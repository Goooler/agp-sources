/*
 * Copyright (C) 2017 The Android Open Source Project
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
package com.android.build.gradle.internal.plugins

import com.android.Version.ANDROID_GRADLE_PLUGIN_VERSION
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.dsl.Lint
import com.android.build.api.dsl.SettingsExtension
import com.android.build.api.extension.impl.DslLifecycleComponentsOperationsRegistrar
import com.android.build.api.variant.LintLifecycleExtension
import com.android.build.gradle.LintLifecycleExtensionImpl
import com.android.build.gradle.internal.SdkComponentsBuildService
import com.android.build.gradle.internal.configurationCacheActive
import com.android.build.gradle.internal.dependency.ModelArtifactCompatibilityRule
import com.android.build.gradle.internal.dsl.LintImpl
import com.android.build.gradle.internal.dsl.LintOptions
import com.android.build.gradle.internal.dsl.decorator.androidPluginDslDecorator
import com.android.build.gradle.internal.errors.AndroidProblemReporterProvider
import com.android.build.gradle.internal.errors.DeprecationReporterImpl
import com.android.build.gradle.internal.errors.SyncIssueReporterImpl
import com.android.build.gradle.internal.ide.dependencies.LibraryDependencyCacheBuildService
import com.android.build.gradle.internal.ide.dependencies.MavenCoordinatesCacheBuildService
import com.android.build.gradle.internal.ide.v2.GlobalSyncService
import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintCopyReportTask
import com.android.build.gradle.internal.lint.AndroidLintGlobalTask
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.AndroidLintTextOutputTask
import com.android.build.gradle.internal.lint.KotlinMultiplatformExtensionWrapper
import com.android.build.gradle.internal.lint.LintFixBuildService
import com.android.build.gradle.internal.lint.LintFromMaven
import com.android.build.gradle.internal.lint.LintMode
import com.android.build.gradle.internal.lint.LintModelWriterTask
import com.android.build.gradle.internal.lint.LintTaskManager
import com.android.build.gradle.internal.lint.getLocalCustomLintChecks
import com.android.build.gradle.internal.profile.AnalyticsConfiguratorService
import com.android.build.gradle.internal.profile.AnalyticsService
import com.android.build.gradle.internal.profile.AnalyticsUtil
import com.android.build.gradle.internal.profile.NoOpAnalyticsService
import com.android.build.gradle.internal.projectIsolationActive
import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.publishing.getAttributes
import com.android.build.gradle.internal.r8.R8FromMaven
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType.LINT_REPORT_LINT_MODEL
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType.LINT_VITAL_REPORT_LINT_MODEL
import com.android.build.gradle.internal.scope.ProjectInfo
import com.android.build.gradle.internal.scope.publishArtifactToConfiguration
import com.android.build.gradle.internal.services.AndroidLocationsBuildService
import com.android.build.gradle.internal.services.DslServicesImpl
import com.android.build.gradle.internal.services.FakeDependencyJarBuildService
import com.android.build.gradle.internal.services.LintClassLoaderBuildService
import com.android.build.gradle.internal.services.ProjectServices
import com.android.build.gradle.internal.services.StringCachingBuildService
import com.android.build.gradle.internal.services.TaskCreationServices
import com.android.build.gradle.internal.services.TaskCreationServicesImpl
import com.android.build.gradle.internal.tasks.LintModelMetadataTask
import com.android.build.gradle.internal.tasks.factory.dependsOn
import com.android.build.gradle.options.BooleanOption.LINT_ANALYSIS_PER_COMPONENT
import com.android.build.gradle.options.BooleanOption.LINT_KMP_COMMON_MAIN
import com.android.build.gradle.options.BooleanOption.LINT_REPORT_AGGREGATION
import com.android.build.gradle.options.Option
import com.android.build.gradle.options.ProjectOptionService
import com.android.build.gradle.options.ProjectOptions
import com.android.build.gradle.options.SyncOptions
import com.android.tools.lint.model.LintModelArtifactType
import com.android.utils.appendCapitalized
import com.android.utils.usLocaleCapitalize
import com.google.wireless.android.sdk.stats.GradleBuildProject
import javax.inject.Inject
import org.gradle.api.Action
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.component.AdhocComponentWithVariants
import org.gradle.api.component.ConfigurationVariantDetails
import org.gradle.api.component.SoftwareComponent
import org.gradle.api.configuration.BuildFeatures
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.plugins.JavaBasePlugin
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSet
import org.gradle.build.event.BuildEventsListenerRegistry
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

const val LINT_PLUGIN_ID = "com.android.lint"

/** Plugin for running lint **without** the Android Gradle plugin, such as in a pure Kotlin project. */
abstract class LintPlugin : Plugin<Project> {
  private lateinit var projectServices: ProjectServices
  private lateinit var dslServices: DslServicesImpl
  private var lintOptions: Lint? = null
  private var dslOperationsRegistrar: DslLifecycleComponentsOperationsRegistrar<Lint>? = null

  internal fun executeDslFinalizationBlocks() {
    dslOperationsRegistrar?.executeDslFinalizationBlocks()
  }

  @get:Inject abstract val listenerRegistry: BuildEventsListenerRegistry

  @get:Inject abstract val buildFeatures: BuildFeatures

  override fun apply(project: Project) {
    // We run by default in headless mode, so the JVM doesn't steal focus.
    System.setProperty("java.awt.headless", "true")

    createProjectServices(project)

    dslServices = DslServicesImpl(projectServices, project.providers.provider { null }, null)

    val dslOperationsRegistrar = createExtension(project, dslServices)
    // Check if settings plugin is applied and initialize extensions from settings
    initExtensionFromSettings(project, lintOptions!!)
    withJavaPlugin(project) { registerTasks(project, dslOperationsRegistrar) }
  }

