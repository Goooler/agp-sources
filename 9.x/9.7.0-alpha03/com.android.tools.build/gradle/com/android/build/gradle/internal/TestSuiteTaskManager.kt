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

package com.android.build.gradle.internal

import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.artifact.impl.InternalScopedArtifacts
import com.android.build.api.component.impl.computeTaskName
import com.android.build.api.dsl.TestTaskContext
import com.android.build.api.variant.ScopedArtifacts
import com.android.build.api.variant.TestSuiteSourceSet
import com.android.build.api.variant.impl.TestSuiteSourceContainer
import com.android.build.api.variant.impl.capitalizeFirstChar
import com.android.build.gradle.internal.component.ApkCreationConfig
import com.android.build.gradle.internal.component.ComponentCreationConfig
import com.android.build.gradle.internal.component.TestComponentCreationConfig
import com.android.build.gradle.internal.component.TestSuiteCreationConfig
import com.android.build.gradle.internal.component.TestSuiteTargetCreationConfig
import com.android.build.gradle.internal.coverage.CoverageClassListTask
import com.android.build.gradle.internal.coverage.JacocoOptions
import com.android.build.gradle.internal.coverage.getTestSuiteJacocoVersion
import com.android.build.gradle.internal.dsl.ScreenshotAgpTestSuiteImpl.Companion.SCREENSHOT_TEST_ENGINE_ID
import com.android.build.gradle.internal.res.LinkApplicationAndroidResourcesTask
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.tasks.AndroidTestDiscoveryTask
import com.android.build.gradle.internal.tasks.CompressAssetsTask
import com.android.build.gradle.internal.tasks.DeviceSerialTestTask
import com.android.build.gradle.internal.tasks.ProcessNavigationXmlTask
import com.android.build.gradle.internal.tasks.SigningConfigVersionsWriterTask
import com.android.build.gradle.internal.tasks.SigningConfigWriterTask
import com.android.build.gradle.internal.tasks.StripDebugSymbolsTask
import com.android.build.gradle.internal.tasks.ValidateResourcesTask
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationConfig
import com.android.build.gradle.internal.tasks.factory.dependsOn
import com.android.build.gradle.internal.testsuites.impl.TestSuiteHostJarCreationConfig
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.tasks.CompileNavigationXmlTask
import com.android.build.gradle.tasks.TestSuiteTestTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.testing.jacoco.plugins.JacocoPlugin
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension

class TestSuiteTaskManager(project: Project, globalConfig: GlobalTaskCreationConfig) : TaskManager(project, globalConfig) {

  fun createApkTestSuiteTasks(
    testSuite: TestSuiteCreationConfig,
    sourceContainer: TestSuiteSourceContainer,
    javacTask: TaskProvider<out JavaCompile>,
    preBuildTask: TaskProvider<out Task>,
  ): TaskProvider<out Task> {
    val apkCreationConfig = sourceContainer.creationConfig as ApkCreationConfig

    val deviceCoverageEnabled = testSuite.codeCoverageEnabled && testSuite.testedVariant.debuggable
    // Like the androidTest APK, a suite's test APK carries the on-device coverage agent, which the test engine attaches from it.
    // Only suites that collect coverage on a debuggable variant need it.
    if (deviceCoverageEnabled) {
      handleJacocoDependencies(apkCreationConfig)
      handleOnTheFlyCoverageDependencies(apkCreationConfig)
    }
    populateDependencyStreams(apkCreationConfig)
    // The suite's test task passes the list to the test engine, for the coverage agent to instrument the classes that the report covers.
    if (CoverageClassListTask.isEnabled(apkCreationConfig.services, deviceCoverageEnabled)) {
      taskFactory.register(
        CoverageClassListTask.CreationAction(
          apkCreationConfig,
          testSuite.testedVariant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT).getFinalArtifacts(ScopedArtifact.CLASSES),
        )
      )
    }

    val taskContainer = apkCreationConfig.taskContainer
    taskContainer.javacTask = javacTask
    taskContainer.preBuildTask = preBuildTask

    val sourceGenTask = taskFactory.register(apkCreationConfig.computeTaskNameInternal("generate", "Sources"))
    taskContainer.sourceGenTask = sourceGenTask

