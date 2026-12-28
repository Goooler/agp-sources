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

package com.android.build.gradle.tasks

import com.android.SdkConstants
import com.android.Version
import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.AgpTestSuiteInputParameters
import com.android.build.api.testsuites.TestEngineInputProperty
import com.android.build.api.testsuites.TestSuiteExecutionClient.Companion.DEFAULT_ENV_VARIABLE
import com.android.build.api.variant.ScopedArtifacts
import com.android.build.api.variant.TestSuiteSourceSet
import com.android.build.api.variant.impl.BuiltArtifactsLoaderImpl
import com.android.build.api.variant.impl.JUnitEngineSpecImplForVariant
import com.android.build.api.variant.impl.TestSuiteSourceContainer
import com.android.build.gradle.internal.AvdComponentsBuildService
import com.android.build.gradle.internal.BuildToolsExecutableInput
import com.android.build.gradle.internal.component.ApkCreationConfig
import com.android.build.gradle.internal.component.DeviceTestCreationConfig
import com.android.build.gradle.internal.component.InstrumentedTestCreationConfig
import com.android.build.gradle.internal.component.TestSuiteCreationConfig
import com.android.build.gradle.internal.component.TestSuiteTargetCreationConfig
import com.android.build.gradle.internal.component.VariantCreationConfig
import com.android.build.gradle.internal.computeAbiFromArchitecture
import com.android.build.gradle.internal.computeAvdName
import com.android.build.gradle.internal.coverage.CoverageClassListTask
import com.android.build.gradle.internal.coverage.JacocoConfigurations
import com.android.build.gradle.internal.coverage.NON_DEBUGGABLE_COVERAGE_WARNING_PREFIX
import com.android.build.gradle.internal.coverage.ON_DEVICE_COVERAGE_HITS_FILE
import com.android.build.gradle.internal.coverage.ON_DEVICE_COVERAGE_METADATA_FILE
import com.android.build.gradle.internal.coverage.TestSuiteCoverageWorkAction
import com.android.build.gradle.internal.coverage.filterValidJacocoCoverageFiles
import com.android.build.gradle.internal.coverage.findOnDeviceCoverageFiles
import com.android.build.gradle.internal.dsl.AndroidAgpTestSuiteImpl
import com.android.build.gradle.internal.dsl.ManagedVirtualDevice
import com.android.build.gradle.internal.initialize
import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactType.R_CLASS_JAR
import com.android.build.gradle.internal.scope.BootClasspathBuilder
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType
import com.android.build.gradle.internal.services.TaskCreationServices
import com.android.build.gradle.internal.services.getBuildService
import com.android.build.gradle.internal.tasks.BuildAnalyzer
import com.android.build.gradle.internal.tasks.DeviceProviderInstrumentTestTask.DeviceProviderFactory
import com.android.build.gradle.internal.tasks.GlobalTask
import com.android.build.gradle.internal.tasks.JacocoTask
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationAction
import com.android.build.gradle.internal.tasks.getApkFiles
import com.android.build.gradle.internal.test.BuiltArtifactsSplitOutputMatcher.computeBestOutput
import com.android.build.gradle.internal.test.report.JUNIT_PLATFORM_REPORTING_OUTPUT_DIR_PROPERTY
import com.android.build.gradle.internal.test.report.JunitAttachmentsArgumentProvider
import com.android.build.gradle.internal.test.report.SuiteEnvironmentMetadataExtractor
import com.android.build.gradle.internal.test.report.XMLReportAggregator
import com.android.build.gradle.internal.test.report.clearTestReportAggregationResults
import com.android.build.gradle.internal.test.report.processTestReportAggregation
import com.android.build.gradle.internal.test.report.withMarkdownReportLine
import com.android.build.gradle.internal.testing.ADDITIONAL_TEST_OUTPUT_DIR_ON_DEVICE_KEY
import com.android.build.gradle.internal.testing.COVERAGE_DIR_ON_DEVICE_KEY
import com.android.build.gradle.internal.testing.COVERAGE_FILE_ON_DEVICE_KEY
import com.android.build.gradle.internal.testing.COVERAGE_TYPE_KEY
import com.android.build.gradle.internal.testing.EMULATOR_CONTROL_ENABLED_KEY
import com.android.build.gradle.internal.testing.INSTRUMENTATION_ARGS_KEY
import com.android.build.gradle.internal.testing.INSTRUMENTATION_RUNNER_CLASS_KEY
import com.android.build.gradle.internal.testing.INSTRUMENTATION_TARGET_PACKAGE_ID_KEY
import com.android.build.gradle.internal.testing.INSTRUMENT_IN_PCC_KEY
import com.android.build.gradle.internal.testing.STREAM_BASE64_ENCODED_RESULT_KEY
import com.android.build.gradle.internal.testing.TEST_COVERAGE_ENABLED_KEY
import com.android.build.gradle.internal.testing.TEST_PACKAGE_ID_KEY
import com.android.build.gradle.internal.testing.TestData
import com.android.build.gradle.internal.testing.UNINSTALL_AFTER_TESTS_KEY
import com.android.build.gradle.internal.testing.USE_TEST_STORAGE_SERVICE_KEY
import com.android.build.gradle.internal.testing.configureAndroidTestEngine
import com.android.build.gradle.internal.testing.configureAndroidTestEngineJvmArgs
import com.android.build.gradle.internal.testing.formatInstrumentationArgs
import com.android.build.gradle.internal.testing.parseInstrumentationArgs
import com.android.build.gradle.internal.testsuites.impl.HostJarTestSuiteTaskManager
import com.android.build.gradle.internal.testsuites.impl.TestSuiteHostJarCreationConfig
import com.android.build.gradle.internal.utils.setDisallowChanges
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.options.IntegerOption
import com.android.build.gradle.options.StringOption
import com.android.buildanalyzer.common.TaskCategory
import com.android.builder.core.BuilderConstants
import com.android.builder.core.ComponentType
import com.android.builder.testing.api.DeviceConfigProvider
import com.android.builder.testing.api.DeviceConfigProviderImpl
import com.android.builder.testing.api.DeviceConnector
import com.android.builder.testing.api.DeviceException
import com.android.utils.FileUtils
import com.google.common.collect.ImmutableList
import java.io.File
import java.util.Locale
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import javax.inject.Inject
import kotlin.collections.asIterable
import kotlin.collections.joinToString
import kotlin.collections.plus
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
import org.gradle.api.plugins.JavaBasePlugin
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.VerificationException
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.util.GradleVersion
import org.gradle.workers.WorkerExecutor
import shadow.bundletool.com.android.utils.PathUtils

@CacheableTask
@BuildAnalyzer(primaryTaskCategory = TaskCategory.TEST)
abstract class TestSuiteTestTask : Test(), GlobalTask {

  @get:Nested abstract val engineInputParameters: ListProperty<AgpTestSuiteInputParameter>

  @get:Nested abstract val buildTools: BuildToolsExecutableInput

  @get:Input abstract val engineInputProperties: MapProperty<String, String>

  @get:InputFiles @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sourceFolders: ConfigurableFileCollection

