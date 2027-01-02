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

package com.android.build.gradle.internal.coverage

import com.android.build.gradle.internal.coverage.renderer.CodeCoverageReportOrchestrator
import com.android.build.gradle.internal.coverage.report.ReportType
import com.android.tools.coverage.reporter.CoverageData
import com.android.tools.coverage.reporter.CoverageXmlMerger
import java.io.File
import java.nio.file.Files
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters

interface TestSuiteCoverageWorkParameters : WorkParameters {
  val coverageFiles: ConfigurableFileCollection
  val reportDir: DirectoryProperty
  val classFolders: ConfigurableFileCollection

  /** Directories where the JaCoCo agent dumped the classes that it instrumented, if any (see [selectClassFilesFromDump]). */
  val classDumpDirs: ConfigurableFileCollection
  val sourceFolders: ConfigurableFileCollection
  val reportName: Property<String>

  val projectName: Property<String>
  val variantName: Property<String>
  val testSuiteName: Property<String>
  val rootProjectName: Property<String>
  val rootProjectDir: DirectoryProperty
}

abstract class TestSuiteCoverageWorkAction : WorkAction<TestSuiteCoverageWorkParameters> {
  override fun execute() {
    execute(Logging.getLogger(TestSuiteCoverageWorkAction::class.java))
  }

  internal fun execute(logger: Logger) {
    val reportDir = parameters.reportDir.asFile.orNull
    try {
      val coverageFiles = parameters.coverageFiles.files
      // With android.experimental.androidTest.coverage.useOnDeviceAgent, device tests write the agent's .pb files instead of JaCoCo's
      // execution data.
      val warnings = LinkedHashSet<String>()
      val jacocoFiles = filterValidJacocoCoverageFiles(coverageFiles.filter { it.extension != "pb" }, warnings::add)
      warnings.forEach(logger::warn)
      val onDeviceRuns = findOnDeviceCoverageFiles(coverageFiles.filter { it.extension == "pb" }.map { it.parentFile }.distinct())
      val onDeviceCoverage =
        if (onDeviceRuns.isEmpty()) {
          null
        } else {
          val testSuiteName = parameters.testSuiteName.get()
          readOnDeviceCoverage(onDeviceRuns) { run, e ->
            logger.warn("Unable to generate the on-device coverage report of '$testSuiteName' from ${run.metadata.parent}", e)
          }
        }
      if (jacocoFiles.isNotEmpty() || onDeviceCoverage != null) {
        val xmlReportFileName = "report"
        if (onDeviceCoverage == null) {
          generateReport(
            coverageFiles = jacocoFiles,
            reportDir = parameters.reportDir.asFile.get(),
            classFolders = parameters.classFolders.files,
            sourceFolders = parameters.sourceFolders.files,
            tabWidth = 4,
            reportName = parameters.reportName.get(),
            logger = logger,
            reportTypes = listOf(ReportType.XML),
            xmlReportName = xmlReportFileName,
            classDumpDirs = parameters.classDumpDirs.files,
          )
        } else {
          writeOnDeviceXmlReport(jacocoFiles, onDeviceCoverage, File(parameters.reportDir.asFile.get(), "${xmlReportFileName}.xml"), logger)
        }

        val xmlFile = File(parameters.reportDir.asFile.get(), "${xmlReportFileName}.xml")
        val rootDir = parameters.rootProjectDir.get().asFile

        val successfulReportGeneration =
          CodeCoverageReportOrchestrator.orchestrate(
            inputDirectories = listOf(parameters.reportDir.asFile.get()),
            htmlReportDir = parameters.reportDir,
            rootProjectName = parameters.rootProjectName.get(),
            rootProjectDir = rootDir,
            modulePathOverride = parameters.projectName.get(),
            variantNameOverride = parameters.variantName.get(),
            testSuiteNameOverride = parameters.testSuiteName.get(),
            sourcePaths = parameters.sourceFolders.files.map { it.relativeToOrNull(rootDir)?.path ?: it.path },
          )

        if (successfulReportGeneration) {
          val reportLocation = parameters.reportDir.locationOnly.get().file("index.html").asFile.toURI()
          logger.lifecycle("View coverage report at $reportLocation")
        } else {
          logger.warn("No code coverage data was found for test suite '${parameters.testSuiteName.get()}', skipping report generation.")
        }
      } else {
        deleteDirectoryIfEmpty(reportDir)
      }
    } catch (e: Exception) {
      deleteDirectoryIfEmpty(reportDir)
      logger.warn("Unable to generate coverage report in $reportDir", e)
    }
  }

