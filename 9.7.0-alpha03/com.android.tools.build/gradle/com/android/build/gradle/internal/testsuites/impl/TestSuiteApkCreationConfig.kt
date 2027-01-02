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

import com.android.SdkConstants
import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.component.impl.features.DexingImpl
import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.TestedExtension
import com.android.build.api.variant.ApkPackaging
import com.android.build.api.variant.ComponentIdentity
import com.android.build.api.variant.InternalSources
import com.android.build.api.variant.SourceDirectories
import com.android.build.api.variant.impl.AndroidResourcesImpl
import com.android.build.api.variant.impl.ApkPackagingImpl
import com.android.build.api.variant.impl.FlatSourceDirectoriesImpl
import com.android.build.api.variant.impl.LayeredSourceDirectoriesImpl
import com.android.build.api.variant.impl.SigningConfigImpl
import com.android.build.api.variant.impl.TestSuiteSourceContainer
import com.android.build.gradle.internal.api.TestApkTestSuiteSourceSet
import com.android.build.gradle.internal.component.ApkCreationConfig
import com.android.build.gradle.internal.component.ConsumableCreationConfig
import com.android.build.gradle.internal.component.NestedComponentCreationConfig
import com.android.build.gradle.internal.component.TargetSdkAwareConfig
import com.android.build.gradle.internal.component.TestSuiteCreationConfig
import com.android.build.gradle.internal.component.VariantCreationConfig
import com.android.build.gradle.internal.component.features.DexingCreationConfig
import com.android.build.gradle.internal.component.features.InstrumentationCreationConfig
import com.android.build.gradle.internal.dependency.VariantDependencies
import com.android.build.gradle.internal.dependency.getProvidedClasspath
import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactScope
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ConsumedConfigType
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.MutableTaskContainer
import com.android.build.gradle.internal.services.BuiltInKaptSupportMode
import com.android.build.gradle.internal.variant.VariantPathHelper
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.options.Option
import com.android.build.gradle.options.OptionalBooleanOption
import com.android.build.gradle.options.getOption
import com.android.builder.core.ComponentType
import com.android.builder.core.ComponentTypeImpl
import com.android.builder.errors.IssueReporter
import com.android.utils.appendCapitalized
import java.io.File
import java.util.Locale
import java.util.function.Predicate
import org.gradle.api.JavaVersion
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider

class TestSuiteApkCreationConfig(val testSuite: TestSuiteCreationConfig, val sourceContainer: TestSuiteSourceContainer) :
  ApkCreationConfig,
  NestedComponentCreationConfig,
  ConsumableCreationConfig by testSuite.testedVariant,
  TargetSdkAwareConfig by (testSuite.testedVariant as TargetSdkAwareConfig) {

  // The suite's APK is a test-only APK with no TestComponentCreationConfig, which TEST_APK describes. The tasks that build a TEST_APK
  // treat its classes as test code: for example, R8 keeps all of them (ProguardConfigurableTask).
  override val componentType: ComponentType
    get() = ComponentTypeImpl.TEST_APK

  override val mainVariant: VariantCreationConfig
    get() = testSuite.testedVariant

  override val name: String
    get() = sourceContainer.identifier

  override val baseName: String
    get() = sourceContainer.identifier

  override val applicationId: Provider<String>
    get() = testSuite.testApplicationId

  override val namespace: Provider<String> by lazy {
    val testedExtension = sourceContainer.project.extensions.findByType(TestedExtension::class.java)
    val testNs = testedExtension?.testNamespace
    val issueReporter = testSuite.variantServices.issueReporter
    testSuite.testedVariant.namespace.map { mainNs ->
      if (testNs != null) {
        if (testNs == mainNs) {
          issueReporter.reportError(
            IssueReporter.Type.NAMESPACE_CONFLICT,
            "namespace and testNamespace have the same value (\"$testNs\"), which is not allowed.",
          )
        }
        testNs
      } else {
        "$mainNs.test"
      }
    }
  }

  override val artifacts: ArtifactsImpl
    get() = sourceContainer.artifacts

  override val builtInKaptSupportMode: BuiltInKaptSupportMode
    get() = BuiltInKaptSupportMode.NotSupported

  override val useBuiltInKaptSupport: Boolean
    get() = false

  override fun getBuiltInKotlincOutput(): Provider<Directory>? =
    artifacts.get(InternalArtifactType.BUILT_IN_KOTLINC).takeIf { useBuiltInKotlinSupport }

  override fun getBuiltInKaptArtifact(internalArtifactType: InternalArtifactType<Directory>): Provider<Directory>? = null

  override val testOnlyApk: Boolean
    get() = true

  override val requiresJacocoTransformation: Boolean
    get() = testSuite.codeCoverageEnabled && mainVariant.debuggable && mainVariant.componentType.isAar

  override val instrumentationCreationConfig: InstrumentationCreationConfig?
    get() = null

  override val shouldPackageProfilerDependencies: Boolean
    get() = false

  override val advancedProfilingTransforms: List<String>
    get() = emptyList()

  override val packaging: ApkPackaging by lazy {
    val testedApkConfig = testSuite.testedVariant as? ApkCreationConfig
    if (testedApkConfig != null) {
      testedApkConfig.packaging
    } else {
      val extension = sourceContainer.project.extensions.findByType(CommonExtension::class.java)
      val dslPackaging = extension?.packaging ?: error("Packaging options not found")
      ApkPackagingImpl(dslPackaging, testSuite.variantServices, testSuite.testedVariant.minSdk.apiLevel)
    }
  }

  override val signingConfig: SigningConfigImpl? by lazy {
    val testedApkConfig = testSuite.testedVariant as? ApkCreationConfig
    if (testedApkConfig != null) {
      testedApkConfig.signingConfig
    } else {
      val extension = sourceContainer.project.extensions.findByType(CommonExtension::class.java)
      val dslSigningConfig = extension?.signingConfigs?.findByName("debug") as? com.android.build.gradle.internal.dsl.SigningConfig
      dslSigningConfig?.let {
        SigningConfigImpl(
          it,
          testSuite.variantServices,
          testSuite.testedVariant.minSdk.apiLevel,
          targetApi = null,
          validatedSigningConfig = artifacts.get(InternalArtifactType.VALIDATE_SIGNING_CONFIG),
        )
      }
    }
  }

  override val variantDependencies: VariantDependencies by lazy {
    val classpath = sourceContainer.suiteSourceClasspath
    VariantDependencies(
      variantName = name,
      // The suite's test APK is a test component of testedVariant, which ANDROID_TEST describes. For a tested application or dynamic
      // feature, VariantDependencies.getArtifactCollection subtracts the classes, Java resources and manifests already packaged in the
      // tested APK from the runtime classpath.
      componentType = ComponentTypeImpl.ANDROID_TEST,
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

  override val providedOnlyClasspath: FileCollection by lazy {
    getProvidedClasspath(
      compileClasspath =
        variantDependencies.getArtifactCollection(
          ConsumedConfigType.COMPILE_CLASSPATH,
          ArtifactScope.ALL,
          AndroidArtifacts.ArtifactType.CLASSES_JAR,
        ),
      runtimeClasspath =
        variantDependencies.getArtifactCollection(
          ConsumedConfigType.RUNTIME_CLASSPATH,
          ArtifactScope.ALL,
          AndroidArtifacts.ArtifactType.CLASSES_JAR,
        ),
    )
  }

  override fun computeLocalFileDependencies(filePredicate: Predicate<File>): FileCollection =
    variantDependencies.computeLocalFileDependencies(testSuite.variantServices, filePredicate)

  override fun computeLocalPackagedJars(): FileCollection = computeLocalFileDependencies { file ->
    file.name.lowercase(Locale.US).endsWith(SdkConstants.DOT_JAR)
  }

  override val dexing: DexingCreationConfig by lazy {
    DexingImpl(
      component = this,
      multiDexEnabledFromDsl = null,
      multiDexProguardFile = null,
      multiDexKeepFile = null,
      internalServices = testSuite.variantServices,
    )
  }

  override val enableApiModeling: Boolean
    get() =
      (testSuite.testedVariant as? ApkCreationConfig)?.enableApiModeling
        ?: (testSuite.services.projectOptions.get(OptionalBooleanOption.ENABLE_API_MODELING_AND_GLOBAL_SYNTHETICS)
          ?: !testSuite.testedVariant.debuggable)

  override val enableGlobalSynthetics: Boolean
    get() =
      (testSuite.testedVariant as? ApkCreationConfig)?.enableGlobalSynthetics
        ?: run {
          val enableForDebug = testSuite.services.projectOptions.get(BooleanOption.ENABLE_GLOBAL_SYNTHETICS_FOR_ALL_DEBUG_BUILDS)
          val legacyBehavior = !testSuite.testedVariant.debuggable || isJavaLanguageLevelAbove14()
          testSuite.services.projectOptions.get(OptionalBooleanOption.ENABLE_API_MODELING_AND_GLOBAL_SYNTHETICS)
            ?: (enableForDebug || legacyBehavior)
        }

  private fun isJavaLanguageLevelAbove14(): Boolean {
    return testSuite.global.compileOptions.sourceCompatibility.isCompatibleWith(JavaVersion.VERSION_14) &&
      testSuite.global.compileOptions.targetCompatibility.isCompatibleWith(JavaVersion.VERSION_14)
  }

  override val androidResources: AndroidResourcesImpl
    get() = testSuite.testedVariant.androidResources ?: error("Android resources are required for Test Suite APK")

  override val isForceAotCompilation: Boolean
    get() = false

  override val taskContainer: MutableTaskContainer by lazy { MutableTaskContainer() }

  override val sources: InternalSources by lazy { TestSuiteSources(testSuite.testedVariant.sources, sourceContainer) }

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
}

class TestSuiteSources(val delegate: InternalSources, val sourceContainer: TestSuiteSourceContainer) : InternalSources by delegate {
  override val java: FlatSourceDirectoriesImpl?
    get() = (sourceContainer.source as? TestApkTestSuiteSourceSet)?.java

  override val kotlin: FlatSourceDirectoriesImpl?
    get() = (sourceContainer.source as? TestApkTestSuiteSourceSet)?.kotlin

  override val assets: LayeredSourceDirectoriesImpl?
    get() = null

  override val res: LayeredSourceDirectoriesImpl?
    get() = (sourceContainer.source as? TestApkTestSuiteSourceSet)?.res

  override val jniLibs: LayeredSourceDirectoriesImpl?
    get() = null

  override val resources: FlatSourceDirectoriesImpl?
    get() = (sourceContainer.source as? TestApkTestSuiteSourceSet)?.resources

  override val baselineProfiles: FlatSourceDirectoriesImpl?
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

  override fun java(action: (FlatSourceDirectoriesImpl) -> Unit) {
    java?.let(action)
  }

  override fun kotlin(action: (FlatSourceDirectoriesImpl) -> Unit) {
    kotlin?.let(action)
  }

  override fun res(action: (LayeredSourceDirectoriesImpl) -> Unit) {
    res?.let(action)
  }

  override fun assets(action: (LayeredSourceDirectoriesImpl) -> Unit) {
    assets?.let(action)
  }

  override fun jniLibs(action: (LayeredSourceDirectoriesImpl) -> Unit) {
    jniLibs?.let(action)
  }

  override fun resources(action: (FlatSourceDirectoriesImpl) -> Unit) {
    resources?.let(action)
  }

  override fun baselineProfiles(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun aidl(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun renderscript(action: (FlatSourceDirectoriesImpl) -> Unit) {}

  override fun shaders(action: (LayeredSourceDirectoriesImpl) -> Unit) {}

  override fun mlModels(action: (LayeredSourceDirectoriesImpl) -> Unit) {}
}

class TestSuitePathHelper(
  val sourceContainer: TestSuiteSourceContainer,
  val testedVariantPathHelper: VariantPathHelper,
  componentIdentity: ComponentIdentity,
  projectOptionsLookup: (Option<*>) -> Any?,
  fileCreator: (Any) -> File,
) :
  VariantPathHelper(
    buildDirectory = testedVariantPathHelper.buildDirectory,
    componentIdentity = componentIdentity,
    componentType = ComponentTypeImpl.TEST_APK,
    directorySegmentsLambda = { emptyList() },
    baseNameLambda = { sourceContainer.identifier },
    baseNameWithSplitsLambda = { splitName -> "main-$splitName" },
    projectOptionsLookup = projectOptionsLookup,
    fileCreator = fileCreator,
  ) {
  override val dirName: String
    get() = sourceContainer.identifier

  override val baseName: String
    get() = sourceContainer.identifier
}