    val compileTask = taskFactory.register(apkCreationConfig.computeTaskNameInternal("compile", "Sources"))
    taskContainer.compileTask = compileTask
    TaskManager.setJavaCompilerTask(javacTask, apkCreationConfig)

    val resourceGenTask = taskFactory.register(ValidateResourcesTask.CreateAction(apkCreationConfig))
    taskContainer.resourceGenTask = resourceGenTask

    val assetGenTask = taskFactory.register(apkCreationConfig.computeTaskNameInternal("generate", "Assets"))
    taskContainer.assetGenTask = assetGenTask

    createAssembleTask(apkCreationConfig)

    createMergeResourcesTask(apkCreationConfig, true, emptySet())
    val appCompileRClass = apkCreationConfig.services.projectOptions[BooleanOption.ENABLE_APP_COMPILE_TIME_R_CLASS]
    if (appCompileRClass) {
      basicCreateMergeResourcesTask(
        apkCreationConfig,
        MergeType.PACKAGE,
        includeDependencies = false,
        processResources = false,
        alsoOutputNotCompiledResources = false,
        emptySet(),
        null,
      )
    }
    createMergeAssetsTask(apkCreationConfig)
    taskFactory.register(CompressAssetsTask.CreationAction(apkCreationConfig))
    createNavigationProcessingTasks(apkCreationConfig)
    createApkProcessResTask(apkCreationConfig)
    createProcessJavaResTask(apkCreationConfig, apkCreationConfig.packaging)
    createMergeJniLibFoldersTasks(apkCreationConfig)
    taskFactory.register(StripDebugSymbolsTask.CreationAction(apkCreationConfig))
    createPostCompilationTasks(apkCreationConfig)
    createValidateSigningTask(apkCreationConfig)

    taskFactory.register(SigningConfigWriterTask.CreationAction(apkCreationConfig))
    taskFactory.register(SigningConfigVersionsWriterTask.CreationAction(apkCreationConfig))

    taskFactory.register(AndroidTestDiscoveryTask.CreationAction(apkCreationConfig))

    createPackagingTask(apkCreationConfig)