  @get:InputFiles @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) abstract val binaryFolders: ConfigurableFileCollection

  /**
   * The app bundle file used for dynamic feature testing.
   *
   * For dynamic features, we need to extract a set of APKs (base + feature + other splits) that are compatible with the target device. This
   * extraction happens at execution time because the set of APKs depends on the connected device's configuration.
   */
  @get:InputFiles @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) abstract val apkBundle: ConfigurableFileCollection

  /** Comma-separated list of paths to utility APKs to be installed before testing. */
  @get:InputFiles @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) abstract val testUtilApks: ConfigurableFileCollection

  /**
   * The directory containing the extracted layoutlib runtime distribution, populated when the engine requests
   * [AgpTestSuiteInputParameters.LAYOUTLIB_DATA_DIR]. Marked [Internal] because it is already fingerprinted via [engineInputParameters].
   */
  @get:Internal abstract val layoutlibDataDir: ConfigurableFileCollection

  /** The module name within the bundle that contains the tests. */
  @get:Input @get:Optional abstract val bundleModuleName: Property<String>

  /**
   * The ABIs supported by the tested variant (e.g. from `ndk.abiFilters`).
   *
   * When the tested APKs directory contains multiple APKs (e.g. ABI splits), this is used together with each device's ABIs to select the
   * tested APK to install on that device. See [selectTestedApksForDevice].
   */
  @get:Input @get:Optional abstract val testedApksSupportedAbis: SetProperty<String>

  /** The execution mode for the test suite. */
  @get:Input @get:Optional abstract val executionMode: Property<String>

  @get:Input @get:Optional abstract val animationsDisabled: Property<Boolean>

  /**
   * The input properties file of the test engines, written when the task runs.
   *
   * It holds absolute paths and is only read by the test process, so it is [LocalState]: it is not stored in the build cache, which keeps
   * the cached outputs relocatable.
   */
  @get:LocalState abstract val engineInputPropertiesFiles: RegularFileProperty

  /** The java.util.logging configuration of the test process, written when the task runs. See [engineInputPropertiesFiles]. */
  @get:LocalState abstract val julConfigurationFile: RegularFileProperty

  /**
   * Suppresses AGP's default `-Djava.util.logging.config.file` argument when the user configured that system property. Set when the task
   * runs, like [suppressDefaultJunitAttachmentsDir].
   */
  @get:Internal abstract val suppressDefaultJulConfiguration: Property<Boolean>

  @get:OutputFile abstract val logFile: RegularFileProperty

  @get:OutputFile abstract val streamingOutputFile: RegularFileProperty

  @get:OutputDirectory abstract val resultsDir: DirectoryProperty

  @get:OutputDirectory @get:Optional abstract val xmlResultsDirectory: DirectoryProperty

  @get:OutputDirectory @get:Optional abstract val additionalTestOutputDir: DirectoryProperty

  /**
   * The coverage data of the tests, which the task publishes: JaCoCo's execution data of the host tests (see
   * [configureCoverageAndMetadata]), the coverage files that the test engine pulls from the devices, and the [TEST_SUITE_METADATA_FILE] of
   * the test suite. The consumers of the published directory, such as the coverage reports of `testAllSuites`, only find the coverage data
   * of the task there.
   */
  @get:OutputDirectory abstract val coverageDir: DirectoryProperty

  @get:Nested abstract val deviceProviderFactory: DeviceProviderFactory

  /** Logical identifiers written to cached outputs (`xmlResultsDirectory`, `coverageDir/metadata.txt`, HTML and coverage reports). */
  @get:Input @get:Optional abstract val modulePath: Property<String>

  @get:Input @get:Optional abstract val testedVariantName: Property<String>

  @get:Input @get:Optional abstract val testSuiteName: Property<String>

  @get:Input @get:Optional abstract val testSuiteTarget: Property<String>

  /** Root project display name written to `coverageReportDir` when code coverage is enabled. */
  @get:Input @get:Optional abstract val rootProjectName: Property<String>

  @get:Internal abstract val rootProjectDir: DirectoryProperty

  /** Whether to also write the Markdown test report, `report.md`, next to the HTML test report. */
  @get:Input abstract val markdownReportEnabled: Property<Boolean>

  /**
   * Specifies the target devices for test execution using a comma-separated list of serial numbers.
   *
   * When this property is set, tests will run only on the devices corresponding to the given serials. If this property is not provided or
   * is null, tests will be executed on all currently connected and online devices.
   */
  @get:Input @get:Optional abstract val androidDeviceSerials: Property<String>

  /**
   * Whether the tests also run on the devices connected through adb, in addition to [managedDevices]. Defaults to true.
   *
   * Gradle Managed Device tasks set this to false so that they run only on the managed devices they launch.
   */
  @get:Input @get:Optional abstract val includeConnectedDevices: Property<Boolean>

  @get:Nested abstract val managedDevices: ListProperty<ManagedVirtualDevice>

  /**
   * The number of shards to split the test execution into.
   *
   * This input is only relevant for Gradle Managed Devices (GMD) and is ignored for other test targets (e.g., connected devices).
   */
  @get:Input @get:Optional abstract val shardCount: Property<Int>

  @get:Internal abstract val avdService: Property<AvdComponentsBuildService>

  @Input
  override fun getIgnoreFailures(): Boolean {
    return super.getIgnoreFailures()
  }

  @get:Inject abstract val workerExecutor: WorkerExecutor

  @get:Classpath @get:Optional abstract val jacocoAntClasspath: ConfigurableFileCollection

  /**
   * The source directories to be used for matching with coverage files when generating reports.
   *
   * We use [ListProperty] of [Provider] of [List] of [ConfigurableFileTree] because:
   * 1. [ListProperty] allows lazy collection of multiple independent source sets (e.g., separate registrations for Java and Kotlin source
   *    directories) without evaluating them during configuration.
   * 2. [Provider] and [List] handle the lazy resolution of directories that might not exist or are not fully configured yet.
   * 3. [ConfigurableFileTree] preserves the root directory (via [ConfigurableFileTree.getDir]) of each source tree. This is critical for
   *    Jacoco report generation to correctly resolve package structures and locate source files, which would be lost if using a flat
   *    [FileCollection].
   */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val coverageSourceDirectories: ListProperty<Provider<List<ConfigurableFileTree>>>

  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val coverageClassDirectories: ConfigurableFileCollection

  @get:Input @get:Optional abstract val coverageEnabled: Property<Boolean>

  /** The version of JaCoCo that collects the coverage data of the task, recorded in the [TEST_SUITE_METADATA_FILE] of the data. */
  @get:Input @get:Optional abstract val coverageJacocoVersion: Property<String>

  @get:OutputDirectory @get:Optional abstract val coverageReportDir: DirectoryProperty

  /**
   * The directory where the JaCoCo agent dumps the classes that it instruments, for tests that render Compose previews (see
   * [configureCoverageOfRenderedPreviews]). The coverage report analyzes the dumped version of the tested classes.
   *
   * Only the coverage report of this task reads it, so it is not an output: the JaCoCo extension of the task tracks it as local state.
   */
  @get:Internal abstract val coverageClassDumpDir: DirectoryProperty

  @get:Input @get:Optional abstract val hasDeviceTests: Property<Boolean>

  /** Android resource source directories of the tested variant, ordered from highest-priority overlay to main. */
  @get:Internal abstract val testedVariantResDirectories: ConfigurableFileCollection

  /** Resource XML files (`values/` and `xml*` folders) from [testedVariantResDirectories] read for report metadata and backup rules. */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val testedVariantMetadataResFiles: ConfigurableFileCollection

  /** Merged manifest of the tested variant used to populate suite environment metadata. */
  @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val testedVariantMergedManifest: RegularFileProperty

  /** Application or package identifier of the tested variant. */
  @get:Input @get:Optional abstract val testedApplicationId: Property<String>

  /** Additional engine input properties contributed by suite configurators and merged as defaults into `junit_inputs.txt`. */
  @get:Input @get:Optional abstract val additionalEngineInputProperties: MapProperty<String, String>

  /** Additional suite-level properties contributed by suite configurators and injected into aggregated JUnit XML `<properties>`. */
  @get:Input @get:Optional abstract val suiteReportProperties: MapProperty<String, String>

  /** Optional suite type identifier written to suite environment metadata. */
  @get:Input @get:Optional abstract val suiteType: Property<String>

  /** Scratch directory where JUnit Platform writes `TestReporter.publishFile` attachments during execution. */
  @get:Internal abstract val junitAttachmentsDirectory: DirectoryProperty

  /** Suppresses AGP's default `-Djunit.platform.reporting.output.dir` argument when the user configured that property explicitly. */
  @get:Internal abstract val suppressDefaultJunitAttachmentsDir: Property<Boolean>

  init {
    jvmArgumentProviders.add(JulConfigurationArgumentProvider(julConfigurationFile, suppressDefaultJulConfiguration))
  }

  private val noDeviceListeners = mutableListOf<NoDeviceListener>()

  /** Adds a [listener] to notify when the tests can't start because no device is available. */
  internal fun addNoDeviceListener(listener: NoDeviceListener) {
    noDeviceListeners += listener
  }

  @TaskAction
  override fun executeTests() {

    // I suspect Gradle considers that it is the responsibility of the test engine to clean
    // up the output folders but the fact is that we never run in incremental mode so keeping
    // the previous runs output folders is of little to no interest, I will therefore clean
    // up those folders, although we should check with Gradle what is their official policy.
    // In fact, I am suspecting that since the test engine is running in a separate process,
    // Gradle has no way to monitor what is written to these directories so it leaves it
    // untouched at the next execution.
    val testResultsDir = resultsDir.get().asFile
    PathUtils.deleteRecursivelyIfExists(testResultsDir.toPath())
    PathUtils.deleteRecursivelyIfExists(coverageDir.get().asFile.toPath())
    // The agent adds the classes that it instruments to the dump of previous runs, whose coverage data is gone.
    coverageClassDumpDir.orNull?.asFile?.let { PathUtils.deleteRecursivelyIfExists(it.toPath()) }
    junitAttachmentsDirectory.orNull?.asFile?.let { PathUtils.deleteRecursivelyIfExists(it.toPath()) }
    if (additionalTestOutputDir.isPresent) {
      PathUtils.deleteRecursivelyIfExists(additionalTestOutputDir.get().asFile.toPath())
    }
    if (coverageReportDir.isPresent) {
      PathUtils.deleteRecursivelyIfExists(coverageReportDir.get().asFile.toPath())
    }
    val junitXmlDir = reports.junitXml.outputLocation.orNull?.asFile
    if (junitXmlDir != null && !FileUtils.isSameFile(junitXmlDir, testResultsDir)) {
      PathUtils.deleteRecursivelyIfExists(junitXmlDir.toPath())
    }
    clearTestReportAggregationResults(xmlResultsDirectory)
    logFile.get().asFile.delete()

    val streamingFile = streamingOutputFile.get().asFile
    streamingFile.parentFile.mkdirs()
    if (streamingFile.exists()) {
      streamingFile.delete()
    }
    streamingFile.createNewFile()

    val engineInputParameters: List<TestEngineInputProperty> =
      engineInputParameters.get().map { inputProperty ->
        val resolvedPath = inputProperty.fileCollection.files.joinToString(File.pathSeparator) { it.absolutePath }
        TestEngineInputProperty(inputProperty.type.propertyName, resolvedPath)
      }

    doExecuteTests(engineInputParameters)
  }

  protected open fun doExecuteTests(engineInputParameters: List<TestEngineInputProperty>) {
    // only get the connected devices if the test requested an APK.
    if (
      engineInputParameters.any { inputParameter ->
        inputParameter.name == AgpTestSuiteInputParameters.TESTED_APKS.propertyName ||
          inputParameter.name == AgpTestSuiteInputParameters.TEST_APKS.propertyName
      }
    ) {
      runUnwrappingVerificationFailures {
        provisionDevicesAndExecute { onlineDevices -> executeTests(engineInputParameters, onlineDevices) }
      }
    } else {
      executeTests(engineInputParameters)
    }
  }

  private fun provisionDevicesAndExecute(onDevicesReady: (onlineDevices: List<DeviceTestTarget>) -> Unit) {
    if (!includeConnectedDevices.getOrElse(true)) {
      provisionManagedDevicesAndExecute { managedDevices ->
        if (managedDevices.isEmpty()) {
          noDeviceListeners.forEach { it.onNoDevice() }
          throw DeviceException("No managed devices available!")
        }
        onDevicesReady(managedDevices)
      }
      return
    }
    provisionConnectedDevicesAndExecute { connectedDevices, deviceException ->
      provisionManagedDevicesAndExecute { managedDevices ->
        val onlineDevices = connectedDevices + managedDevices
        if (onlineDevices.isEmpty()) {
          noDeviceListeners.forEach { it.onNoDevice() }
          throw deviceException ?: DeviceException("No connected devices!")
        }
        onDevicesReady(onlineDevices)
      }
    }
  }

  private fun provisionConnectedDevicesAndExecute(
    onDevicesReady: (onlineDevices: List<DeviceTestTarget>, exception: DeviceException?) -> Unit
  ) {
    val deviceProvider = deviceProviderFactory.getDeviceProvider(buildTools.adbExecutable(), androidDeviceSerials.orNull)
    try {
      deviceProvider.use { onDevicesReady(connectedDeviceTargets(deviceProvider.devices), null) }
    } catch (e: DeviceException) {
      onDevicesReady(listOf(), e)
    }
  }

  private fun provisionManagedDevicesAndExecute(onDevicesReady: (onlineDeviceSerials: List<DeviceTestTarget>) -> Unit) {
    provisionManagedDevicesAndExecute(managedDevices.get().asIterable().iterator(), mutableListOf(), onDevicesReady)
  }

  private fun provisionManagedDevicesAndExecute(
    iterator: Iterator<ManagedVirtualDevice>,
    onlineDevices: MutableList<DeviceTestTarget>,
    onDevicesReady: (onlineDeviceSerials: List<DeviceTestTarget>) -> Unit,
  ) {
    if (!iterator.hasNext()) {
      onDevicesReady(onlineDevices)
      return
    }
    val device = iterator.next()
    val avdName = computeAvdName(device)
    val desiredDeviceCount = if (shardCount.isPresent) shardCount.get() else 1
    avdService.get().runWithAvds(avdName, desiredDeviceCount) { onlineDeviceSerials ->
      if (desiredDeviceCount > 1) {
        val devicesAcquired = onlineDeviceSerials.size
        if (devicesAcquired != desiredDeviceCount) {
          logger.warn(
            "Unable to retrieve $desiredDeviceCount devices, only " +
              "$devicesAcquired available. Proceeding to run tests on " +
              "$devicesAcquired shards."
          )
        }
        onlineDeviceSerials.forEachIndexed { index, serial ->
          onlineDevices.add(
            DeviceTestTarget(
              serial,
              { DslDeviceConfigProvider(device) },
              "${device.name}_$index",
              numShards = devicesAcquired,
              shardIndex = index,
              apiLevel = { device.sdkVersion },
            )
          )
        }
      } else {
        onlineDevices.add(
          DeviceTestTarget(onlineDeviceSerials.first(), { DslDeviceConfigProvider(device) }, device.name, apiLevel = { device.sdkVersion })
        )
      }
      provisionManagedDevicesAndExecute(iterator, onlineDevices, onDevicesReady)
    }
  }

  /**
   * Selects the tested APKs to install on [target] when the tested APKs directory contains multiple APKs (e.g. ABI splits).
   *
   * Without this, the test engine would install every APK of the tested APKs directory together as splits of a single app, which fails for
   * multi-APK outputs. This mirrors the APK selection of the non-JUnit-engine test runners, using the device's ABIs (for a Gradle Managed
   * Device, these are derived from its `testedAbi` when set).
   *
   * @return the APKs to install on [target], or `null` if no per-device selection is needed (a single tested APK, or no build metadata).
   */
  private fun selectTestedApksForDevice(engineInputParameters: List<TestEngineInputProperty>, target: DeviceTestTarget): List<File>? {
    val selectedApks =
      selectTestedApks(engineInputParameters, testedApksSupportedAbis.getOrElse(emptySet())) { target.deviceConfigProvider } ?: return null
    if (selectedApks.isEmpty()) {
      logger.warn(
        "No tested APK matches the ABIs ${target.deviceConfigProvider.abis} of device ${target.deviceName ?: target.serialNumber}."
      )
    }
    return selectedApks
  }

  private fun executeTests(engineInputParameters: List<TestEngineInputProperty>, onlineDevices: List<DeviceTestTarget> = listOf()) {
    val standardInputs =
      mutableListOf(
        TestEngineInputProperty(TestEngineInputProperty.LOGGING_FILE, providerToPath(logFile)),
        TestEngineInputProperty(TestEngineInputProperty.STREAMING_FILE, providerToPath(streamingOutputFile)),
        TestEngineInputProperty(TestEngineInputProperty.RESULTS_DIR, providerToPath(resultsDir)),
        TestEngineInputProperty(TestEngineInputProperty.COVERAGE_DIR, providerToPath(coverageDir)),
      )

    if (additionalTestOutputDir.isPresent) {
      standardInputs.add(
        TestEngineInputProperty("android-test.additional-test-output-dir-on-host", providerToPath(additionalTestOutputDir))
      )
    }

    standardInputs.add(
      TestEngineInputProperty(AgpTestSuiteInputParameters.ADB_EXECUTABLE.propertyName, buildTools.adbExecutable().get().asFile.absolutePath)
    )

    if (!testUtilApks.isEmpty) {
      standardInputs.add(
        TestEngineInputProperty(
          AgpTestSuiteInputParameters.TEST_UTIL_APKS.propertyName,
          testUtilApks.joinToString(separator = ",") { it.absolutePath },
        )
      )
    }

    if (executionMode.isPresent) {
      standardInputs.add(TestEngineInputProperty(AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE.propertyName, executionMode.get()))
    }

    if (animationsDisabled.isPresent) {
      standardInputs.add(
        TestEngineInputProperty(AgpTestSuiteInputParameters.ANIMATIONS_DISABLED.propertyName, animationsDisabled.get().toString())
      )
    }

    if (!sourceFolders.isEmpty) {
      standardInputs.add(
        TestEngineInputProperty(
          TestEngineInputProperty.SOURCE_FOLDERS,
          sourceFolders.files.joinToString(separator = File.pathSeparator) { it.absolutePath },
        )
      )
    }

    if (!binaryFolders.isEmpty) {
      standardInputs.add(
        TestEngineInputProperty(
          TestEngineInputProperty.BINARY_FOLDERS,
          binaryFolders.files.joinToString(separator = File.pathSeparator) { it.absolutePath },
        )
      )
    }

    if (onlineDevices.isNotEmpty()) {
      val onlineDeviceSerials = onlineDevices.joinToString(",") { it.serialNumber }
      standardInputs.add(TestEngineInputProperty(TestEngineInputProperty.SERIAL_IDS, onlineDeviceSerials))

      val useDeviceSpecificPaths = managedDevices.get().isNotEmpty()

      onlineDevices.forEach { target ->
        val serial = target.serialNumber
        if (useDeviceSpecificPaths) {
          standardInputs.add(TestEngineInputProperty("${TestEngineInputProperty.RESULTS_DIR}[$serial]", providerToPath(resultsDir)))
          standardInputs.add(TestEngineInputProperty("${TestEngineInputProperty.COVERAGE_DIR}[$serial]", providerToPath(coverageDir)))
          if (additionalTestOutputDir.isPresent) {
            standardInputs.add(
              TestEngineInputProperty("android-test.additional-test-output-dir-on-host[$serial]", providerToPath(additionalTestOutputDir))
            )
          }
          target.deviceName?.let { deviceName ->
            standardInputs.add(TestEngineInputProperty("android-test.device-id[$serial]", deviceName))
          }
        }

        if (target.numShards != null && target.shardIndex != null) {
          standardInputs.add(TestEngineInputProperty("android-test.num-shards[$serial]", target.numShards.toString()))
          standardInputs.add(TestEngineInputProperty("android-test.shard-index[$serial]", target.shardIndex.toString()))
        }

        if (!apkBundle.isEmpty) {
          val extractedApks = getApkFiles(apkBundle.singleFile.toPath(), target.deviceConfigProvider, bundleModuleName.orNull)
          val apksString = extractedApks.joinToString(",") { it.toAbsolutePath().toString() }
          standardInputs.add(
            TestEngineInputProperty("${AgpTestSuiteInputParameters.TESTED_APKS.propertyName}[${target.serialNumber}]", apksString)
          )
        } else {
          selectTestedApksForDevice(engineInputParameters, target)?.let { selectedApks ->
            standardInputs.add(
              TestEngineInputProperty(
                "${AgpTestSuiteInputParameters.TESTED_APKS.propertyName}[${target.serialNumber}]",
                selectedApks.joinToString(",") { it.absolutePath },
              )
            )
          }
        }
      }
    }

    // Configures java.util.logging to redirect all output from the test execution process
    // to a separate log file. Note that Gradle redirects java.util.logging to stderr by
    // default, which is why we need this configuration file to prevent JUL logs from
    // cluttering the Gradle console. JulConfigurationArgumentProvider passes the file to the test process: setting the system property here
    // would change an input of the task while it runs.
    val userConfiguredJul =
      isJulConfigFileConfigured(
        systemProperties = systemProperties,
        jvmArgs = jvmArgs.orEmpty(),
        jvmArgumentProviders = jvmArgumentProviders,
      )
    suppressDefaultJulConfiguration.set(userConfiguredJul)
    if (!userConfiguredJul) {
      val julConfigFile = julConfigurationFile.get().asFile
      julConfigFile.parentFile?.mkdirs()
      julConfigFile.writeText(
        """
        handlers = java.util.logging.FileHandler, java.util.logging.ConsoleHandler
        .level = INFO
        java.util.logging.FileHandler.level = INFO
        java.util.logging.FileHandler.pattern = ${logFile.get().asFile.absolutePath.replace("\\", "/")}
        java.util.logging.FileHandler.formatter = java.util.logging.SimpleFormatter
        java.util.logging.FileHandler.append = true
        java.util.logging.ConsoleHandler.level = INFO
        java.util.logging.ConsoleHandler.formatter = java.util.logging.SimpleFormatter
        """
          .trimIndent()
      )
    }

    val effectiveEngineInputProperties = engineInputProperties.get().toMutableMap()
    additionalEngineInputProperties.getOrElse(emptyMap()).forEach { (key, value) ->
      effectiveEngineInputProperties.putIfAbsent(key, value)
    }
    if (hasDeviceTests.getOrElse(false)) {
      val testsRegex =
        buildTestsRegexFromFilter(
          includePatterns = filter.includePatterns,
          // The public TestFilter doesn't expose `--tests` patterns; only Gradle's DefaultTestFilter does.
          commandLineIncludePatterns = (filter as? DefaultTestFilter)?.commandLineIncludePatterns.orEmpty(),
          excludePatterns = filter.excludePatterns,
        )
      if (testsRegex != null) {
        val existingArgs = effectiveEngineInputProperties[INSTRUMENTATION_ARGS_KEY].orEmpty()
        if (containsInstrumentationArgKey(existingArgs, "tests_regex")) {
          logger.warn("Test filters are ignored for the device tests of $path because the instrumentation argument 'tests_regex' is set.")
        } else {
          val regexArg = formatInstrumentationArgs(mapOf("tests_regex" to testsRegex))
          effectiveEngineInputProperties[INSTRUMENTATION_ARGS_KEY] = if (existingArgs.isBlank()) regexArg else "$existingArgs,$regexArg"
        }
      }
    }

    // write all the input properties for the junit engine. This mean the input properties
    // that were requested through the TestSuite DSL/Variant APIs but also the default ones
    // that are always provided.
    val inputsFile = engineInputPropertiesFiles.asFile.get()
    inputsFile.parentFile?.mkdirs()
    AgpTestSuiteInputsSerializer.serialize(
      engineInputProperties = effectiveEngineInputProperties,
      engineInputParameters = engineInputParameters.plus(standardInputs),
      into = inputsFile,
    )

    val customReportingOutputDir =
      resolveConfiguredJunitReportingOutputDir(
        systemProperties = systemProperties,
        jvmArgs = jvmArgs.orEmpty(),
        workingDir = workingDir,
        jvmArgumentProviders = jvmArgumentProviders,
      )
    suppressDefaultJunitAttachmentsDir.set(customReportingOutputDir != null)

    // Gradle's exception for failing tests, rethrown at the end with the location of report.md, which only exists after the finally block.
    var testFailure: VerificationException? = null
    var markdownReport: File? = null
    try {
      runJUnitPlatformTests()
    } catch (e: VerificationException) {
      testFailure = e
    } finally {
      val testResultsDir = resultsDir.get().asFile
      val htmlOutputDirFile = this.reports.html.outputLocation.get().asFile

      if (xmlResultsDirectory.isPresent) {
        val existingResDirs = testedVariantResDirectories.files.filter { it.exists() }
        val manifestMetadata =
          SuiteEnvironmentMetadataExtractor.parseMergedManifest(
            manifestFile = testedVariantMergedManifest.orNull?.asFile,
            resDirs = existingResDirs,
          )
        val suiteEnvironmentProps =
          SuiteEnvironmentMetadataExtractor.buildSuiteEnvironmentProperties(
            suiteType = suiteType.orNull,
            testedApplicationId = testedApplicationId.orNull,
            agpVersion = Version.ANDROID_GRADLE_PLUGIN_VERSION,
            gradleVersion = GradleVersion.current().version,
            testLibraryVersion = effectiveEngineInputProperties[KEY_INPUT_TEST_LIBRARY_VERSION],
            runner = (options as? JUnitPlatformOptions)?.includeEngines?.firstOrNull(),
            manifestMetadata = manifestMetadata,
            extraProperties = suiteReportProperties.getOrElse(emptyMap()),
          )
        val attachmentsRoot = customReportingOutputDir ?: junitAttachmentsDirectory.orNull?.asFile
        val hasEngineXmlResults =
          testResultsDir.exists() && testResultsDir.walk().any { it.isFile && it.name.endsWith(".xml", ignoreCase = true) }
        processTestReportAggregation(
          sourceDir = testResultsDir,
          xmlResultsDirectory = xmlResultsDirectory,
          modulePath = this.modulePath.get(),
          variantName = this.testedVariantName.get(),
          suiteName = this.testSuiteName.get(),
          target = this.testSuiteTarget.get(),
          logger = logger,
          additionalProperties = suiteEnvironmentProps,
          allowedAttachmentRoot = attachmentsRoot,
        )
        val junitXmlDir = this.reports.junitXml.outputLocation.orNull?.asFile
        if (junitXmlDir != null && !FileUtils.isSameFile(junitXmlDir, testResultsDir)) {
          processTestReportAggregation(
            sourceDir = junitXmlDir,
            xmlResultsDirectory = xmlResultsDirectory,
            modulePath = this.modulePath.get(),
            variantName = this.testedVariantName.get(),
            suiteName = this.testSuiteName.get(),
            target = this.testSuiteTarget.get(),
            logger = logger,
            excludeFileFilter = { file ->
              // Gradle reports each device of android-test-engine as a class named `device_<serial>`, which duplicates the
              // engine's own per-device XML.
              hasEngineXmlResults && file.name.startsWith("TEST-device_")
            },
            additionalProperties = suiteEnvironmentProps,
            allowedAttachmentRoot = attachmentsRoot,
          )
        }

        val rootDir = this.rootProjectDir.get().asFile
        val aggregator = XMLReportAggregator(listOf(xmlResultsDirectory.get().asFile), this.modulePath.get(), rootDir)
        markdownReport = aggregator.writeReport(htmlOutputDirFile, writeMarkdown = markdownReportEnabled.getOrElse(false))
      }

      // Also write metadata to coverage directory so that the consumers of the coverage data can identify the suite: the coverage
      // collection task, and the consumers of the directory, which is published per test suite.
      writeCoverageMetadata(
        directory = this.coverageDir.get().asFile,
        modulePath = this.modulePath.get(),
        testedVariantName = this.testedVariantName.get(),
        testSuiteName = this.testSuiteName.get(),
        testSuiteTarget = this.testSuiteTarget.get(),
        jacocoVersion = coverageJacocoVersion.orNull,
      )

      if (coverageEnabled.getOrElse(false)) {
        val coverageWarnings = LinkedHashSet(extractNonDebuggableCoverageWarnings(this.logFile.get().asFile))
        if (jacocoAntClasspath.isEmpty) {
          coverageWarnings.forEach(logger::warn)
          logger.warn(
            "Test suite '${testSuiteName.get()}' resolves to different JaCoCo versions on host and device. " +
              "Please ensure a single Jacoco version is configured."
          )
        } else {
          try {
            val coverageFiles = mutableListOf<File>()
            val coverageRootDir = this.coverageDir.get().asFile

            // JaCoCo's execution data of the host and device tests, or complete (.pb metadata + hits) runs of the on-device coverage agent.
            val (pbFiles, rawJacocoFiles) =
              coverageRootDir
                .walk()
                .filter { it.isFile && (it.extension == "ec" || it.extension == "exec" || it.extension == "pb") }
                .toList()
                .partition { it.extension == "pb" }
            val onDeviceRuns = if (pbFiles.isNotEmpty()) findOnDeviceCoverageFiles(listOf(coverageRootDir)) else emptyList()
            onDeviceRuns.forEach { coverageFiles.addAll(listOf(it.metadata, it.hits)) }
            val pairedPbFiles = onDeviceRuns.flatMapTo(mutableSetOf()) { listOf(it.metadata, it.hits) }
            val hasIncompleteOnDevicePbFiles = pbFiles.any { it !in pairedPbFiles }
            coverageFiles.addAll(filterValidJacocoCoverageFiles(rawJacocoFiles, coverageWarnings::add))
            coverageWarnings.forEach(logger::warn)
            val sourceFolders: List<File> =
              coverageSourceDirectories
                .getOrElse(emptyList())
                .map { it.get().map(ConfigurableFileTree::getDir) }
                .flatten()
                .distinctBy { it.absolutePath }

            if (coverageFiles.isNotEmpty() && coverageReportDir.isPresent) {
              if (hasIncompleteOnDevicePbFiles) {
                logger.warn(
                  "Incomplete on-device coverage data for test suite '${testSuiteName.get()}' (task '$path'): " +
                    "expected both $ON_DEVICE_COVERAGE_METADATA_FILE and $ON_DEVICE_COVERAGE_HITS_FILE; " +
                    "partial on-device coverage was skipped."
                )
              }
              // Execute using Worker API to isolate Jacoco classpath
              workerExecutor
                .classLoaderIsolation { classpath -> classpath.classpath.from(jacocoAntClasspath.files) }
                .submit(TestSuiteCoverageWorkAction::class.java) {
                  it.coverageFiles.setFrom(coverageFiles)
                  it.reportDir.set(coverageReportDir)
                  it.classFolders.setFrom(coverageClassDirectories)
                  coverageClassDumpDir.orNull?.let { classDumpDir -> it.classDumpDirs.setFrom(classDumpDir) }
                  it.sourceFolders.setFrom(sourceFolders)
                  it.reportName.set(testedVariantName.get())
                  it.projectName.set(modulePath.get())
                  it.variantName.set(testedVariantName.get())
                  it.testSuiteName.set(testSuiteName.get())
                  it.rootProjectName.set(rootProjectName.get())
                  it.rootProjectDir.set(rootProjectDir)
                }
            } else if (coverageFiles.isEmpty() && coverageWarnings.none { it.startsWith(NON_DEBUGGABLE_COVERAGE_WARNING_PREFIX) }) {
              logger.warn(
                buildNoCoverageWarning(
                  effectiveEngineInputProperties,
                  onlineDeviceApiLevels = { onlineDevices.map { it.apiLevel } },
                  hasIncompleteOnDevicePbFiles = hasIncompleteOnDevicePbFiles,
                )
              )
            }
          } catch (e: Exception) {
            logger.warn("Failed to generate code coverage report: ${e.message}", e)
          }
        }
      }
    }
    testFailure?.let { throw withMarkdownReportLine(it, markdownReport) }
  }

  internal open fun runJUnitPlatformTests() = super.executeTests()

  internal fun buildNoCoverageWarning(
    engineInputProperties: Map<String, String> = emptyMap(),
    onlineDeviceApiLevels: () -> List<Int?> = { emptyList() },
    hasIncompleteOnDevicePbFiles: Boolean = false,
  ): String {
    val prefix = "No code coverage data was collected for test suite '${testSuiteName.get()}' (task '$path')"
    val onDeviceCoverage = engineInputProperties[COVERAGE_TYPE_KEY] == "ON_THE_FLY"
    val effectiveMode = executionMode.orNull ?: engineInputProperties[AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE.propertyName]
    val isOrchestrator = effectiveMode?.uppercase(Locale.US) in ORCHESTRATOR_EXECUTION_MODES
    val clearPackageData =
      parseInstrumentationArgs(engineInputProperties[INSTRUMENTATION_ARGS_KEY])["clearPackageData"].equals("true", ignoreCase = true)
    val useTestStorage = engineInputProperties[USE_TEST_STORAGE_SERVICE_KEY].equals("true", ignoreCase = true)
    val apis by lazy(onlineDeviceApiLevels)
    val logWarn by lazy { logFile.orNull?.asFile?.let(::extractCoverageWarningFromEngineLog) }
    return when {
      isOrchestrator && clearPackageData && onDeviceCoverage ->
        "$prefix: Android Test Orchestrator with 'clearPackageData=true' clears the app data directory where the on-device coverage agent writes coverage data."
      isOrchestrator && clearPackageData && !useTestStorage ->
        "$prefix: Android Test Orchestrator with 'clearPackageData=true' clears coverage data on the device unless 'useTestStorageService=true' is enabled."
      onDeviceCoverage && apis.isNotEmpty() && apis.all { it != null && it < ON_DEVICE_COVERAGE_MIN_API_LEVEL } ->
        "$prefix: On-device code coverage requires Android 9 (API $ON_DEVICE_COVERAGE_MIN_API_LEVEL) or higher, but target device runs API ${apis.filterNotNull().max()}."
      hasIncompleteOnDevicePbFiles ->
        "$prefix: Incomplete on-device coverage data (expected both $ON_DEVICE_COVERAGE_METADATA_FILE and $ON_DEVICE_COVERAGE_HITS_FILE); the test process may have crashed before dumping coverage."
      logWarn != null -> "$prefix: $logWarn"
      hasDeviceTests.getOrElse(false) ->
        "$prefix. This can happen if no tests ran, the test process crashed before dumping coverage, 'clearPackageData' wiped coverage data on the device, or on-device coverage ran below API $ON_DEVICE_COVERAGE_MIN_API_LEVEL."
      else -> "$prefix. Ensure that tests executed and the JaCoCo agent was able to write execution data."
    }
  }

  private fun providerToPath(value: Provider<out FileSystemLocation>): String = value.get().asFile.absolutePath

  class CreationAction(
    val creationConfig: TestSuiteCreationConfig,
    val testSuiteTarget: TestSuiteTargetCreationConfig,
    val taskName: String,
    private val targetManagedDevices: List<ManagedVirtualDevice>,
    private val deviceSerials: Provider<List<String>>? = null,
    private val isUpdate: Boolean = false,
    private val jacocoVersion: String? = null,
  ) : GlobalTaskCreationAction<LegacyReportingTestSuiteTestTask>() {

    override val name: String
      get() = taskName

    override val type: Class<LegacyReportingTestSuiteTestTask> = LegacyReportingTestSuiteTestTask::class.java

    override fun configure(task: LegacyReportingTestSuiteTestTask) {
      super.configure(task)
      task.group = JavaBasePlugin.VERIFICATION_GROUP

      val hostJarSourceContainers = creationConfig.sourceContainers.filter { it.source is TestSuiteSourceSet.HostJar }
      val runsOnDevices =
        runsOnDevices(
          engineInputs = creationConfig.junitEngineSpec.inputs,
          hasTestApkSource = creationConfig.sourceContainers.any { it.source is TestSuiteSourceSet.TestApk },
          hasManagedDevices = targetManagedDevices.isNotEmpty(),
        )
      configureOutputReuse(task, runsOnDevices = runsOnDevices)
      val hasHostJar = hostJarSourceContainers.isNotEmpty()
      val testApkSource =
        creationConfig.sourceContainers.firstOrNull { it.source is TestSuiteSourceSet.TestApk }?.source as? TestSuiteSourceSet.TestApk
      val testedVariant = creationConfig.testedVariant
      val testSuiteName = creationConfig.name
      val targetName = testSuiteTarget.name
      val variantName = testedVariant.name
      val collectsDeviceCoverage = testApkSource != null && creationConfig.codeCoverageEnabled && testedVariant.debuggable && !isUpdate
      val coverageEnabledForTask = coverageEnabledForTask()
      val resolvedJacocoVersion = if (coverageEnabledForTask) jacocoVersion else null
      if (coverageEnabledForTask && hasHostJar && resolvedJacocoVersion != null) {
        task.project.extensions.findByType(JacocoPluginExtension::class.java)?.toolVersion = resolvedJacocoVersion
      }

      configureCoverageAndMetadata(
        task = task,
        services = creationConfig.services,
        codeCoverageEnabled = coverageEnabledForTask,
        jacocoVersion = resolvedJacocoVersion,
        testedVariant = testedVariant,
        testSuiteName = testSuiteName,
        testSuiteTarget = targetName,
        variantName = variantName,
        hasHostJar = hasHostJar,
      )

      val classesDir = task.project.layout.buildDirectory.file(task.name)

      task.testClassesDirs =
        creationConfig.services.fileCollection().also { fileCollection ->
          fileCollection.from(classesDir)
          hostJarSourceContainers.forEach { sourceContainer ->
            fileCollection.from(
              sourceContainer.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.POST_COMPILATION_CLASSES)
            )
          }
        }
      task.classpath =
        creationConfig.services.fileCollection().also { fileCollection ->
          if (hasHostJar) {
            // Place the generated test config directory (com/android/tools/test_config.properties) first on the classpath so host test
            // runners can locate the suite's merged manifest, resources, and assets.
            if (HostJarTestSuiteTaskManager.hasAndroidResources(creationConfig)) {
              hostJarSourceContainers.forEach { sourceContainer ->
                fileCollection.from(sourceContainer.artifacts.get(InternalArtifactType.UNIT_TEST_CONFIG_DIRECTORY))
              }
            }
            fileCollection.from(classesDir)
            // The suite's compiled classes and Java resources (src/<suite>/resources) precede its dependencies.
            hostJarSourceContainers.forEach { sourceContainer ->
              fileCollection.from(
                sourceContainer.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.POST_COMPILATION_CLASSES)
              )
              fileCollection.from(sourceContainer.artifacts.get(InternalArtifactType.JAVA_RES))
            }
            // The R classes linked for the suite precede the tested module's runtime classes, so the linked IDs are the ones loaded.
            fileCollection.from(getLinkedRClassJars(hostJarSourceContainers))
            // Classes and Java resources of the runtime dependencies, which include the tested module (see
            // TestSuiteDependenciesBuilder.addTestedModuleDependencies). Classes come from the host runtime classpath, which also holds the
            // test engines. Java resources come from the runtime classpath, which holds the suite's dependencies: the engine jars carry
            // their own Java resources.
            hostJarSourceContainers.forEach { sourceContainer ->
              fileCollection.from(
                sourceContainer.suiteSourceClasspath.getHostRuntimeClasspathArtifacts(AndroidArtifacts.ArtifactType.CLASSES_JAR)
              )
              fileCollection.from(
                sourceContainer.suiteSourceClasspath
                  .getArtifactCollection(AndroidArtifacts.ConsumedConfigType.RUNTIME_CLASSPATH, AndroidArtifacts.ArtifactType.JAVA_RES)
                  .artifactFiles
              )
            }
            // Generated runtime R classes of a tested library and its dependencies, for a suite that links no Android resources (see
            // HostJarTestSuiteTaskManager.hasRuntimeStubRClasses).
            if (HostJarTestSuiteTaskManager.hasRuntimeStubRClasses(creationConfig)) {
              hostJarSourceContainers.forEach { sourceContainer ->
                fileCollection.from(sourceContainer.artifacts.get(InternalArtifactType.COMPILE_AND_RUNTIME_R_CLASS_JAR))
              }
            }
            // Any additional or requested optional libraries of the SDK (for example org.apache.http.legacy).
            fileCollection.from(getAdditionalAndRequestedOptionalLibraries())
            // The mockable android.jar is last, so that dependencies can shadow its classes. It honors
            // testOptions.unitTests.isReturnDefaultValues.
            fileCollection.from(creationConfig.global.mockableJarArtifact)
          } else {
            creationConfig.sourceContainers.forEach { sourceContainer ->
              fileCollection.from(
                sourceContainer.suiteSourceClasspath.getHostRuntimeClasspathArtifacts(AndroidArtifacts.ArtifactType.CLASSES_JAR)
              )
            }
          }
        }

      if (hasHostJar) {
        task.systemProperty("java.awt.headless", "true")
        val isJava17OrNewer =
          task.javaLauncher
            .map { it.metadata.languageVersion.canCompileOrRun(17) }
            .orElse(JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_17))
        task.jvmArgumentProviders.add(HostJarJvmArgumentProvider(isJava17OrNewer))
      }

      // Get all project properties, and system properties (possibly overriding project
      // properties) and register them for the test engine.
      configureAdditionalInputsFile(
        task = task,
        projectDirectory = creationConfig.services.projectInfo.projectDirectory,
        additionalInputFilePath = creationConfig.services.projectOptions.get(StringOption.TEST_SUITE_TEST_TASK_ADDITIONAL_INPUTS_FILE),
      )

      configureDeviceInputs(
        task = task,
        providers = task.project.providers,
        runsOnDevices = runsOnDevices,
        deviceSerials = deviceSerials,
        shardPoolSizeProvider = { creationConfig.services.projectOptions.get(IntegerOption.MANAGED_DEVICE_SHARD_POOL_SIZE) },
      )

      if (creationConfig.junitEngineSpec.inputs.contains(AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE)) {
        task.executionMode.setDisallowChanges(creationConfig.androidTestExecution)
      }

      if (creationConfig.junitEngineSpec.inputs.contains(AgpTestSuiteInputParameters.ANIMATIONS_DISABLED)) {
        task.animationsDisabled.setDisallowChanges(creationConfig.animationsDisabled)
      }

      if (creationConfig.junitEngineSpec.inputs.contains(AgpTestSuiteInputParameters.TEST_UTIL_APKS)) {
        val androidTestUtil = task.project.configurations.findByName(SdkConstants.GRADLE_ANDROID_TEST_UTIL_CONFIGURATION)
        if (androidTestUtil != null) {
          task.testUtilApks.from(androidTestUtil)
        }
      }

      task.managedDevices.addAll(targetManagedDevices)
      task.managedDevices.disallowChanges()
      if (testSuiteTarget.targetDevices.isNotEmpty()) {
        // Run only on the target's managed devices, not also on devices that happen to be connected through adb.
        task.includeConnectedDevices.setDisallowChanges(false)
      }

      creationConfig.sourceContainers.forEach { sourceContainer: TestSuiteSourceContainer ->
        when (val sourceSet = sourceContainer.source) {
          is TestSuiteSourceSet.Assets -> {
            task.sourceFolders.from(sourceSet.get().all)
            task.testDefinitionDirs.from(sourceSet.get().all)
          }
          is TestSuiteSourceSet.HostJar -> {
            task.binaryFolders.from(
              sourceContainer.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.POST_COMPILATION_CLASSES)
            )
          }
          is TestSuiteSourceSet.TestApk -> {
            task.testDefinitionDirs.from(sourceContainer.artifacts.get(InternalArtifactType.ANDROID_TEST_DISCOVERY_LIST))
          }
        }
      }

      val junitEngineSpec = (creationConfig.junitEngineSpec as JUnitEngineSpecImplForVariant)
      val resolvedInputs = junitEngineSpec.inputs
      resolvedInputs.forEach { inputParameter: AgpTestSuiteInputParameters ->
        when (inputParameter) {
          AgpTestSuiteInputParameters.MERGED_MANIFEST -> {
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(
                AgpTestSuiteInputParameters.MERGED_MANIFEST,
                task.project.files(testedVariant.artifacts.get(SingleArtifact.MERGED_MANIFEST)),
              )
            )
          }

          AgpTestSuiteInputParameters.TESTED_APKS -> {
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(
                AgpTestSuiteInputParameters.TESTED_APKS,
                task.project.files(testedVariant.artifacts.get(SingleArtifact.APK)),
              )
            )
          }

          AgpTestSuiteInputParameters.RESOURCES_AP_ARCHIVE -> {
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(
                AgpTestSuiteInputParameters.RESOURCES_AP_ARCHIVE,
                task.project.files(creationConfig.artifacts.get(InternalArtifactType.APK_FOR_LOCAL_TEST)),
              )
            )
          }

          AgpTestSuiteInputParameters.TEST_CLASSES -> {
            val testClasses =
              task.project.objects.fileCollection().also { fc ->
                creationConfig.sourceContainers.forEach { sc ->
                  fc.from(sc.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.CLASSES))
                }
              }
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.TEST_CLASSES, testClasses))
          }

          AgpTestSuiteInputParameters.TEST_CLASSPATH -> {
            val testClasspath =
              task.project.objects.fileCollection().also { fc ->
                creationConfig.sourceContainers.forEach { sc ->
                  // The suite's Java resources (src/<suite>/resources) come first. Engines that load the test code in their own class
                  // loader (for example the screenshot renderer) read them from this input.
                  if (sc.source is TestSuiteSourceSet.HostJar) {
                    fc.from(sc.artifacts.get(InternalArtifactType.JAVA_RES))
                  }
                  fc.from(
                    sc.suiteSourceClasspath.getRuntimeClasspathArtifacts(
                      com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactType.CLASSES_JAR
                    )
                  )
                  fc.from(
                    sc.suiteSourceClasspath.getRuntimeClasspathArtifacts(
                      com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactType.JAVA_RES
                    )
                  )
                }
              }
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.TEST_CLASSPATH, testClasspath))
          }

          AgpTestSuiteInputParameters.ANDROID_RES_DIRS -> {
            val testResourceDirs =
              task.project.objects.fileCollection().also { fc ->
                creationConfig.sourceContainers.forEach { sc ->
                  fc.from(
                    sc.suiteSourceClasspath.getRuntimeClasspathArtifacts(
                      com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactType.ANDROID_RES
                    )
                  )
                  fc.from(
                    sc.suiteSourceClasspath.getCompileClasspathArtifacts(
                      com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactType.ANDROID_RES
                    )
                  )
                }
              }
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.ANDROID_RES_DIRS, testResourceDirs))
          }

          AgpTestSuiteInputParameters.R_CLASS_JARS -> {
            val testRClassJars =
              task.project.objects.fileCollection().also { fc ->
                val linkedRClassJars = getLinkedRClassJars(hostJarSourceContainers)
                fc.from(linkedRClassJars)
                if (HostJarTestSuiteTaskManager.hasRuntimeStubRClasses(creationConfig)) {
                  hostJarSourceContainers.forEach { sc ->
                    fc.from(sc.artifacts.get(InternalArtifactType.COMPILE_AND_RUNTIME_R_CLASS_JAR))
                  }
                } else if (linkedRClassJars.isEmpty() && !testedVariant.componentType.isAar) {
                  testedVariant.androidResourcesCreationConfig?.compiledRClassArtifact?.let { fc.from(it) }
                }
                // Only the compile classpath: R class jars of dependencies are published as api artifacts (see
                // AndroidArtifacts.PublishedConfigSpec of R_CLASS_JAR), the runtime classpath never carries any.
                creationConfig.sourceContainers.forEach { sc ->
                  fc.from(sc.suiteSourceClasspath.getCompileClasspathArtifacts(R_CLASS_JAR))
                }
              }
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.R_CLASS_JARS, testRClassJars))
          }

          AgpTestSuiteInputParameters.MAIN_CLASSES -> {
            val mainClasses =
              task.project.objects
                .fileCollection()
                .from(testedVariant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.CLASSES))
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.MAIN_CLASSES, mainClasses))
          }

          AgpTestSuiteInputParameters.MAIN_CLASSPATH -> {
            val mainClasspath =
              task.project.objects
                .fileCollection()
                .from(testedVariant.artifacts.forScope(ScopedArtifacts.Scope.ALL).getFinalArtifacts(ScopedArtifact.CLASSES))
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.MAIN_CLASSPATH, mainClasspath))
          }

          AgpTestSuiteInputParameters.SDK_FONTS_DIR -> {
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(
                AgpTestSuiteInputParameters.SDK_FONTS_DIR,
                task.project.files(task.buildTools.sdkDirectoryProvider().map { it.dir("fonts") }),
              )
            )
          }

          AgpTestSuiteInputParameters.LAYOUTLIB_DATA_DIR -> {
            hostJarSourceContainers.forEach { sc ->
              // setFrom: the rendering engine reads LAYOUTLIB_DATA_DIR as a single directory, so it holds one source container's value.
              task.layoutlibDataDir.setFrom(sc.suiteSourceClasspath.getExtractedLayoutlibDataDir())
            }
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.LAYOUTLIB_DATA_DIR, task.layoutlibDataDir)
            )
          }

          AgpTestSuiteInputParameters.LAYOUTLIB_CLASSPATH -> {
            val layoutlibClasspath =
              task.project.objects.fileCollection().also { fc ->
                creationConfig.sourceContainers.forEach { sc ->
                  if (sc.source is TestSuiteSourceSet.HostJar) {
                    fc.from(sc.suiteSourceClasspath.getEnginesClasspathArtifacts(AndroidArtifacts.ArtifactType.CLASSES_JAR))
                  }
                }
              }
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.LAYOUTLIB_CLASSPATH, layoutlibClasspath))
          }

          AgpTestSuiteInputParameters.ADB_EXECUTABLE -> {
            // do nothing so far, we always do it but it might change in the near future.
          }

          AgpTestSuiteInputParameters.TEST_APKS -> {
            val testApkSourceContainer = creationConfig.sourceContainers.firstOrNull { it.source is TestSuiteSourceSet.TestApk }
            // Fall back to the main creationConfig artifacts if no explicit TestApk source container
            // is defined. This supports default androidTest paths and standalone test projects
            // where the test APK is produced directly by the variant.
            val apkProvider =
              if (testApkSourceContainer != null) {
                testApkSourceContainer.artifacts.get(SingleArtifact.APK)
              } else {
                creationConfig.artifacts.get(SingleArtifact.APK)
              }
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.TEST_APKS, task.project.files(apkProvider))
            )
          }

          AgpTestSuiteInputParameters.AAPT2_EXECUTABLE -> {
            task.engineInputParameters.add(
              AgpTestSuiteInputParameter(
                AgpTestSuiteInputParameters.AAPT2_EXECUTABLE,
                task.project.files(task.buildTools.aapt2ExecutableProvider()),
              )
            )
          }

          AgpTestSuiteInputParameters.TEST_UTIL_APKS,
          AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE,
          AgpTestSuiteInputParameters.ANIMATIONS_DISABLED -> {
            // Handled via task properties and standardInputs in executeTests
          }

          AgpTestSuiteInputParameters.STATIC_FILES -> {
            task.engineInputParameters.add(AgpTestSuiteInputParameter(AgpTestSuiteInputParameters.STATIC_FILES, task.sourceFolders))
          }
        }
      }

      // always wire adb inputs
      // TODO: Find ways to do this on demand.
      task.buildTools.initialize(
        task,
        creationConfig.services.buildServiceRegistry,
        creationConfig.global.compileSdkHashString,
        creationConfig.global.buildToolsRevision,
      )

      val usesAndroidTestEngine = AndroidAgpTestSuiteImpl.ANDROID_TEST_ENGINE_ID in creationConfig.junitEngineSpec.includeEngines
      task.hasDeviceTests.setDisallowChanges(testApkSource != null && (!hasHostJar || usesAndroidTestEngine))

      // This Gradle property key is hard coded in Android Studio.
      // We will remove it once Android Studio can consume test report using
      // the tooling api.
      task.legacyTestReportingRedirectionEnabled.setDisallowChanges(
        task.project.providers.gradleProperty(LegacyReportingTestSuiteTestTask.ENABLE_UTP_REPORTING_PROPERTY).orNull?.toBoolean() ?: false
      )

      // Only a suite that collects device coverage carries the on-device coverage agent in its test APK, so only such a suite asks the
      // engine to attach it.
      val onDeviceCoverage =
        collectsDeviceCoverage && creationConfig.services.projectOptions.get(BooleanOption.ENABLE_ON_THE_FLY_CODE_COVERAGE)

      if (testApkSource != null) {
        task.engineInputProperties.put(UNINSTALL_AFTER_TESTS_KEY, "true")
        task.engineInputProperties.put(TEST_COVERAGE_ENABLED_KEY, collectsDeviceCoverage.toString())
        val emulatorControl = creationConfig.global.androidTestOptions.emulatorControl
        val emulatorControlEnabled =
          emulatorControl.enable && creationConfig.services.projectOptions.get(BooleanOption.ENABLE_EMULATOR_CONTROL)
        task.engineInputProperties.put(EMULATOR_CONTROL_ENABLED_KEY, emulatorControlEnabled.toString())
        task.engineInputProperties.put(
          INSTRUMENT_IN_PCC_KEY,
          creationConfig.global.androidTestOptions.instrumentInPrivateComputeCore.toString(),
        )
        task.engineInputProperties.put(
          STREAM_BASE64_ENCODED_RESULT_KEY,
          task.legacyTestReportingRedirectionEnabled.map { it.toString() },
        )
      }

      task.engineInputProperties.putAll(junitEngineSpec.inputProperties)
      task.engineInputProperties.put(TestEngineInputProperty.TESTED_APPLICATION_ID, testedVariant.applicationId)
      task.engineInputProperties.put(COVERAGE_TYPE_KEY, if (onDeviceCoverage) "ON_THE_FLY" else "NONE")

      if (testApkSource != null) {
        // These match the test APK manifest, which ProcessTestManifest builds from the same providers.
        task.engineInputProperties.put(TEST_PACKAGE_ID_KEY, creationConfig.testApplicationId)
        task.engineInputProperties.put(INSTRUMENTATION_TARGET_PACKAGE_ID_KEY, creationConfig.instrumentationTargetPackageId)
        task.engineInputProperties.put(INSTRUMENTATION_RUNNER_CLASS_KEY, creationConfig.instrumentationRunner(testApkSource))
        // Like the instrumentation arguments below, command-line options take precedence over the suite's values.
        if (creationConfig.services.projectOptions.get(BooleanOption.ANDROID_TEST_LEAVE_APKS_INSTALLED_AFTER_RUN)) {
          task.engineInputProperties.put(UNINSTALL_AFTER_TESTS_KEY, "false")
        }

        val cliRunnerArgs = creationConfig.services.projectOptions.extraInstrumentationTestRunnerArgs
        val suiteRunnerArgs = creationConfig.instrumentationRunnerArguments
        // Runner arguments declared on the suite, overridden by the command-line ones.
        val extraRunnerArgs = suiteRunnerArgs.zip(cliRunnerArgs) { suite, cli -> suite + cli }
        task.engineInputProperties.put(
          USE_TEST_STORAGE_SERVICE_KEY,
          junitEngineSpec.inputProperties.getting(USE_TEST_STORAGE_SERVICE_KEY).orElse("").zip(extraRunnerArgs) { propValue, runnerArgs ->
            runnerArgs["useTestStorageService"] ?: propValue.ifBlank { "false" }
          },
        )
        task.engineInputProperties.put(
          COVERAGE_FILE_ON_DEVICE_KEY,
          junitEngineSpec.inputProperties.getting(COVERAGE_FILE_ON_DEVICE_KEY).orElse("").zip(extraRunnerArgs) { propValue, runnerArgs ->
            runnerArgs["coverageFile"] ?: propValue
          },
        )
        task.engineInputProperties.put(
          COVERAGE_DIR_ON_DEVICE_KEY,
          junitEngineSpec.inputProperties.getting(COVERAGE_DIR_ON_DEVICE_KEY).orElse("").zip(extraRunnerArgs) { propValue, runnerArgs ->
            runnerArgs["coverageFilePath"] ?: propValue
          },
        )
        task.engineInputProperties.put(
          ADDITIONAL_TEST_OUTPUT_DIR_ON_DEVICE_KEY,
          junitEngineSpec.inputProperties.getting(ADDITIONAL_TEST_OUTPUT_DIR_ON_DEVICE_KEY).orElse("").zip(extraRunnerArgs) {
            propValue,
            runnerArgs ->
            runnerArgs["additionalTestOutputDir"] ?: propValue
          },
        )
        if (usesAndroidTestEngine && creationConfig.services.projectOptions[BooleanOption.ENABLE_ADDITIONAL_ANDROID_TEST_OUTPUT]) {
          task.additionalTestOutputDir.set(
            creationConfig.services.projectInfo.getOutputsDir().map {
              it.dir("android_test_additional_output/${testedVariant.name}/$name")
            }
          )
        }

        val suiteArgs = junitEngineSpec.inputProperties.getting(INSTRUMENTATION_ARGS_KEY).orElse("")
        // The list of the tested classes, which the agent instruments instead of the classes under the prefix (see
        // CoverageClassListTask). The task that writes it is registered with the test APK.
        val testApkCreationConfig =
          creationConfig.sourceContainers.firstOrNull { it.source is TestSuiteSourceSet.TestApk }?.creationConfig as? ApkCreationConfig
        val classListPath =
          if (
            onDeviceCoverage &&
              testApkCreationConfig != null &&
              CoverageClassListTask.isEnabled(creationConfig.services, collectsDeviceCoverage)
          ) {
            // The engine reads the list, so the list is an input of the task. The arguments only hold its location, without the task
            // that writes it: the configuration cache computes them before that task runs.
            task.inputs
              .files(testApkCreationConfig.artifacts.get(InternalArtifactType.ON_DEVICE_COVERAGE_CLASS_LIST))
              .withPropertyName("coverageClassList")
              .withPathSensitivity(PathSensitivity.NONE)
            testApkCreationConfig.artifacts.getArtifactContainer(InternalArtifactType.ON_DEVICE_COVERAGE_CLASS_LIST).locationOnly().map {
              it.asFile.absolutePath
            }
          } else {
            creationConfig.services.provider { "" }
          }
        val prefixesArg = "com.android.tools.coverage.prefixes"
        val mergedArgsProvider =
          testedVariant.namespace
            .zip(suiteArgs) { namespace, args -> namespace to args }
            .zip(classListPath) { (namespace, args), classList -> Triple(namespace, args, classList) }
            .zip(extraRunnerArgs) { (namespace, args, classList), runnerArgs ->
              val parts = mutableListOf<String>()
              if (onDeviceCoverage) {
                // The agent instruments the classes under the tested app's namespace, as for androidTest. Without this prefix, the engine
                // falls back to the tested application id, which doesn't match when there is an applicationIdSuffix.
                parts.add(formatInstrumentationArgs(mapOf(prefixesArg to namespace.replace('.', '/'))))
                // A prefix that the suite or the command line sets keeps working: the class list would replace it.
                val prefixIsSet = containsInstrumentationArgKey(args, prefixesArg) || prefixesArg in runnerArgs
                if (classList.isNotEmpty() && !prefixIsSet) {
                  parts.add(formatInstrumentationArgs(mapOf(CoverageClassListTask.INSTRUMENTATION_ARG to classList)))
                }
              }
              if (args.isNotBlank()) {
                parts.add(args)
              }
              if (runnerArgs.isNotEmpty()) {
                parts.add(formatInstrumentationArgs(runnerArgs))
              }
              parts.joinToString(",")
            }
        task.engineInputProperties.putAll(
          mergedArgsProvider.map { merged -> if (merged.isNotBlank()) mapOf(INSTRUMENTATION_ARGS_KEY to merged) else emptyMap() }
        )
      }
      task.engineInputProperties.disallowChanges()
      task.additionalTestOutputDir.disallowChanges()

      task.useJUnitPlatform { testFramework: JUnitPlatformOptions ->
        testFramework.includeEngines(*creationConfig.junitEngineSpec.includeEngines.toTypedArray())
      }
      if (usesAndroidTestEngine) {
        configureAndroidTestEngineJvmArgs(task)
      }

      task.engineInputParameters.disallowChanges()
      // TODO : Improve file handling by using Artifacts APIs.
      task.engineInputPropertiesFiles.setDisallowChanges(
        task.project.layout.buildDirectory.file("intermediates/${testedVariant.name}/$name/junit_inputs.txt")
      )
      task.julConfigurationFile.setDisallowChanges(
        task.project.layout.buildDirectory.file("intermediates/${testedVariant.name}/$name/logging.properties")
      )
      task.logFile.setDisallowChanges(
        task.project.layout.buildDirectory.file("intermediates/${testedVariant.name}/$name/junit_engines_logging.txt")
      )
      task.streamingOutputFile.setDisallowChanges(
        task.project.layout.buildDirectory.file("intermediates/${testedVariant.name}/$name/streaming.txt")
      )
      task.resultsDir.set(task.project.layout.buildDirectory.dir("intermediates/${testedVariant.name}/$name/results"))
      task.environment(DEFAULT_ENV_VARIABLE, task.engineInputPropertiesFiles.get().asFile.absolutePath)
      task.environment("junit.platform.commons.logging.level", "debug")
      task.deviceProviderFactory.timeOutInMs.setDisallowChanges(10000)

      task.avdService.setDisallowChanges(getBuildService(creationConfig.services.buildServiceRegistry))

      // TODO : Provide this as a DSL setting
      val debugJunitEngine = task.project.providers.environmentVariable("DEBUG_JUNIT_ENGINE").orNull
      if (!debugJunitEngine.isNullOrEmpty()) {
        val serverArg: String = if (debugJunitEngine.equals("socket-listen", ignoreCase = true)) "n" else "y"
        task.jvmArgs("-agentlib:jdwp=transport=dt_socket,server=$serverArg,suspend=y,address=5006")
      }

      val testTaskReports = task.reports
      // Set html to true so that Gradle's error message contains clickable link to the html file.
      testTaskReports.html.required.setDisallowChanges(true)
      testTaskReports.junitXml.required.setDisallowChanges(true)
      val xmlReport = testTaskReports.junitXml
      xmlReport.outputLocation.convention(creationConfig.services.projectInfo.getTestResultsFolder().map { it.dir(task.name) })
      // Keeps each test's output and attachment markers inside its <testcase>, so the report can show them per test.
      xmlReport.isOutputPerTestCase = true

      val htmlReport = testTaskReports.html
      htmlReport.outputLocation.fileProvider(creationConfig.services.projectInfo.getTestReportFolder().map { it.dir(task.name).asFile })
    }

    /**
     * Returns the R class jars produced by the test suite's own resource linking tasks (see
     * [com.android.build.gradle.internal.testsuites.impl.HostJarTestSuiteTaskManager.setupAndroidResourceTasks]): the R class of the tested
     * variant only holds placeholder IDs for a library, and misses the resources of the dependencies that only the test suite has for an
     * application.
     */
    private fun getLinkedRClassJars(hostJarSourceContainers: List<TestSuiteSourceContainer>) =
      hostJarSourceContainers
        .mapNotNull { sc -> (sc.creationConfig as? TestSuiteHostJarCreationConfig)?.takeIf { it.hasLinkedRClasses() } }
        .map { it.artifacts.get(InternalArtifactType.COMPILE_AND_RUNTIME_R_CLASS_JAR) }

    /**
     * The SDK's additional libraries and the optional libraries requested via `useLibrary`, resolved lazily through a [Callable] when the
     * test task's classpath is evaluated.
     */
    private fun getAdditionalAndRequestedOptionalLibraries(): FileCollection =
      creationConfig.services.fileCollection(
        Callable {
          val versionedSdkLoader = creationConfig.global.versionedSdkLoader.get()
          BootClasspathBuilder.computeAdditionalAndRequestedOptionalLibraries(
            creationConfig.services,
            versionedSdkLoader.additionalLibrariesProvider.get(),
            versionedSdkLoader.optionalLibrariesProvider.get(),
            false,
            ImmutableList.copyOf(creationConfig.global.libraryRequests),
            creationConfig.services.issueReporter,
          )
        }
      )

    private fun coverageEnabledForTask(): Boolean {
      if (!creationConfig.codeCoverageEnabled || isUpdate) return false
      val hasTestApk = creationConfig.sourceContainers.any { it.source is TestSuiteSourceSet.TestApk }
      if (!hasTestApk) return true
      val hasHostJar = creationConfig.sourceContainers.any { it.source is TestSuiteSourceSet.HostJar }
      return hasHostJar || creationConfig.testedVariant.debuggable
    }

    override fun handleProvider(taskProvider: TaskProvider<LegacyReportingTestSuiteTestTask>) {
      super.handleProvider(taskProvider)

      // Verification test tasks publish to TEST_SUITE_RESULTS (which is aggregated into testAllSuites, and published per test suite).
      // Update/recording tasks publish to TEST_SUITE_UPDATE_RESULTS so that running aggregate reporting tasks
      // (like testAllSuites) does not schedule update tasks.
      val artifacts = creationConfig.testedVariant.artifacts
      if (isUpdate) {
        artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::xmlResultsDirectory)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_UPDATE_RESULTS)
        artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::coverageDir)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_UPDATE_CODE_COVERAGE)
      } else {
        artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::xmlResultsDirectory)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_RESULTS, testResultsQualifiers(creationConfig.name, testSuiteTarget.name))
        // Without code coverage, the coverage directory only holds the metadata of the task: it isn't qualified, so it isn't published.
        val coverageDirRequest = artifacts.use(taskProvider).wiredWith(TestSuiteTestTask::coverageDir)
        if (coverageEnabledForTask()) {
          coverageDirRequest.toAppendTo(
            InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE,
            testResultsQualifiers(creationConfig.name, testSuiteTarget.name),
          )
        } else {
          coverageDirRequest.toAppendTo(InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE)
        }
      }
    }
  }

  /**
   * Specialized [GlobalTaskCreationAction] to register the legacy 'connectedAndroidTest' task using the newer [TestSuiteTestTask]
   * implementation.
   *
   * This allows the transition from the legacy [DeviceProviderInstrumentTestTask] to the JUnit Platform-based execution while maintaining
   * backward compatibility for the default 'connected' check path, without requiring users to explicitly configure the test suite DSL.
   */
  class ConnectedTestSuiteCreationAction(
    private val creationConfig: InstrumentedTestCreationConfig,
    private val testData: TestData,
    private val connectedCheckSerials: Provider<List<String>>,
  ) : GlobalTaskCreationAction<LegacyReportingTestSuiteTestTask>() {

    override val name: String
      get() =
        if (creationConfig.componentType.isSeparateTestProject) {
          creationConfig.computeTaskNameInternal("connected", ComponentType.ANDROID_TEST_SUFFIX)
        } else {
          creationConfig.computeTaskNameInternal("connected")
        }

    override val type: Class<LegacyReportingTestSuiteTestTask> = LegacyReportingTestSuiteTestTask::class.java

    override fun configure(task: LegacyReportingTestSuiteTestTask) {
      super.configure(task)

      val globalConfig = creationConfig.global
      val testedConfig = (creationConfig as? DeviceTestCreationConfig)?.mainVariant
      val variantName = testedConfig?.name ?: creationConfig.name

      task.group = JavaBasePlugin.VERIFICATION_GROUP
      task.description = "Installs and runs the tests for $variantName on connected devices."
      configureOutputReuse(task, runsOnDevices = true)

      configureCoverageAndMetadata(
        task = task,
        services = creationConfig.services,
        codeCoverageEnabled = creationConfig.codeCoverageEnabled,
        jacocoVersion =
          if (creationConfig.codeCoverageEnabled) JacocoTask.getAndroidTestJacocoVersion(checkNotNull(testedConfig)) else null,
        testedVariant = testedConfig,
        testSuiteName = CONNECTED_TEST_TEST_SUITE_NAME,
        testSuiteTarget = CONNECTED_TEST_TEST_SUITE_TARGET_NAME,
        variantName = variantName,
      )

      task.deviceProviderFactory.timeOutInMs.setDisallowChanges(globalConfig.installationOptions.timeOutInMs)

      task.buildTools.initialize(task, creationConfig)

      task.androidDeviceSerials.setDisallowChanges(connectedCheckSerials.map { it.joinToString(",") })

      task.executionMode.setDisallowChanges(globalConfig.androidTestOptions.execution)

      val androidTestUtil = task.project.configurations.findByName(SdkConstants.GRADLE_ANDROID_TEST_UTIL_CONFIGURATION)
      if (androidTestUtil != null) {
        task.testUtilApks.from(task.project.files(androidTestUtil))
      }

      // Gradle's Test task requires a non-empty testDefinitionDirs to avoid being skipped
      // as NO-SOURCE. For Android instrumentation tests, discovery occurs dynamically
      // on the device via 'am instrument' at execution time, which is opaque to Gradle.
      //
      // We use the output of the AndroidTestDiscoveryTask as a trigger to ensure
      // task execution only when tests are discovered host-side, while letting
      // AndroidTestEngine handle the actual test orchestration on-device.
      task.testDefinitionDirs.from(
        creationConfig.artifacts.get(com.android.build.gradle.internal.scope.InternalArtifactType.ANDROID_TEST_DISCOVERY_LIST)
      )

      configureAndroidTestEngine(task, creationConfig, testData, "connected")
      if (testedConfig == null) {
        task.testedApplicationId.setDisallowChanges(testData.instrumentationTargetPackageId)
      }

      var buildTarget: String
      var flavorFolder = if (creationConfig.componentType.isAar) "" else creationConfig.flavorName ?: ""
      if (flavorFolder.isNotEmpty()) {
        buildTarget = variantName.substring(flavorFolder.length).lowercase(Locale.US)
        flavorFolder = "${BuilderConstants.FD_FLAVORS}/$flavorFolder"
      } else {
        buildTarget = variantName
      }
      val providerFolder = BuilderConstants.CONNECTED
      val subFolder = "$providerFolder/$buildTarget/$flavorFolder"

      val additionalTestOutputDir =
        creationConfig.services.projectInfo.getOutputsDir().map {
          it.dir("connected_android_test_additional_output/${creationConfig.name}/$providerFolder")
        }
      task.additionalTestOutputDir.set(additionalTestOutputDir)
      task.additionalTestOutputDir.disallowChanges()

      val testOptions = globalConfig.androidTestOptions
      val testTaskReports = task.reports
      val reportDir = testOptions.reportDir
      if (reportDir != null) {
        testTaskReports.html.outputLocation.set(File(reportDir, subFolder))
        testTaskReports.html.outputLocation.disallowChanges()
      } else {
        testTaskReports.html.outputLocation.setDisallowChanges(
          creationConfig.services.projectInfo.getReportsDir().map { it.dir("${BuilderConstants.FD_ANDROID_TESTS}/$subFolder") }
        )
      }
    }

    override fun handleProvider(taskProvider: TaskProvider<LegacyReportingTestSuiteTestTask>) {
      super.handleProvider(taskProvider)

      creationConfig.taskContainer.connectedTestTask = taskProvider

      creationConfig.artifacts
        .setInitialProvider(taskProvider, TestSuiteTestTask::coverageDir)
        .withName("connected")
        .on(InternalArtifactType.CODE_COVERAGE)

      val connectedResultsQualifiers = testResultsQualifiers(CONNECTED_TEST_TEST_SUITE_NAME, CONNECTED_TEST_TEST_SUITE_TARGET_NAME)
      if (creationConfig is DeviceTestCreationConfig) {
        // As for test suites, only the coverage directory of a task with code coverage is qualified, and published.
        val coverageDirRequest = creationConfig.mainVariant.artifacts.use(taskProvider).wiredWith(TestSuiteTestTask::coverageDir)
        if (creationConfig.codeCoverageEnabled) {
          coverageDirRequest.toAppendTo(InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE, connectedResultsQualifiers)
        } else {
          coverageDirRequest.toAppendTo(InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE)
        }

        creationConfig.mainVariant.artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::xmlResultsDirectory)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_RESULTS, connectedResultsQualifiers)
      } else {
        creationConfig.artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::xmlResultsDirectory)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_RESULTS, connectedResultsQualifiers)
      }

      val artifacts =
        if (creationConfig is DeviceTestCreationConfig) {
          creationConfig.mainVariant.artifacts
        } else {
          creationConfig.artifacts
        }

      val globalConfig = creationConfig.global
      val testedConfig = (creationConfig as? DeviceTestCreationConfig)?.mainVariant
      val variantName = testedConfig?.name ?: creationConfig.name
      var buildTarget: String
      var flavorFolder = if (creationConfig.componentType.isAar) "" else creationConfig.flavorName ?: ""
      if (flavorFolder.isNotEmpty()) {
        buildTarget = variantName.substring(flavorFolder.length).lowercase(Locale.US)
        flavorFolder = "${BuilderConstants.FD_FLAVORS}/$flavorFolder"
      } else {
        buildTarget = variantName
      }
      val providerFolder = BuilderConstants.CONNECTED
      val subFolder = "$providerFolder/$buildTarget/$flavorFolder"

      val testOptions = globalConfig.androidTestOptions
      val resultsDir = testOptions.resultsDir
      val request = artifacts.setInitialProvider(taskProvider, TestSuiteTestTask::resultsDir)

      if (resultsDir != null) {
        val f = File(resultsDir)
        val resolvedFile =
          if (f.isAbsolute) {
            File(f, subFolder)
          } else {
            File(creationConfig.services.projectInfo.projectDirectory.asFile, File(resultsDir, subFolder).path)
          }
        request.atLocation(resolvedFile)
      } else {
        val defaultLocation =
          creationConfig.services.projectInfo.getOutputsDir().map { it.dir("${BuilderConstants.FD_ANDROID_RESULTS}/$subFolder") }
        request.atLocation(defaultLocation)
      }
      request.on(InternalArtifactType.ANDROID_TEST_RESULTS)
    }
  }

  /**
   * Specialized [GlobalTaskCreationAction] to register the managed device task using the newer [TestSuiteTestTask] implementation.
   *
   * This allows the transition from the legacy [ManagedDeviceInstrumentationTestTask] to the JUnit Platform-based execution.
   */
  class ManagedDeviceTestSuiteCreationAction(
    private val creationConfig: InstrumentedTestCreationConfig,
    private val device: ManagedVirtualDevice,
    private val testData: TestData,
    private val testResultOutputDir: File,
    private val testReportOutputDir: File,
    private val additionalTestOutputDir: File,
    private val coverageOutputDir: File,
    private val nameSuffix: String = "",
  ) : GlobalTaskCreationAction<LegacyReportingTestSuiteTestTask>() {

    override val name: String
      get() = creationConfig.computeTaskNameInternal(device.name, nameSuffix)

    override val type: Class<LegacyReportingTestSuiteTestTask> = LegacyReportingTestSuiteTestTask::class.java

    override fun handleProvider(taskProvider: TaskProvider<LegacyReportingTestSuiteTestTask>) {
      super.handleProvider(taskProvider)

      val isAdditionalAndroidTestOutputEnabled = creationConfig.services.projectOptions[BooleanOption.ENABLE_ADDITIONAL_ANDROID_TEST_OUTPUT]
      if (isAdditionalAndroidTestOutputEnabled) {
        creationConfig.artifacts
          .setInitialProvider(taskProvider, LegacyReportingTestSuiteTestTask::additionalTestOutputDir)
          .atLocation(additionalTestOutputDir.absolutePath)
          .on(InternalArtifactType.MANAGED_DEVICE_ANDROID_TEST_ADDITIONAL_OUTPUT)
      }

      // The managed device is the target, as in the metadata of the results (see configureCoverageAndMetadata).
      val resultsQualifiers = testResultsQualifiers(CONNECTED_TEST_TEST_SUITE_NAME, device.name)
      if (creationConfig is DeviceTestCreationConfig) {
        // Appending to TEST_SUITE_CODE_COVERAGE intentionally sets coverageDir to
        // build/intermediates/test_suite_code_coverage/<variant>/<taskName> so both
        // TestResultsCollectionTask and JacocoReportTask read the same directory.
        creationConfig.artifacts
          .setInitialProvider(taskProvider, LegacyReportingTestSuiteTestTask::coverageDir)
          .on(InternalArtifactType.MANAGED_DEVICE_CODE_COVERAGE)

        val coverageDirRequest = creationConfig.mainVariant.artifacts.use(taskProvider).wiredWith(TestSuiteTestTask::coverageDir)
        if (creationConfig.codeCoverageEnabled) {
          coverageDirRequest.toAppendTo(InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE, resultsQualifiers)
        } else {
          coverageDirRequest.toAppendTo(InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE)
        }

        creationConfig.mainVariant.artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::xmlResultsDirectory)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_RESULTS, resultsQualifiers)
      } else {
        creationConfig.artifacts
          .setInitialProvider(taskProvider, LegacyReportingTestSuiteTestTask::coverageDir)
          .atLocation(coverageOutputDir.absolutePath)
          .on(InternalArtifactType.MANAGED_DEVICE_CODE_COVERAGE)

        creationConfig.artifacts
          .use(taskProvider)
          .wiredWith(TestSuiteTestTask::xmlResultsDirectory)
          .toAppendTo(InternalMultipleArtifactType.TEST_SUITE_RESULTS, resultsQualifiers)
      }
    }

    override fun configure(task: LegacyReportingTestSuiteTestTask) {
      super.configure(task)

      val globalConfig = creationConfig.global
      val testedConfig = (creationConfig as? DeviceTestCreationConfig)?.mainVariant
      val variantName = testedConfig?.name ?: creationConfig.name

      task.group = JavaBasePlugin.VERIFICATION_GROUP
      task.description = "Installs and runs the tests for $variantName on managed device ${device.name}."
      configureOutputReuse(task, runsOnDevices = true)

      configureCoverageAndMetadata(
        task = task,
        services = creationConfig.services,
        codeCoverageEnabled = creationConfig.codeCoverageEnabled,
        jacocoVersion =
          if (creationConfig.codeCoverageEnabled) JacocoTask.getAndroidTestJacocoVersion(checkNotNull(testedConfig)) else null,
        testedVariant = testedConfig,
        testSuiteName = CONNECTED_TEST_TEST_SUITE_NAME,
        testSuiteTarget = device.name,
        variantName = variantName,
      )

      task.deviceProviderFactory.timeOutInMs.setDisallowChanges(globalConfig.installationOptions.timeOutInMs)

      task.buildTools.initialize(task, creationConfig)

      task.managedDevices.add(device)
      task.managedDevices.disallowChanges()
      // Run only on the managed device, not also on the devices that happen to be connected through adb.
      task.includeConnectedDevices.setDisallowChanges(false)

      val shardPoolSize = creationConfig.services.projectOptions.get(IntegerOption.MANAGED_DEVICE_SHARD_POOL_SIZE)
      task.shardCount.setDisallowChanges(shardPoolSize ?: 1)

      task.executionMode.setDisallowChanges(globalConfig.androidTestOptions.execution)

      val androidTestUtil = task.project.configurations.findByName(SdkConstants.GRADLE_ANDROID_TEST_UTIL_CONFIGURATION)
      if (androidTestUtil != null) {
        task.testUtilApks.from(task.project.files(androidTestUtil))
      }

      task.testDefinitionDirs.from(
        creationConfig.artifacts.get(com.android.build.gradle.internal.scope.InternalArtifactType.ANDROID_TEST_DISCOVERY_LIST)
      )

      val subFolder = creationConfig.computeTaskNameInternal(device.name, nameSuffix)

      configureAndroidTestEngine(task, creationConfig, testData, subFolder)
      if (testedConfig == null) {
        task.testedApplicationId.setDisallowChanges(testData.instrumentationTargetPackageId)
      }

      task.resultsDir.set(testResultOutputDir)

      val testTaskReports = task.reports
      testTaskReports.html.outputLocation.set(testReportOutputDir)
      testTaskReports.html.outputLocation.disallowChanges()

      task.avdService.setDisallowChanges(getBuildService(creationConfig.services.buildServiceRegistry))
    }
  }

  class AgpTestSuiteInputParameter(
    @get:Input val type: AgpTestSuiteInputParameters,
    @get:Internal val fileCollection: FileCollection,
  ) {
    /**
     * Normalized with [Classpath] for JVM classpath, class-directory, and JAR parameter types (see [isClasspathInputParameter]) so ZIP
     * entry timestamps and outer JAR paths do not invalidate the build cache while classpath order is preserved.
     */
    @get:Classpath
    @get:Optional
    val classpathFiles: FileCollection?
      get() = fileCollection.takeIf { isClasspathInputParameter(type) }

    /**
     * Normalized with relative paths for non-classpath file and directory parameter types (resources, manifests, APKs, fonts, layoutlib
     * data).
     */
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val inputFiles: FileCollection?
      get() = fileCollection.takeIf { !isClasspathInputParameter(type) }
  }

  /** Notified when the tests of a [TestSuiteTestTask] can't start because no device is available. */
  internal fun interface NoDeviceListener {
    fun onNoDevice()
  }

  class DeviceTestTarget(
    val serialNumber: String,
    deviceConfigProvider: () -> DeviceConfigProvider,
    val deviceName: String? = null,
    val numShards: Int? = null,
    val shardIndex: Int? = null,
    apiLevel: (() -> Int)? = null,
  ) {
    /**
     * Read on first use: only app bundle tests and multi-APK (e.g. ABI split) outputs need it, and reading it fails if a connected device
     * went offline.
     */
    val deviceConfigProvider: DeviceConfigProvider by lazy(deviceConfigProvider)

    /** Device API level read lazily without invoking [deviceConfigProvider] (`am get-config`), or `null` if unavailable. */
    val apiLevel: Int? by lazy { runCatching { apiLevel?.invoke() ?: this.deviceConfigProvider.apiLevel }.getOrNull()?.takeIf { it > 0 } }
  }

  /**
   * Implementation of [DeviceConfigProvider] that resolves device characteristics directly from the [ManagedVirtualDevice] DSL. This
   * ensures that for Gradle Managed Devices, we use the configured settings (e.g., API level, ABIs) as the source of truth rather than
   * querying the device at runtime.
   */
  class DslDeviceConfigProvider(val device: ManagedVirtualDevice) : DeviceConfigProvider {
    override fun getConfigFor(abi: String?): String = requireNotNull(abi)

    override fun getDensity(): Int = -1

    override fun getLanguage(): String? = null

    override fun getRegion(): String? = null

    override fun getAbis(): MutableList<String> = mutableListOf(device.testedAbi ?: computeAbiFromArchitecture(device))

    override fun getApiCodeName(): String? = device.sdkPreview

    override fun getApiLevel(): Int = device.sdkVersion
  }

  class AgpTestSuiteInputsSerializer {
    companion object {
      fun serialize(engineInputParameters: List<TestEngineInputProperty>, engineInputProperties: Map<String, String>, into: File) {
        val properties = Properties()
        engineInputParameters.plus(engineInputProperties.map { TestEngineInputProperty(it.key, it.value) }).forEach {
          testEngineInputProperty ->
          properties.put(testEngineInputProperty.name, testEngineInputProperty.value)
        }
        into.writer(Charsets.UTF_8).use { properties.store(it, "Input properties for test engine") }
      }
    }
  }

  companion object {
    const val TEST_SUITE_METADATA_FILE = "metadata.txt"
    const val TEST_SUITE_METADATA_MODULE_KEY = "modulePath"
    const val TEST_SUITE_METADATA_VARIANT_KEY = "testedVariantName"
    const val TEST_SUITE_METADATA_SUITE_KEY = "testSuiteName"
    const val TEST_SUITE_METADATA_TARGET_KEY = "testTarget"

    /** The version of JaCoCo that collected the coverage data, in the [TEST_SUITE_METADATA_FILE] of a coverage directory. */
    const val TEST_SUITE_METADATA_JACOCO_VERSION_KEY = "jacocoVersion"

    const val CONNECTED_TEST_TEST_SUITE_NAME = "androidTest"

    const val UNIT_TEST_TEST_SUITE_NAME = "UnitTest"

    const val CONNECTED_TEST_TEST_SUITE_TARGET_NAME = "connected"

    /**
     * The qualifiers of the results and of the coverage data that a test task appends to [InternalMultipleArtifactType.TEST_SUITE_RESULTS]
     * and [InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE]: its test suite and its target, which identify the task within a variant.
     */
    fun testResultsQualifiers(testSuiteName: String, testSuiteTarget: String): Map<String, String> =
      mapOf(TEST_SUITE_METADATA_SUITE_KEY to testSuiteName, TEST_SUITE_METADATA_TARGET_KEY to testSuiteTarget)

    /**
     * Writes [TEST_SUITE_METADATA_FILE] to [directory], which holds the coverage data of a test task: the module, variant, test suite and
     * target of the task, and the version of JaCoCo that collected the data, if any. The directory is published per test suite, so its
     * consumers only know the data from this file.
     */
    @JvmStatic
    fun writeCoverageMetadata(
      directory: File,
      modulePath: String,
      testedVariantName: String,
      testSuiteName: String,
      testSuiteTarget: String,
      jacocoVersion: String? = null,
    ): File {
      directory.mkdirs()
      val metadata =
        listOfNotNull(
          "$TEST_SUITE_METADATA_MODULE_KEY=$modulePath",
          "$TEST_SUITE_METADATA_VARIANT_KEY=$testedVariantName",
          "$TEST_SUITE_METADATA_SUITE_KEY=$testSuiteName",
          "$TEST_SUITE_METADATA_TARGET_KEY=$testSuiteTarget",
          jacocoVersion?.let { "$TEST_SUITE_METADATA_JACOCO_VERSION_KEY=$it" },
        )
      return File(directory, TEST_SUITE_METADATA_FILE).also { it.writeText(metadata.joinToString("\n")) }
    }

    /** Engine input property holding the test library version shown in the report's suite environment. */
    internal const val KEY_INPUT_TEST_LIBRARY_VERSION = "com.android.agp.test.TEST_LIBRARY_VERSION"

    /** The system property that points java.util.logging to its configuration file. */
    internal const val JUL_CONFIG_FILE_PROPERTY = "java.util.logging.config.file"

    /** Why the outputs of a task that runs tests on devices are never reused. */
    internal const val RUNS_ON_DEVICES_REASON = "Runs tests on devices, whose state is not an input of the task"

    /**
     * Returns whether a test suite task runs its tests on devices: it has a test APK source ([hasTestApkSource]), runs on Gradle Managed
     * Devices ([hasManagedDevices]), or requests any device-oriented [AgpTestSuiteInputParameters] in [engineInputs].
     */
    internal fun runsOnDevices(
      engineInputs: Collection<AgpTestSuiteInputParameters>,
      hasTestApkSource: Boolean,
      hasManagedDevices: Boolean,
    ): Boolean = hasTestApkSource || hasManagedDevices || engineInputs.any(::isDeviceInputParameter)

    private fun isDeviceInputParameter(input: AgpTestSuiteInputParameters): Boolean =
      when (input) {
        AgpTestSuiteInputParameters.TESTED_APKS,
        AgpTestSuiteInputParameters.TEST_APKS,
        AgpTestSuiteInputParameters.TEST_UTIL_APKS,
        AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE,
        AgpTestSuiteInputParameters.ADB_EXECUTABLE,
        AgpTestSuiteInputParameters.ANIMATIONS_DISABLED -> true
        AgpTestSuiteInputParameters.STATIC_FILES,
        AgpTestSuiteInputParameters.TEST_CLASSES,
        AgpTestSuiteInputParameters.TEST_CLASSPATH,
        AgpTestSuiteInputParameters.MERGED_MANIFEST,
        AgpTestSuiteInputParameters.RESOURCES_AP_ARCHIVE,
        AgpTestSuiteInputParameters.AAPT2_EXECUTABLE,
        AgpTestSuiteInputParameters.SDK_FONTS_DIR,
        AgpTestSuiteInputParameters.LAYOUTLIB_DATA_DIR,
        AgpTestSuiteInputParameters.LAYOUTLIB_CLASSPATH,
        AgpTestSuiteInputParameters.ANDROID_RES_DIRS,
        AgpTestSuiteInputParameters.R_CLASS_JARS,
        AgpTestSuiteInputParameters.MAIN_CLASSES,
        AgpTestSuiteInputParameters.MAIN_CLASSPATH -> false
      }

    /**
     * Returns whether [input] carries JVM classpath entries (class directories, JARs, or classpath Java resources) that should be
     * fingerprinted with [Classpath] normalization rather than [PathSensitivity.RELATIVE].
     */
    internal fun isClasspathInputParameter(input: AgpTestSuiteInputParameters): Boolean =
      when (input) {
        AgpTestSuiteInputParameters.TEST_CLASSES,
        AgpTestSuiteInputParameters.TEST_CLASSPATH,
        AgpTestSuiteInputParameters.MAIN_CLASSES,
        AgpTestSuiteInputParameters.MAIN_CLASSPATH,
        AgpTestSuiteInputParameters.R_CLASS_JARS,
        AgpTestSuiteInputParameters.LAYOUTLIB_CLASSPATH -> true
        AgpTestSuiteInputParameters.STATIC_FILES,
        AgpTestSuiteInputParameters.MERGED_MANIFEST,
        AgpTestSuiteInputParameters.TESTED_APKS,
        AgpTestSuiteInputParameters.RESOURCES_AP_ARCHIVE,
        AgpTestSuiteInputParameters.TEST_APKS,
        AgpTestSuiteInputParameters.TEST_UTIL_APKS,
        AgpTestSuiteInputParameters.ANDROID_TEST_EXECUTION_MODE,
        AgpTestSuiteInputParameters.AAPT2_EXECUTABLE,
        AgpTestSuiteInputParameters.ADB_EXECUTABLE,
        AgpTestSuiteInputParameters.ANIMATIONS_DISABLED,
        AgpTestSuiteInputParameters.SDK_FONTS_DIR,
        AgpTestSuiteInputParameters.LAYOUTLIB_DATA_DIR,
        AgpTestSuiteInputParameters.ANDROID_RES_DIRS -> false
      }

    /**
     * Configures whether Gradle can reuse the outputs of [task], from an earlier run (UP-TO-DATE) or from the build cache (FROM-CACHE).
     *
     * A task that runs on devices ([runsOnDevices]) always runs: the result depends on the devices, which are not inputs of the task. Its
     * outputs are not stored in the build cache either, since they would never be loaded. Other tasks, which run on the host JVM only, keep
     * the behavior of Gradle's [Test] task: they are up to date and cacheable when their inputs didn't change.
     */
    internal fun configureOutputReuse(task: TestSuiteTestTask, runsOnDevices: Boolean) {
      if (runsOnDevices) {
        task.outputs.upToDateWhen { false }
        task.outputs.doNotCacheIf(RUNS_ON_DEVICES_REASON) { true }
      }
    }

    /**
     * Wires `androidDeviceSerials` and `shardCount` only when [runsOnDevices] is true so host-only suites do not depend on `ANDROID_SERIAL`
     * or managed-device sharding options in their task inputs or configuration cache keys.
     */
    internal fun configureDeviceInputs(
      task: TestSuiteTestTask,
      providers: ProviderFactory,
      runsOnDevices: Boolean,
      deviceSerials: Provider<List<String>>?,
      shardPoolSizeProvider: () -> Int?,
    ) {
      if (runsOnDevices) {
        // Configure the device serials for the test execution.
        // 1. If a list of serials provider is passed (e.g. from the connectedCheck task), we use it.
        //    However, if that list resolves to empty (meaning no task-specific serials were specified),
        //    we fall back to the ANDROID_SERIAL environment variable provider.
        // 2. If the serials provider itself is null, we directly use the ANDROID_SERIAL env var.
        if (deviceSerials != null) {
          val finalSerials = deviceSerials.flatMap { list ->
            if (list.isEmpty()) {
              providers.environmentVariable("ANDROID_SERIAL")
            } else {
              providers.provider { list.joinToString(",") }
            }
          }
          task.androidDeviceSerials.setDisallowChanges(finalSerials)
        } else {
          task.androidDeviceSerials.setDisallowChanges(providers.environmentVariable("ANDROID_SERIAL"))
        }
        task.shardCount.setDisallowChanges(shardPoolSizeProvider() ?: 1)
      } else {
        task.androidDeviceSerials.disallowChanges()
        task.shardCount.disallowChanges()
      }
    }

    /**
     * Configures [task] to pass [additionalInputFilePath] to the test engines if non-blank, resolving relative paths against
     * [projectDirectory].
     */
    internal fun configureAdditionalInputsFile(
      task: TestSuiteTestTask,
      projectDirectory: Directory,
      additionalInputFilePath: String?,
    ) {
      val path = additionalInputFilePath?.takeIf { it.isNotBlank() } ?: return
      // The argument provider passes the file to the test engines as a system property and fingerprints its contents, not its location.
      task.jvmArgumentProviders.add(AdditionalInputsFileArgumentProvider(projectDirectory.file(path).asFile))
    }

    /**
     * Returns whether `java.util.logging.config.file` is already configured via [systemProperties], [jvmArgs], or any user
     * [jvmArgumentProviders] (ignoring AGP's own [JulConfigurationArgumentProvider] and [JunitAttachmentsArgumentProvider]).
     */
    internal fun isJulConfigFileConfigured(
      systemProperties: Map<String, Any?>,
      jvmArgs: Iterable<String>,
      jvmArgumentProviders: Iterable<CommandLineArgumentProvider> = emptyList(),
    ): Boolean {
      val propFlag = "-D$JUL_CONFIG_FILE_PROPERTY"
      val matchesFlag: (String) -> Boolean = { arg -> arg == propFlag || arg.startsWith("$propFlag=") }
      return systemProperties.containsKey(JUL_CONFIG_FILE_PROPERTY) ||
        jvmArgs.any(matchesFlag) ||
        jvmArgumentProviders
          .asSequence()
          .filter { it !is JulConfigurationArgumentProvider && it !is JunitAttachmentsArgumentProvider }
          .flatMap { it.asArguments().asSequence() }
          .any(matchesFlag)
    }

    /**
     * Resolves an explicit `junit.platform.reporting.output.dir` directory configured in [jvmArgumentProviders], [jvmArgs], or
     * [systemProperties], matching Gradle's command-line argument order (`systemProperties`, then `jvmArgs`, then [jvmArgumentProviders]).
     * Ignores AGP's own [JunitAttachmentsArgumentProvider]. Relative paths are resolved against [workingDir].
     */
    internal fun resolveConfiguredJunitReportingOutputDir(
      systemProperties: Map<String, Any?>,
      jvmArgs: Iterable<String>,
      workingDir: File,
      jvmArgumentProviders: Iterable<CommandLineArgumentProvider> = emptyList(),
    ): File? {
      val fromProviders =
        jvmArgumentProviders
          .asSequence()
          .filter { it !is JunitAttachmentsArgumentProvider }
          .flatMap { it.asArguments().asSequence() }
          .mapNotNull(::extractReportingOutputDirArg)
          .lastOrNull()
      val fromJvmArgs = jvmArgs.asSequence().mapNotNull(::extractReportingOutputDirArg).lastOrNull()
      val rawPath =
        (fromProviders ?: fromJvmArgs ?: systemProperties[JUNIT_PLATFORM_REPORTING_OUTPUT_DIR_PROPERTY]?.toString())?.takeIf {
          it.isNotBlank()
        } ?: return null
      val file = File(rawPath)
      return if (file.isAbsolute) file else File(workingDir, rawPath)
    }

    private fun extractReportingOutputDirArg(arg: String): String? {
      val propFlag = "-D$JUNIT_PLATFORM_REPORTING_OUTPUT_DIR_PROPERTY"
      return when {
        arg == propFlag -> ""
        arg.startsWith("$propFlag=") -> arg.substring(propFlag.length + 1)
        else -> null
      }
    }

    /** Returns the test targets for the [devices] connected through adb. */
    internal fun connectedDeviceTargets(devices: List<DeviceConnector>): List<DeviceTestTarget> = devices.map { device ->
      DeviceTestTarget(device.serialNumber, { DeviceConfigProviderImpl(device) }, apiLevel = { device.apiLevel })
    }

    /**
     * Selects the tested APKs matching a device when the tested APKs directory (the [AgpTestSuiteInputParameters.TESTED_APKS] engine input)
     * contains multiple APKs, such as ABI splits.
     *
     * @param engineInputParameters the resolved engine input parameters.
     * @param supportedAbis the ABIs supported by the tested variant.
     * @param deviceConfigProvider provides the device characteristics. Only called when a selection is needed, as reading it may query the
     *   device.
     * @return the matching APKs (possibly empty if none matches), or `null` if no per-device selection is needed: the tested APKs directory
     *   is absent, has no build metadata, or contains a single APK.
     */
    internal fun selectTestedApks(
      engineInputParameters: List<TestEngineInputProperty>,
      supportedAbis: Set<String>,
      deviceConfigProvider: () -> DeviceConfigProvider,
    ): List<File>? {
      val testedApksDir =
        engineInputParameters
          .singleOrNull { it.name == AgpTestSuiteInputParameters.TESTED_APKS.propertyName }
          ?.value
          ?.split(File.pathSeparator)
          ?.singleOrNull()
          ?.let(::File)
          ?.takeIf { it.isDirectory } ?: return null
      val builtArtifacts = BuiltArtifactsLoaderImpl.loadFromDirectory(testedApksDir) ?: return null
      if (builtArtifacts.elements.size <= 1) {
        return null
      }
      return computeBestOutput(deviceConfigProvider().abis, builtArtifacts, supportedAbis)
    }

    /** Parsed metadata from [TEST_SUITE_METADATA_FILE] inside a coverage data directory. */
    data class CoverageDataMetadata(
      val modulePath: String,
      val testedVariantName: String,
      val testSuiteName: String,
      val testTarget: String,
      val jacocoVersion: String?,
    )

    fun parseCoverageMetadata(metadataFile: File): CoverageDataMetadata? {
      if (!metadataFile.isFile) return null
      val metadata =
        metadataFile
          .readLines()
          .mapNotNull { line ->
            val parts = line.split("=", limit = 2)
            if (parts.size == 2) parts[0].trim() to parts[1].trim() else null
          }
          .toMap()
      val modulePath = metadata[TEST_SUITE_METADATA_MODULE_KEY]?.takeIf { it.isNotEmpty() } ?: return null
      val testedVariantName = metadata[TEST_SUITE_METADATA_VARIANT_KEY]?.takeIf { it.isNotEmpty() } ?: return null
      val testSuiteName = metadata[TEST_SUITE_METADATA_SUITE_KEY]?.takeIf { it.isNotEmpty() } ?: return null
      val testTarget = metadata[TEST_SUITE_METADATA_TARGET_KEY]?.takeIf { it.isNotEmpty() } ?: "unknown_target"
      val jacocoVersion = metadata[TEST_SUITE_METADATA_JACOCO_VERSION_KEY]?.takeIf { it.isNotEmpty() }
      return CoverageDataMetadata(
        modulePath = modulePath,
        testedVariantName = testedVariantName,
        testSuiteName = testSuiteName,
        testTarget = testTarget,
        jacocoVersion = jacocoVersion,
      )
    }

    fun parseMetadata(metadataFile: File): Map<String, String> {
      val metadata =
        metadataFile
          .readLines()
          .mapNotNull { line ->
            val parts = line.split("=", limit = 2)
            if (parts.size == 2) parts[0].trim() to parts[1].trim() else null
          }
          .toMap()

      return mapOf(
        TEST_SUITE_METADATA_MODULE_KEY to (metadata[TEST_SUITE_METADATA_MODULE_KEY] ?: "unknown_module"),
        TEST_SUITE_METADATA_VARIANT_KEY to (metadata[TEST_SUITE_METADATA_VARIANT_KEY] ?: "unknown_variant"),
        TEST_SUITE_METADATA_SUITE_KEY to (metadata[TEST_SUITE_METADATA_SUITE_KEY] ?: "unknown_suite"),
        TEST_SUITE_METADATA_TARGET_KEY to (metadata[TEST_SUITE_METADATA_TARGET_KEY] ?: "unknown_target"),
      )
    }

    /**
     * Returns the coverage report directory of a test task, relative to the build directory.
     *
     * A test suite runs on several variants and targets, so each of its tasks writes to
     * `reports/coverage/testSuites/<suite>/<variant>/<target>`. The `testSuites` directory keeps these reports apart from the JaCoCo
     * reports in `reports/coverage/test` and `reports/coverage/androidTest`. Without it, the built-in androidTest tasks (suite
     * `androidTest`, target `connected`) would write to `reports/coverage/androidTest/<buildType>/connected`, the JaCoCo report directory
     * of projects without flavors.
     */
    internal fun coverageReportPath(testSuiteName: String, variantName: String, testSuiteTarget: String): String =
      "reports/coverage/testSuites/$testSuiteName/$variantName/$testSuiteTarget"

    /**
     * Keeps the agent of Gradle's JaCoCo plugin on the [taskProvider] task only if it collects host coverage ([collectsHostCoverage]).
     *
     * Once applied, by AGP for a host test suite or the unit tests with code coverage, or by the build, the plugin attaches its agent to
     * every [Test] task of the project, test suite tasks included. The task is configured through [taskProvider] once the plugin is
     * applied, which runs after the plugin configured the task, whether the plugin is applied before or after the task is registered or
     * created.
     *
     * When the task collects host coverage, the agent also instruments the classes that have no code source, which it skips by default:
     * Robolectric and the screenshot test renderer define the tested classes in their own classloaders, without a code source. It leaves
     * out the classes that the JDK generates without a code source (e.g. serialization accessors), as instrumenting them breaks the test
     * JVM.
     */
    internal fun configureJacocoAgent(project: Project, taskProvider: TaskProvider<out TestSuiteTestTask>, collectsHostCoverage: Boolean) {
      project.pluginManager.withPlugin("jacoco") {
        taskProvider.configure { task ->
          val jacoco = task.extensions.getByType(JacocoTaskExtension::class.java)
          jacoco.isEnabled = collectsHostCoverage
          if (collectsHostCoverage) {
            jacoco.isIncludeNoLocationClasses = true
            val excludes = jacoco.excludes.orEmpty()
            if (JDK_INTERNAL_CLASSES !in excludes) {
              jacoco.excludes = excludes + JDK_INTERNAL_CLASSES
            }
          }
        }
      }
    }

    /**
     * Configures the agent of Gradle's JaCoCo plugin on the [taskProvider] task, which collects host coverage, for tests that render
     * Compose previews, such as screenshot tests.
     *
     * The renderer defines the tested classes only after rewriting them with ASM, and the agent identifies a class by a checksum of the
     * bytes that it instruments. So the agent dumps the classes that it instruments into [classDumpDir]: the coverage data is for the
     * rewritten classes, so the coverage report analyzes those in place of the classes on disk (see `selectClassFilesFromDump`).
     */
    internal fun configureCoverageOfRenderedPreviews(
      project: Project,
      taskProvider: TaskProvider<out TestSuiteTestTask>,
      classDumpDir: Provider<Directory>,
    ) {
      project.pluginManager.withPlugin("jacoco") {
        taskProvider.configure { task ->
          val jacoco = task.extensions.getByType(JacocoTaskExtension::class.java)
          jacoco.classDumpDirectory.convention(classDumpDir)
          task.coverageClassDumpDir.setDisallowChanges(jacoco.classDumpDirectory.locationOnly)
        }
      }
    }

    /** The classes that the JDK generates without a code source, which the JaCoCo agent must not instrument. */
    private const val JDK_INTERNAL_CLASSES = "jdk.internal.*"

    fun configureCoverageAndMetadata(
      task: TestSuiteTestTask,
      services: TaskCreationServices,
      codeCoverageEnabled: Boolean,
      jacocoVersion: String?,
      testedVariant: VariantCreationConfig?,
      testSuiteName: String,
      testSuiteTarget: String,
      variantName: String,
      hasHostJar: Boolean = false,
    ) {
      if (codeCoverageEnabled) {
        task.coverageEnabled.setDisallowChanges(true)
        if (jacocoVersion != null) {
          task.coverageJacocoVersion.setDisallowChanges(jacocoVersion)
          val jacocoAntConfiguration = JacocoConfigurations.getJacocoAntTaskConfigurationForVersion(task.project, jacocoVersion)
          task.jacocoAntClasspath.from(task.project.files(jacocoAntConfiguration))

          val realTestedVariant =
            checkNotNull(testedVariant) {
              "Tested variant must be non-null when code coverage is enabled."
            }
          val mainClasses =
            task.project.objects
              .fileCollection()
              .from(realTestedVariant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.CLASSES))
          task.coverageClassDirectories.from(mainClasses)

          realTestedVariant.sources.java { javaSources -> task.coverageSourceDirectories.addAll(javaSources.getAsFileTrees()) }
          realTestedVariant.sources.kotlin { kotlinSources ->
            task.coverageSourceDirectories.addAll(kotlinSources.getAsFileTrees())
          }
          task.coverageSourceDirectories.disallowChanges()
          task.coverageReportDir.set(
            task.project.layout.buildDirectory.dir(coverageReportPath(testSuiteName, variantName, testSuiteTarget))
          )
          task.rootProjectName.setDisallowChanges(services.projectInfo.rootProjectName)

          if (hasHostJar) {
            // Gradle's JaCoCo plugin writes the execution data of the host tests to build/jacoco/<task>.exec, which the task doesn't
            // publish. Like the coverage files of the device tests, it goes to the coverage directory instead: TestResultsCollectionTask
            // only reads the coverage data of a test suite from there, for the coverage reports of testAllSuites. Only the location of
            // the directory is mapped: mapping the output of the task itself can't be queried before the task runs, such as when the
            // configuration cache stores the destination file.
            val hostCoverageFileName = "${task.name}${SdkConstants.DOT_EXEC}"
            task.extensions
              .findByType(JacocoTaskExtension::class.java)
              ?.setDestinationFile(task.coverageDir.locationOnly.map { it.file(hostCoverageFileName).asFile })
          }
        }
      } else {
        task.coverageEnabled.setDisallowChanges(false)
      }

      val attachmentsDirProvider = task.project.layout.buildDirectory.dir("intermediates/$variantName/${task.name}/attachments")
      task.junitAttachmentsDirectory.setDisallowChanges(attachmentsDirProvider)
      task.jvmArgumentProviders.add(JunitAttachmentsArgumentProvider(attachmentsDirProvider, task.suppressDefaultJunitAttachmentsDir))
      if (testedVariant != null) {
        testedVariant.artifacts.setTaskInputToFinalProduct(SingleArtifact.MERGED_MANIFEST, task.testedVariantMergedManifest)
        task.testedApplicationId.setDisallowChanges(testedVariant.applicationId)
        val variantResDirs = services.fileCollection()
        testedVariant.sources.res { resSources ->
          variantResDirs.from(resSources.all.map { layers -> layers.flatMap { it.reversed() } })
        }
        task.testedVariantResDirectories.from(variantResDirs)
        task.testedVariantMetadataResFiles.from(
          variantResDirs.asFileTree.matching { pattern ->
            pattern.include("values/*.xml", "xml/*.xml", "xml-*/*.xml")
          }
        )
      } else {
        task.testedVariantMergedManifest.disallowChanges()
      }
      task.testedVariantResDirectories.disallowChanges()
      task.testedVariantMetadataResFiles.disallowChanges()

      task.testSuiteName.setDisallowChanges(testSuiteName)
      task.testSuiteTarget.setDisallowChanges(testSuiteTarget)
      task.testedVariantName.setDisallowChanges(variantName)
      task.modulePath.setDisallowChanges(services.projectInfo.path)
      if (!codeCoverageEnabled || jacocoVersion == null) {
        task.rootProjectName.disallowChanges()
      }
      task.rootProjectDir.set(services.projectInfo.rootDir)
      task.rootProjectDir.disallowChanges()
      // Test suite tasks always write the new HTML report, so report.md only needs its own option.
      task.markdownReportEnabled.setDisallowChanges(services.projectOptions[BooleanOption.ENABLE_MARKDOWN_TEST_REPORT])
    }

    private const val ON_DEVICE_COVERAGE_MIN_API_LEVEL = 28
    private const val MAX_ENGINE_LOG_WARNING_LENGTH = 500
    private val ORCHESTRATOR_EXECUTION_MODES = setOf("ANDROIDX_TEST_ORCHESTRATOR", "ANDROID_TEST_ORCHESTRATOR")
    private val SPECIFIC_COVERAGE_LOG_KEYWORDS = listOf("agent extraction", "teststorageservice")
    private val NON_FATAL_COVERAGE_LOG_PREFIXES = listOf(NON_DEBUGGABLE_COVERAGE_WARNING_PREFIX, "Failed to remove the coverage class list")
    private val CONTROL_CHAR_REGEX = Regex("""[\p{Cntrl}]+""")

    internal fun extractCoverageWarningFromEngineLog(logFile: File): String? {
      if (!logFile.isFile) return null
      return logFile.useLines { lines ->
        var fromCoverageLogger = false
        for (raw in lines) {
          val line = raw.trim()
          val msg = (line.removePrefix("WARNING:").takeIf { it != line } ?: line.removePrefix("SEVERE:").takeIf { it != line })?.trim()
          if (!msg.isNullOrEmpty()) {
            val isCoverageError =
              NON_FATAL_COVERAGE_LOG_PREFIXES.none { msg.startsWith(it) } &&
                (fromCoverageLogger || SPECIFIC_COVERAGE_LOG_KEYWORDS.any { msg.contains(it, ignoreCase = true) })
            fromCoverageLogger = false
            if (isCoverageError) return@useLines msg.replace(CONTROL_CHAR_REGEX, " ").trim().take(MAX_ENGINE_LOG_WARNING_LENGTH)
          } else {
            fromCoverageLogger = line.contains("CoverageAgentExtractor") || line.contains("AndroidTestCoverageCollector")
          }
        }
        null
      }
    }

    internal fun containsInstrumentationArgKey(rawArgs: String, key: String): Boolean = parseInstrumentationArgs(rawArgs).containsKey(key)

    /**
     * Translates Gradle `--tests` and DSL `filter` patterns into a single regex for AndroidX Runner's `tests_regex` argument, which matches
     * against `<className>#<methodName>`. Returns `null` when no filtering is active.
     */
    internal fun buildTestsRegexFromFilter(
      includePatterns: Set<String>,
      commandLineIncludePatterns: Set<String>,
      excludePatterns: Set<String>,
    ): String? {
      val dslIncludes = includePatterns.filter { it.isNotBlank() && it != "*" }
      val cliIncludes = commandLineIncludePatterns.filter { it.isNotBlank() && it != "*" }
      val excludes = excludePatterns.filter { it.isNotBlank() }

      if (dslIncludes.isEmpty() && cliIncludes.isEmpty() && excludes.isEmpty()) {
        return null
      }

      if (excludes.any { it == "*" }) {
        return "^(?!)x$"
      }

      val dslUnion = dslIncludes.takeIf { it.isNotEmpty() }?.joinToString("|") { stripAnchors(gradleTestPatternToRegex(it)) }
      val cliUnion = cliIncludes.takeIf { it.isNotEmpty() }?.joinToString("|") { stripAnchors(gradleTestPatternToRegex(it)) }
      val excludeUnion = excludes.takeIf { it.isNotEmpty() }?.joinToString("|") { stripAnchors(gradleTestPatternToRegex(it)) }

      val positiveBody =
        when {
          dslUnion != null && cliUnion != null -> "(?=(?:$dslUnion)$)(?:$cliUnion)"
          dslUnion != null -> if (dslIncludes.size == 1) dslUnion else "(?:$dslUnion)"
          cliUnion != null -> if (cliIncludes.size == 1) cliUnion else "(?:$cliUnion)"
          else -> ".*"
        }
      val negativeLookahead = if (excludeUnion != null) "(?!(?:$excludeUnion)$)" else ""
      return "^$negativeLookahead$positiveBody$"
    }

    private fun stripAnchors(regex: String): String = regex.removePrefix("^").removeSuffix("$")

    /**
     * Translates a Gradle test filter pattern into a regex over AndroidX Runner test ids (`<className>#<methodName>`), following Gradle's
     * matching rules: the pattern matches `<className>` or `<className>.<methodName>`, `*` matches anything, and a pattern starting with an
     * upper-case letter matches the simple class name. Parameterized methods (`method[0]`) match their method name.
     */
    internal fun gradleTestPatternToRegex(pattern: String): String {
      val body = pattern.split('*').joinToString(".*") { literal -> literal.split('.').joinToString("[.#]") { escapeRegexLiteral(it) } }
      val simpleClassNamePrefix = if (pattern.firstOrNull()?.isUpperCase() == true) "(?:[^#]*\\.)?" else ""
      return "^$simpleClassNamePrefix$body(?:\\[.*\\])?(?:#.*)?$"
    }

    private fun escapeRegexLiteral(literal: String): String =
      buildString(literal.length) {
        for (c in literal) {
          if (c in "\\.^$+?()[]{}|") {
            append('\\')
          }
          append(c)
        }
      }

    /**
     * Extracts distinct non-debuggable coverage warnings written by the test engine to [engineLogFile].
     *
     * JUL logs inside the forked test worker JVM are redirected to [engineLogFile] and hidden from the Gradle console unless `--info` is
     * enabled, so [TestSuiteTestTask] surfaces these warnings via Gradle's task logger.
     */
    internal fun extractNonDebuggableCoverageWarnings(engineLogFile: File): List<String> {
      if (!engineLogFile.isFile) return emptyList()
      return engineLogFile.useLines { lines ->
        lines
          .mapNotNull { line ->
            val index = line.indexOf(NON_DEBUGGABLE_COVERAGE_WARNING_PREFIX)
            if (index >= 0) line.substring(index).trim() else null
          }
          .distinct()
          .toList()
      }
    }
  }
}

