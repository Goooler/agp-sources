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

import com.android.Version
import com.android.build.api.dsl.AgpTestSuiteDependencies
import com.android.build.api.dsl.AgpTestSuiteInputParameters
import com.android.build.api.dsl.AgpTestSuiteTarget
import com.android.build.api.dsl.AndroidTestSuite
import com.android.build.api.dsl.InstrumentationRunner
import com.android.build.gradle.internal.services.DslServices
import com.android.builder.model.TestOptions.Execution
import com.android.builder.model.v2.ide.ProjectType
import com.android.utils.HelpfulEnumConverter
import com.google.common.base.Preconditions
import com.google.common.base.Verify
import javax.inject.Inject
import org.gradle.api.Action
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.artifacts.dsl.DependencyHandler

/** Implementation of [InstrumentationRunner]. The AGP DSL decorator implements its properties. */
abstract class InstrumentationRunnerImpl @Inject constructor(dslServices: DslServices) : InstrumentationRunner {
  abstract override var className: String?
  abstract override val arguments: MutableMap<String, String>
}

/**
 * Implementation of [AndroidTestSuite], the `testOptions.androidTestSuites { ... }` DSL.
 *
 * Captures user-facing DSL configuration and buffers `dependencies { ... }` actions until the underlying [AndroidAgpTestSuiteImpl] is
 * instantiated when the suite is bridged into `testOptions.customSuites`. The AGP DSL decorator implements the abstract properties and the
 * `instrumentationRunner {}` block.
 */
abstract class AndroidTestSuiteImpl @Inject constructor(private val _name: String, dslServices: DslServices) : AndroidTestSuite {

  override fun getName(): String = _name

  abstract override val targetVariants: MutableList<String>

  /** Adds one or more target variants to [targetVariants] (Groovy DSL convenience matching [AgpTestSuiteImpl]). */
  fun targetVariants(vararg targetVariants: String) = this.targetVariants.addAll(targetVariants)

  abstract override var codeCoverage: Boolean

  abstract override val instrumentationRunner: InstrumentationRunner

  private var _execution = Execution.HOST

  override var execution: String
    get() = Verify.verifyNotNull(EXECUTION_CONVERTER.reverse().convert(_execution), "No string representation for enum.")
    set(value) {
      @Suppress("NULLABILITY_MISMATCH_BASED_ON_JAVA_ANNOTATIONS")
      _execution = Preconditions.checkNotNull(EXECUTION_CONVERTER.convert(value), "The value of `execution` cannot be null.")
    }

  abstract override var animationsDisabled: Boolean

  override val targets: NamedDomainObjectContainer<AgpTestSuiteTarget> =
    dslServices.domainObjectContainer(AgpTestSuiteTarget::class.java) { targetName ->
      AgpTestSuiteTargetImpl(targetName)
    }

  internal val dependenciesActions = mutableListOf<AgpTestSuiteDependencies.() -> Unit>()
  internal var dependenciesHandler: ((AgpTestSuiteDependencies.() -> Unit) -> Unit)? = null

  override fun dependencies(action: AgpTestSuiteDependencies.() -> Unit) {
    val handler = dependenciesHandler
    if (handler != null) {
      handler(action)
    } else {
      dependenciesActions.add(action)
    }
  }

  fun dependencies(action: Action<AgpTestSuiteDependencies>) {
    dependencies { action.execute(this) }
  }

  companion object {
    private val EXECUTION_CONVERTER = HelpfulEnumConverter(Execution::class.java)

    /** Suite names become a segment of the generated test application ID, so they must be valid package name segments. */
    private val VALID_SUITE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*")

    internal fun isValidSuiteName(name: String): Boolean = VALID_SUITE_NAME.matches(name)
  }
}

/**
 * Internal AGP test suite for an [AndroidTestSuite], bridged into `testOptions.customSuites`.
 *
 * It wires what a generic custom suite would configure by hand:
 * 1. A `testApk` source container in `src/<suite>/`.
 * 2. The Android Test Engine and its result listener at the AGP version, and the JUnit Platform ([JUNIT_PLATFORM_VERSION]).
 * 3. The [AgpTestSuiteInputParameters.TEST_APKS], [AgpTestSuiteInputParameters.AAPT2_EXECUTABLE],
 *    [AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE], [AgpTestSuiteInputParameters.ANIMATIONS_DISABLED] and
 *    [AgpTestSuiteInputParameters.TEST_UTIL_APKS] inputs, plus [AgpTestSuiteInputParameters.TESTED_APKS] for modules other than libraries,
 *    whose test APK instruments itself.
 * 4. A `default` target when the suite declares none (see [defaultTargetName]).
 */
open class AndroidAgpTestSuiteImpl
@Inject
constructor(
  internal val androidTestSuite: AndroidTestSuiteImpl,
  dslServices: DslServices,
  dependencyHandler: DependencyHandler,
) : AgpTestSuiteImpl(androidTestSuite.getName(), dslServices, false) {

  override val targetVariants: MutableList<String>
    get() = androidTestSuite.targetVariants

  override var codeCoverage: Boolean
    get() = androidTestSuite.codeCoverage
    set(value) {
      androidTestSuite.codeCoverage = value
    }

  override fun getTargets(): NamedDomainObjectContainer<AgpTestSuiteTarget> = androidTestSuite.targets

  override val defaultTargetName: String
    get() = DEFAULT_TARGET_NAME

  init {
    testApk {
      androidTestSuite.dependenciesHandler = { action -> this.dependencies(action) }
      androidTestSuite.dependenciesActions.forEach { this.dependencies(it) }
      androidTestSuite.dependenciesActions.clear()
    }

    useJunitEngine {
      includeEngines.add(ANDROID_TEST_ENGINE_ID)
      inputs.addAll(
        listOf(
          AgpTestSuiteInputParameters.TEST_APKS,
          AgpTestSuiteInputParameters.AAPT2_EXECUTABLE,
          AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE,
          AgpTestSuiteInputParameters.ANIMATIONS_DISABLED,
          AgpTestSuiteInputParameters.TEST_UTIL_APKS,
        )
      )
      if (dslServices.projectType != ProjectType.LIBRARY) {
        inputs.add(AgpTestSuiteInputParameters.TESTED_APKS)
      }

      // The Android Test Engine is released with AGP, so it always resolves to the AGP version.
      val engineVersion = Version.ANDROID_GRADLE_PLUGIN_VERSION
      enginesDependencies.add(dependencyHandler.create("com.android.tools.androidtest:android-test-engine:$engineVersion"))
      enginesDependencies.add(dependencyHandler.create("com.android.tools.androidtest:android-test-engine-result-listener:$engineVersion"))
      enginesDependencies.add(dependencyHandler.create("org.junit.platform:junit-platform-engine:$JUNIT_PLATFORM_VERSION"))
      enginesDependencies.add(dependencyHandler.create("org.junit.platform:junit-platform-launcher:$JUNIT_PLATFORM_VERSION"))
    }
  }

  companion object {
    const val ANDROID_TEST_ENGINE_ID = "android-test-engine"

    /** The JUnit Platform version used with the Android Test Engine, as in `AndroidTestEngineConfigurer`. */
    const val JUNIT_PLATFORM_VERSION = "1.12.0"

    /** The target used when a suite declares no targets. It runs on adb-connected devices. */
    const val DEFAULT_TARGET_NAME = "default"

    /** The runner used when neither the suite DSL nor the suite manifest names one. */
    const val DEFAULT_INSTRUMENTATION_RUNNER = "androidx.test.runner.AndroidJUnitRunner"
  }
}