  private fun initExtensionFromSettings(project: Project, lintOptions: Lint) {
    val properties = project.extensions.extraProperties
    if (properties.has("_android_settings")) {
      val settings = properties.get("_android_settings") as? SettingsExtension
      settings?.lint?.let { settingsLint -> lintOptions.applySettings(settingsLint) }
    }
  }

  private fun registerTasks(project: Project, dslOperationsRegistrar: DslLifecycleComponentsOperationsRegistrar<Lint>) {
    val javaExtension: JavaPluginExtension = getJavaPluginExtension(project) ?: return
    val customLintChecksConfig = BasePlugin.createCustomLintChecksConfig(project)
    val customLintChecks = getLocalCustomLintChecks(customLintChecksConfig)
    registerTasks(project, javaExtension, customLintChecks, dslOperationsRegistrar)
    ModelArtifactCompatibilityRule.setUp(project.dependencies.attributesSchema)
  }

  private fun registerTasks(
    project: Project,
    javaExtension: JavaPluginExtension,
    customLintChecks: FileCollection,
    dslOperationsRegistrar: DslLifecycleComponentsOperationsRegistrar<Lint>,
  ) {
    registerBuildServices(project)
    val artifacts = ArtifactsImpl(project, "global")
    val taskCreationServices: TaskCreationServices = TaskCreationServicesImpl(projectServices)
    // Create the 'lint' task before afterEvaluate to avoid breaking existing build scripts that
    // expect it to be present during evaluation
    val lintTask =
      project.tasks.register("lint", AndroidLintGlobalTask::class.java) {
        it.group = JavaBasePlugin.VERIFICATION_GROUP
        it.description = "Runs lint for project `${project.name}`"
      }
    project.tasks.named(JavaBasePlugin.CHECK_TASK_NAME).dependsOn(lintTask)
    val lintFixTask =
      project.tasks.register("lintFix", AndroidLintGlobalTask::class.java) {
        it.group = JavaBasePlugin.VERIFICATION_GROUP
        it.description = "Generates the lint report for project `${project.name}` and applies any safe suggestions to the source code."
      }
    val updateLintBaselineTask =
      project.tasks.register("updateLintBaseline", AndroidLintGlobalTask::class.java) {
        it.group = JavaBasePlugin.VERIFICATION_GROUP
        it.description = "Updates the lint baseline for project `${project.name}`."
      }
    val lintVitalTask =
      project.tasks.register("lintVital", AndroidLintGlobalTask::class.java) {
        it.group = JavaBasePlugin.VERIFICATION_GROUP
        it.description = "Generates the lint report for just the fatal issues for project `${project.name}`"
      }

    // Avoid reading the lintOptions DSL and build directory before the build author can customize
    // them
    project.afterEvaluate {
      dslOperationsRegistrar.executeDslFinalizationBlocks()

      // kotlinExtensionWrapper will be null if the KotlinMultiplatformExtension is not on the
      // runtime classpath.
      val kotlinExtensionWrapper =
        try {
          // This will throw an (ignored) ClassNotFoundException if
          // KotlinMultiplatformExtension is not on the runtime classpath.
          Class.forName("org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension")
          val kotlinExtension = project.extensions.findByName("kotlin") as? KotlinMultiplatformExtension
          kotlinExtension?.let { KotlinMultiplatformExtensionWrapper(it) }
        } catch (ignored: ClassNotFoundException) {
          null
        }
      val isKmp = kotlinExtensionWrapper != null
      val kmpJvmTargetNames: List<String>? =
        kotlinExtensionWrapper
          ?.kotlinExtension
          ?.targets
          ?.filter { it.platformType == KotlinPlatformType.jvm && it.name != KotlinMultiplatformAndroidPlugin.ANDROID_TARGET_NAME }
          ?.map { it.name }
          ?.sorted()
      val isCommonKmp: Boolean
      val commonMainCompileKotlinTaskName: String?
      if (isKmp && kmpJvmTargetNames.isNullOrEmpty()) {
        if (kotlinExtensionWrapper.hasAndroidTarget(project)) {
          // Don't register JVM-specific or common-only lint tasks if this KMP project has an
          // Android target and no JVM targets: KmpTaskManager / AGP already analyzes
          // commonMain + androidMain and hooks into the top-level lifecycle tasks (`lint`,
          // `lintFix`, `updateLintBaseline`, `lintVital`).
          return@afterEvaluate
        }
        if (!taskCreationServices.projectOptions[LINT_KMP_COMMON_MAIN]) {
          // Pure non-JVM KMP commonMain linting is gated behind an experimental flag.
          return@afterEvaluate
        }
        val commonMainCompilation = kotlinExtensionWrapper.findCommonMainCompilation() ?: return@afterEvaluate
        isCommonKmp = true
        commonMainCompileKotlinTaskName = commonMainCompilation.compileKotlinTaskName
      } else {
        isCommonKmp = false
        commonMainCompileKotlinTaskName = null
      }
      // Analyze pure non-JVM KMP commonMain + commonTest together in a single invocation so
      // commonTest resolves commonMain symbols directly from source without compiling metadata.
      val isPerComponentLintAnalysis = !isCommonKmp && (isKmp || taskCreationServices.projectOptions.get(LINT_ANALYSIS_PER_COMPONENT))
      val lintReportAggregation = taskCreationServices.projectOptions.get(LINT_REPORT_AGGREGATION)
      val jvmTargetNames = if (isCommonKmp) emptyList() else kmpJvmTargetNames ?: listOf("jvm")
      val taskSuffix = if (isCommonKmp) "Common" else "Jvm"
      val targetLabel = if (isCommonKmp) "common KMP" else "JVM"
      val includeUnitTest = isPerComponentLintAnalysis && lintOptions!!.ignoreTestSources.not()
      val lintTextOutputTask =
        project.tasks.register("lint$taskSuffix", AndroidLintTextOutputTask::class.java) { task ->
          task.configureForStandalone(taskCreationServices, artifacts, lintOptions!!)
        }
      lintTask.dependsOn(lintTextOutputTask)
      // uastReferenceKotlinCompileTaskName is the name of KotlinCompile task used as a
      // reference when deciding whether to use K2 UAST.
      // There can be multiple "main" kotlin compile tasks if it's a KMP project. If
      // different kotlin compile tasks use different language versions, we use the
      // language version of the first kotlin compile task instead of potentially mixing
      // versions of UAST in the lint tasks.
      val uastReferenceKotlinCompileTaskName =
        when {
          commonMainCompileKotlinTaskName != null -> commonMainCompileKotlinTaskName
          !kmpJvmTargetNames.isNullOrEmpty() -> "compileKotlin".appendCapitalized(kmpJvmTargetNames[0])
          else -> "compileKotlin"
        }
      val updateLintBaselineSubTask =
        project.tasks.register("updateLintBaseline$taskSuffix", AndroidLintTask::class.java) { task ->
          task.description = "Updates the $targetLabel lint baseline for project `${project.name}`."
          task.configureForStandalone(
            taskCreationServices,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetNames,
            isPerComponentLintAnalysis,
            customLintChecks,
            lintOptions!!,
            artifacts.getAll(InternalMultipleArtifactType.LINT_PARTIAL_RESULTS),
            artifacts.getAll(LINT_REPORT_LINT_MODEL),
            if (includeUnitTest) {
              artifacts.getAll(InternalMultipleArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS)
            } else {
              null
            },
            if (includeUnitTest) {
              artifacts.getAll(InternalMultipleArtifactType.UNIT_TEST_LINT_MODEL)
            } else {
              null
            },
            LintMode.UPDATE_BASELINE,
            uastReferenceKotlinCompileTaskName,
            checkDependenciesOverride = if (lintReportAggregation) false else null,
            isCommonKmp = isCommonKmp,
          )
        }
      updateLintBaselineTask.dependsOn(updateLintBaselineSubTask)

      fun registerLintReportTask(
        taskName: String,
        taskDescription: String,
        checkDependenciesOverride: Boolean?,
        useHtmlV2: Boolean,
        reportNamePrefix: String,
        isAggregated: Boolean = false,
      ) =
        project.tasks
          .register(taskName, AndroidLintTask::class.java) { task ->
            task.description = taskDescription
            task.configureForStandalone(
              taskCreationServices,
              javaExtension,
              kotlinExtensionWrapper,
              jvmTargetNames,
              isPerComponentLintAnalysis,
              customLintChecks,
              lintOptions!!,
              artifacts.getAll(InternalMultipleArtifactType.LINT_PARTIAL_RESULTS),
              artifacts.getAll(LINT_REPORT_LINT_MODEL),
              if (includeUnitTest) {
                artifacts.getAll(InternalMultipleArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS)
              } else {
                null
              },
              if (includeUnitTest) {
                artifacts.getAll(InternalMultipleArtifactType.UNIT_TEST_LINT_MODEL)
              } else {
                null
              },
              LintMode.REPORTING,
              uastReferenceKotlinCompileTaskName,
              checkDependenciesOverride = checkDependenciesOverride,
              useHtmlV2 = useHtmlV2,
              // Baselines are local-only when aggregation is enabled, so the aggregated report task
              // must not auto-create a missing baseline file with dependency issues.
              treatMissingBaselineAsEmpty = isAggregated,
              isCommonKmp = isCommonKmp,
            )
            task.mustRunAfter(updateLintBaselineSubTask)
          }
          .also {
            AndroidLintTask.VariantCreationAction.registerLintIntermediateArtifacts(
              it,
              artifacts,
              if (isAggregated) InternalArtifactType.AGGREGATED_LINT_INTERMEDIATE_TEXT_REPORT
              else InternalArtifactType.LINT_INTERMEDIATE_TEXT_REPORT,
              if (isAggregated) InternalArtifactType.AGGREGATED_LINT_RETURN_VALUE else InternalArtifactType.LINT_RETURN_VALUE,
              prefix = if (isAggregated) "aggregated-" else "",
            )
            AndroidLintTask.VariantCreationAction.registerLintReportArtifacts(
              it,
              artifacts,
              null,
              projectServices.projectInfo.buildDirectory.dir("reports"),
              reportNamePrefix,
              if (isAggregated) SingleArtifact.AGGREGATED_LINT_TEXT_REPORT else SingleArtifact.LINT_TEXT_REPORT,
              if (isAggregated) SingleArtifact.AGGREGATED_LINT_HTML_REPORT else SingleArtifact.LINT_HTML_REPORT,
              if (isAggregated) SingleArtifact.AGGREGATED_LINT_XML_REPORT else SingleArtifact.LINT_XML_REPORT,
              if (isAggregated) SingleArtifact.AGGREGATED_LINT_SARIF_REPORT else SingleArtifact.LINT_SARIF_REPORT,
            )
          }

      if (lintReportAggregation) {
        val localLintReportTask =
          registerLintReportTask(
            taskName = "createLocalLintReport$taskSuffix",
            taskDescription = "Creates the local $targetLabel lint report for project `${project.name}`",
            checkDependenciesOverride = false,
            useHtmlV2 = true,
            reportNamePrefix = "local-lint-results",
          )
        lintTextOutputTask.dependsOn(localLintReportTask)

        val lintAggregatedTextOutputTask =
          project.tasks.register("lintAggregated$taskSuffix", AndroidLintTextOutputTask::class.java) { task ->
            task.configureForStandalone(taskCreationServices, artifacts, lintOptions!!, isAggregated = true)
          }
        lintTask.dependsOn(lintAggregatedTextOutputTask)

        val aggregatedLintReportTask =
          registerLintReportTask(
            taskName = "createAggregatedLintReport$taskSuffix",
            taskDescription = "Creates the aggregated $targetLabel lint report for project `${project.name}`",
            checkDependenciesOverride = true,
            useHtmlV2 = true,
            reportNamePrefix = "aggregated-lint-results",
            isAggregated = true,
          )
        // Serialize aggregated reporting after local reporting so missing explicit baseline creation
        // finishes before aggregated reporting reads it.
        aggregatedLintReportTask.configure { @Suppress("GradlePerformance") it.mustRunAfter(localLintReportTask) }
        lintAggregatedTextOutputTask.dependsOn(aggregatedLintReportTask)
      } else {
        registerLintReportTask(
          taskName = "lintReport$taskSuffix",
          taskDescription = "Generates the $targetLabel lint report for project `${project.name}`",
          checkDependenciesOverride = null,
          useHtmlV2 = false,
          reportNamePrefix = "lint-results",
        )
      }

      val lintVitalSubTask =
        project.tasks.register("lintVital$taskSuffix", AndroidLintTextOutputTask::class.java) { task ->
          task.configureForStandalone(taskCreationServices, artifacts, lintOptions!!, fatalOnly = true)
        }
      lintVitalTask.dependsOn(lintVitalSubTask)
      project.tasks
        .register("lintVitalReport$taskSuffix", AndroidLintTask::class.java) { task ->
          task.description = "Generates the $targetLabel lint report for just the fatal issues for project `${project.name}`"
          task.configureForStandalone(
            taskCreationServices,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetNames,
            isPerComponentLintAnalysis,
            customLintChecks,
            lintOptions!!,
            artifacts.getAll(InternalMultipleArtifactType.LINT_VITAL_PARTIAL_RESULTS),
            artifacts.getAll(LINT_VITAL_REPORT_LINT_MODEL),
            unitTestPartialResults = null,
            unitTestLintModel = null,
            LintMode.REPORTING,
            uastReferenceKotlinCompileTaskName,
            fatalOnly = true,
            isCommonKmp = isCommonKmp,
          )
          task.mustRunAfter(updateLintBaselineSubTask)
        }
        .also {
          AndroidLintTask.VariantCreationAction.registerLintIntermediateArtifacts(
            it,
            artifacts,
            InternalArtifactType.LINT_VITAL_INTERMEDIATE_TEXT_REPORT,
            InternalArtifactType.LINT_VITAL_RETURN_VALUE,
          )
        }

      val lintFixSubTask =
        project.tasks.register("lintFix$taskSuffix", AndroidLintTask::class.java) { task ->
          task.description =
            "Generates the $targetLabel lint report for project `${project.name}` and applies any safe suggestions to the source code."
          task.configureForStandalone(
            taskCreationServices,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetNames,
            isPerComponentLintAnalysis,
            customLintChecks,
            lintOptions!!,
            artifacts.getAll(InternalMultipleArtifactType.LINT_PARTIAL_RESULTS),
            artifacts.getAll(LINT_REPORT_LINT_MODEL),
            if (includeUnitTest) {
              artifacts.getAll(InternalMultipleArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS)
            } else {
              null
            },
            if (includeUnitTest) {
              artifacts.getAll(InternalMultipleArtifactType.UNIT_TEST_LINT_MODEL)
            } else {
              null
            },
            LintMode.REPORTING,
            uastReferenceKotlinCompileTaskName,
            autoFix = true,
            isCommonKmp = isCommonKmp,
          )
          task.mustRunAfter(updateLintBaselineSubTask)
        }
      lintFixTask.dependsOn(lintFixSubTask)

      if (isPerComponentLintAnalysis) {
        for (jvmTargetName in jvmTargetNames) {
          val lintAnalysisMainTask =
            project.tasks.register("lintAnalyze${jvmTargetName.usLocaleCapitalize()}Main", AndroidLintAnalysisTask::class.java) { task ->
              task.description = "Runs JVM lint analysis for main component of project `${project.name}`"
              task.configureForStandalone(
                taskCreationServices,
                javaExtension,
                kotlinExtensionWrapper,
                customLintChecks,
                lintOptions!!,
                LintModelArtifactType.MAIN,
                fatalOnly = false,
                jvmTargetName,
                uastReferenceKotlinCompileTaskName,
              )
            }
          AndroidLintAnalysisTask.registerOutputArtifacts(
            lintAnalysisMainTask,
            InternalMultipleArtifactType.LINT_PARTIAL_RESULTS,
            artifacts,
          )
          publishLintArtifact(
            project,
            lintAnalysisMainTask.flatMap { it.partialResultsDirectory },
            AndroidArtifacts.ArtifactType.LINT_PARTIAL_RESULTS,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetName,
          )

          val lintModelWriterMainTask =
            project.tasks.register("generate${jvmTargetName.usLocaleCapitalize()}MainLintModel", LintModelWriterTask::class.java) { task ->
              task.configureForStandalone(
                taskCreationServices,
                javaExtension,
                kotlinExtensionWrapper,
                lintOptions!!,
                artifacts.getOutputPath(
                  InternalMultipleArtifactType.LINT_PARTIAL_RESULTS,
                  "lintAnalyze${jvmTargetName.usLocaleCapitalize()}Main",
                ),
                LintModelArtifactType.MAIN,
                fatalOnly = false,
                jvmTargetName,
              )
            }
          LintModelWriterTask.registerOutputArtifacts(lintModelWriterMainTask, LINT_REPORT_LINT_MODEL, artifacts)
          publishLintArtifact(
            project,
            lintModelWriterMainTask.flatMap { it.outputDirectory },
            AndroidArtifacts.ArtifactType.LINT_MODEL,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetName,
          )
          if (includeUnitTest) {
            // Create custom compile and runtime classpath configurations for unit tests
            // for the standalone lint plugin because the existing configurations don't
            // include the main jar output in their artifacts.
            // Create these configurations eagerly here to avoid recent problems when
            // creating Configurations during task configuration.
            // TODO(b/327452732) stop creating these extra configurations.
            val libraryCategory = project.objects.named(Category::class.java, Category.LIBRARY)
            val standardJvmEnvironment = project.objects.named(TargetJvmEnvironment::class.java, TargetJvmEnvironment.STANDARD_JVM)
            val testCompileClasspath =
              project.configurations.create("${jvmTargetName}TestCompileClasspathForLint").apply {
                isCanBeConsumed = false
                isCanBeResolved = true
                attributes.attribute(Category.CATEGORY_ATTRIBUTE, libraryCategory)
                attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_API))
                attributes.attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, standardJvmEnvironment)
              }
            val testRuntimeClasspath =
              project.configurations.create("${jvmTargetName}TestRuntimeClasspathForLint").apply {
                isCanBeConsumed = false
                isCanBeResolved = true
                attributes.attribute(Category.CATEGORY_ATTRIBUTE, libraryCategory)
                attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                attributes.attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, standardJvmEnvironment)
              }
            val lintAnalysisTestTask =
              project.tasks.register("lintAnalyze${jvmTargetName.usLocaleCapitalize()}Test", AndroidLintAnalysisTask::class.java) { task ->
                task.description = "Runs JVM lint analysis for test component of project `${project.name}`"
                task.configureForStandalone(
                  taskCreationServices,
                  javaExtension,
                  kotlinExtensionWrapper,
                  customLintChecks,
                  lintOptions!!,
                  LintModelArtifactType.UNIT_TEST,
                  fatalOnly = false,
                  jvmTargetName,
                  uastReferenceKotlinCompileTaskName,
                  testCompileClasspath,
                  testRuntimeClasspath,
                )
              }
            AndroidLintAnalysisTask.registerOutputArtifacts(
              lintAnalysisTestTask,
              InternalMultipleArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS,
              artifacts,
            )
            publishLintArtifact(
              project,
              lintAnalysisTestTask.flatMap { it.partialResultsDirectory },
              AndroidArtifacts.ArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS,
              javaExtension,
              kotlinExtensionWrapper,
              jvmTargetName,
            )

            val lintModelWriterTestTask =
              project.tasks.register("generate${jvmTargetName.usLocaleCapitalize()}TestLintModel", LintModelWriterTask::class.java) { task
                ->
                task.configureForStandalone(
                  taskCreationServices,
                  javaExtension,
                  kotlinExtensionWrapper,
                  lintOptions!!,
                  artifacts.getOutputPath(
                    InternalMultipleArtifactType.UNIT_TEST_LINT_PARTIAL_RESULTS,
                    "lintAnalyze${jvmTargetName.usLocaleCapitalize()}Test",
                  ),
                  LintModelArtifactType.UNIT_TEST,
                  fatalOnly = false,
                  jvmTargetName,
                  testCompileClasspath,
                  testRuntimeClasspath,
                )
              }
            LintModelWriterTask.registerOutputArtifacts(
              lintModelWriterTestTask,
              InternalMultipleArtifactType.UNIT_TEST_LINT_MODEL,
              artifacts,
            )
            publishLintArtifact(
              project,
              lintModelWriterTestTask.flatMap { it.outputDirectory },
              AndroidArtifacts.ArtifactType.UNIT_TEST_LINT_MODEL,
              javaExtension,
              kotlinExtensionWrapper,
              jvmTargetName,
            )
          }
          val lintVitalAnalysisMainTask =
            project.tasks.register("lintVitalAnalyze${jvmTargetName.usLocaleCapitalize()}Main", AndroidLintAnalysisTask::class.java) { task
              ->
              task.description = "Runs JVM lint analysis on just the fatal issues for main component of project `${project.name}`"
              task.configureForStandalone(
                taskCreationServices,
                javaExtension,
                kotlinExtensionWrapper,
                customLintChecks,
                lintOptions!!,
                LintModelArtifactType.MAIN,
                fatalOnly = true,
                jvmTargetName,
                uastReferenceKotlinCompileTaskName,
              )
            }
          AndroidLintAnalysisTask.registerOutputArtifacts(
            lintVitalAnalysisMainTask,
            InternalMultipleArtifactType.LINT_VITAL_PARTIAL_RESULTS,
            artifacts,
          )
          publishLintArtifact(
            project,
            lintVitalAnalysisMainTask.flatMap { it.partialResultsDirectory },
            AndroidArtifacts.ArtifactType.LINT_VITAL_PARTIAL_RESULTS,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetName,
          )