/**
 * Runs [action], rethrowing a [VerificationException] (thrown when tests fail) without the [ExecutionException]s that device provisioning
 * wraps it in.
 *
 * `DeviceProvider.use` and the managed device locks taken by [AvdComponentsBuildService.runWithAvds] wrap any failure in an
 * [ExecutionException], once per device provider or managed device. With `--continue`, Gradle only runs the tasks that consume this task's
 * outputs (such as test report aggregation) if the task fails with a [VerificationException] itself. Other failures are rethrown unchanged.
 */
internal fun runUnwrappingVerificationFailures(action: () -> Unit) {
  try {
    action()
  } catch (e: ExecutionException) {
    var cause = e.cause
    while (cause is ExecutionException) {
      cause = cause.cause
    }
    throw cause as? VerificationException ?: e
  }
}

internal class HostJarJvmArgumentProvider(@get:Input val java17OrNewer: Provider<Boolean>) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> =
    if (java17OrNewer.get()) {
      listOf("--add-opens=java.base/java.io=ALL-UNNAMED")
    } else {
      emptyList()
    }
}

/**
 * Passes the file of [StringOption.TEST_SUITE_TEST_TASK_ADDITIONAL_INPUTS_FILE] to the test engines as a system property.
 *
 * The contents of the file are an input of the task, but not its location, which keeps the task relocatable.
 */
internal class AdditionalInputsFileArgumentProvider(
  @get:InputFile @get:PathSensitive(PathSensitivity.NONE) val additionalInputsFile: File
) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> =
    listOf("-D${StringOption.TEST_SUITE_TEST_TASK_ADDITIONAL_INPUTS_FILE.propertyName}=${additionalInputsFile.absolutePath}")
}

/**
 * Points java.util.logging of the test process to [julConfigurationFile], which the task writes when it runs, unless the user configured
 * the system property ([suppressArgument]).
 *
 * Both properties are [Internal]: the file is local state of the task.
 */
internal class JulConfigurationArgumentProvider(
  @get:Internal val julConfigurationFile: Provider<RegularFile>,
  @get:Internal val suppressArgument: Provider<Boolean>,
) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> {
    if (suppressArgument.getOrElse(false)) {
      return emptyList()
    }
    val configFile = julConfigurationFile.orNull?.asFile ?: return emptyList()
    return listOf("-D${TestSuiteTestTask.JUL_CONFIG_FILE_PROPERTY}=${configFile.absolutePath}")
  }
}
