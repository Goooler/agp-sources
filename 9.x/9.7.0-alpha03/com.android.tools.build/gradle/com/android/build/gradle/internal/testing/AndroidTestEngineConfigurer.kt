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

package com.android.build.gradle.internal.testing

import com.android.Version
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.AgpTestSuiteInputParameters
import com.android.build.api.testsuites.TestEngineInputProperty
import com.android.build.api.testsuites.TestSuiteExecutionClient.Companion.DEFAULT_ENV_VARIABLE
import com.android.build.gradle.internal.component.DeviceTestCreationConfig
import com.android.build.gradle.internal.component.InstrumentedTestCreationConfig
import com.android.build.gradle.internal.component.TestVariantCreationConfig
import com.android.build.gradle.internal.test.AbstractTestDataImpl
import com.android.build.gradle.internal.test.BundleTestDataImpl
import com.android.build.gradle.internal.utils.setDisallowChanges
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.tasks.LegacyReportingTestSuiteTestTask
import com.android.build.gradle.tasks.TestSuiteTestTask
import org.gradle.api.JavaVersion
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.process.CommandLineArgumentProvider

/** Helper to configure [LegacyReportingTestSuiteTestTask] to run with Android Test Engine. */
fun configureAndroidTestEngine(
  task: LegacyReportingTestSuiteTestTask,
  creationConfig: InstrumentedTestCreationConfig,
  testData: TestData,
  subFolder: String,
) {
  val globalConfig = creationConfig.global
  val testedConfig = (creationConfig as? DeviceTestCreationConfig)?.mainVariant

  // The Android test engine is built and released in lockstep with the Android Gradle plugin
  // (same version, same gmaven release), so it always resolves to the exact AGP version.
  val androidTestEngineVersion = Version.ANDROID_GRADLE_PLUGIN_VERSION

  task.classpath =
    creationConfig.services.fileCollection().also {
      it.from(
        creationConfig.services.configurations.detachedConfiguration(
          creationConfig.services.dependencies.create("com.android.tools.androidtest:android-test-engine:$androidTestEngineVersion"),
          creationConfig.services.dependencies.create(
            "com.android.tools.androidtest:android-test-engine-result-listener:$androidTestEngineVersion"
          ),
          creationConfig.services.dependencies.create("org.junit.platform:junit-platform-engine:1.12.0"),
          creationConfig.services.dependencies.create("org.junit.platform:junit-platform-launcher:1.12.0"),
        )
      )
    }

  task.useJUnitPlatform { testFramework: JUnitPlatformOptions -> testFramework.includeEngines("android-test-engine") }
  configureAndroidTestEngineJvmArgs(task)
  task.hasDeviceTests.setDisallowChanges(true)

  task.animationsDisabled.setDisallowChanges(creationConfig.services.provider { globalConfig.androidTestOptions.animationsDisabled })

  val isLibrary = testedConfig?.componentType?.isAar ?: false

  if (testedConfig != null && !isLibrary) {
    task.engineInputParameters.add(
      TestSuiteTestTask.AgpTestSuiteInputParameter(
        AgpTestSuiteInputParameters.TESTED_APKS,
        task.project.files(testedConfig.artifacts.get(SingleArtifact.APK)),
      )
    )
  } else if (creationConfig is TestVariantCreationConfig) {
    task.engineInputParameters.add(
      TestSuiteTestTask.AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.TESTED_APKS, task.project.files(creationConfig.testedApks))
    )
  }
  task.engineInputParameters.add(
    TestSuiteTestTask.AgpTestSuiteInputParameter(
      AgpTestSuiteInputParameters.TEST_APKS,
      task.project.files(creationConfig.artifacts.get(SingleArtifact.APK)),
    )
  )

  task.engineInputProperties.put(TestEngineInputProperty.TESTED_APPLICATION_ID, testData.applicationId)
  task.engineInputProperties.put(
    AgpTestSuiteInputParameters.AAPT2_EXECUTABLE.propertyName,
    task.buildTools.aapt2ExecutableProvider().map { it.asFile.absolutePath },
  )

  task.engineInputProperties.put(INSTRUMENTATION_RUNNER_CLASS_KEY, testData.instrumentationRunner)
  task.engineInputProperties.put(TEST_PACKAGE_ID_KEY, testData.applicationId)
  task.engineInputProperties.put(INSTRUMENTATION_TARGET_PACKAGE_ID_KEY, testData.instrumentationTargetPackageId)
  task.engineInputProperties.put(
    INSTRUMENTATION_ARGS_KEY,
    testData.instrumentationRunnerArguments.map(::formatInstrumentationArgs),
  )
  task.engineInputProperties.put(
    UNINSTALL_AFTER_TESTS_KEY,
    (!globalConfig.services.projectOptions.get(BooleanOption.ANDROID_TEST_LEAVE_APKS_INSTALLED_AFTER_RUN)).toString(),
  )
  task.engineInputProperties.put("android-test.force-aot-compilation", creationConfig.isForceAotCompilation.toString())

  val emulatorControl = globalConfig.androidTestOptions.emulatorControl
  val projectOptions = creationConfig.services.projectOptions
  val emulatorControlEnabled = emulatorControl.enable && projectOptions.get(BooleanOption.ENABLE_EMULATOR_CONTROL)
  task.engineInputProperties.put(EMULATOR_CONTROL_ENABLED_KEY, emulatorControlEnabled.toString())

  task.engineInputProperties.put(
    USE_TEST_STORAGE_SERVICE_KEY,
    testData.instrumentationRunnerArguments.map { it.getOrDefault("useTestStorageService", "false") },
  )
  task.engineInputProperties.put(TEST_COVERAGE_ENABLED_KEY, testData.testCoverageEnabled.map { it.toString() })
  task.engineInputProperties.put(INSTRUMENT_IN_PCC_KEY, testData.privateComputeCoreInstrumentation.map { it.toString() })
  task.engineInputProperties.put(
    COVERAGE_FILE_ON_DEVICE_KEY,
    testData.instrumentationRunnerArguments.map { it.getOrDefault("coverageFile", "") },
  )
  task.engineInputProperties.put(
    COVERAGE_DIR_ON_DEVICE_KEY,
    testData.instrumentationRunnerArguments.map { it.getOrDefault("coverageFilePath", "") },
  )
  task.engineInputProperties.put(
    COVERAGE_TYPE_KEY,
    if (creationConfig.services.projectOptions.get(BooleanOption.ENABLE_ON_THE_FLY_CODE_COVERAGE)) {
      "ON_THE_FLY"
    } else {
      "NONE"
    },
  )

  if (testData is BundleTestDataImpl) {
    task.apkBundle.from(testData.apkBundle)
    task.bundleModuleName.setDisallowChanges(testData.moduleName)
  }
  if (testData is AbstractTestDataImpl) {
    task.testedApksSupportedAbis.setDisallowChanges(testData.supportedAbis)
  }

  task.legacyTestReportingRedirectionEnabled.setDisallowChanges(
    task.project.providers.gradleProperty(LegacyReportingTestSuiteTestTask.ENABLE_UTP_REPORTING_PROPERTY).orNull?.toBoolean() ?: false
  )
  task.engineInputProperties.put(
    STREAM_BASE64_ENCODED_RESULT_KEY,
    task.legacyTestReportingRedirectionEnabled.map { it.toString() },
  )

  task.engineInputProperties.put(
    ADDITIONAL_TEST_OUTPUT_DIR_ON_DEVICE_KEY,
    testData.instrumentationRunnerArguments.map { it.getOrDefault("additionalTestOutputDir", "") },
  )

  task.engineInputProperties.disallowChanges()

  task.engineInputPropertiesFiles.setDisallowChanges(
    task.project.layout.buildDirectory.file("intermediates/androidTest/${creationConfig.name}/$subFolder/junit_inputs.txt")
  )
  task.julConfigurationFile.setDisallowChanges(
    task.project.layout.buildDirectory.file("intermediates/androidTest/${creationConfig.name}/$subFolder/logging.properties")
  )
  task.logFile.setDisallowChanges(
    task.project.layout.buildDirectory.file("intermediates/androidTest/${creationConfig.name}/$subFolder/junit_engines_logging.txt")
  )
  task.streamingOutputFile.setDisallowChanges(
    task.project.layout.buildDirectory.file("intermediates/androidTest/${creationConfig.name}/$subFolder/streaming.txt")
  )

  task.environment(DEFAULT_ENV_VARIABLE, task.engineInputPropertiesFiles.get().asFile.absolutePath)
}

