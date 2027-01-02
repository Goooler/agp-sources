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

import com.android.build.gradle.internal.coverage.JacocoConfigurations
import com.android.build.gradle.internal.tasks.BuildAnalyzer
import com.android.build.gradle.internal.tasks.NonIncrementalGlobalTask
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationAction
import com.android.build.gradle.internal.tasks.factory.TaskFactory
import com.android.build.gradle.internal.utils.fromDisallowChanges
import com.android.build.gradle.internal.utils.setDisallowChanges
import com.android.buildanalyzer.common.TaskCategory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault

/**
 * Stages the resolved JaCoCo Ant classpath jars for a single [jacocoVersion] alongside a [JACOCO_VERSION_FILE_NAME] marker file, so
 * downstream coverage report consumers can bucket modules by JaCoCo version in isolated classloaders while remaining compatible with
 * Configuration Cache and Isolated Projects.
 *
 * Registered lazily at most once per `(project, jacocoVersion)` and only executed when a consumer actually requests coverage for a suite
 * using that version.
 */
@DisableCachingByDefault(because = "Hardlinks or copies local JaCoCo jars; faster than a build cache round trip")
@BuildAnalyzer(primaryTaskCategory = TaskCategory.TEST)
abstract class CollectJacocoClasspathTask : NonIncrementalGlobalTask() {

  @get:Input abstract val jacocoVersion: Property<String>

  @get:Classpath abstract val jacocoAntClasspath: ConfigurableFileCollection

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  override fun doTaskAction() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
    outDir.resolve(JACOCO_VERSION_FILE_NAME).writeText(jacocoVersion.get())

    val usedNames = hashSetOf(JACOCO_VERSION_FILE_NAME)
    for (jar in jacocoAntClasspath.files.filter { it.isFile }.sortedWith(compareBy({ it.name }, { it.invariantSeparatorsPath }))) {
      var targetName = jar.name
      var index = 1
      while (!usedNames.add(targetName)) {
        targetName =
          if (jar.extension.isEmpty()) {
            "${jar.nameWithoutExtension}_${index++}"
          } else {
            "${jar.nameWithoutExtension}_${index++}.${jar.extension}"
          }
      }
      val dest = outDir.resolve(targetName)
      try {
        Files.createLink(dest.toPath(), jar.toPath())
      } catch (_: IOException) {
        jar.copyTo(dest, overwrite = true)
      } catch (_: UnsupportedOperationException) {
        jar.copyTo(dest, overwrite = true)
      }
    }
  }

  class CreationAction(private val jacocoVersion: String) : GlobalTaskCreationAction<CollectJacocoClasspathTask>() {

    override val name: String = taskNameForVersion(jacocoVersion)

    override val type: Class<CollectJacocoClasspathTask> = CollectJacocoClasspathTask::class.java

    override fun configure(task: CollectJacocoClasspathTask) {
      super.configure(task)
      task.jacocoVersion.setDisallowChanges(jacocoVersion)
      val configuration = JacocoConfigurations.getJacocoAntTaskConfigurationForVersion(task.project, jacocoVersion)
      task.jacocoAntClasspath.fromDisallowChanges(configuration)
      task.outputDir.setDisallowChanges(
        task.project.layout.buildDirectory.dir("intermediates/jacoco_ant_classpath/${sanitizeVersion(jacocoVersion)}")
      )
    }
  }

  companion object {
    const val JACOCO_VERSION_FILE_NAME = "jacoco-version.txt"

    fun sanitizeVersion(version: String): String = JacocoConfigurations.sanitizeVersion(version)

    fun taskNameForVersion(version: String): String = "collectJacocoAntClasspath${sanitizeVersion(version)}"

    fun registerOrGet(project: Project, taskFactory: TaskFactory, jacocoVersion: String): TaskProvider<CollectJacocoClasspathTask> {
      val taskName = taskNameForVersion(jacocoVersion)
      return if (taskName in project.tasks.names) {
        project.tasks.named(taskName, CollectJacocoClasspathTask::class.java)
      } else {
        taskFactory.register(CreationAction(jacocoVersion))
      }
    }

    /** Reads [JACOCO_VERSION_FILE_NAME] and all jar files from a staged classpath directory. */
    fun readClasspathDirectory(directory: File): Pair<String, List<File>>? {
      if (!directory.isDirectory) return null
      val versionFile = directory.resolve(JACOCO_VERSION_FILE_NAME)
      if (!versionFile.isFile) return null
      val version = versionFile.readText().trim().takeIf { it.isNotEmpty() } ?: return null
      val jars =
        directory.listFiles()?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }?.sortedBy { it.name }.orEmpty()
      return version to jars
    }
  }
}