          val lintVitalModelWriterMainTask =
            project.tasks.register(
              "generateLintVital${jvmTargetName.usLocaleCapitalize()}MainLintModel",
              LintModelWriterTask::class.java,
            ) { task ->
              task.configureForStandalone(
                taskCreationServices,
                javaExtension,
                kotlinExtensionWrapper,
                lintOptions!!,
                artifacts.getOutputPath(
                  InternalMultipleArtifactType.LINT_VITAL_PARTIAL_RESULTS,
                  "lintVitalAnalyze${jvmTargetName.usLocaleCapitalize()}Main",
                ),
                LintModelArtifactType.MAIN,
                fatalOnly = true,
                jvmTargetName,
              )
            }
          LintModelWriterTask.registerOutputArtifacts(lintVitalModelWriterMainTask, LINT_VITAL_REPORT_LINT_MODEL, artifacts)
          publishLintArtifact(
            project,
            lintVitalModelWriterMainTask.flatMap { it.outputDirectory },
            AndroidArtifacts.ArtifactType.LINT_VITAL_LINT_MODEL,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetName,
          )
        }
      } else {
        val standaloneKotlinExtension = if (isCommonKmp) kotlinExtensionWrapper else null
        if (isCommonKmp) {
          // Register transitive pure-KMP lint producer/consumer configurations lazily during
          // evaluation so multi-hop commonMainImplementation project deps propagate lint artifacts.
          kotlinExtensionWrapper?.registerCommonMainLintRuntimeElementsConfiguration(project)
          kotlinExtensionWrapper?.registerCommonMainLintDependenciesConfiguration(project)
        }
        // Register the clean commonTest external-klib configuration lazily here (outside task
        // configuration) so resolving commonTest external klibs never triggers main compilation.
        val commonTestCompileClasspath =
          if (isCommonKmp && !lintOptions!!.ignoreTestSources) {
            kotlinExtensionWrapper?.registerCommonTestCompileClasspathConfiguration(project)
          } else {
            null
          }
        val lintAnalysisTask =
          project.tasks.register("lintAnalyze$taskSuffix", AndroidLintAnalysisTask::class.java) { task ->
            task.description = "Runs $targetLabel lint analysis for project `${project.name}`"
            task.configureForStandalone(
              taskCreationServices,
              javaExtension,
              kotlinExtensionWrapper = standaloneKotlinExtension,
              customLintChecks,
              lintOptions!!,
              lintModelArtifactType = null,
              fatalOnly = false,
              jvmTargetName = null,
              uastReferenceKotlinCompileTaskName,
              testCompileClasspath = commonTestCompileClasspath?.get(),
              isCommonKmp = isCommonKmp,
            )
          }
        AndroidLintAnalysisTask.registerOutputArtifacts(lintAnalysisTask, InternalMultipleArtifactType.LINT_PARTIAL_RESULTS, artifacts)
        publishLintArtifact(
          project,
          lintAnalysisTask.flatMap { it.partialResultsDirectory },
          AndroidArtifacts.ArtifactType.LINT_PARTIAL_RESULTS,
          javaExtension,
          kotlinExtensionWrapper = standaloneKotlinExtension,
          jvmTargetName = null,
          isCommonKmp = isCommonKmp,
        )
        val lintVitalAnalysisTask =
          project.tasks.register("lintVitalAnalyze$taskSuffix", AndroidLintAnalysisTask::class.java) { task ->
            task.description = "Runs $targetLabel lint analysis on just the fatal issues for project `${project.name}`"
            task.configureForStandalone(
              taskCreationServices,
              javaExtension,
              kotlinExtensionWrapper = standaloneKotlinExtension,
              customLintChecks,
              lintOptions!!,
              lintModelArtifactType = null,
              fatalOnly = true,
              jvmTargetName = null,
              uastReferenceKotlinCompileTaskName,
              isCommonKmp = isCommonKmp,
            )
          }
        AndroidLintAnalysisTask.registerOutputArtifacts(
          lintVitalAnalysisTask,
          InternalMultipleArtifactType.LINT_VITAL_PARTIAL_RESULTS,
          artifacts,
        )
        publishLintArtifact(
          project,
          lintVitalAnalysisTask.flatMap { it.partialResultsDirectory },
          AndroidArtifacts.ArtifactType.LINT_VITAL_PARTIAL_RESULTS,
          javaExtension,
          kotlinExtensionWrapper = standaloneKotlinExtension,
          jvmTargetName = null,
          isCommonKmp = isCommonKmp,
        )

        val lintModelWriterTask =
          project.tasks.register("generate${taskSuffix}LintModel", LintModelWriterTask::class.java) { task ->
            task.configureForStandalone(
              taskCreationServices,
              javaExtension,
              kotlinExtensionWrapper = standaloneKotlinExtension,
              lintOptions!!,
              artifacts.getOutputPath(InternalMultipleArtifactType.LINT_PARTIAL_RESULTS, "lintAnalyze$taskSuffix"),
              lintModelArtifactType = null,
              fatalOnly = false,
              jvmTargetName = null,
              isCommonKmp = isCommonKmp,
            )
          }
        LintModelWriterTask.registerOutputArtifacts(lintModelWriterTask, LINT_REPORT_LINT_MODEL, artifacts)
        publishLintArtifact(
          project,
          lintModelWriterTask.flatMap { it.outputDirectory },
          AndroidArtifacts.ArtifactType.LINT_MODEL,
          javaExtension,
          kotlinExtensionWrapper = standaloneKotlinExtension,
          jvmTargetName = null,
          isCommonKmp = isCommonKmp,
        )
        val lintVitalModelWriterTask =
          project.tasks.register("generateLintVital${taskSuffix}LintModel", LintModelWriterTask::class.java) { task ->
            task.configureForStandalone(
              taskCreationServices,
              javaExtension,
              kotlinExtensionWrapper = standaloneKotlinExtension,
              lintOptions!!,
              artifacts.getOutputPath(InternalMultipleArtifactType.LINT_VITAL_PARTIAL_RESULTS, "lintVitalAnalyze$taskSuffix"),
              lintModelArtifactType = null,
              fatalOnly = true,
              jvmTargetName = null,
              isCommonKmp = isCommonKmp,
            )
          }
        LintModelWriterTask.registerOutputArtifacts(lintVitalModelWriterTask, LINT_VITAL_REPORT_LINT_MODEL, artifacts)
        publishLintArtifact(
          project,
          lintVitalModelWriterTask.flatMap { it.outputDirectory },
          AndroidArtifacts.ArtifactType.LINT_VITAL_LINT_MODEL,
          javaExtension,
          kotlinExtensionWrapper = standaloneKotlinExtension,
          jvmTargetName = null,
          isCommonKmp = isCommonKmp,
        )
      }
      val lintModelMetadataWriterTask =
        project.tasks.register("write${taskSuffix}LintModelMetadata", LintModelMetadataTask::class.java) { task ->
          task.configureForStandalone(project)
        }
      LintModelMetadataTask.registerOutputArtifacts(lintModelMetadataWriterTask, artifacts)
      if (isPerComponentLintAnalysis) {
        for (jvmTargetName in jvmTargetNames) {
          publishLintArtifact(
            project,
            lintModelMetadataWriterTask.flatMap { it.outputFile },
            AndroidArtifacts.ArtifactType.LINT_MODEL_METADATA,
            javaExtension,
            kotlinExtensionWrapper,
            jvmTargetName,
          )
        }
      } else {
        publishLintArtifact(
          project,
          lintModelMetadataWriterTask.flatMap { it.outputFile },
          AndroidArtifacts.ArtifactType.LINT_MODEL_METADATA,
          javaExtension,
          kotlinExtensionWrapper = if (isCommonKmp) kotlinExtensionWrapper else null,
          jvmTargetName = null,
          isCommonKmp = isCommonKmp,
        )
      }
      if (LintTaskManager.needsCopyReportTask(lintOptions!!)) {
        val copyLintReportsTask =
          project.tasks.register("copy${taskSuffix}LintReports", AndroidLintCopyReportTask::class.java) { task ->
            task.configureForStandalone(artifacts, lintOptions!!)
          }
        lintTextOutputTask.configure { it.finalizedBy(copyLintReportsTask) }
      }

      // We don't want to publish the lint models or partial results to repositories.
      // Remove them.
      if (kotlinExtensionWrapper == null) {
        javaExtension.sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME) { mainSourceSet ->
          listOf(mainSourceSet.runtimeElementsConfigurationName, mainSourceSet.apiElementsConfigurationName).forEach { configurationName ->
            project.configurations.getByName(configurationName) { configuration ->
              project.components.configureEach { component: SoftwareComponent ->
                if (component.name == "java" && component is AdhocComponentWithVariants) {
                  component.withVariantsFromConfiguration(configuration) { variant: ConfigurationVariantDetails ->
                    val category = variant.configurationVariant.attributes.getAttribute(Category.CATEGORY_ATTRIBUTE)
                    if (category?.name == Category.VERIFICATION) {
                      variant.skip()
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  /** Publishes a lint model or partial results directory. */
  private fun publishLintArtifact(
    project: Project,
    provider: Provider<FileSystemLocation>,
    artifactType: AndroidArtifacts.ArtifactType,
    javaExtension: JavaPluginExtension,
    kotlinExtensionWrapper: KotlinMultiplatformExtensionWrapper?,
    jvmTargetName: String?,
    isCommonKmp: Boolean = false,
  ) {
    if (isCommonKmp) {
      kotlinExtensionWrapper?.registerCommonMainLintRuntimeElementsConfiguration(project)?.configure { configuration ->
        publishArtifactToConfiguration(
          configuration,
          provider,
          artifactType,
          artifactType.getAttributes { type, name -> projectServices.objectFactory.named(type, name) },
          isDirectory = true,
        )
      }
      return
    }
    val configurationNames: List<String> =
      when {
        kotlinExtensionWrapper == null -> {
          val mainSourceSet = javaExtension.sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
          listOf(mainSourceSet.runtimeElementsConfigurationName, mainSourceSet.apiElementsConfigurationName)
        }
        else -> {
          val jvmTarget = jvmTargetName?.let { kotlinExtensionWrapper.kotlinExtension.targets.findByName(it) }
          val jvmMainCompilation = jvmTarget?.compilations?.findByName("main")
          if (jvmMainCompilation != null) {
            listOf(jvmTarget.apiElementsConfigurationName, jvmTarget.runtimeElementsConfigurationName)
          } else {
            emptyList()
          }
        }
      }
    configurationNames.forEach { configurationName ->
      project.configurations.findByName(configurationName)?.let { configuration ->
        publishArtifactToConfiguration(
          configuration,
          provider,
          artifactType,
          artifactType.getAttributes { type, name -> projectServices.objectFactory.named(type, name) },
          isDirectory = true,
        )
      }
    }
  }

  private fun createExtension(project: Project, dslServices: DslServicesImpl): DslLifecycleComponentsOperationsRegistrar<Lint> {
    val lintImplClass = androidPluginDslDecorator.decorate(LintImpl::class.java)
    val lintOptions = project.extensions.create(Lint::class.java, "lint", lintImplClass, dslServices)
    this.lintOptions = lintOptions
    val decoratedLintOptionsClass = androidPluginDslDecorator.decorate(LintOptions::class.java)
    // create the old lintOptions DSL that just delegates to the new one anyway.
    project.extensions.create("lintOptions", decoratedLintOptionsClass, dslServices, lintOptions)
    val dslOperationsRegistrar = DslLifecycleComponentsOperationsRegistrar<Lint>(lintOptions)
    this.dslOperationsRegistrar = dslOperationsRegistrar
    project.extensions.create(
      LintLifecycleExtension::class.java,
      "lintLifecycle",
      LintLifecycleExtensionImpl::class.java,
      dslOperationsRegistrar,
    )
    return dslOperationsRegistrar
  }

  private fun withJavaPlugin(project: Project, action: Action<Plugin<*>>) {
    project.plugins.withType(JavaBasePlugin::class.java, action)
  }

  private fun getJavaPluginExtension(project: Project): JavaPluginExtension? {
    val javaExtension = project.extensions.findByType(JavaPluginExtension::class.java)
    if (javaExtension == null) {
      project.logger.warn("Cannot apply lint if the java or kotlin Gradle plugins " + "have not also been applied")
    }
    return javaExtension
  }

  // See BasePlugin
  private fun createProjectServices(project: Project) {
    val objectFactory = project.objects
    val logger = project.logger
    val projectPath = project.path
    val projectOptions = ProjectOptionService.RegistrationAction(project).execute().get().projectOptions
    val androidProblemsReporter = AndroidProblemReporterProvider.RegistrationAction(project, projectOptions).execute().get().reporter()
    val syncIssueReporter =
      SyncIssueReporterImpl(
        SyncOptions.getModelQueryMode(projectOptions),
        SyncOptions.getErrorFormatMode(projectOptions),
        logger,
        androidProblemsReporter,
        SyncOptions.getSyncWarningSuppression(projectOptions),
      )
    val deprecationReporter = DeprecationReporterImpl(syncIssueReporter, projectOptions, projectPath)
    val projectInfo = ProjectInfo(project)
    val lintFromMaven = LintFromMaven.from(project, projectOptions, syncIssueReporter)
    projectServices =
      ProjectServices(
        syncIssueReporter,
        deprecationReporter,
        objectFactory,
        project.logger,
        project.providers,
        project.layout,
        projectOptions,
        project.gradle.sharedServices,
        lintFromMaven,
        null,
        maxWorkerCount = project.gradle.startParameter.maxWorkerCount,
        projectInfo = projectInfo,
        fileResolver = { o: Any -> project.file(o) },
        configurationContainer = project.configurations,
        dependencyHandler = project.dependencies,
        extraProperties = project.extensions.extraProperties,
        emptyTaskCreator = { name -> project.tasks.register(name) },
        project.pluginManager,
        // Standalone lint doesn't run R8.
        r8FromMaven = R8FromMaven.withDefaultVersion(project),
      )
    projectOptions.allOptions.forEach { (option: Option<*>, value: Any) ->
      projectServices.deprecationReporter.reportOptionIssuesIfAny(option, value)
    }
  }

  private fun registerBuildServices(project: Project) {
    val projectOptions: ProjectOptions = projectServices.projectOptions
    if (projectOptions.isAnalyticsEnabled) {
      val configuratorService = AnalyticsConfiguratorService.RegistrationAction(project).execute().get()
      configuratorService.getProjectBuilder(project.path)?.let {
        it
          .setAndroidPluginVersion(ANDROID_GRADLE_PLUGIN_VERSION)
          .setPluginGeneration(GradleBuildProject.PluginGeneration.FIRST)
          .setOptions(AnalyticsUtil.toProto(projectServices.projectOptions))
      }
      AnalyticsService.RegistrationAction(
          project,
          configuratorService,
          listenerRegistry,
          buildFeatures.configurationCacheActive(),
          buildFeatures.projectIsolationActive(),
        )
        .execute()
    } else {
      NoOpAnalyticsService.RegistrationAction(project).execute()
    }

    val stringCachingService = StringCachingBuildService.RegistrationAction(project).execute()
    val mavenCoordinatesCacheBuildService = MavenCoordinatesCacheBuildService.RegistrationAction(project, stringCachingService).execute()
    LibraryDependencyCacheBuildService.RegistrationAction(project, mavenCoordinatesCacheBuildService).execute()
    GlobalSyncService.RegistrationAction(project, mavenCoordinatesCacheBuildService).execute()
    val androidProblemReporterProvider = AndroidProblemReporterProvider.RegistrationAction(project, projectOptions).execute()
    SyncIssueReporterImpl.GlobalSyncIssueService.RegistrationAction(
        project,
        SyncOptions.getModelQueryMode(projectServices.projectOptions),
        SyncOptions.getErrorFormatMode(projectServices.projectOptions),
        androidProblemReporterProvider,
        SyncOptions.getSyncWarningSuppression(projectServices.projectOptions),
      )
      .execute()

    AndroidLocationsBuildService.RegistrationAction(project).execute()

    SdkComponentsBuildService.RegistrationAction(project, projectServices.projectOptions).execute()
    LintFixBuildService.RegistrationAction(project).execute()
    LintClassLoaderBuildService.RegistrationAction(project).execute()

    FakeDependencyJarBuildService.RegistrationAction(project).execute()
  }
}