  /**
   * Writes the XML report of [onDeviceCoverage] into [xmlFile]. JaCoCo's execution data is about the class files and the agent's data about
   * the DEX code, so the two can't be combined: a suite with host and device tests gets the XML report of each merged, which keeps the
   * better covered of the two for each method and line.
   */
  private fun writeOnDeviceXmlReport(jacocoFiles: List<File>, onDeviceCoverage: CoverageData, xmlFile: File, logger: Logger) {
    xmlFile.parentFile?.mkdirs()
    val reportName = parameters.reportName.get()
    val sourceFolders = parameters.sourceFolders.files
    val classFolders = parameters.classFolders.files
    val projectClasses = findProjectClasses(classFolders)
    val generatedCode = findGeneratedCode(classFolders)
    if (jacocoFiles.isEmpty()) {
      generateOnTheFlyXml(onDeviceCoverage, xmlFile, reportName, sourceFolders, projectClasses, generatedCode)
      return
    }
    val reportsDir = Files.createTempDirectory("coverage").toFile()
    try {
      generateReport(
        coverageFiles = jacocoFiles,
        reportDir = reportsDir,
        classFolders = classFolders,
        sourceFolders = sourceFolders,
        tabWidth = 4,
        reportName = reportName,
        logger = logger,
        reportTypes = listOf(ReportType.XML),
        xmlReportName = "jacoco",
        classDumpDirs = parameters.classDumpDirs.files,
      )
      val onDeviceReport = File(reportsDir, "on-device.xml")
      generateOnTheFlyXml(onDeviceCoverage, onDeviceReport, reportName, sourceFolders, projectClasses, generatedCode)
      CoverageXmlMerger().merge(listOf(File(reportsDir, "jacoco.xml"), onDeviceReport), reportName, xmlFile)
    } finally {
      reportsDir.deleteRecursively()
    }
  }
}

// Keep in sync with nonDebuggableCoverageWarning in
// com.android.tools.androidtest.testengine.collector.AndroidTestCoverageCollector.kt.
internal const val NON_DEBUGGABLE_COVERAGE_WARNING_PREFIX = "Cannot collect code coverage because tested package "

// JaCoCo ExecutionDataWriter header: 1-byte BLOCK_HEADER (0x01), 2-byte MAGIC_NUMBER (0xC0C0), 2-byte FORMAT_VERSION.
private const val JACOCO_HEADER_SIZE = 5L
private const val JACOCO_BLOCK_HEADER: Byte = 0x01
private const val JACOCO_MAGIC_BYTE: Byte = 0xC0.toByte()
private val RUN_AS_NOT_DEBUGGABLE_REGEX =
  Regex("""run-as:\s*(?:package not debuggable:\s*(\S+)|package '([^']+)' is not debuggable)""", RegexOption.IGNORE_CASE)

/**
 * Validates JaCoCo execution data files (`.ec` / `.exec`), deleting corrupt or `run-as` error files and returning only valid files.
 *
 * Empty (0-byte) `.exec` files written by the host JVM JaCoCo agent when no classes executed are accepted by `ExecFileLoader`, whereas any
 * non-empty file must begin with the 5-byte JaCoCo execution data header.
 */
internal fun filterValidJacocoCoverageFiles(
  files: Collection<File>,
  onWarning: (String) -> Unit,
  deleteInvalidFiles: Boolean = true,
): List<File> {
  val valid = mutableListOf<File>()
  for (file in files) {
    if (!file.isFile) continue
    if (isValidOrEmptyJacocoExecFile(file)) {
      valid += file
      continue
    }
    val snippet = runCatching { file.inputStream().use { String(it.readNBytes(256), Charsets.UTF_8) } }.getOrDefault("")
    val match = RUN_AS_NOT_DEBUGGABLE_REGEX.find(snippet)
    val pkg = match?.groupValues?.get(1)?.ifEmpty { match.groupValues[2] }
    if (!pkg.isNullOrEmpty()) {
      onWarning("${NON_DEBUGGABLE_COVERAGE_WARNING_PREFIX}'$pkg' is not debuggable.")
    } else {
      onWarning("Ignoring invalid JaCoCo coverage file: ${file.absolutePath}")
    }
    if (deleteInvalidFiles) {
      file.delete()
    }
  }
  return valid
}

private fun isValidOrEmptyJacocoExecFile(file: File): Boolean {
  val length = file.length()
  if (length == 0L) return true
  if (length < JACOCO_HEADER_SIZE) return false
  return runCatching {
      file.inputStream().use { input ->
        val header = ByteArray(3)
        input.readNBytes(header, 0, header.size) == header.size &&
          header[0] == JACOCO_BLOCK_HEADER &&
          header[1] == JACOCO_MAGIC_BYTE &&
          header[2] == JACOCO_MAGIC_BYTE
      }
    }
    .getOrDefault(false)
}

private fun deleteDirectoryIfEmpty(directory: File?) {
  if (directory != null && directory.isDirectory && directory.listFiles().isNullOrEmpty()) {
    directory.delete()
  }
}
