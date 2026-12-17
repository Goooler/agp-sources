/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.build.gradle.internal.dsl

import com.android.build.api.dsl.AgpTestSuiteDependencies
import com.android.build.api.dsl.AgpTestSuiteTarget
import com.android.build.api.dsl.RobolectricTestSuite
import com.android.build.api.dsl.UnitTestSuite
import com.android.build.gradle.internal.services.DslServices
import javax.inject.Inject
import org.gradle.api.Action
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.artifacts.dsl.DependencyHandler
import org.gradle.api.provider.ProviderFactory

/**
 * Base implementation of the host test suite DSL types, [UnitTestSuite] (`testOptions.unitTestSuites`) and [RobolectricTestSuite]
 * (`testOptions.robolectricTests`), which declare the same members.
 *
 * Captures user-facing DSL configuration and buffers `dependencies { ... }` actions until the underlying [HostJarAgpTestSuiteImpl] is
 * instantiated when the suite is bridged into `testOptions.customSuites`.
 */
abstract class HostJarTestSuiteImpl(private val _name: String, dslServices: DslServices) : Named {

  override fun getName(): String = _name

  // Implemented by the DSL decorator, which also generates the Groovy setter for the list. HostJarAgpTestSuiteImpl reads targetVariants and
  // codeCoverage.
  abstract val targetVariants: MutableList<String>

  /** Adds one or more target variants to [targetVariants] (Groovy DSL convenience matching [AgpTestSuiteImpl]). */
  fun targetVariants(vararg targetVariants: String) = this.targetVariants.addAll(targetVariants)

  abstract var codeCoverage: Boolean

  val targets: NamedDomainObjectContainer<AgpTestSuiteTarget> =
    dslServices.domainObjectContainer(AgpTestSuiteTarget::class.java) { targetName ->
      AgpTestSuiteTargetImpl(targetName)
    }

  internal val dependenciesActions = mutableListOf<AgpTestSuiteDependencies.() -> Unit>()
  internal var dependenciesHandler: ((AgpTestSuiteDependencies.() -> Unit) -> Unit)? = null

  fun dependencies(action: AgpTestSuiteDependencies.() -> Unit) {
    val handler = dependenciesHandler
    if (handler != null) {
      handler(action)
    } else {
      dependenciesActions.add(action)
    }
  }

  /** Configures the suite's dependencies (Groovy DSL and Gradle Action support). */
  fun dependencies(action: Action<AgpTestSuiteDependencies>) {
    dependencies { action.execute(this) }
  }
}

/** Implementation of [UnitTestSuite], declared in `testOptions.unitTestSuites`. */
abstract class UnitTestSuiteImpl @Inject constructor(name: String, dslServices: DslServices) :
  HostJarTestSuiteImpl(name, dslServices), UnitTestSuite

/** Implementation of [RobolectricTestSuite], declared in `testOptions.robolectricTests`. */
abstract class RobolectricTestSuiteImpl @Inject constructor(name: String, dslServices: DslServices) :
  HostJarTestSuiteImpl(name, dslServices), RobolectricTestSuite {

  abstract override var robolectricVersion: String?
}

/**
 * The suite registered in `testOptions.customSuites` for a [UnitTestSuite] or a [RobolectricTestSuite].
 *
 * It sets what a `customSuites` host suite has to set by hand:
 * 1. A `hostJar` source container (`src/<suite>/`), with Android resources on or off depending on [androidResourcesIncluded].
 * 2. The JUnit Vintage and JUnit Jupiter engines, so the suite runs JUnit 4 and JUnit 5 tests. The JUnit BOM, both engines and the JUnit
 *    Platform launcher are added to the engine dependencies, which go on the host test runtime classpath only.
 * 3. A `default` target when the suite declares no target ([defaultTargetName]).
 */
