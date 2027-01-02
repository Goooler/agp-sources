/*
 * Copyright (C) 2020 The Android Open Source Project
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

@file:Suppress("UnstableApiUsage")

package com.android.build.gradle.internal.lint

import com.android.SdkConstants.VALUE_TRUE
import com.android.Version
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.dsl.Lint
import com.android.build.api.variant.DeviceTestBuilder
import com.android.build.api.variant.HasDeviceTests
import com.android.build.api.variant.HasTestFixtures
import com.android.build.api.variant.HasUnitTest
import com.android.build.gradle.internal.SdkComponentsBuildService
import com.android.build.gradle.internal.component.ComponentCreationConfig
import com.android.build.gradle.internal.component.KmpComponentCreationConfig
import com.android.build.gradle.internal.component.KmpCreationConfig
import com.android.build.gradle.internal.component.VariantCreationConfig
import com.android.build.gradle.internal.dependency.VariantDependencies
import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactScope
import com.android.build.gradle.internal.publishing.AndroidArtifacts.ArtifactType
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.InternalArtifactType.ANDROID_TEST_LINT_MODEL
import com.android.build.gradle.internal.scope.InternalArtifactType.ANDROID_TEST_LINT_PARTIAL_RESULTS
import com.android.build.gradle.internal.scope.InternalArtifactType.TEST_FIXTURES_LINT_MODEL
import com.android.build.gradle.internal.scope.InternalArtifactType.TEST_FIXTURES_LINT_PARTIAL_RESULTS
import com.android.build.gradle.internal.scope.InternalArtifactType.UNIT_TEST_LINT_MODEL
import com.android.build.gradle.internal.scope.InternalArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType.LINT_REPORT_LINT_MODEL
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType.LINT_VITAL_REPORT_LINT_MODEL
import com.android.build.gradle.internal.services.TaskCreationServices
import com.android.build.gradle.internal.services.getBuildService
import com.android.build.gradle.internal.services.getLintParallelBuildService
import com.android.build.gradle.internal.tasks.BuildAnalyzer
import com.android.build.gradle.internal.tasks.NonIncrementalTask
import com.android.build.gradle.internal.tasks.factory.VariantTaskCreationAction
import com.android.build.gradle.internal.utils.fromDisallowChanges
import com.android.build.gradle.internal.utils.setDisallowChanges
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.options.BooleanOption.LINT_ANALYSIS_PER_COMPONENT
import com.android.buildanalyzer.common.TaskCategory
import com.android.utils.FileUtils
import com.google.common.annotations.VisibleForTesting
import java.io.File
import java.util.Collections
import javax.inject.Inject
import org.gradle.api.JavaVersion
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.configuration.ShowStacktrace
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor

/** Task to invoke lint with the --report-only flag. */
@DisableCachingByDefault
@BuildAnalyzer(primaryTaskCategory = TaskCategory.LINT)
abstract class AndroidLintTask : NonIncrementalTask() {

  @get:Nested abstract val lintTool: LintTool

  @get:Input abstract val textReportEnabled: Property<Boolean>

  @get:OutputFile @get:Optional abstract val textReportOutputFile: RegularFileProperty

  @get:OutputFile @get:Optional abstract val intermediateTextReport: RegularFileProperty

  @get:Input abstract val htmlReportEnabled: Property<Boolean>

  @get:OutputFile @get:Optional abstract val htmlReportOutputFile: RegularFileProperty

  @get:Input abstract val xmlReportEnabled: Property<Boolean>

  @get:OutputFile @get:Optional abstract val xmlReportOutputFile: RegularFileProperty

  @get:Input abstract val sarifReportEnabled: Property<Boolean>

  @get:OutputFile @get:Optional abstract val sarifReportOutputFile: RegularFileProperty

  @get:Internal abstract val androidSdkHome: Property<String>

  @get:Input abstract val androidGradlePluginVersion: Property<String>

  @get:Input abstract val offline: Property<Boolean>

  @get:Input abstract val android: Property<Boolean>

  @get:Input abstract val topLevelLintDsl: Property<Boolean>

  @get:Input abstract val fatalOnly: Property<Boolean>

  @get:Input abstract val autoFix: Property<Boolean>

  @get:Internal abstract val lintFixBuildService: Property<LintFixBuildService>

  @get:Input abstract val checkOnly: ListProperty<String>

  @get:Classpath abstract val lintRuleJars: ConfigurableFileCollection

  @get:Nested abstract val projectInputs: ProjectInputs

  @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val lintModels: ConfigurableFileCollection

  @get:InputFiles @get:PathSensitive(PathSensitivity.ABSOLUTE) abstract val mainDependencyLintModels: ConfigurableFileCollection

  @get:InputFiles @get:PathSensitive(PathSensitivity.ABSOLUTE) abstract val dynamicFeatureLintModels: ConfigurableFileCollection

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  @get:Optional
  abstract val nestedComponentLintModels: ConfigurableFileCollection

  @get:InputFiles @get:PathSensitive(PathSensitivity.ABSOLUTE) @get:Optional abstract val partialResults: ConfigurableFileCollection

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  @get:Optional
  abstract val dependencyPartialResults: ConfigurableFileCollection

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  @get:Optional
  abstract val nestedComponentPartialResults: ConfigurableFileCollection

