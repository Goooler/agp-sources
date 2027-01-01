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

package com.android.build.gradle.internal.test.tasks

import com.android.build.api.variant.impl.capitalizeFirstChar
import com.android.build.gradle.internal.component.ComponentCreationConfig
import com.android.build.gradle.internal.coverage.OnDeviceCoverageFiles
import com.android.build.gradle.internal.coverage.filterValidJacocoCoverageFiles
import com.android.build.gradle.internal.coverage.findGeneratedCode
import com.android.build.gradle.internal.coverage.findOnDeviceCoverageFiles
import com.android.build.gradle.internal.coverage.findProjectClasses
import com.android.build.gradle.internal.coverage.generateOnTheFlyXml
import com.android.build.gradle.internal.coverage.generateReport
import com.android.build.gradle.internal.coverage.readOnDeviceCoverage
import com.android.build.gradle.internal.coverage.renderer.CodeCoverageReportOrchestrator
import com.android.build.gradle.internal.coverage.report.ReportType
import com.android.build.gradle.internal.dependency.AndroidAttributes
import com.android.build.gradle.internal.publishing.ALL_TEST_SUITES
import com.android.build.gradle.internal.publishing.AndroidArtifacts
import com.android.build.gradle.internal.publishing.TEST_SUITE_ATTRIBUTE
import com.android.build.gradle.internal.publishing.filterByTestSuites
import com.android.build.gradle.internal.publishing.localCoverageClasses
import com.android.build.gradle.internal.publishing.registerTestSuiteAttributeRules
import com.android.build.gradle.internal.publishing.testCoverageDataByTestSuite
import com.android.build.gradle.internal.publishing.testResultsByTestSuite
import com.android.build.gradle.internal.scope.ArtifactBuiltBy
import com.android.build.gradle.internal.tasks.BuildAnalyzer
import com.android.build.gradle.internal.tasks.NonIncrementalGlobalTask
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationAction
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationConfig
import com.android.build.gradle.internal.test.report.XMLReportAggregator
import com.android.build.gradle.internal.test.report.markdownReportFailureLine
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.tasks.TestSuiteTestTask
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_FILE
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_MODULE_KEY
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_SUITE_KEY
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_VARIANT_KEY
import com.android.buildanalyzer.common.TaskCategory
import com.android.tools.coverage.reporter.CoverageData
import com.android.tools.coverage.reporter.CoverageDataMerger
import com.android.tools.coverage.reporter.CoverageXmlMerger
import com.android.utils.XmlUtils
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.plugins.JavaBasePlugin
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.VerificationException
import org.gradle.internal.logging.ConsoleRenderer
import org.gradle.workers.ClassLoaderWorkerSpec
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.w3c.dom.Node

@CacheableTask
@BuildAnalyzer(primaryTaskCategory = TaskCategory.TEST)
abstract class TestReportTask : NonIncrementalGlobalTask() {

  @get:Input abstract val rootProjectName: Property<String>

  /** Directories containing JUnit XML results (and optional `attachments/`), directly from test tasks or project dependencies. */
  @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val testResults: ConfigurableFileCollection

  @get:OutputDirectory abstract val testReport: DirectoryProperty

