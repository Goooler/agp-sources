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

package com.android.build.gradle.internal.testsuites.impl

import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.component.impl.LifecycleTasksImpl
import com.android.build.api.component.impl.getMainTargetSdkVersion
import com.android.build.api.variant.AndroidVersion
import com.android.build.api.variant.Component
import com.android.build.api.variant.InternalSources
import com.android.build.api.variant.JavaCompilation
import com.android.build.api.variant.SourceDirectories
import com.android.build.api.variant.impl.FlatSourceDirectoriesImpl
import com.android.build.api.variant.impl.LayeredSourceDirectoriesImpl
import com.android.build.api.variant.impl.TestSuiteSourceContainer
import com.android.build.gradle.internal.api.HostJarTestSuiteSourceSet
import com.android.build.gradle.internal.component.ApplicationCreationConfig
import com.android.build.gradle.internal.component.ComponentCreationConfig
import com.android.build.gradle.internal.component.HostTestCreationConfig
import com.android.build.gradle.internal.component.TestSuiteCreationConfig
import com.android.build.gradle.internal.component.VariantCreationConfig
import com.android.build.gradle.internal.component.features.AndroidResourcesCreationConfig
import com.android.build.gradle.internal.dependency.VariantDependencies
import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.MutableTaskContainer
import com.android.build.gradle.internal.services.BuiltInKaptSupportMode
import com.android.build.gradle.internal.variant.VariantPathHelper
import com.android.build.gradle.options.getOption
import com.android.builder.core.ComponentType
import com.android.builder.core.ComponentTypeImpl
import com.android.utils.appendCapitalized
import java.io.File
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test

class TestSuiteHostJarCreationConfig(val testSuite: TestSuiteCreationConfig, val sourceContainer: TestSuiteSourceContainer) :
  HostTestCreationConfig, Component by (testSuite.testedVariant as Component), ComponentCreationConfig by testSuite.testedVariant {

  override val componentType: ComponentType
    get() = ComponentTypeImpl.UNIT_TEST

  // HostTestCreationConfig
  override val hostTestName: String
    get() = testSuite.name

  override fun runTestTaskConfigurationActions(testTask: TaskProvider<out Test>) {
    // Handled by HostJarTestSuiteTaskManager
  }

  override val codeCoverageEnabled: Boolean
    get() = testSuite.codeCoverageEnabled

  // HostTest
  override val androidResourcesIncluded: Boolean
    get() = testSuite.androidResourcesIncluded

  override fun configureTestTask(action: (Test) -> Unit) {
    // No-op
  }

  override fun withTestTaskProvider(action: (TaskProvider<out Test>) -> Unit) {
    // No-op
  }

  // TestComponent
  override val manifestPlaceholders: MapProperty<String, String> by lazy {
    manifestPlaceholdersCreationConfig?.placeholders
      ?: services.mapProperty(String::class.java, String::class.java).also { it.set(emptyMap<String, String>()) }
  }

  // TestComponentCreationConfig
  override fun <T> onTestedVariant(action: (VariantCreationConfig) -> T): T {
    return action(testSuite.testedVariant)
  }

  // NestedComponentCreationConfig
  override val mainVariant: VariantCreationConfig
    get() = testSuite.testedVariant

  // TestCreationConfig
  override val targetSdkVersion: AndroidVersion
    get() = global.unitTestOptions.targetSdkVersion ?: getMainTargetSdkVersion()

  override val instrumentationRunner: Provider<String>
    get() = testSuite.services.provider { "androidx.test.runner.AndroidJUnitRunner" }

  override val testedApplicationId: Provider<String>
    get() = testSuite.testedVariant.applicationId

  // ComponentCreationConfig overrides
  override val name: String
    get() = sourceContainer.identifier

  override val artifacts: ArtifactsImpl
    get() = sourceContainer.artifacts

  override val builtInKaptSupportMode: BuiltInKaptSupportMode
    get() = BuiltInKaptSupportMode.NotSupported

  override val useBuiltInKaptSupport: Boolean
    get() = false

  override fun getBuiltInKotlincOutput(): Provider<Directory>? =
    artifacts.get(InternalArtifactType.BUILT_IN_KOTLINC).takeIf { useBuiltInKotlinSupport }

  override fun getBuiltInKaptArtifact(internalArtifactType: InternalArtifactType<Directory>): Provider<Directory>? = null

  override val taskContainer: MutableTaskContainer by lazy { MutableTaskContainer() }

  override val sources: InternalSources by lazy { TestSuiteHostJarSources(testSuite.testedVariant.sources, sourceContainer) }

  override val androidResourcesCreationConfig: AndroidResourcesCreationConfig? by lazy {
    val baseConfig = testSuite.testedVariant.androidResourcesCreationConfig ?: return@lazy null
    if (hasLinkedRClasses()) {
      object : AndroidResourcesCreationConfig by baseConfig {
        override val compiledRClassArtifact: Provider<RegularFile>
          get() = artifacts.get(InternalArtifactType.COMPILE_AND_RUNTIME_R_CLASS_JAR)

        override fun getCompiledRClasses(configType: AndroidArtifacts.ConsumedConfigType): FileCollection =
          services.fileCollection(compiledRClassArtifact)
      }
    } else {
      baseConfig
    }
  }

  /**
   * Whether this suite links its own Android resources and generates [InternalArtifactType.COMPILE_AND_RUNTIME_R_CLASS_JAR] (see
   * [HostJarTestSuiteTaskManager.setupAndroidResourceTasks]): Android resources are enabled for a tested library or application.
   */
  internal fun hasLinkedRClasses(): Boolean =
    HostJarTestSuiteTaskManager.hasAndroidResources(testSuite) &&
      (testSuite.testedVariant.componentType.isAar || testSuite.testedVariant is ApplicationCreationConfig)

  override val variantDependencies: VariantDependencies by lazy {
    val classpath = sourceContainer.suiteSourceClasspath
    VariantDependencies(
      variantName = name,
      componentType = ComponentTypeImpl.UNIT_TEST,
      compileClasspath = classpath.compileClasspath,
      runtimeClasspath = classpath.runtimeClasspath,
      lintChecksClasspath = testSuite.testedVariant.variantDependencies.lintChecksClasspath,
      sourceSetRuntimeConfigurations = listOf(classpath.runtimeClasspath),
      sourceSetImplementationConfigurations = emptyList(),
      elements = emptyMap(),
      providedClasspath = testSuite.testedVariant.variantDependencies.runtimeClasspath,
      annotationProcessorConfiguration = null,
      reverseMetadataValuesConfiguration = null,
      testedVariant = testSuite.testedVariant,
      project = sourceContainer.project,
      projectOptions = testSuite.services.projectOptions,
      isSelfInstrumenting = false,
      sourceSetConfigurationsMap = emptyMap(),
    )
  }

  override val paths: VariantPathHelper by lazy {
    TestSuitePathHelper(
      sourceContainer = sourceContainer,
      testedVariantPathHelper = testSuite.testedVariant.paths,
      componentIdentity = testSuite.testedVariant,
      projectOptionsLookup = testSuite.services.projectOptions::getOption,
      fileCreator = testSuite.services::file,
    )
  }

  override fun computeTaskNameInternal(prefix: String, suffix: String): String = prefix.appendCapitalized(name, suffix)

  override fun computeTaskNameInternal(prefix: String): String = prefix.appendCapitalized(name)

  // Ambiguity resolution from multiple delegation
  override val compileClasspath: FileCollection
    get() = testSuite.testedVariant.compileClasspath

  override val debuggable: Boolean
    get() = testSuite.testedVariant.debuggable

  override val javaCompilation: JavaCompilation
    get() = testSuite.testedVariant.javaCompilation

  override val lifecycleTasks: LifecycleTasksImpl
    get() = testSuite.testedVariant.lifecycleTasks

  override val namespace: Provider<String>
    get() = testSuite.testedVariant.namespace

  override val buildType: String?
    get() = testSuite.testedVariant.buildType

  override val flavorName: String?
    get() = testSuite.testedVariant.flavorName

  override val productFlavors: List<Pair<String, String>>
    get() = testSuite.testedVariant.productFlavors
}

