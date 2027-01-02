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
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.TreeMap
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault

/**
 * Writes what the consumers that compute the code coverage of a variant need to know about it, besides its classes
 * ([InternalArtifactType.COVERAGE_CLASSES]) and the coverage data of its test tasks: its module, its name, its source directories relative
 * to the root project, and a content fingerprint of its source files. The file is published with the classes (see TestSuitePublishing.kt).
 *
 * The source files themselves aren't published. The coverage reports read them in place, and the fingerprint ensures cacheable downstream
 * report tasks (such as [TestReportTask]) invalidate when source files change without altering compiled bytecode (for example, inline
 * comment or formatting edits).
 */
@DisableCachingByDefault(because = "Writes a small file, faster than a round trip to the build cache")
@BuildAnalyzer(primaryTaskCategory = TaskCategory.TEST)
abstract class CoverageMetadataTask : NonIncrementalTask() {

  @get:Input abstract override val projectPath: Property<String>

  @get:Input abstract val testedVariantName: Property<String>

  /** The source directories of the variant as the task writes them: their paths relative to the root project, with `/` as the separator. */
  @get:Input abstract val sourceDirectories: ListProperty<String>

  /**
   * The source files of the variant, fingerprinted into [outputFile] so downstream cacheable report tasks invalidate when source contents
   * change without changing bytecode.
   *
   * Uses [PathSensitivity.ABSOLUTE] so moving an unchanged file between two already-registered source roots of the same variant (e.g.
   * `src/main/java` to `src/debug/java`) invalidates this task. Because this task is `@DisableCachingByDefault`, its input paths do not
   * enter a build-cache key, while the emitted `sourcesFingerprint` uses root-relative keys to keep downstream consumers relocatable.
   */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  abstract val sourceFiles: ListProperty<Provider<List<ConfigurableFileTree>>>

  /** Root directory of the build, used to produce workspace-relocatable relative keys when fingerprinting [sourceFiles]. */
  @get:Internal abstract val rootProjectDir: DirectoryProperty

  @get:OutputFile abstract val outputFile: RegularFileProperty

  override fun doTaskAction() {
    val rootDir = rootProjectDir.orNull?.asFile
    val trees = sourceFiles.orNull.orEmpty().flatMap { it.get() }
    val fingerprint = computeSourcesFingerprint(trees, rootDir)
    val lines =
      listOf("$TEST_SUITE_METADATA_MODULE_KEY=${projectPath.get()}", "$TEST_SUITE_METADATA_VARIANT_KEY=${testedVariantName.get()}") +
        sourceDirectories.get().distinct().map { "$SOURCE_DIRECTORY_KEY=$it" } +
        "$SOURCES_FINGERPRINT_KEY=$fingerprint"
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
      val rootDir = creationConfig.services.projectInfo.rootDir
      task.rootProjectDir.set(rootDir)
      task.rootProjectDir.disallowChanges()
      // The providers of the directories carry the tasks that generate sources, and can only be read once those tasks have run: the task
      // depends on them, as the classes that are published with its file do.
      creationConfig.java { javaSources ->
        task.sourceDirectories.addAll(javaSources.all.map { relativePaths(it, rootDir) })
        task.sourceFiles.addAll(javaSources.getAsFileTrees())
      }
      creationConfig.kotlin { kotlinSources ->
        task.sourceDirectories.addAll(kotlinSources.all.map { relativePaths(it, rootDir) })
        task.sourceFiles.addAll(kotlinSources.getAsFileTrees())
      }
      task.sourceDirectories.disallowChanges()
      task.sourceFiles.disallowChanges()
    }
  }

  companion object {
    const val COVERAGE_METADATA_FILE_NAME = "coverage-metadata.txt"

    /** The key of each source directory of the variant, relative to the root project. The file has one line per directory. */
    const val SOURCE_DIRECTORY_KEY = "sourceDirectory"

    /** The key for the SHA-256 fingerprint of the variant's source files. */
    const val SOURCES_FINGERPRINT_KEY = "sourcesFingerprint"

    /** Parsed contents of [COVERAGE_METADATA_FILE_NAME]. */
    data class CoverageVariantMetadata(
      val modulePath: String,
      val testedVariantName: String,
      val sourceDirectories: List<String>,
    )

    fun parseMetadataFile(metadataFile: File): CoverageVariantMetadata? {
      if (!metadataFile.isFile) return null
      var modulePath: String? = null
      var testedVariantName: String? = null
      val sourceDirectories = mutableListOf<String>()
      for (line in metadataFile.readLines()) {
        val parts = line.split("=", limit = 2)
        if (parts.size != 2) continue
        val key = parts[0].trim()
        val value = parts[1].trim()
        when (key) {
          TEST_SUITE_METADATA_MODULE_KEY -> modulePath = value
          TEST_SUITE_METADATA_VARIANT_KEY -> testedVariantName = value
          SOURCE_DIRECTORY_KEY -> if (value.isNotEmpty()) sourceDirectories.add(value)
        }
      }
      val mod = modulePath?.takeIf { it.isNotEmpty() } ?: return null
      val variant = testedVariantName?.takeIf { it.isNotEmpty() } ?: return null
      return CoverageVariantMetadata(mod, variant, sourceDirectories)
    }

    /**
     * Computes a deterministic, workspace-relocatable SHA-256 fingerprint over all files in [sourceTrees].
     *
     * Entries are keyed by `(rootRelativeSourceDir, relativeFilePath)` and sorted lexicographically so the digest is independent of
     * filesystem traversal order, duplicate source-root registrations, and absolute checkout paths.
     */
    internal fun computeSourcesFingerprint(sourceTrees: Collection<ConfigurableFileTree>, rootDir: File?): String {
      val filesByKey = TreeMap<String, File>()
      for (tree in sourceTrees) {
        val dir = tree.dir
        if (!dir.isDirectory) continue
        val dirKey = if (rootDir != null) relativePath(dir, rootDir) else dir.invariantSeparatorsPath
        tree.visit { details ->
          if (!details.isDirectory) {
            filesByKey.putIfAbsent("$dirKey\u0000${details.relativePath.pathString}", details.file)
          }
        }
      }

      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(8192)
      for ((key, file) in filesByKey) {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(keyBytes.size).array())
        digest.update(keyBytes)
        digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(file.length()).array())
        file.inputStream().use { input ->
          while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
          }
        }
      }
      return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    /**
     * The paths of [directories] relative to [rootDir], with `/` as the separator on every platform, falling back to the absolute path when
     * a directory has a different root than [rootDir] (for example on another drive on Windows).
     */
    internal fun relativePaths(directories: Collection<Directory>, rootDir: File): List<String> = directories.map {
      relativePath(it.asFile, rootDir)
    }

    private fun relativePath(file: File, rootDir: File): String =
      file.relativeToOrNull(rootDir)?.invariantSeparatorsPath ?: file.invariantSeparatorsPath
  }
}