/**
 * Adds the JVM arguments that the Android Test Engine needs to the test JVM of [task], which doesn't inherit the JVM arguments of the
 * Gradle daemon (org.gradle.jvmargs).
 *
 * The arguments depend on the Java version of the test JVM, which can be a toolchain other than the JVM running Gradle, and which the build
 * can still change after this call.
 */
internal fun configureAndroidTestEngineJvmArgs(task: Test) {
  val isJava24OrNewer =
    task.javaLauncher
      .map { it.metadata.languageVersion.canCompileOrRun(24) }
      .orElse(JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_24))
  task.jvmArgumentProviders.add(AndroidTestEngineJvmArgumentProvider(isJava24OrNewer))
}

/**
 * Allows the memory-access methods of `sun.misc.Unsafe` on JDK 24+, where the JVM otherwise prints a warning when protobuf-java, which the
 * Android Test Engine uses, calls them (b/561717242). Older JVMs either don't warn (JDK 23) or fail to start with the option. See also
 * [com.android.build.gradle.internal.testing.utp.utpWorkerJvmArgs].
 */
internal class AndroidTestEngineJvmArgumentProvider(@get:Input val java24OrNewer: Provider<Boolean>) : CommandLineArgumentProvider {
  // TODO(b/382713504): Remove once protobuf-java stops calling the memory-access methods of sun.misc.Unsafe.
  override fun asArguments(): Iterable<String> =
    if (java24OrNewer.get()) {
      listOf("--sun-misc-unsafe-memory-access=allow")
    } else {
      emptyList()
    }
}