    return taskContainer.assembleTask
  }

  /**
   * Creates the manifest, asset, and resource tasks for [hostJarConfig], which has Android resources enabled (see
   * [com.android.build.gradle.internal.testsuites.impl.HostJarTestSuiteTaskManager.hasAndroidResources]).
   */
  fun createHostJarTestSuiteResourcesTasks(hostJarConfig: TestSuiteHostJarCreationConfig) {
    // Add a task to process the manifest
    createProcessTestManifestTask(hostJarConfig)

    // Add a task to merge the assets folders
    createMergeTestSuiteAssetsTask(hostJarConfig)

    if (hostJarConfig.buildFeatures.androidResources) {
      createMergeAndLinkResourcesTasks(hostJarConfig)
    }
  }

  /**
   * Merges the assets of the tested variant of [hostJarConfig] with the assets of the runtime classpath of the host jar sources of the test
   * suite.
   */
  private fun createMergeTestSuiteAssetsTask(hostJarConfig: TestSuiteHostJarCreationConfig) {
    val testedVariant = hostJarConfig.mainVariant
    val testedArtifacts = testedVariant.artifacts
    val artifacts = hostJarConfig.artifacts

    artifacts.copy(InternalArtifactType.SHADER_ASSETS, testedArtifacts)
    artifacts.copy(InternalArtifactType.MERGED_ML_MODELS, testedArtifacts)
    hostJarConfig.taskContainer.assetGenTask.dependsOn(testedVariant.taskContainer.assetGenTask)

    createMergeAssetsTask(hostJarConfig, includeDependencies = true)
  }

  /**
   * Merges the resources of the tested variant of [hostJarConfig] with the resources of the runtime classpath of the host jar sources of
   * the test suite, and links them.
   */
  private fun createMergeAndLinkResourcesTasks(hostJarConfig: TestSuiteHostJarCreationConfig) {
    val testedVariant = hostJarConfig.mainVariant
    val testedArtifacts = testedVariant.artifacts
    val artifacts = hostJarConfig.artifacts

    // Reuse the intermediates of the tested variant that do not depend on its dependencies.
    artifacts.copy(InternalArtifactType.RENDERSCRIPT_GENERATED_RES, testedArtifacts)
    artifacts.copy(InternalArtifactType.GENERATED_RES, testedArtifacts)
    artifacts.copy(InternalArtifactType.GENERATED_LOCALE_CONFIG, testedArtifacts)
    artifacts.copy(InternalArtifactType.ANDROID_RES_SOURCE_SET_PATH_MAP, testedArtifacts)
    artifacts.copy(InternalArtifactType.LOCAL_ONLY_SYMBOL_LIST, testedArtifacts)
    artifacts.copy(InternalArtifactType.COMPILED_NAVIGATION_RES, testedArtifacts)
    hostJarConfig.taskContainer.resourceGenTask.dependsOn(testedVariant.taskContainer.resourceGenTask)

    createCheckAarMetadataTask(hostJarConfig)

    basicCreateMergeResourcesTask(
      hostJarConfig,
      MergeType.MERGE,
      includeDependencies = true,
      processResources = true,
      alsoOutputNotCompiledResources = false,
      flags = emptySet(),
      taskProviderCallback = null,
    )

    taskFactory.register(
      LinkApplicationAndroidResourcesTask.CreationAction(
        creationConfig = hostJarConfig,
        generateLegacyMultidexMainDexProguardRules = false,
        sourceArtifactType = MergeType.MERGE,
        baseName = hostJarConfig.services.projectInfo.getProjectBaseName(),
        isLibrary = false,
      )
    )
  }

  fun createTestSuiteProcessTestManifestTask(config: TestComponentCreationConfig) {
    createProcessTestManifestTask(config)
  }

  fun createAnchorTasksForSuite(creationConfig: ComponentCreationConfig) {
    createAnchorTasks(creationConfig)
  }

  fun createAssembleTaskForSuite(creationConfig: ComponentCreationConfig) {
    createAssembleTask(creationConfig)
  }

  // Packages the Java resources of the suite's subproject and external library runtime dependencies into its test APK.
  // TestSuiteApkCreationConfig.variantDependencies subtracts those a tested application APK already packages.
  override val javaResMergingScopes: Set<InternalScopedArtifacts.InternalScope> =
    setOf(InternalScopedArtifacts.InternalScope.SUB_PROJECTS, InternalScopedArtifacts.InternalScope.EXTERNAL_LIBS)

  fun createTasks(creationConfig: TestSuiteCreationConfig) {
    val isHostSuite = creationConfig.sourceContainers.any { it.source is TestSuiteSourceSet.HostJar }
    val collectsHostCoverage = isHostSuite && creationConfig.codeCoverageEnabled
    // The screenshot test engine renders Compose previews with rewritten copies of the tested classes, so the coverage report needs the
    // classes that the JaCoCo agent instrumented (see TestSuiteTestTask.configureCoverageOfRenderedPreviews).
    val rendersPreviews = SCREENSHOT_TEST_ENGINE_ID in creationConfig.junitEngineSpec.includeEngines
    if (collectsHostCoverage) {
      if (!project.plugins.hasPlugin(JacocoPlugin::class.java)) {
        project.pluginManager.apply(JacocoPlugin::class.java)
        project.extensions.findByType(JacocoPluginExtension::class.java)?.toolVersion = JacocoOptions.DEFAULT_VERSION
      }
    }
    // Capture eagerly at registration time (before BasePlugin runs configureJacocoTransforms, which resets
    // JacocoPluginExtension.toolVersion)
    // so TestSuiteTestTask matches HostTestTaskManager and JACOCO_CLASSPATH publication.
    val suiteJacocoVersion = if (creationConfig.codeCoverageEnabled) getTestSuiteJacocoVersion(project, creationConfig) else null

    // first create all tasks related to processing the source folders.
    val allSourcesProcessingTasks =
      creationConfig.sourceContainers.mapNotNull { testSuiteSourceContainer ->
        testSuiteSourceContainer.createTasks(
          testSuiteTaskManager = this,
          taskCreationServices = creationConfig.services,
          creationConfig = creationConfig,
        )
      }
    val connectedCheckSerials: Provider<List<String>> =
      taskFactory.named(globalConfig.taskNames.connectedCheck).flatMap { test -> (test as DeviceSerialTestTask).serialValues }

    val tasks = mutableListOf(Pair("test", false))
    if (creationConfig.requiresUpdateTask.get()) {
      tasks.add(Pair("update", true))
    }

    val managedDevicesByTarget =
      creationConfig.targets.values
        .filter { it.enabled }
        .associateWith { creationConfig.global.androidTestOptions.managedDevices.resolveTargetDevices(it.targetDevices) }
    // The "test" task of each target, which runs after the "update" task of the same target when both run: the update task writes the
    // reference data that the test task reads.
    val testTasksByTarget = mutableMapOf<TestSuiteTargetCreationConfig, TaskProvider<out Task>>()
    tasks.forEach { (verb, isUpdate) ->
      managedDevicesByTarget.forEach { (target, targetManagedDevices) ->
        val taskName =
          computeTaskName(
            creationConfig.testedVariant.name,
            verb,
            "${creationConfig.name.capitalizeFirstChar()}${target.uniqueName.capitalizeFirstChar()}TestSuite",
          )
        val testSuiteTestTask =
          taskFactory.register(
            TestSuiteTestTask.CreationAction(
              creationConfig,
              target,
              taskName,
              targetManagedDevices,
              connectedCheckSerials,
              isUpdate,
              jacocoVersion = if (isUpdate) null else suiteJacocoVersion,
            )
          )
        if (isUpdate) {
          testTasksByTarget[target]?.configure { testTask ->
            // Ordering only (not dependsOn): satisfies Gradle's implicit dependency check when both update and test run in the same build.
            @Suppress("GradlePerformance") testTask.mustRunAfter(testSuiteTestTask)
          }
        } else {
          testTasksByTarget[target] = testSuiteTestTask
        }
        // Only the test tasks of a host suite with code coverage run with the JaCoCo agent: the update tasks collect no coverage.
        TestSuiteTestTask.configureJacocoAgent(project, testSuiteTestTask, collectsHostCoverage = collectsHostCoverage && !isUpdate)
        if (collectsHostCoverage && !isUpdate && rendersPreviews) {
          TestSuiteTestTask.configureCoverageOfRenderedPreviews(
            project,
            testSuiteTestTask,
            project.layout.buildDirectory.dir(
              "$TEST_SUITE_COVERAGE_CLASS_DUMP_DIR/${creationConfig.name}/${creationConfig.testedVariant.name}/${target.name}"
            ),
          )
        }
        val context =
          object : TestTaskContext {
            override val targetName: String
              get() = target.name

            override val isUpdateTask: Boolean
              get() = isUpdate

            override val suiteName: String
              get() = creationConfig.name

            override val targetedVariant: String
              get() = creationConfig.testedVariant.name

            override val targetedDevices: Collection<String>
              get() = target.targetDevices

            override fun toString(): String {
              return super.toString() +
                "targetName:$targetName, isUpdateTask:$isUpdateTask, suiteName:$suiteName," +
                " targetedVariant:$targetedVariant, " +
                "devices = ${targetedDevices.joinToString(separator = ":")}"
            }
          }
        creationConfig.runTestTaskConfigurationActions(context, testSuiteTestTask)

        // add sources processing dependencies
        allSourcesProcessingTasks.forEach { sourceProcessingTask -> testSuiteTestTask.dependsOn(sourceProcessingTask) }

        // Adds GMD Setup task dependency.
        targetManagedDevices.forEach { testSuiteTestTask.dependsOn(setupTaskName(it)) }
      }
    }
  }

  private fun createNavigationProcessingTasks(creationConfig: ComponentCreationConfig) {
    taskFactory.register(ProcessNavigationXmlTask.LibraryCreationAction(creationConfig))
    taskFactory.register(CompileNavigationXmlTask.CreationAction(creationConfig))
  }
}

private const val TEST_SUITE_COVERAGE_CLASS_DUMP_DIR = "intermediates/test_suite_coverage_class_dump"