  /**
   * The merged manifest of the main variant.
   *
   * Lint reads the merged manifest during the reporting phase (e.g., in `Detector.checkMergedProject`), but the lint model only references
   * it by path, so it must be declared as an input of this task; otherwise this task can be incorrectly UP-TO-DATE after a manifest-only
   * change.
   */
  @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) @get:Optional abstract val mergedManifest: RegularFileProperty

  /**
   * The manifest merge report of the main variant, which lint uses during the reporting phase to map merged manifest elements back to
   * source locations. Like [mergedManifest], the lint model only references it by path.
   */
  @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) @get:Optional abstract val manifestMergeReport: RegularFileProperty

  @get:Input abstract val printStackTrace: Property<Boolean>

  @get:Nested abstract val systemPropertyInputs: SystemPropertyInputs

  @get:Nested abstract val environmentVariableInputs: EnvironmentVariableInputs

  @get:OutputFile @get:Optional abstract val returnValueOutputFile: RegularFileProperty

  @get:Input abstract val lintMode: Property<LintMode>

  @get:Input abstract val missingBaselineIsEmptyBaseline: Property<Boolean>

  @get:Input abstract val baselineOmitLineNumbers: Property<Boolean>

  @get:Input abstract val useHtmlV2: Property<Boolean>

  @get:Nested abstract val uastInputs: UastInputs

  override fun doTaskAction() {
    lintTool.lintClassLoaderBuildService.get().shouldDispose = true
    if (systemPropertyInputs.lintAutofix.orNull == VALUE_TRUE) {
      logger.warn(
        "Running lint with -Dlint.autofix=true is not supported by the Android Gradle " +
          "Plugin. Please try running the lintFix task instead."
      )
    }
    val baselineFile = projectInputs.lintOptions.getResolvedBaseline()
    var originalBaselineFileText: String? = null
    var originalBaselineFileLines: List<String>? = null
    if (lintMode.get() == LintMode.UPDATE_BASELINE) {
      // Warn and return early if no baseline file is specified.
      if (baselineFile == null) {
        logger.warn(getUpdateBaselineWarning(topLevelLintDsl.getOrElse(!android.get())))
        return
      }
      if (baselineFile.isFile) {
        originalBaselineFileText = baselineFile.readText()
        originalBaselineFileLines = baselineFile.readLines()
      }
      // Delete existing baseline file if running the updateLintBaseline task.
      FileUtils.deleteIfExists(baselineFile)
      if (projectInputs.lintOptions.defaultBaseline.get() && baselineFile.name != LINT_BASELINE_FILE_NAME) {
        val legacyBaselineFile = baselineFile.parentFile?.resolve(LINT_BASELINE_FILE_NAME)
        if (legacyBaselineFile != null && legacyBaselineFile.exists()) {
          logger.warn(
            "A legacy baseline file (${legacyBaselineFile.absolutePath}) was found. " +
              "Target-specific baselines are now used for Kotlin Multiplatform projects. " +
              "Please delete ${legacyBaselineFile.name} to avoid unintended fallback."
          )
        }
      }
    }
    workerExecutor.noIsolation().submit(AndroidLintLauncherWorkAction::class.java) { parameters ->
      parameters.arguments.set(generateCommandLineArguments())
      parameters.lintTool.set(lintTool)
      parameters.android.set(android)
      parameters.topLevelLintDsl.set(topLevelLintDsl.getOrElse(!android.get()))
      parameters.fatalOnly.set(fatalOnly)
      parameters.lintFixBuildService.set(lintFixBuildService)
      parameters.returnValueOutputFile.set(returnValueOutputFile)
      parameters.lintMode.set(lintMode)
      parameters.hasBaseline.set(projectInputs.lintOptions.baseline.isPresent)
      parameters.useK2Uast.set(uastInputs.useK2Uast)
    }
    if (
      lintMode.get() == LintMode.UPDATE_BASELINE &&
        originalBaselineFileText != null &&
        originalBaselineFileLines != null &&
        baselineFile != null
    ) {
      workerExecutor.await()
      // Don't change the baseline file if the only changes are the lint or AGP versions
      // listed in the file (b/248338457).
      if (!isBaselineChanged(originalBaselineFileLines, baselineFile)) {
        baselineFile.writeText(originalBaselineFileText)
      }
    }
  }

  /**
   * Non-isolated work action to launch lint in a possibly process-isolated work action
   *
   * This extra layer exists to use the LintFixBuildService to only run one lint fix at a time.
   */
  abstract class AndroidLintLauncherWorkAction : WorkAction<AndroidLintLauncherWorkAction.LauncherParameters> {
    abstract class LauncherParameters : WorkParameters {
      @get:Nested abstract val lintTool: Property<LintTool>
      abstract val arguments: ListProperty<String>
      abstract val android: Property<Boolean>
      abstract val topLevelLintDsl: Property<Boolean>
      abstract val fatalOnly: Property<Boolean>
      // Build service to prevent multiple lint fix runs from happening concurrently.
      abstract val lintFixBuildService: Property<LintFixBuildService>
      abstract val returnValueOutputFile: RegularFileProperty
      abstract val lintMode: Property<LintMode>
      abstract val hasBaseline: Property<Boolean>
      abstract val useK2Uast: Property<Boolean>
    }

    @get:Inject abstract val workerExecutor: WorkerExecutor

    override fun execute() {
      val lintFixBuildService: LintFixBuildService? = parameters.lintFixBuildService.orNull
      parameters.lintTool
        .get()
        .submit(
          workerExecutor = workerExecutor,
          mainClass = "com.android.tools.lint.Main",
          arguments = parameters.arguments.get(),
          android = parameters.android.get(),
          fatalOnly = parameters.fatalOnly.get(),
          await = lintFixBuildService != null, // Allow only one lintFix to execute at a time.
          lintMode = parameters.lintMode.get(),
          hasBaseline = parameters.hasBaseline.get(),
          useK2Uast = parameters.useK2Uast.get(),
          returnValueOutputFile = parameters.returnValueOutputFile.orNull?.asFile,
          topLevelLintDsl = parameters.topLevelLintDsl.get(),
        )
    }
  }

  @VisibleForTesting
  internal fun generateCommandLineArguments(): List<String> {

    val arguments = mutableListOf<String>()
    // Some Global flags
    if (autoFix.get()) {
      arguments += "--apply-suggestions"
      arguments += "--abort-if-suggestions-applied"
    }
    if (fatalOnly.get()) {
      arguments += "--fatalOnly"
    }
    if (lintMode.get() == LintMode.UPDATE_BASELINE) {
      arguments += "--update-baseline"
    }
    arguments += "--report-only"
    arguments += listOf("--jdk-home", systemPropertyInputs.javaHome.get())
    androidSdkHome.orNull?.let { arguments.add("--sdk-home", it) }

    if (textReportEnabled.get()) {
      arguments.add("--text", textReportOutputFile.get())
    }
    intermediateTextReport.orNull?.let { arguments.add("--text", it) }
    if (htmlReportEnabled.get()) {
      val htmlFlag = if (useHtmlV2.get()) "--html-v2" else "--html"
      arguments.add(htmlFlag, htmlReportOutputFile.get())
    }
    if (xmlReportEnabled.get()) {
      arguments.add("--xml", xmlReportOutputFile.get())
    }
    if (sarifReportEnabled.get()) {
      arguments.add("--sarif", sarifReportOutputFile.get())
    }
    if (autoFix.get()) {
      arguments.add("--text", "stdout")
    }

    val models = LinkedHashSet<String>(1)
    for (model in lintModels) {
      models.add(model.absolutePath)
    }
    for (model in nestedComponentLintModels) {
      models.add(model.absolutePath)
    }
    for (model in dynamicFeatureLintModels) {
      models.add(model.absolutePath)
    }
    for (model in mainDependencyLintModels.files) {
      models.add(model.absolutePath)
    }

    arguments += "--lint-model"
    arguments += models.asLintPaths()

    for (check in checkOnly.get()) {
      arguments += listOf("--check", check)
    }

    val rules = lintRuleJars.files.filter { it.isFile }.map { it.absolutePath }
    if (rules.isNotEmpty()) {
      arguments += "--lint-rule-jars"
      arguments += rules.asLintPaths()
    }
    if (printStackTrace.get()) {
      arguments += "--stacktrace"
    }
    val baselineFile = projectInputs.lintOptions.getResolvedBaseline()
    if (baselineFile != null) {
      val isUpdating = lintMode.get() == LintMode.UPDATE_BASELINE
      val treatAsEmptyIfMissing = missingBaselineIsEmptyBaseline.get() || (projectInputs.lintOptions.defaultBaseline.get() && !isUpdating)
      if (baselineFile.exists() || isUpdating || treatAsEmptyIfMissing) {
        arguments.add("--baseline", baselineFile.absolutePath)
      }
    }
    arguments += lintTool.initializeLintCacheDir()
    if (systemPropertyInputs.lintBaselinesContinue.orNull == VALUE_TRUE) {
      arguments += "--continue-after-baseline-created"
    }
    if (
      missingBaselineIsEmptyBaseline.get() ||
        (projectInputs.lintOptions.defaultBaseline.get() && lintMode.get() != LintMode.UPDATE_BASELINE)
    ) {
      arguments += "--missing-baseline-is-empty-baseline"
    }
    if (baselineOmitLineNumbers.get()) {
      arguments += "--baseline-omit-line-numbers"
    }

    // Pass information to lint using the --client-id, --client-name, and --client-version flags
    // so that lint can apply gradle-specific and version-specific behaviors.
    arguments.add("--client-id", "gradle")
    arguments.add("--client-name", "AGP")
    arguments.add("--client-version", Version.ANDROID_GRADLE_PLUGIN_VERSION)

    if (offline.get()) {
      arguments += "--offline"
    }

    if (projectInputs.lintOptions.checkDependencies.isPresent) {
      arguments +=
        if (projectInputs.lintOptions.checkDependencies.get()) {
          "--check-dependencies"
        } else {
          "--no-check-dependencies"
        }
    }

    return Collections.unmodifiableList(arguments)
  }

  // See LintUtils.splitPath: Using `;` as a suffix to avoid triggering the path that uses `:`,
  // even if there is only one path.
  private fun Collection<String>.asLintPaths() = joinToString(separator = ";", postfix = ";")

  private fun MutableList<String>.add(arg: String, path: RegularFile) {
    add(arg)
    add(path.asFile.absolutePath)
  }

  private fun MutableList<String>.add(arg: String, value: String) {
    add(arg)
    add(value)
  }

  /** Creates the lintVariant Task. Linting a variant also includes looking at the tests for that variant. */
  class SingleVariantCreationAction(variant: VariantWithTests) : VariantCreationAction(variant) {
    override val name: String = creationConfig.computeTaskNameInternal("lintReport")
    override val fatalOnly: Boolean
      get() = false

    override val autoFix: Boolean
      get() = false

    override val lintMode: LintMode
      get() = LintMode.REPORTING

    override val description: String
      get() = "Run lint on the ${creationConfig.name} variant"

    override fun handleProvider(taskProvider: TaskProvider<AndroidLintTask>) {
      registerLintIntermediateArtifacts(
        taskProvider,
        creationConfig.artifacts,
        InternalArtifactType.LINT_INTERMEDIATE_TEXT_REPORT,
        InternalArtifactType.LINT_RETURN_VALUE,
        variantName = creationConfig.name,
      )
      registerLintReportArtifacts(
        taskProvider,
        creationConfig.artifacts,
        creationConfig.name,
        creationConfig.services.projectInfo.getReportsDir(),
        "lint-results",
        SingleArtifact.LINT_TEXT_REPORT,
        SingleArtifact.LINT_HTML_REPORT,
        SingleArtifact.LINT_XML_REPORT,
        SingleArtifact.LINT_SARIF_REPORT,
      )
    }

    override fun configureOutputSettings(task: AndroidLintTask) {
      task.configureOutputSettings(creationConfig.global.lintOptions)
    }
  }

  /** Creates the createLocalLintReport task. */
  class LocalLintReportCreationAction(variant: VariantWithTests) : VariantCreationAction(variant) {
    override val name: String = creationConfig.computeTaskNameInternal("createLocalLintReport")
    override val fatalOnly: Boolean
      get() = false

    override val checkDependenciesOverride: Boolean
      get() = false

    override val autoFix: Boolean
      get() = false

    override val lintMode: LintMode
      get() = LintMode.REPORTING

    override val description: String
      get() = "Create local lint report on the ${creationConfig.name} variant"

    override fun handleProvider(taskProvider: TaskProvider<AndroidLintTask>) {
      registerLintIntermediateArtifacts(
        taskProvider,
        creationConfig.artifacts,
        InternalArtifactType.LINT_INTERMEDIATE_TEXT_REPORT,
        InternalArtifactType.LINT_RETURN_VALUE,
        variantName = creationConfig.name,
      )
      registerLintReportArtifacts(
        taskProvider,
        creationConfig.artifacts,
        creationConfig.name,
        creationConfig.services.projectInfo.getReportsDir(),
        "local-lint-results",
        SingleArtifact.LINT_TEXT_REPORT,
        SingleArtifact.LINT_HTML_REPORT,
        SingleArtifact.LINT_XML_REPORT,
        SingleArtifact.LINT_SARIF_REPORT,
      )
    }

    override fun configureOutputSettings(task: AndroidLintTask) {
      task.configureOutputSettings(creationConfig.global.lintOptions)
    }
  }

  /** Creates the createAggregatedLintReport task. */
  class AggregatedLintReportCreationAction(variant: VariantWithTests) : VariantCreationAction(variant) {
    override val name: String = creationConfig.computeTaskNameInternal("createAggregatedLintReport")
    override val fatalOnly: Boolean
      get() = false

    override val autoFix: Boolean
      get() = false

    override val lintMode: LintMode
      get() = LintMode.REPORTING

    override val description: String
      get() = "Create aggregated lint report on the ${creationConfig.name} variant"

    override val checkDependenciesOverride: Boolean
      get() = true

    // Baselines are local-only when aggregation is enabled, so the aggregated report task
    // must not auto-create a missing baseline file with dependency issues.
    override val treatMissingBaselineAsEmpty: Boolean
      get() = true

    override fun handleProvider(taskProvider: TaskProvider<AndroidLintTask>) {
      registerLintIntermediateArtifacts(
        taskProvider,
        creationConfig.artifacts,
        InternalArtifactType.AGGREGATED_LINT_INTERMEDIATE_TEXT_REPORT,
        InternalArtifactType.AGGREGATED_LINT_RETURN_VALUE,
        prefix = "aggregated-",
        variantName = creationConfig.name,
      )
      registerLintReportArtifacts(
        taskProvider,
        creationConfig.artifacts,
        creationConfig.name,
        creationConfig.services.projectInfo.getReportsDir(),
        "aggregated-lint-results",
        SingleArtifact.AGGREGATED_LINT_TEXT_REPORT,
        SingleArtifact.AGGREGATED_LINT_HTML_REPORT,
        SingleArtifact.AGGREGATED_LINT_XML_REPORT,
        SingleArtifact.AGGREGATED_LINT_SARIF_REPORT,
      )
    }

    override fun configureOutputSettings(task: AndroidLintTask) {
      task.configureOutputSettings(creationConfig.global.lintOptions)
    }
  }

  /** Creates the lintFix task. */
  class FixSingleVariantCreationAction(variant: VariantWithTests) : VariantCreationAction(variant) {
    override val name: String = creationConfig.computeTaskNameInternal("lintFix")
    override val fatalOnly: Boolean
      get() = false

    override val autoFix: Boolean
      get() = true

    override val lintMode: LintMode
      get() = LintMode.REPORTING

    override val description: String
      get() = "Fix lint on the ${creationConfig.name} variant"
  }

  /** CreationAction for the lintVital task. Does not use the variant with tests. */
  class LintVitalCreationAction(variant: VariantCreationConfig) :
    VariantCreationAction(VariantWithTests(variant, androidTest = null, unitTest = null, testFixtures = null)) {
    override val name: String = creationConfig.computeTaskNameInternal("lintVitalReport")
    override val fatalOnly: Boolean
      get() = true

    override val autoFix: Boolean
      get() = false

    override val lintMode: LintMode
      get() = LintMode.REPORTING

    override val description: String
      get() = "Run lint with only the fatal issues enabled on the ${creationConfig.name} variant"

    override fun handleProvider(taskProvider: TaskProvider<AndroidLintTask>) {
      registerLintIntermediateArtifacts(
        taskProvider,
        creationConfig.artifacts,
        InternalArtifactType.LINT_VITAL_INTERMEDIATE_TEXT_REPORT,
        InternalArtifactType.LINT_VITAL_RETURN_VALUE,
        variantName = creationConfig.name,
      )
    }
  }

  /** Creates the updateLintBaseline task. */
  class UpdateBaselineCreationAction(variant: VariantWithTests) : VariantCreationAction(variant) {
    override val name: String = creationConfig.computeTaskNameInternal("updateLintBaseline")
    override val fatalOnly: Boolean
      get() = false

    override val autoFix: Boolean
      get() = false

    override val lintMode: LintMode
      get() = LintMode.UPDATE_BASELINE

    override val description: String
      get() = "Update the lint baseline using the ${creationConfig.name} variant"

    override val checkDependenciesOverride: Boolean?
      get() =
        if (creationConfig.services.projectOptions.get(BooleanOption.LINT_REPORT_AGGREGATION)) {
          false
        } else {
          super.checkDependenciesOverride
        }
  }

  abstract class VariantCreationAction(val variant: VariantWithTests) :
    VariantTaskCreationAction<AndroidLintTask, VariantCreationConfig>(variant.main) {
    final override val type: Class<AndroidLintTask>
      get() = AndroidLintTask::class.java

    abstract val fatalOnly: Boolean
    abstract val autoFix: Boolean
    abstract val description: String
    abstract val lintMode: LintMode
    open val checkDependenciesOverride: Boolean?
      get() = null
    open val treatMissingBaselineAsEmpty: Boolean
      get() = false

    final override fun configure(task: AndroidLintTask) {
      super.configure(task)

      task.description = description

      task.initializeOutputTypesConvention()
      task.initializeGlobalInputs(
        variant.main.services,
        isAndroid = true,
        lintMode,
        creationConfig.global.lintOptions,
        creationConfig.global.compileOptions.targetCompatibility,
        topLevelLintDsl = creationConfig is KmpComponentCreationConfig,
      )
      task.lintRuleJars.from(creationConfig.global.localCustomLintChecks)
      task.lintRuleJars.from(
        creationConfig.variantDependencies.getArtifactFileCollection(
          AndroidArtifacts.ConsumedConfigType.LINT_CHECKS_CLASSPATH,
          ArtifactScope.ALL,
          ArtifactType.LINT,
        )
      )
      task.lintRuleJars.disallowChanges()
      task.fatalOnly.setDisallowChanges(fatalOnly)
      task.autoFix.setDisallowChanges(autoFix)
      task.lintMode.setDisallowChanges(lintMode)
      task.useHtmlV2.setDisallowChanges(
        creationConfig.services.projectOptions.get(BooleanOption.LINT_REPORT_AGGREGATION) &&
          (this is LocalLintReportCreationAction || this is AggregatedLintReportCreationAction)
      )
      if (autoFix) {
        val service = getBuildService(creationConfig.services.buildServiceRegistry, LintFixBuildService::class.java)
        task.lintFixBuildService.set(service)
        task.usesService(service)
      }
      task.lintFixBuildService.disallowChanges()
      task.checkOnly.setDisallowChanges(creationConfig.services.provider { creationConfig.global.lintOptions.checkOnly })
      task.projectInputs.initialize(variant, lintMode, checkDependenciesOverride)
      task.outputs.upToDateWhen {
        // Workaround for b/193244776
        // Ensure the task runs if inputBaselineFile is set and the file doesn't exist,
        // unless missingBaselineIsEmptyBaseline is true or the default baseline convention is used.
        task.projectInputs.lintOptions.getResolvedBaseline()?.exists() ?: true ||
          task.missingBaselineIsEmptyBaseline.get() ||
          task.projectInputs.lintOptions.defaultBaseline.get()
      }
      val hasDynamicFeatures = creationConfig.global.hasDynamicFeatures
      val isLintAnalysisPerComponent =
        variant.main.services.projectOptions.get(LINT_ANALYSIS_PER_COMPONENT) || variant.main is KmpCreationConfig
      task.partialResults.from(
        if (fatalOnly) {
          creationConfig.artifacts.get(InternalArtifactType.LINT_VITAL_PARTIAL_RESULTS)
        } else {
          creationConfig.artifacts.get(InternalArtifactType.LINT_PARTIAL_RESULTS)
        }
      )
      task.partialResults.from(
        if (fatalOnly) {
          creationConfig.artifacts.getAll(InternalMultipleArtifactType.LINT_VITAL_PARTIAL_RESULTS)
        } else {
          creationConfig.artifacts.getAll(InternalMultipleArtifactType.LINT_PARTIAL_RESULTS)
        }
      )
      task.partialResults.disallowChanges()
      // Lint reads these files in the reporting phase, but the lint model only contains their
      // paths, so they must be declared as inputs explicitly to keep this task from being
      // incorrectly UP-TO-DATE after a manifest-only change.
      task.mergedManifest.setDisallowChanges(creationConfig.artifacts.get(SingleArtifact.MERGED_MANIFEST))
      task.manifestMergeReport.setDisallowChanges(creationConfig.artifacts.get(InternalArtifactType.MANIFEST_MERGE_REPORT))
      task.lintModels.fromDisallowChanges(
        if (fatalOnly) {
          creationConfig.artifacts.getAll(LINT_VITAL_REPORT_LINT_MODEL)
        } else {
          creationConfig.artifacts.getAll(LINT_REPORT_LINT_MODEL)
        }
      )
      val lintModelArtifactType =
        if (fatalOnly) {
          ArtifactType.LINT_VITAL_LINT_MODEL
        } else {
          ArtifactType.LINT_MODEL
        }
      val lintPartialResultsArtifactType =
        if (fatalOnly) {
          ArtifactType.LINT_VITAL_PARTIAL_RESULTS
        } else {
          ArtifactType.LINT_PARTIAL_RESULTS
        }
      if (hasDynamicFeatures) {
        task.dynamicFeatureLintModels.from(
          creationConfig.variantDependencies.getArtifactFileCollection(
            AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
            ArtifactScope.PROJECT,
            lintModelArtifactType,
          )
        )
        task.dependencyPartialResults.from(
          creationConfig.variantDependencies.getArtifactFileCollection(
            AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
            ArtifactScope.PROJECT,
            lintPartialResultsArtifactType,
          )
        )
        if (!fatalOnly && isLintAnalysisPerComponent) {
          // Add dynamic feature unit test lint models and partial results
          task.dynamicFeatureLintModels.from(
            creationConfig.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
              ArtifactScope.PROJECT,
              ArtifactType.UNIT_TEST_LINT_MODEL,
            )
          )
          task.dependencyPartialResults.from(
            creationConfig.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
              ArtifactScope.PROJECT,
              ArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS,
            )
          )

          // Add dynamic feature android test lint models and partial results
          task.dynamicFeatureLintModels.from(
            creationConfig.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
              ArtifactScope.PROJECT,
              ArtifactType.ANDROID_TEST_LINT_MODEL,
            )
          )
          task.dependencyPartialResults.from(
            creationConfig.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
              ArtifactScope.PROJECT,
              ArtifactType.ANDROID_TEST_LINT_PARTIAL_RESULTS,
            )
          )

          // Add test fixtures lint models and partial results
          task.dynamicFeatureLintModels.from(
            creationConfig.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
              ArtifactScope.PROJECT,
              ArtifactType.TEST_FIXTURES_LINT_MODEL,
            )
          )
          task.dependencyPartialResults.from(
            creationConfig.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.REVERSE_METADATA_VALUES,
              ArtifactScope.PROJECT,
              ArtifactType.TEST_FIXTURES_LINT_PARTIAL_RESULTS,
            )
          )
        }
      }
      task.dynamicFeatureLintModels.disallowChanges()
      task.mainDependencyLintModels.addRuntimeAndCompileArtifacts(creationConfig, ArtifactScope.PROJECT, lintModelArtifactType)
      task.dependencyPartialResults.addRuntimeAndCompileArtifacts(creationConfig, ArtifactScope.PROJECT, lintPartialResultsArtifactType)
      if (!fatalOnly && isLintAnalysisPerComponent) {
        val ignoreTestSources = task.projectInputs.lintOptions.ignoreTestSources.get()
        val ignoreTestFixturesSources = task.projectInputs.lintOptions.ignoreTestFixturesSources.get()
        // Add unit test lint models and partial results
        if ((creationConfig as? HasUnitTest)?.unitTest != null && ignoreTestSources.not()) {
          task.nestedComponentLintModels.from(creationConfig.artifacts.get(UNIT_TEST_LINT_MODEL))
          task.nestedComponentPartialResults.from(creationConfig.artifacts.get(UNIT_TEST_LINT_PARTIAL_RESULTS))
        }
        task.mainDependencyLintModels.addRuntimeAndCompileArtifacts(
          creationConfig,
          ArtifactScope.PROJECT,
          ArtifactType.UNIT_TEST_LINT_MODEL,
        )
        task.dependencyPartialResults.addRuntimeAndCompileArtifacts(
          creationConfig,
          ArtifactScope.PROJECT,
          ArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS,
        )

        // Add android test lint models and partial results
        if ((creationConfig as? HasDeviceTests)?.deviceTests?.get(DeviceTestBuilder.ANDROID_TEST_TYPE) != null && ignoreTestSources.not()) {
          task.nestedComponentLintModels.from(creationConfig.artifacts.get(ANDROID_TEST_LINT_MODEL))
          task.nestedComponentPartialResults.from(creationConfig.artifacts.get(ANDROID_TEST_LINT_PARTIAL_RESULTS))
        }
        task.mainDependencyLintModels.addRuntimeAndCompileArtifacts(
          creationConfig,
          ArtifactScope.PROJECT,
          ArtifactType.ANDROID_TEST_LINT_MODEL,
        )
        task.dependencyPartialResults.addRuntimeAndCompileArtifacts(
          creationConfig,
          ArtifactScope.PROJECT,
          ArtifactType.ANDROID_TEST_LINT_PARTIAL_RESULTS,
        )

        // Add test fixtures lint models and partial results
        if ((creationConfig as? HasTestFixtures)?.testFixtures != null && ignoreTestFixturesSources.not()) {
          task.nestedComponentLintModels.from(creationConfig.artifacts.get(TEST_FIXTURES_LINT_MODEL))
          task.nestedComponentPartialResults.from(creationConfig.artifacts.get(TEST_FIXTURES_LINT_PARTIAL_RESULTS))
        }
        task.mainDependencyLintModels.addRuntimeAndCompileArtifacts(
          creationConfig,
          ArtifactScope.PROJECT,
          ArtifactType.TEST_FIXTURES_LINT_MODEL,
        )
        task.dependencyPartialResults.addRuntimeAndCompileArtifacts(
          creationConfig,
          ArtifactScope.PROJECT,
          ArtifactType.TEST_FIXTURES_LINT_PARTIAL_RESULTS,
        )
      }
      task.mainDependencyLintModels.disallowChanges()
      task.dependencyPartialResults.disallowChanges()
      task.nestedComponentLintModels.disallowChanges()
      task.nestedComponentPartialResults.disallowChanges()
      task.lintTool.initialize(
        creationConfig.services,
        task,
        creationConfig.global.lintOptions,
        creationConfig.global.compileOptions.targetCompatibility,
      )
      if (autoFix) {
        task.outputs.upToDateWhen {
          it.logger.debug(LINT_FIX_UP_TO_DATE_MESSAGE)
          false
        }
      }
      if (lintMode == LintMode.UPDATE_BASELINE) {
        // The updateLintBaseline task should never be UP-TO-DATE because the baseline file
        // is not annotated as an output
        task.outputs.upToDateWhen { false }
      }
      configureOutputSettings(task)
      task.finalizeOutputTypes()
      if (treatMissingBaselineAsEmpty) {
        task.missingBaselineIsEmptyBaseline.setDisallowChanges(true)
      } else {
        task.missingBaselineIsEmptyBaseline.setDisallowChanges(
          creationConfig.services.projectOptions.getProvider(BooleanOption.MISSING_LINT_BASELINE_IS_EMPTY_BASELINE)
        )
      }
      task.baselineOmitLineNumbers.setDisallowChanges(
        creationConfig.services.projectOptions.getProvider(BooleanOption.LINT_BASELINE_OMIT_LINE_NUMBERS)
      )
      task.uastInputs.initialize(task.project, variant.main)
    }

    open fun configureOutputSettings(task: AndroidLintTask) {}

    companion object {
      @JvmStatic
      fun registerLintReportArtifacts(
        taskProvider: TaskProvider<AndroidLintTask>,
        artifacts: ArtifactsImpl,
        variantName: String?,
        reportsDirectory: Provider<Directory>,
        namePrefix: String,
        textReportType: SingleArtifact<RegularFile>,
        htmlReportType: SingleArtifact<RegularFile>,
        xmlReportType: SingleArtifact<RegularFile>,
        sarifReportType: SingleArtifact<RegularFile>,
      ) {
        val name = namePrefix + if (variantName != null) "-$variantName" else ""
        artifacts
          .setInitialProvider(taskProvider, AndroidLintTask::textReportOutputFile)
          .atLocation(reportsDirectory)
          .withName("$name.txt")
          .on(textReportType)
        artifacts
          .setInitialProvider(taskProvider, AndroidLintTask::htmlReportOutputFile)
          .atLocation(reportsDirectory)
          .withName("$name.html")
          .on(htmlReportType)
        artifacts
          .setInitialProvider(taskProvider, AndroidLintTask::xmlReportOutputFile)
          .atLocation(reportsDirectory)
          .withName("$name.xml")
          .on(xmlReportType)
        artifacts
          .setInitialProvider(taskProvider, AndroidLintTask::sarifReportOutputFile)
          .atLocation(reportsDirectory)
          .withName("$name.sarif")
          .on(sarifReportType)
      }

      @JvmStatic
      fun registerLintIntermediateArtifacts(
        taskProvider: TaskProvider<AndroidLintTask>,
        artifacts: ArtifactsImpl,
        intermediateTextReportArtifactType: InternalArtifactType<RegularFile>,
        returnValueArtifactType: InternalArtifactType<RegularFile>,
        prefix: String = "",
        variantName: String? = null,
      ) {
        val reportName = "${prefix}lint-results" + if (variantName != null) "-$variantName" else ""
        artifacts
          .setInitialProvider(taskProvider, AndroidLintTask::intermediateTextReport)
          .withName("$reportName.txt")
          .on(intermediateTextReportArtifactType)

        val returnValueName = "${prefix}return-value" + if (variantName != null) "-$variantName" else ""
        artifacts
          .setInitialProvider(taskProvider, AndroidLintTask::returnValueOutputFile)
          .withName("$returnValueName.txt")
          .on(returnValueArtifactType)
      }
    }
  }

  private fun initializeOutputTypesConvention() {
    textReportEnabled.convention(false)
    htmlReportEnabled.convention(false)
    xmlReportEnabled.convention(false)
    sarifReportEnabled.convention(false)
    useHtmlV2.convention(false)
  }

  private fun finalizeOutputTypes() {
    textReportEnabled.disallowChanges()
    htmlReportEnabled.disallowChanges()
    xmlReportEnabled.disallowChanges()
    sarifReportEnabled.disallowChanges()
    useHtmlV2.disallowChanges()
  }

  private fun initializeGlobalInputs(
    services: TaskCreationServices,
    isAndroid: Boolean,
    lintMode: LintMode,
    lintOptions: Lint? = null,
    projectTargetCompatibility: JavaVersion? = null,
    topLevelLintDsl: Boolean = !isAndroid,
  ) {
    val buildServiceRegistry = project.gradle.sharedServices
    this.androidGradlePluginVersion.setDisallowChanges(Version.ANDROID_GRADLE_PLUGIN_VERSION)
    this.android.setDisallowChanges(isAndroid)
    this.topLevelLintDsl.setDisallowChanges(topLevelLintDsl)
    if (isAndroid) {
      val sdkComponentsBuildService = getBuildService(buildServiceRegistry, SdkComponentsBuildService::class.java)
      this.androidSdkHome.set(sdkComponentsBuildService.flatMap { it.sdkDirectoryProvider }.map { it.asFile.absolutePath })
    }
    this.androidSdkHome.disallowChanges()

    this.offline.setDisallowChanges(project.gradle.startParameter.isOffline)

    // Also include Lint jars set via the environment variable ANDROID_LINT_JARS
    val globalLintJarsFromEnvVariable: Provider<List<String>> =
      project.providers.environmentVariable(ANDROID_LINT_JARS_ENVIRONMENT_VARIABLE).orElse("").map {
        it.split(File.pathSeparator).filter(String::isNotEmpty)
      }
    this.lintRuleJars.from(globalLintJarsFromEnvVariable)

    if (project.gradle.startParameter.showStacktrace != ShowStacktrace.INTERNAL_EXCEPTIONS) {
      printStackTrace.setDisallowChanges(true)
    } else {
      printStackTrace.setDisallowChanges(
        project.providers
          .environmentVariable(LINT_PRINT_STACKTRACE_ENVIRONMENT_VARIABLE)
          .map { it.equals("true", ignoreCase = true) }
          .orElse(services.projectOptions.getProvider(BooleanOption.PRINT_LINT_STACK_TRACE))
      )
    }

    val runInProcess =
      isLintRunInProcess(
        runInProcess = services.projectOptions.get(BooleanOption.RUN_LINT_IN_PROCESS),
        hasToolchainSpec = hasToolchainSpec(lintOptions?.toolchain),
      )
    val launcherProvider = getLintJavaLauncherProvider(project, lintOptions, projectTargetCompatibility, services.projectOptions)

    systemPropertyInputs.initialize(project.providers, lintMode, launcherProvider)
    environmentVariableInputs.initialize(project.providers, lintMode)
    this.usesService(services.buildServiceRegistry.getLintParallelBuildService(services.projectOptions, runInProcess))
  }

  fun configureForStandalone(
    taskCreationServices: TaskCreationServices,
    javaPluginExtension: JavaPluginExtension,
    kotlinExtensionWrapper: KotlinMultiplatformExtensionWrapper?,
    jvmTargetNames: List<String>,
    isPerComponentLintAnalysis: Boolean,
    customLintChecksConfig: FileCollection,
    lintOptions: Lint,
    partialResults: Provider<List<Directory>>,
    lintModels: Provider<List<Directory>>,
    unitTestPartialResults: Provider<List<Directory>>?,
    unitTestLintModel: Provider<List<Directory>>?,
    lintMode: LintMode,
    uastReferenceKotlinCompileTaskName: String,
    fatalOnly: Boolean = false,
    autoFix: Boolean = false,
    checkDependenciesOverride: Boolean? = null,
    useHtmlV2: Boolean = false,
    treatMissingBaselineAsEmpty: Boolean = false,
    isCommonKmp: Boolean = false,
  ) {
    this.initializeOutputTypesConvention()
    initializeGlobalInputs(taskCreationServices, isAndroid = false, lintMode, lintOptions, javaPluginExtension.targetCompatibility)
    this.variantName = ""
    this.analyticsService.setDisallowChanges(getBuildService(taskCreationServices.buildServiceRegistry))
    this.fatalOnly.setDisallowChanges(fatalOnly)
    this.autoFix.setDisallowChanges(autoFix)
    this.lintMode.setDisallowChanges(lintMode)
    this.useHtmlV2.setDisallowChanges(useHtmlV2)
    if (autoFix) {
      val service = getBuildService(taskCreationServices.buildServiceRegistry, LintFixBuildService::class.java)
      this.lintFixBuildService.set(service)
      this.usesService(service)
    }
    this.lintFixBuildService.disallowChanges()
    this.checkOnly.setDisallowChanges(lintOptions.checkOnly)
    this.lintTool.initialize(taskCreationServices, this, lintOptions, javaPluginExtension.targetCompatibility)
    this.projectInputs.initializeForStandalone(
      project,
      taskCreationServices.projectOptions,
      javaPluginExtension,
      lintOptions,
      lintMode,
      checkDependenciesOverride = checkDependenciesOverride,
      isKmp = kotlinExtensionWrapper != null,
      isCommonKmp = isCommonKmp,
    )
    // Workaround for b/193244776 - Ensure the task runs if a baseline file is set and the file
    // doesn't exist, unless missingBaselineIsEmptyBaseline is true or the default baseline convention is used.
    this.outputs.upToDateWhen {
      this.projectInputs.lintOptions.getResolvedBaseline()?.exists() ?: true ||
        this.missingBaselineIsEmptyBaseline.get() ||
        this.projectInputs.lintOptions.defaultBaseline.get()
    }
    this.lintRuleJars.fromDisallowChanges(customLintChecksConfig)
    this.partialResults.fromDisallowChanges(partialResults)
    this.lintModels.fromDisallowChanges(lintModels)
    // Standalone (non-Android) projects have no merged manifest.
    this.mergedManifest.disallowChanges()
    this.manifestMergeReport.disallowChanges()
    unitTestPartialResults?.let { this.nestedComponentPartialResults.from(it) }
    this.nestedComponentPartialResults.disallowChanges()
    unitTestLintModel?.let { this.nestedComponentLintModels.from(it) }
    this.nestedComponentLintModels.disallowChanges()
    this.dynamicFeatureLintModels.disallowChanges()
    // Wire the lint models and partial results of project dependencies, matching Android variants.
    val projectOptions = taskCreationServices.projectOptions
    val commonLintDependencyConfig =
      if (isCommonKmp) {
        kotlinExtensionWrapper?.registerCommonMainLintDependenciesConfiguration(project)?.get()
      } else {
        null
      }
    val dependencyConfigurations =
      when {
        isCommonKmp -> emptyList()
        kotlinExtensionWrapper == null -> {
          val mainSourceSet = javaPluginExtension.sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
          listOf(
            project.configurations.getByName(mainSourceSet.runtimeClasspathConfigurationName),
            project.configurations.getByName(mainSourceSet.compileClasspathConfigurationName),
          )
        }
        else -> kotlinExtensionWrapper.findMainJvmDependencyConfigurations(project, jvmTargetNames)
      }
    fun addDependencyArtifacts(lintModelType: ArtifactType, partialResultsType: ArtifactType) {
      if (isCommonKmp) {
        if (kotlinExtensionWrapper != null && commonLintDependencyConfig != null) {
          mainDependencyLintModels.from(
            kotlinExtensionWrapper.getCommonMainLintArtifactCollection(project, commonLintDependencyConfig, lintModelType).artifactFiles
          )
          dependencyPartialResults.from(
            kotlinExtensionWrapper
              .getCommonMainLintArtifactCollection(project, commonLintDependencyConfig, partialResultsType)
              .artifactFiles
          )
        }
        return
      }
      for (configuration in dependencyConfigurations) {
        mainDependencyLintModels.from(
          VariantDependencies.getArtifactFileCollection(project, projectOptions, configuration, ArtifactScope.PROJECT, lintModelType)
        )
        dependencyPartialResults.from(
          VariantDependencies.getArtifactFileCollection(project, projectOptions, configuration, ArtifactScope.PROJECT, partialResultsType)
        )
      }
    }
    if (fatalOnly) {
      addDependencyArtifacts(ArtifactType.LINT_VITAL_LINT_MODEL, ArtifactType.LINT_VITAL_PARTIAL_RESULTS)
    } else {
      addDependencyArtifacts(ArtifactType.LINT_MODEL, ArtifactType.LINT_PARTIAL_RESULTS)
      if (isPerComponentLintAnalysis) {
        addDependencyArtifacts(ArtifactType.UNIT_TEST_LINT_MODEL, ArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS)
      }
    }
    this.mainDependencyLintModels.disallowChanges()
    this.dependencyPartialResults.disallowChanges()
    when {
      fatalOnly -> {
        // do nothing
      }
      autoFix -> {
        this.outputs.upToDateWhen {
          it.logger.debug(LINT_FIX_UP_TO_DATE_MESSAGE)
          false
        }
      }
      lintMode == LintMode.UPDATE_BASELINE -> {
        // The updateLintBaseline task should never be UP-TO-DATE because the baseline file
        // is not annotated as an output
        this.outputs.upToDateWhen { false }
      }
      else -> {
        configureOutputSettings(lintOptions)
      }
    }
    this.finalizeOutputTypes()
    if (treatMissingBaselineAsEmpty) {
      this.missingBaselineIsEmptyBaseline.setDisallowChanges(true)
    } else {
      this.missingBaselineIsEmptyBaseline.setDisallowChanges(
        taskCreationServices.projectOptions.getProvider(BooleanOption.MISSING_LINT_BASELINE_IS_EMPTY_BASELINE)
      )
    }
    this.baselineOmitLineNumbers.setDisallowChanges(
      taskCreationServices.projectOptions.getProvider(BooleanOption.LINT_BASELINE_OMIT_LINE_NUMBERS)
    )
    this.uastInputs.initializeForStandalone(project, taskCreationServices, uastReferenceKotlinCompileTaskName)
  }

  private fun configureOutputSettings(lintOptions: Lint) {
    // Always output the text report for the text output task
    this.textReportEnabled.setDisallowChanges(true)
    this.htmlReportEnabled.setDisallowChanges(lintOptions.htmlReport)
    this.xmlReportEnabled.setDisallowChanges(lintOptions.xmlReport)
    this.sarifReportEnabled.setDisallowChanges(lintOptions.sarifReport)
  }

  companion object {
    private const val LINT_FIX_UP_TO_DATE_MESSAGE = "Lint fix task potentially modifies sources so cannot be up-to-date"

    @VisibleForTesting
    internal fun getUpdateBaselineWarning(topLevelLintDsl: Boolean): String {
      val example =
        if (topLevelLintDsl) {
          """
          ```
          lint {
              baseline = file("lint-baseline.xml")
          }
          ```
          """
            .trimIndent()
        } else {
          """
          ```
          android {
              lint {
                  baseline = file("lint-baseline.xml")
              }
          }
          ```
          """
            .trimIndent()
        }
      val header =
        """
        No baseline file is specified, so no baseline file will be created.

        Please specify a baseline file in the build.gradle file like so:
        """
          .trimIndent()
      return "$header\n\n$example"
    }

    /**
     * Return whether [newBaselineFile] has different content than [originalBaselineFileLines], ignoring changes to the attributes of the
     * <issues> element (b/248338457).
     */
    private fun isBaselineChanged(originalBaselineFileLines: List<String>, newBaselineFile: File): Boolean {
      if (!newBaselineFile.isFile) {
        return true
      }
      val newBaselineFileLines = newBaselineFile.readLines()
      if (originalBaselineFileLines.size != newBaselineFileLines.size) {
        return true
      }
      newBaselineFileLines.forEachIndexed { i, newLine ->
        // ignore changes to the attributes of the <issues> element
        if (!newLine.startsWith("<issues")) {
          val originalLine = originalBaselineFileLines[i]
          if (originalLine.trim() != newLine.trim()) {
            return true
          }
        }
      }
      return false
    }

    private fun ConfigurableFileCollection.addRuntimeAndCompileArtifacts(
      creationConfig: ComponentCreationConfig,
      artifactScope: ArtifactScope,
      artifactType: ArtifactType,
    ) {
      from(
        creationConfig.variantDependencies.getArtifactFileCollection(
          AndroidArtifacts.ConsumedConfigType.RUNTIME_CLASSPATH,
          artifactScope,
          artifactType,
        )
      )
      from(
        creationConfig.variantDependencies.getArtifactFileCollection(
          AndroidArtifacts.ConsumedConfigType.COMPILE_CLASSPATH,
          artifactScope,
          artifactType,
        )
      )
    }
  }
}