  /** Raw coverage data directories (each with `metadata.txt` + `.exec`/`.ec` and/or on-device `.pb` files). */
  @get:InputFiles @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) abstract val coverageData: ConfigurableFileCollection

  /** Local variants' paired `(classes directory, coverage-metadata.txt)` inputs. */
  @get:Nested @get:Optional abstract val localCoverageVariants: ListProperty<LocalCoverageVariant>

  /** Dependency variants' paired `(classes directory, coverage-metadata.txt)` inputs resolved from `COVERAGE_CLASSES`. */
  @get:Nested @get:Optional abstract val dependencyCoverageVariants: SetProperty<ResolvedCoverageVariant>

  /** Directories staged by [CollectJacocoClasspathTask], each holding `jacoco-version.txt` and `org.jacoco.ant` jars. */
  @get:InputFiles @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) abstract val jacocoClasspaths: ConfigurableFileCollection

  @get:OutputDirectory @get:Optional abstract val coverageHtmlReportDir: DirectoryProperty

  @get:Internal abstract val rootProjectDir: RegularFileProperty

  /** Whether to also write the Markdown test report, `report.md`, next to the HTML test report. */
  @get:Input abstract val markdownReportEnabled: Property<Boolean>

  interface LocalCoverageVariant {
    @get:Classpath val classesDirectory: DirectoryProperty

    /**
     * `coverage-metadata.txt` written by [CoverageMetadataTask], which includes `sourcesFingerprint` so Gradle invalidates this cacheable
     * task when covered source files change without changing bytecode.
     */
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) val metadataFile: RegularFileProperty
  }

  data class ResolvedCoverageVariant(
    @get:Classpath val classesDirectory: File,
    /** `coverage-metadata.txt` published with `COVERAGE_CLASSES`, including `sourcesFingerprint` for source-content cache invalidation. */
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) val metadataFile: File,
  )

  /** Registers a local variant's `(classesDirectory, metadataFile)` pair as a coverage input. */
  fun addLocalCoverageVariant(classesDir: Provider<Directory>, metadataFile: Provider<RegularFile>) {
    val localVariant = project.objects.newInstance(LocalCoverageVariant::class.java)
    localVariant.classesDirectory.set(classesDir)
    localVariant.metadataFile.set(metadataFile)
    localCoverageVariants.add(localVariant)
  }

  /**
   * Registers a cross-project `COVERAGE_CLASSES` [ArtifactCollection], pairing each resolved variant's classes directory with its
   * `coverage-metadata.txt` file and wiring producer task dependencies.
   */
  fun addDependencyCoverageClasses(classesCollection: ArtifactCollection) {
    dependencyCoverageVariants.addAll(classesCollection.resolvedArtifacts.map(::pairResolvedCoverageArtifacts))
    // ArtifactCollection.resolvedArtifacts does not propagate producer tasks through ListProperty<@Nested>.
    dependsOn(classesCollection.artifactFiles)
  }

  private data class VariantKey(val modulePath: String, val variantName: String)

  private class MutableSuiteCoverage {
    val jacocoFiles = LinkedHashSet<File>()
    val onDeviceRuns = LinkedHashSet<OnDeviceCoverageFiles>()
    val jacocoVersions = LinkedHashSet<String>()
    var hasMissingJacocoVersion = false
    val dirs = LinkedHashSet<File>()
  }

  private data class VariantClassInfo(
    val classesDir: File,
    val relativeSourceDirs: List<String>,
  )

  override fun doTaskAction() {
    val inputDirectories: List<File> = testResults.files.filter { it.isDirectory }.distinctBy { it.canonicalFile }
    val testReportDir = testReport.get().asFile
    val rootDir = rootProjectDir.get().asFile

    val aggregator = XMLReportAggregator(inputDirectories, rootProjectName.get(), rootDir)
    val markdownReport = aggregator.writeReport(testReportDir, writeMarkdown = markdownReportEnabled.getOrElse(false))

    // --- CODE COVERAGE REPORT GENERATION ---
    try {
      generateCodeCoverageReport(rootDir)
    } catch (e: Exception) {
      logger.warn("Unable to generate code coverage report: ${e.message}", e)
    }

    if (aggregator.getFailedTestCount() > 0) {
      val reportUrl = ConsoleRenderer().asClickableFileUrl(File(testReportDir, "index.html"))
      val message = "There were failing tests. See the report at: $reportUrl"
      throw VerificationException(if (markdownReport != null) "$message\n${markdownReportFailureLine(markdownReport)}" else message)
    }
  }

  private fun generateCodeCoverageReport(rootDir: File) {
    if (!coverageHtmlReportDir.isPresent) return

    val coverageDirs = coverageData.files.filter { it.isDirectory }.distinctBy { it.canonicalFile }
    if (coverageDirs.isEmpty()) {
      logNoCoverageInfo()
      return
    }

    // Group raw coverage data by (modulePath, testedVariantName) -> testSuiteName.
    val coverageByVariant = linkedMapOf<VariantKey, LinkedHashMap<String, MutableSuiteCoverage>>()
    for (dir in coverageDirs) {
      val metadataFile = File(dir, TEST_SUITE_METADATA_FILE)
      val metadata = TestSuiteTestTask.parseCoverageMetadata(metadataFile) ?: continue
      val jacocoFiles = dir.walkTopDown().filter { it.isFile && (it.extension == "ec" || it.extension == "exec") }.toList()
      val onDeviceRuns = findOnDeviceCoverageFiles(listOf(dir))
      if (jacocoFiles.isEmpty() && onDeviceRuns.isEmpty()) continue

      val variantKey = VariantKey(metadata.modulePath, metadata.testedVariantName)
      val suites = coverageByVariant.getOrPut(variantKey) { linkedMapOf() }
      val suite = suites.getOrPut(metadata.testSuiteName) { MutableSuiteCoverage() }
      suite.dirs.add(dir)
      suite.jacocoFiles.addAll(jacocoFiles)
      suite.onDeviceRuns.addAll(onDeviceRuns)
      if (jacocoFiles.isNotEmpty()) {
        val version = metadata.jacocoVersion
        if (version != null) {
          suite.jacocoVersions.add(version)
        } else {
          suite.hasMissingJacocoVersion = true
        }
      }
    }

    if (coverageByVariant.isEmpty()) {
      logNoCoverageInfo()
      return
    }

    // Index classes + source directories by (modulePath, testedVariantName), deduplicated across variants.
    val classesByVariant = linkedMapOf<VariantKey, VariantClassInfo>()
    fun registerVariantClasses(classesDir: File, metadataFile: File) {
      val meta = CoverageMetadataTask.parseMetadataFile(metadataFile) ?: return
      val key = VariantKey(meta.modulePath, meta.testedVariantName)
      classesByVariant.putIfAbsent(key, VariantClassInfo(classesDir, meta.sourceDirectories))
    }
    if (localCoverageVariants.isPresent) {
      for (local in localCoverageVariants.get()) {
        registerVariantClasses(local.classesDirectory.get().asFile, local.metadataFile.get().asFile)
      }
    }
    if (dependencyCoverageVariants.isPresent) {
      for (dep in dependencyCoverageVariants.get()) {
        registerVariantClasses(dep.classesDirectory, dep.metadataFile)
      }
    }

    // Index resolved JaCoCo Ant classpaths by version.
    val jacocoClasspathByVersion = linkedMapOf<String, List<File>>()
    for (dir in jacocoClasspaths.files.filter { it.isDirectory }.distinctBy { it.canonicalFile }) {
      val (version, jars) = CollectJacocoClasspathTask.readClasspathDirectory(dir) ?: continue
      if (jars.isNotEmpty()) {
        jacocoClasspathByVersion.putIfAbsent(version, jars)
      }
    }

    // Validate JaCoCo version consistency per (module, variant) and resolve version bucket before running any workers.
    data class VariantWorkPlan(
      val variantKey: VariantKey,
      val classInfo: VariantClassInfo,
      val suites: Map<String, MutableSuiteCoverage>,
      val jacocoJars: List<File>,
    )

    val workPlans = mutableListOf<VariantWorkPlan>()
    val sortedEntries = coverageByVariant.entries.sortedWith(compareBy({ it.key.modulePath }, { it.key.variantName }))
    for ((variantKey, suites) in sortedEntries) {
      val classInfo = classesByVariant[variantKey]
      if (classInfo == null) {
        logger.info("Skipping coverage for ${variantKey.modulePath} (${variantKey.variantName}): no coverage classes available.")
        continue
      }

      val suitesWithJacoco = suites.filterValues { it.jacocoFiles.isNotEmpty() }
      val resolvedJars: List<File> =
        if (suitesWithJacoco.isNotEmpty()) {
          val hasMissingVersion = suitesWithJacoco.values.any { it.hasMissingJacocoVersion }
          val allVersions = suitesWithJacoco.values.flatMapTo(linkedSetOf()) { it.jacocoVersions }
          if (hasMissingVersion || allVersions.size != 1) {
            logger.warn(
              "Cannot generate coverage report for ${variantKey.modulePath} (variant '${variantKey.variantName}'). " +
                "Please ensure a single Jacoco version is configured."
            )
            continue
          }

          val version = allVersions.single()
          val jars = jacocoClasspathByVersion[version]
          if (jars.isNullOrEmpty()) {
            logger.warn(
              "Cannot generate coverage report for ${variantKey.modulePath} (variant '${variantKey.variantName}'): " +
                "JaCoCo Ant classpath for version '$version' was not resolved."
            )
            continue
          }
          jars
        } else {
          emptyList()
        }

      workPlans.add(VariantWorkPlan(variantKey, classInfo, suites, resolvedJars))
    }

    if (workPlans.isEmpty()) {
      logNoCoverageInfo()
      return
    }

    val xmlTempDir = Files.createTempDirectory("agp-coverage-xml").toFile()
    try {
      for ((index, plan) in workPlans.withIndex()) {
        val variantXmlDir = File(xmlTempDir, String.format(Locale.US, "v%04d", index)).apply { mkdirs() }
        val absoluteSourceFolders =
          plan.classInfo.relativeSourceDirs.map { rel ->
            val f = File(rel)
            if (f.isAbsolute) f else File(rootDir, rel)
          }

        val suiteNames = mutableListOf<String>()
        val suiteDirPaths = mutableListOf<String>()
        for ((suiteName, suiteData) in plan.suites) {
          for (dir in suiteData.dirs) {
            suiteNames.add(suiteName)
            suiteDirPaths.add(dir.absolutePath)
          }
        }

        val queue =
          if (plan.jacocoJars.isNotEmpty()) {
            workerExecutor.classLoaderIsolation { spec: ClassLoaderWorkerSpec -> spec.classpath.from(plan.jacocoJars) }
          } else {
            workerExecutor.noIsolation()
          }

        queue.submit(VariantCoverageXmlWorkAction::class.java) { params ->
          params.reportOutputDir.set(variantXmlDir)
          params.modulePath.set(plan.variantKey.modulePath)
          params.variantName.set(plan.variantKey.variantName)
          params.classFolders.setFrom(plan.classInfo.classesDir)
          params.sourceFolders.setFrom(absoluteSourceFolders)
          params.relativeSourceFolders.set(plan.classInfo.relativeSourceDirs)
          params.coverageDirSuiteNames.set(suiteNames)
          params.coverageDirPaths.set(suiteDirPaths)
        }
      }

      workerExecutor.await()

      val successfulReportGeneration =
        CodeCoverageReportOrchestrator.orchestrate(
          listOf(xmlTempDir),
          coverageHtmlReportDir,
          rootProjectName.get(),
          rootDir,
        )

      if (successfulReportGeneration) {
        val reportLocation = ConsoleRenderer().asClickableFileUrl(File(coverageHtmlReportDir.get().asFile, "index.html"))
        logger.lifecycle("View coverage report at $reportLocation")
      }
    } finally {
      xmlTempDir.deleteRecursively()
    }
  }

  private fun logNoCoverageInfo() {
    logger.info(
      """
      Code coverage report was not generated.
      To enable code coverage, please set `enableUnitTestCoverage = true` and/or `enableAndroidTestCoverage = true` in the relevant build types inside your module-level build.gradle files.
      """
        .trimIndent()
    )
  }

  interface VariantCoverageWorkParameters : WorkParameters {
    val reportOutputDir: DirectoryProperty
    val modulePath: Property<String>
    val variantName: Property<String>
    val classFolders: ConfigurableFileCollection
    val sourceFolders: ConfigurableFileCollection
    val relativeSourceFolders: ListProperty<String>
    val coverageDirSuiteNames: ListProperty<String>
    val coverageDirPaths: ListProperty<String>
  }

  /**
   * Generates per-suite and `"Aggregated"` JaCoCo / on-device coverage XML reports for a single `(module, variant)` inside a
   * JaCoCo-version-isolated worker classloader.
   */
  abstract class VariantCoverageXmlWorkAction : WorkAction<VariantCoverageWorkParameters> {

    private class SuiteFiles {
      val jacocoFiles = LinkedHashSet<File>()
      val onDeviceRuns = LinkedHashSet<OnDeviceCoverageFiles>()
    }

    private class SuiteReportResult(val jacocoSucceeded: Boolean, val onDeviceCoverage: CoverageData?)

    override fun execute() {
      val temporaryReportsDir = lazy { Files.createTempDirectory("coverage-merge").toFile() }
      try {
        val usedXmlFileNames = mutableSetOf<String>()
        val modulePath = parameters.modulePath.get()
        val variantName = parameters.variantName.get()
        val formattedName = formatProjectName(modulePath)
        val reportOutputDir = parameters.reportOutputDir.asFile.get()
        val relativeSources = parameters.relativeSourceFolders.get()

        val projectClasses by lazy { findProjectClasses(parameters.classFolders.files) }
        val generatedCode by lazy { findGeneratedCode(parameters.classFolders.files) }

        fun writeOnDeviceXmlReport(coverage: CoverageData, outputFile: File, reportName: String) =
          generateOnTheFlyXml(coverage, outputFile, reportName, parameters.sourceFolders.files, projectClasses, generatedCode)

        fun writeXmlReport(
          testSuiteName: String,
          jacocoFiles: Collection<File>,
          getOnDeviceCoverage: () -> CoverageData?,
        ): SuiteReportResult {
          val baseReportName = "${variantName}${formattedName}${testSuiteName.capitalizeFirstChar()}"
          var xmlReportFileName = "${baseReportName}XmlReport"

          var counter = 1
          val originalXmlReportFileName = xmlReportFileName
          while (usedXmlFileNames.contains(xmlReportFileName)) {
            xmlReportFileName = "${originalXmlReportFileName}_${counter++}"
          }
          val stagingDir = temporaryReportsDir.value
          val stagedXmlFile = File(stagingDir, "${xmlReportFileName}.xml")
          stagedXmlFile.delete()

          val hasJacocoXml =
            if (jacocoFiles.isNotEmpty()) {
              try {
                generateReport(
                  coverageFiles = jacocoFiles,
                  reportDir = stagingDir,
                  classFolders = parameters.classFolders.files,
                  sourceFolders = parameters.sourceFolders.files,
                  tabWidth = 4,
                  reportName = baseReportName,
                  logger = logger,
                  reportTypes = listOf(ReportType.XML),
                  xmlReportName = xmlReportFileName,
                )
                stagedXmlFile.isFile
              } catch (e: Exception) {
                logger.warn("Unable to generate Jacoco XML report for '$testSuiteName'", e)
                stagedXmlFile.delete()
                false
              }
            } else {
              false
            }

          val onDeviceCoverage =
            try {
              getOnDeviceCoverage()?.also { coverage ->
                if (!hasJacocoXml) {
                  writeOnDeviceXmlReport(coverage, stagedXmlFile, baseReportName)
                } else {
                  val onDeviceXmlFile = File.createTempFile("onDevice", ".xml", stagingDir)
                  writeOnDeviceXmlReport(coverage, onDeviceXmlFile, baseReportName)
                  val mergedXmlFile = File.createTempFile("merged", ".xml", stagingDir)
                  CoverageXmlMerger().merge(listOf(stagedXmlFile, onDeviceXmlFile), baseReportName, mergedXmlFile)
                  mergedXmlFile.copyTo(stagedXmlFile, overwrite = true)
                }
              }
            } catch (e: Exception) {
              if (!hasJacocoXml) {
                logger.warn("Unable to generate the on-device coverage report of '$testSuiteName'", e)
                stagedXmlFile.delete()
              } else {
                logger.warn("Unable to add the on-device coverage to the '$testSuiteName' coverage report", e)
              }
              null
            }

          if (!hasJacocoXml && onDeviceCoverage == null) {
            return SuiteReportResult(jacocoSucceeded = false, onDeviceCoverage = null)
          }

          try {
            injectMetadataInXmlReport(
              stagedXmlFile,
              mapOf(
                TEST_SUITE_METADATA_MODULE_KEY to modulePath,
                TEST_SUITE_METADATA_SUITE_KEY to testSuiteName,
                TEST_SUITE_METADATA_VARIANT_KEY to variantName,
              ),
              sourceFolders = relativeSources,
            )
            val finalXmlFile = File(reportOutputDir, "${xmlReportFileName}.xml")
            stagedXmlFile.copyTo(finalXmlFile, overwrite = true)
            usedXmlFileNames.add(xmlReportFileName)
          } catch (e: Exception) {
            logger.warn("Unable to finalize coverage XML report for '$testSuiteName'", e)
            stagedXmlFile.delete()
          }
          return SuiteReportResult(jacocoSucceeded = hasJacocoXml, onDeviceCoverage = onDeviceCoverage)
        }

        val suites = LinkedHashMap<String, SuiteFiles>()
        val names = parameters.coverageDirSuiteNames.get()
        val paths = parameters.coverageDirPaths.get()
        for (i in names.indices) {
          val suiteName = names[i]
          val dir = File(paths[i])
          if (!dir.isDirectory) continue
          val suite = suites.getOrPut(suiteName) { SuiteFiles() }
          val rawJacocoFiles = dir.walkTopDown().filter { it.isFile && (it.extension == "ec" || it.extension == "exec") }.toList()
          suite.jacocoFiles +=
            filterValidJacocoCoverageFiles(
              files = rawJacocoFiles,
              onWarning = { warning -> logger.warn("Unable to generate Jacoco XML report: $warning") },
              deleteInvalidFiles = false,
            )
          suite.onDeviceRuns += findOnDeviceCoverageFiles(listOf(dir))
        }

        val reportedJacocoFiles = LinkedHashSet<File>()
        val reportedOnDeviceCoverage = mutableListOf<CoverageData>()
        for ((testSuiteName, coverage) in suites) {
          val result =
            writeXmlReport(testSuiteName, coverage.jacocoFiles) {
              readOnDeviceCoverage(coverage.onDeviceRuns) { run, e ->
                logger.warn("Unable to generate the on-device coverage report of '$testSuiteName' from ${run.metadata.parent}", e)
              }
            }
          if (result.jacocoSucceeded) {
            reportedJacocoFiles += coverage.jacocoFiles
          }
          result.onDeviceCoverage?.let { reportedOnDeviceCoverage += it }
        }

        writeXmlReport("Aggregated", reportedJacocoFiles) {
          if (reportedOnDeviceCoverage.isEmpty()) null else CoverageDataMerger().merge(reportedOnDeviceCoverage)
        }
      } catch (e: Exception) {
        logger.warn("Unable to generate Jacoco XML report", e)
      } finally {
        if (temporaryReportsDir.isInitialized()) {
          temporaryReportsDir.value.deleteRecursively()
        }
      }
    }

    companion object {
      private val logger = Logging.getLogger(VariantCoverageXmlWorkAction::class.java)

      fun formatProjectName(projectName: String): String =
        projectName.split(':').filter { it.isNotEmpty() }.joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }

      fun injectMetadataInXmlReport(xmlFile: File, properties: Map<String, String>, sourceFolders: List<String>) {
        val docFactory = XmlUtils.createDocumentBuilderFactory()
        docFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false)
        docFactory.isIgnoringElementContentWhitespace = true

        val docBuilder = docFactory.newDocumentBuilder()
        val document = docBuilder.parse(xmlFile)

        val propertiesList = document.getElementsByTagName("properties")
        val propertiesNode: Node =
          if (propertiesList.length == 0) {
            val node = document.createElement("properties")
            document.documentElement.appendChild(node)
            node
          } else {
            propertiesList.item(0)
          }
        properties.forEach { (key, value) ->
          val propertyElement = document.createElement("property")
          propertyElement.setAttribute("name", key)
          propertyElement.setAttribute("value", value)
          propertiesNode.appendChild(propertyElement)
        }

        val sourcesList = document.getElementsByTagName("sources")
        val sourcesNode: Node =
          if (sourcesList.length == 0) {
            val node = document.createElement("sources")
            document.documentElement.appendChild(node)
            node
          } else {
            sourcesList.item(0)
          }
        sourceFolders.forEach { folderPath ->
          val fileElement = document.createElement("file")
          fileElement.setAttribute("path", folderPath)
          sourcesNode.appendChild(fileElement)
        }

        val transformerFactory = TransformerFactory.newInstance()
        val transformer = transformerFactory.newTransformer()
        document.doctype?.let { doctype ->
          doctype.publicId?.let { transformer.setOutputProperty(OutputKeys.DOCTYPE_PUBLIC, it) }
          doctype.systemId?.let { transformer.setOutputProperty(OutputKeys.DOCTYPE_SYSTEM, it) }
        }
        val source = DOMSource(document)
        xmlFile.outputStream().buffered().use { outputStream -> transformer.transform(source, StreamResult(outputStream)) }
      }
    }
  }

  /**
   * Generalized suite-filtered creation action for [TestReportTask], wiring local variants and optional project dependencies filtered to
   * [testSuites].
   */
  open class SuiteFilteredCreationAction(
    override val name: String,
    private val taskDescription: String,
    val creationConfig: GlobalTaskCreationConfig,
    private val localVariants: Collection<ComponentCreationConfig>,
    private val dependencyVariants: Collection<ComponentCreationConfig> = emptyList(),
    private val testSuites: Set<String> = setOf(ALL_TEST_SUITES),
  ) : GlobalTaskCreationAction<TestReportTask>() {

    override val type = TestReportTask::class.java

    override fun configure(task: TestReportTask) {
      super.configure(task)
      task.group = JavaBasePlugin.VERIFICATION_GROUP
      task.description = taskDescription

      configureSuiteInputs(
        task = task,
        localVariants = localVariants,
        dependencyVariants = dependencyVariants,
        testSuites = testSuites,
      )

      task.rootProjectName.set(creationConfig.services.projectInfo.rootProjectName)
      task.rootProjectDir.set(creationConfig.services.projectInfo.rootDir)
      task.rootProjectDir.disallowChanges()
      // This task is only registered when report aggregation is on, so report.md only needs its own option.
      task.markdownReportEnabled.set(creationConfig.services.projectOptions[BooleanOption.ENABLE_MARKDOWN_TEST_REPORT])
      task.markdownReportEnabled.disallowChanges()

      val reportsDir = task.project.layout.buildDirectory.dir("reports/$name")
      task.testReport.set(reportsDir.map { it.dir("test-report") })
      task.coverageHtmlReportDir.set(reportsDir.map { it.dir("coverage-report") })
    }
  }

  class AggregatedTestReportCreationAction(
    creationConfig: GlobalTaskCreationConfig,
    localVariants: Collection<ComponentCreationConfig>,
    dependencyVariants: Collection<ComponentCreationConfig> = localVariants,
    testSuites: Set<String> = setOf(ALL_TEST_SUITES),
  ) :
    SuiteFilteredCreationAction(
      name = "testAllSuitesWithDependencies",
      taskDescription =
        "Generates an aggregated test results report for unit and instrumentation tests across the current module and its project dependencies.",
      creationConfig = creationConfig,
      localVariants = localVariants,
      dependencyVariants = dependencyVariants,
      testSuites = testSuites,
    )

  class TestReportCreationAction(
    creationConfig: GlobalTaskCreationConfig,
    localVariants: Collection<ComponentCreationConfig>,
    testSuites: Set<String> = setOf(ALL_TEST_SUITES),
  ) :
    SuiteFilteredCreationAction(
      name = "testAllSuites",
      taskDescription = "Generates a test results report for unit and instrumentation tests within the current module.",
      creationConfig = creationConfig,
      localVariants = localVariants,
      dependencyVariants = emptyList(),
      testSuites = testSuites,
    )

  companion object {
    /**
     * Wires [task] directly to the per-suite test results, raw coverage data, coverage classes, and JaCoCo classpaths of [localVariants]
     * and project dependencies of [dependencyVariants], filtered to [testSuites].
     */
    fun configureSuiteInputs(
      task: TestReportTask,
      localVariants: Collection<ComponentCreationConfig>,
      dependencyVariants: Collection<ComponentCreationConfig>,
      testSuites: Set<String>,
    ) {
      val normalizedSuites = if (ALL_TEST_SUITES in testSuites) setOf(ALL_TEST_SUITES) else testSuites
      registerTestSuiteAttributeRules(task.project.dependencies.attributesSchema)

      for (variant in localVariants) {
        val localResults = filterByTestSuites(testResultsByTestSuite(variant), normalizedSuites)
        task.testResults.from(localResults)

        val localCoverage = filterByTestSuites(testCoverageDataByTestSuite(variant), normalizedSuites)
        if (localCoverage.isNotEmpty()) {
          for (entry in localCoverage) {
            when (entry) {
              is ArtifactBuiltBy -> task.coverageData.from(task.project.files(entry.file).builtBy(entry.builtBy))
              else -> task.coverageData.from(entry)
            }
          }
          localCoverageClasses(variant)?.let { (classesDir, metadataFile) ->
            task.addLocalCoverageVariant(classesDir, metadataFile)
          }
          val localJacoco =
            filterByTestSuites(
              variant.taskContainer.jacocoClasspathByTestSuite.mapValues { listOf(it.value) },
              normalizedSuites,
            )
          task.jacocoClasspaths.from(localJacoco)
        }
      }

      for (variant in dependencyVariants) {
        for (suite in normalizedSuites) {
          val attributes = AndroidAttributes(TEST_SUITE_ATTRIBUTE to suite)
          task.testResults.from(
            variant.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.RUNTIME_CLASSPATH,
              AndroidArtifacts.ArtifactScope.PROJECT,
              AndroidArtifacts.ArtifactType.TEST_RESULTS,
              attributes,
            )
          )
          task.coverageData.from(
            variant.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.RUNTIME_CLASSPATH,
              AndroidArtifacts.ArtifactScope.PROJECT,
              AndroidArtifacts.ArtifactType.TEST_COVERAGE_DATA,
              attributes,
            )
          )
          val classesCollection =
            variant.variantDependencies.getArtifactCollection(
              AndroidArtifacts.ConsumedConfigType.RUNTIME_CLASSPATH,
              AndroidArtifacts.ArtifactScope.PROJECT,
              AndroidArtifacts.ArtifactType.COVERAGE_CLASSES,
              attributes,
            )
          task.addDependencyCoverageClasses(classesCollection)
          task.jacocoClasspaths.from(
            variant.variantDependencies.getArtifactFileCollection(
              AndroidArtifacts.ConsumedConfigType.RUNTIME_CLASSPATH,
              AndroidArtifacts.ArtifactScope.PROJECT,
              AndroidArtifacts.ArtifactType.JACOCO_CLASSPATH,
              attributes,
            )
          )
        }
      }

      task.testResults.disallowChanges()
      task.coverageData.disallowChanges()
      task.localCoverageVariants.disallowChanges()
      task.dependencyCoverageVariants.disallowChanges()
      task.jacocoClasspaths.disallowChanges()
    }

    /** Pairs each resolved variant's classes directory and `coverage-metadata.txt` file from a `COVERAGE_CLASSES` artifact view. */
    fun pairResolvedCoverageArtifacts(artifacts: Set<ResolvedArtifactResult>): List<ResolvedCoverageVariant> =
      artifacts
        .groupBy { it.id.componentIdentifier to it.variant.displayName }
        .values
        .mapNotNull { variantArtifacts ->
          val metadataFile = variantArtifacts.firstOrNull { it.file.name == CoverageMetadataTask.COVERAGE_METADATA_FILE_NAME }?.file
          val classesDir = variantArtifacts.firstOrNull { it.file.name != CoverageMetadataTask.COVERAGE_METADATA_FILE_NAME }?.file
          if (classesDir != null && metadataFile != null) {
            ResolvedCoverageVariant(classesDir, metadataFile)
          } else {
            null
          }
        }
  }
}