abstract class HostJarAgpTestSuiteImpl(
  private val dslSuite: HostJarTestSuiteImpl,
  dslServices: DslServices,
  androidResourcesIncluded: Boolean,
  dependencyHandler: DependencyHandler,
) : AgpTestSuiteImpl(dslSuite.name, dslServices, androidResourcesIncluded) {

  override val targetVariants: MutableList<String>
    get() = dslSuite.targetVariants

  override var codeCoverage: Boolean
    get() = dslSuite.codeCoverage
    set(value) {
      dslSuite.codeCoverage = value
    }

  override fun getTargets(): NamedDomainObjectContainer<AgpTestSuiteTarget> = dslSuite.targets

  init {
    requiresUpdateTask = false

    useJunitEngine {
      includeEngines.add(JUNIT_VINTAGE_ENGINE_ID)
      includeEngines.add(JUNIT_JUPITER_ENGINE_ID)
      enginesDependencies.add(dependencyHandler.platform("org.junit:junit-bom:$JUNIT_ENGINES_VERSION"))
      enginesDependencies.add(dependencyHandler.create("org.junit.vintage:junit-vintage-engine:$JUNIT_ENGINES_VERSION"))
      enginesDependencies.add(dependencyHandler.create("org.junit.jupiter:junit-jupiter-engine:$JUNIT_ENGINES_VERSION"))
      enginesDependencies.add(dependencyHandler.create("org.junit.platform:junit-platform-launcher:$JUNIT_PLATFORM_LAUNCHER_VERSION"))
    }

    // Creates the hostJar source container (src/<suite>/java, kotlin, resources) even if the suite declares no dependencies, and replays
    // any dependencies { ... } blocks declared before this suite was bridged.
    hostJar {
      dslSuite.dependenciesHandler = { action -> this.dependencies(action) }
      dslSuite.dependenciesActions.forEach { this.dependencies(it) }
      dslSuite.dependenciesActions.clear()
    }
  }

  override val defaultTargetName: String
    get() = DEFAULT_TARGET_NAME

  companion object {
    /** The JUnit Platform engine identifier for JUnit 4 tests. */
    const val JUNIT_VINTAGE_ENGINE_ID = "junit-vintage"

    /** The JUnit Platform engine identifier for JUnit 5 tests. */
    const val JUNIT_JUPITER_ENGINE_ID = "junit-jupiter"

    /** Name of the target used when the suite declares no target. */
    const val DEFAULT_TARGET_NAME = "default"

    // Update the default JUnit versions documented in UnitTestSuite and RobolectricTestSuite KDoc when bumping these.
    /** Version of the JUnit Jupiter and JUnit Vintage engines, and of the JUnit BOM, added to the engine dependencies. */
    const val JUNIT_ENGINES_VERSION = "5.13.3"

    /** Version of the JUnit Platform launcher added to the engine dependencies. */
    const val JUNIT_PLATFORM_LAUNCHER_VERSION = "1.13.3"
  }
}

/** The suite registered in `testOptions.customSuites` for a [UnitTestSuite]: no Android resources. */
open class UnitAgpTestSuiteImpl
@Inject
constructor(unitSuite: UnitTestSuiteImpl, dslServices: DslServices, dependencyHandler: DependencyHandler) :
  HostJarAgpTestSuiteImpl(unitSuite, dslServices, androidResourcesIncluded = false, dependencyHandler)

/**
 * The suite registered in `testOptions.customSuites` for a [RobolectricTestSuite]: Android resources on, and
 * `org.robolectric:robolectric:<robolectricVersion>` added to the suite's `implementation` dependencies.
 */
open class RobolectricAgpTestSuiteImpl
@Inject
constructor(
  private val robolectricSuite: RobolectricTestSuiteImpl,
  dslServices: DslServices,
  dependencyHandler: DependencyHandler,
  providers: ProviderFactory,
) : HostJarAgpTestSuiteImpl(robolectricSuite, dslServices, androidResourcesIncluded = true, dependencyHandler) {

  /** Trimmed [RobolectricTestSuite.robolectricVersion], or null if it is not set or blank (see `validateRobolectricTestSuites`). */
  internal val robolectricVersion: String?
    get() = robolectricSuite.robolectricVersion?.trim()?.takeIf { it.isNotEmpty() }

  init {
    // This suite may be created before the user's DSL block sets robolectricVersion, so read it lazily. When unset or blank, the
    // provider is absent so no broken dependency is added to the compile classpath during IDE sync while the SyncIssue is reported.
    val versionProvider = providers.provider { robolectricVersion }
    hostJar { dependencies { implementation.add(versionProvider.map { dependencyHandler.create("$ROBOLECTRIC_MODULE:$it") }) } }
  }

  companion object {
    /** The Robolectric module added to the suite's dependencies. */
    const val ROBOLECTRIC_MODULE = "org.robolectric:robolectric"
  }
}
