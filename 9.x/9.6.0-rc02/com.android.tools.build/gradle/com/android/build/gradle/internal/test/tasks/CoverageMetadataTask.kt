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

package com.android.build.gradle.internal.test.tasks

import com.android.build.gradle.internal.coverage.tasks.TestReportCreationConfig
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.tasks.BuildAnalyzer
import com.android.build.gradle.internal.tasks.NonIncrementalTask
import com.android.build.gradle.internal.tasks.factory.VariantTaskCreationAction
import com.android.build.gradle.internal.utils.setDisallowChanges
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_MODULE_KEY
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_VARIANT_KEY
import com.android.buildanalyzer.common.TaskCategory
import java.io.File
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault

/**
 * Writes what the consumers that compute the code coverage of a variant need to know about it, besides its classes
 * ([InternalArtifactType.COVERAGE_CLASSES]) and the coverage data of its test tasks: its module, its name, and its source directories,
 * relative to the root project. The file is published with the classes (see TestSuitePublishing.kt).
 *
 * The source files themselves aren't published. The coverage reports read them in place, as they do from the source directories that
 * [TestResultsCollectionTask] records in its coverage reports.
 */
@DisableCachingByDefault(because = "Writes a small file, faster than a round trip to the build cache")
@BuildAnalyzer(primaryTaskCategory = TaskCategory.TEST)
abstract class CoverageMetadataTask : NonIncrementalTask() {

  @get:Input abstract override val projectPath: Property<String>

  @get:Input abstract val testedVariantName: Property<String>

  /**
   * The source directories of the variant as the task writes them: their paths relative to the root project, with `/` as the separator.
   *
   * The output only depends on where the directories are, so the task tracks their paths rather than the files in them: it runs again when
   * a directory is added, removed or moved, and not when a source file changes.
   */
  @get:Input abstract val sourceDirectories: ListProperty<String>

  @get:OutputFile abstract val outputFile: RegularFileProperty

  override fun doTaskAction() {
    val lines =
      listOf("$TEST_SUITE_METADATA_MODULE_KEY=${projectPath.get()}", "$TEST_SUITE_METADATA_VARIANT_KEY=${testedVariantName.get()}") +
        sourceDirectories.get().distinct().map { "$SOURCE_DIRECTORY_KEY=$it" }
    outputFile.get().asFile.writeText(lines.joinToString("\n"))
  }

  class CreationAction(creationConfig: TestReportCreationConfig) :
    VariantTaskCreationAction<CoverageMetadataTask, TestReportCreationConfig>(creationConfig) {

    override val name = computeTaskName("write", "CoverageMetadata")

    override val type = CoverageMetadataTask::class.java

    override fun handleProvider(taskProvider: TaskProvider<CoverageMetadataTask>) {
      super.handleProvider(taskProvider)
      creationConfig.artifacts
        .setInitialProvider(taskProvider, CoverageMetadataTask::outputFile)
        .withName(COVERAGE_METADATA_FILE_NAME)
        .on(InternalArtifactType.COVERAGE_METADATA)
    }

    override fun configure(task: CoverageMetadataTask) {
      super.configure(task)
      task.testedVariantName.setDisallowChanges(creationConfig.name)
      val rootDir = task.project.rootDir
      // The providers of the directories carry the tasks that generate sources, and can only be read once those tasks have run: the task
      // depends on them, as the classes that are published with its file do.
      creationConfig.java { javaSources -> task.sourceDirectories.addAll(javaSources.all.map { relativePaths(it, rootDir) }) }
      creationConfig.kotlin { kotlinSources -> task.sourceDirectories.addAll(kotlinSources.all.map { relativePaths(it, rootDir) }) }
      task.sourceDirectories.disallowChanges()
    }
  }

  companion object {
    const val COVERAGE_METADATA_FILE_NAME = "coverage-metadata.txt"

    /** The key of each source directory of the variant, relative to the root project. The file has one line per directory. */
    const val SOURCE_DIRECTORY_KEY = "sourceDirectory"

    /**
     * The paths of [directories] relative to [rootDir], with `/` as the separator on every platform, falling back to the absolute path when
     * a directory has a different root than [rootDir] (for example on another drive on Windows).
     */
    internal fun relativePaths(directories: Collection<Directory>, rootDir: File): List<String> = directories.map {
      it.asFile.relativeToOrNull(rootDir)?.invariantSeparatorsPath ?: it.asFile.invariantSeparatorsPath
    }
  }
}