class TestSuiteHostJarSources(val delegate: InternalSources, val sourceContainer: TestSuiteSourceContainer) : InternalSources by delegate {
  override val java: FlatSourceDirectoriesImpl?
    get() = (sourceContainer.source as? HostJarTestSuiteSourceSet)?.java

  override val kotlin: FlatSourceDirectoriesImpl?
    get() = (sourceContainer.source as? HostJarTestSuiteSourceSet)?.kotlin

  override val jniLibs: LayeredSourceDirectoriesImpl?
    get() = null

  override val resources: FlatSourceDirectoriesImpl?
    get() = (sourceContainer.source as? HostJarTestSuiteSourceSet)?.resources

  override val baselineProfiles: FlatSourceDirectoriesImpl?
    get() = null

  override val keepRules: FlatSourceDirectoriesImpl?
    get() = null

  override val aidl: FlatSourceDirectoriesImpl?
    get() = null

  override val renderscript: FlatSourceDirectoriesImpl?
    get() = null

  override val shaders: LayeredSourceDirectoriesImpl?
    get() = null

  override val mlModels: LayeredSourceDirectoriesImpl?
    get() = null

  override val extraSources: Collection<FlatSourceDirectoriesImpl>
    get() = emptyList()

  override fun getByName(name: String): SourceDirectories.Flat =
    throw UnsupportedOperationException("Custom source directories ($name) are not supported on test suites.")

  override val manifestFile: File
    get() = (sourceContainer.source as? HostJarTestSuiteSourceSet)?.manifestFileCandidate ?: delegate.manifestFile

  override val manifestOverlayFiles: Provider<List<File>>
    get() = sourceContainer.project.providers.provider { emptyList() }

  override fun java(action: (FlatSourceDirectoriesImpl) -> Unit) {
    java?.let(action)
  }

  override fun kotlin(action: (FlatSourceDirectoriesImpl) -> Unit) {
    kotlin?.let(action)
  }

  override fun jniLibs(action: (LayeredSourceDirectoriesImpl) -> Unit) {
    jniLibs?.let(action)
  }

  override fun resources(action: (FlatSourceDirectoriesImpl) -> Unit) {
    resources?.let(action)
  }

  override fun baselineProfiles(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun keepRules(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun aidl(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun renderscript(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun shaders(action: (LayeredSourceDirectoriesImpl) -> Unit) {}

  override fun mlModels(action: (LayeredSourceDirectoriesImpl) -> Unit) {}
}
