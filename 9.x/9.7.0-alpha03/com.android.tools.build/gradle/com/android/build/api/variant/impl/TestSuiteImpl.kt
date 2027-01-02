/*
 * Copyright (C) 2025 The Android Open Source Project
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

package com.android.build.api.variant.impl

import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.component.impl.computeTaskName
import com.android.build.api.dsl.AgpTestSuiteInputParameters
import com.android.build.api.dsl.DefaultConfig
import com.android.build.api.dsl.TestTaskContext
import com.android.build.api.variant.JUnitEngineSpec
import com.android.build.api.variant.TestSuite
import com.android.build.api.variant.TestSuiteSourceSet
import com.android.build.api.variant.VariantBuilder
import com.android.build.gradle.internal.component.ApplicationCreationConfig
import com.android.build.gradle.internal.component.TestSuiteCreationConfig
import com.android.build.gradle.internal.component.TestSuiteTargetCreationConfig
import com.android.build.gradle.internal.component.VariantCreationConfig
import com.android.build.gradle.internal.core.dsl.MultiVariantComponentDslInfo
import com.android.build.gradle.internal.core.dsl.VariantDslInfo
import com.android.build.gradle.internal.core.dsl.impl.getInstrumentationRunner
import com.android.build.gradle.internal.dsl.AndroidAgpTestSuiteImpl
import com.android.build.gradle.internal.dsl.BackupAgpTestSuiteImpl
import com.android.build.gradle.internal.dsl.TestSuiteHostJarSpecImpl
import com.android.build.gradle.internal.manifest.ManifestDataProvider
import com.android.build.gradle.internal.services.TaskCreationServices
import com.android.build.gradle.internal.services.VariantServices
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationConfig
import com.android.build.gradle.internal.testing.INSTRUMENTATION_RUNNER_CLASS_KEY
import com.android.build.gradle.internal.testing.INSTRUMENTATION_TARGET_PACKAGE_ID_KEY
import com.android.build.gradle.internal.testing.TEST_PACKAGE_ID_KEY
import com.android.build.gradle.internal.testsuites.impl.JUnitEngineSpecForVariantBuilder
import com.android.build.gradle.internal.testsuites.impl.TestSuiteBuilderImpl
import com.android.build.gradle.internal.variant.VariantComponentInfo
import com.android.builder.dexing.DexingType
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test

/** Implementation of [TestSuite] for test suites declared via the DSL. */
class TestSuiteImpl
internal constructor(
  testSuiteBuilder: TestSuiteBuilderImpl,
  override val sourceContainers: Collection<TestSuiteSourceContainer>,
  val testedVariantComponent: VariantComponentInfo<VariantBuilder, VariantDslInfo, VariantCreationConfig>,
  override val global: GlobalTaskCreationConfig,
  override val variantServices: VariantServices,
  override val services: TaskCreationServices,
  override val artifacts: ArtifactsImpl,
  val defaultConfig: DefaultConfig,
  override val manifestDataProviderBuilder: (File) -> ManifestDataProvider,
) : TestSuite, TestSuiteCreationConfig {

  private val _name = testSuiteBuilder.name
  private val _testSuite = testSuiteBuilder.testSuite

  //
  // Public APIs
  //
  override fun getName() = _name

  private val _junitEngineSpec =
    JUnitEngineSpecImplForVariant(
      testSuiteBuilder.junitEngineSpec as JUnitEngineSpecForVariantBuilder,
      { variantServices.mapPropertyOf(String::class.java, String::class.java, mapOf()) },
    )

  override val junitEngineSpec: JUnitEngineSpec
    get() = _junitEngineSpec

  override val testedVariant: VariantCreationConfig
    get() = testedVariantComponent.variant

  private val requiresDevices: Boolean =
    junitEngineSpec.inputs.any {
      it == AgpTestSuiteInputParameters.TESTED_APKS || it == AgpTestSuiteInputParameters.TEST_APKS
    }

  override val targets: Map<String, TestSuiteTargetCreationConfig> =
    testSuiteBuilder.targets.mapValues { entry ->
      val uniqueTargetName = if (requiresDevices) entry.value.uniqueName() else entry.value.name
      TestSuiteTargetImpl(
        entry.value,
        computeTaskName(
          testedVariant.name,
          "test",
          "${_name.capitalizeFirstChar()}${uniqueTargetName.capitalizeFirstChar()}TestSuite",
        ),
        requiresDevices = requiresDevices,
      )
    }

  override val requiresUpdateTask: Provider<Boolean> = variantServices.provider { testSuiteBuilder.testSuite.requiresUpdateTask }

  override val sources: Collection<TestSuiteSourceSet>
    get() = sourceContainers.map { it.source }

  @Synchronized
  override fun configureTestTasks(action: Test.(context: TestTaskContext) -> Unit) {
    variantTestTaskConfigActions.add(action)
  }

  @Synchronized
  override fun withTestTaskProviders(action: TaskProvider<out Test>.(context: TestTaskContext) -> Unit) {
    testTaskProviderConfigActions.add(action)
  }

  override val codeCoverageEnabled: Boolean = testSuiteBuilder._enableCodeCoverage

  /**
   * Whether Android resources are enabled for this test suite.
   *
   * When the suite declares a `hostJar {}` source container, [TestSuiteHostJarSpecImpl.enableAndroidResources] is authoritative so that
   * user configuration in `hostJar { enableAndroidResources = ... }` takes effect; otherwise this falls back to the suite type's default
   * ([com.android.build.gradle.internal.dsl.AgpTestSuiteImpl.androidResourcesIncluded]).
   */
  override val androidResourcesIncluded: Boolean =
    _testSuite.getSourceContainers().filterIsInstance<TestSuiteHostJarSpecImpl>().firstOrNull()?.enableAndroidResources
      ?: _testSuite.androidResourcesIncluded

  override fun instrumentationRunner(source: TestSuiteSourceSet.TestApk): Provider<String> {
    // Backup tests require BackupRestoreTestRunner (which survives app process
    // death across backup/restore cycles) so ProcessTestManifest generates
    // the matching <instrumentation> declaration in the Test APK manifest.
    if (_testSuite is BackupAgpTestSuiteImpl) {
      return variantServices.provider { "androidx.test.backup.BackupRestoreTestRunner" }
    }
    val manifestDataProv = manifestDataProviderBuilder(source.manifestFile)
    // Android test suites resolve their runner from instrumentationRunner.className,
    // then the suite manifest's <instrumentation android:name>, then AndroidJUnitRunner,
    // without falling back to defaultConfig or flavor runners.
    if (_testSuite is AndroidAgpTestSuiteImpl) {
      return androidTestSuiteInstrumentationRunner(_testSuite, manifestDataProv)
    }
    val dslInfo = testedVariantComponent.variantDslInfo
    val variant = testedVariantComponent.variant
    val productFlavors = (dslInfo as? MultiVariantComponentDslInfo)?.productFlavorList.orEmpty()
    val dexingType = (variant as? ApplicationCreationConfig)?.dexing?.dexingType ?: DexingType.MONO_DEX
    val fallbackRunner = getInstrumentationRunner(productFlavors, defaultConfig, manifestDataProv, dexingType, variantServices)
    return manifestDataProv.manifestData
      .map { it.instrumentationRunner.orEmpty() }
      .filter { it.isNotBlank() }
      .orElse(engineInputProperty(INSTRUMENTATION_RUNNER_CLASS_KEY))
      .orElse(fallbackRunner)
  }

  /**
   * Resolves the instrumentation runner for an `androidTestSuites` suite in order of precedence:
   * 1. `instrumentationRunner.className` (logs a warning if the suite manifest declares a different runner)
   * 2. `<instrumentation android:name>` in the suite's `AndroidManifest.xml`
   * 3. The Variant API `junitEngineSpec` property [INSTRUMENTATION_RUNNER_CLASS_KEY]
   * 4. [AndroidAgpTestSuiteImpl.DEFAULT_INSTRUMENTATION_RUNNER]
   *
   * Unlike custom suites, `defaultConfig` and flavor runners are not used.
   */
  private fun androidTestSuiteInstrumentationRunner(
    suite: AndroidAgpTestSuiteImpl,
    manifestDataProv: ManifestDataProvider,
  ): Provider<String> {
    val manifestRunner = manifestDataProv.manifestData.map { it.instrumentationRunner.orEmpty() }.filter { it.isNotBlank() }
    val dslRunner = suite.androidTestSuite.instrumentationRunner.className?.trim()?.takeIf { it.isNotEmpty() }
    if (dslRunner == null) {
      return manifestRunner
        .orElse(engineInputProperty(INSTRUMENTATION_RUNNER_CLASS_KEY))
        .orElse(AndroidAgpTestSuiteImpl.DEFAULT_INSTRUMENTATION_RUNNER)
    }
    // The lambda must not capture this object, which the configuration cache cannot store.
    val suiteName = _name
    val manifestLocation = manifestDataProv.manifestLocation
    val mismatchReported = runnerMismatchReported
    return manifestRunner
      .map { manifestValue ->
        if (manifestValue != dslRunner && mismatchReported.compareAndSet(false, true)) {
          // Logged rather than reported as a sync issue, because the manifest is read lazily, after configuration.
          Logging.getLogger(TestSuiteImpl::class.java)
            .warn(
              "Test suite '$suiteName' sets instrumentationRunner.className to '$dslRunner', which overrides " +
                "'$manifestValue' declared by <instrumentation android:name> in $manifestLocation."
            )
        }
        dslRunner
      }
      .orElse(dslRunner)
  }

  private val runnerMismatchReported = AtomicBoolean(false)

  override val testApplicationId: Provider<String>
    get() = engineInputProperty(TEST_PACKAGE_ID_KEY).orElse(defaultTestApplicationId)

  /**
   * `<tested applicationId>.test` for custom suites. An `androidTestSuites` suite gets its own ID, `<tested applicationId>.test.<suite>`,
   * or `<namespace>.test.<suite>` for libraries, so that its test APK does not replace the test APK of another suite on the device.
   */
  private val defaultTestApplicationId: Provider<String>
    get() =
      if (_testSuite is AndroidAgpTestSuiteImpl) {
        // The lambda must not capture this object, which the configuration cache cannot store.
        val suiteName = _name
        (if (testedVariant.componentType.isAar) testedVariant.namespace else testedVariant.applicationId).map { "$it.test.$suiteName" }
      } else {
        testedVariant.applicationId.map { "$it.test" }
      }

  override val instrumentationTargetPackageId: Provider<String>
    get() =
      engineInputProperty(INSTRUMENTATION_TARGET_PACKAGE_ID_KEY)
        // A library has no APK of its own, so its test APK instruments itself.
        .orElse(if (testedVariant.componentType.isAar) testApplicationId else testedVariant.applicationId)

  // The lambdas below must not capture `this` (`_testSuite`, `global`), which the configuration cache cannot store.
  override val instrumentationRunnerArguments: Provider<Map<String, String>>
    get() {
      val runnerArgs = (_testSuite as? AndroidAgpTestSuiteImpl)?.androidTestSuite?.instrumentationRunner?.arguments?.toMap() ?: emptyMap()
      return variantServices.provider { runnerArgs }
    }

  override val androidTestExecution: Provider<String>
    get() {
      val execution =
        if (_testSuite is AndroidAgpTestSuiteImpl) _testSuite.androidTestSuite.execution else global.androidTestOptions.execution
      return variantServices.provider { execution }
    }

  override val animationsDisabled: Provider<Boolean>
    get() {
      val animations =
        if (_testSuite is AndroidAgpTestSuiteImpl) _testSuite.androidTestSuite.animationsDisabled
        else global.androidTestOptions.animationsDisabled
      return variantServices.provider { animations }
    }

  private fun engineInputProperty(key: String): Provider<String> = _junitEngineSpec.inputProperties.getting(key).filter { it.isNotBlank() }

  /** Internal APIs */
  private val testTaskConfigActions = testSuiteBuilder.testSuite.testTaskConfigActions.toList()
  private val targetTestTaskConfigActions = testSuiteBuilder.testSuite.getTargetTestTaskConfigActions()
  private val variantTestTaskConfigActions = mutableListOf<Test.(TestTaskContext) -> Unit>()
  private val testTaskProviderConfigActions =
    mutableListOf<TaskProvider<out Test>.(TestTaskContext) -> Unit>().also {
      it.addAll(testSuiteBuilder.testSuite.testTaskProviderConfigActions)
    }

  @Synchronized
  override fun runTestTaskConfigurationActions(context: TestTaskContext, testTaskProvider: TaskProvider<out Test>) {
    testTaskProviderConfigActions.forEach { testTaskProvider.it(context) }
    testTaskConfigActions.forEach { testTaskProvider.configure { testTask -> it(testTask, context) } }
    targetTestTaskConfigActions[context.targetName]?.forEach {
      testTaskProvider.configure { testTask -> it(testTask, context) }
    }
    variantTestTaskConfigActions.forEach { testTaskProvider.configure { testTask -> it(testTask, context) } }
  }
}
