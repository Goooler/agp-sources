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

@file:JvmName("TestSuitePublishing")

package com.android.build.gradle.internal.publishing

import com.android.build.api.variant.impl.HasDeviceTestsCreationConfig
import com.android.build.api.variant.impl.HasHostTestsCreationConfig
import com.android.build.gradle.internal.component.ComponentCreationConfig
import com.android.build.gradle.internal.component.DeviceTestCreationConfig
import com.android.build.gradle.internal.component.VariantCreationConfig
import com.android.build.gradle.internal.coverage.JacocoConfigurations
import com.android.build.gradle.internal.coverage.getTestSuiteJacocoVersion
import com.android.build.gradle.internal.coverage.getUnitTestJacocoVersion
import com.android.build.gradle.internal.dependency.AndroidAttributes
import com.android.build.gradle.internal.scope.ArtifactBuiltBy
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.scope.InternalMultipleArtifactType
import com.android.build.gradle.internal.scope.publishArtifactsToConfiguration
import com.android.build.gradle.internal.tasks.JacocoTask
import com.android.build.gradle.internal.tasks.factory.TaskFactory
import com.android.build.gradle.internal.test.tasks.CollectJacocoClasspathTask
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.CONNECTED_TEST_TEST_SUITE_NAME
import com.android.build.gradle.tasks.TestSuiteTestTask.Companion.TEST_SUITE_METADATA_SUITE_KEY
import com.android.build.gradle.tasks.factory.AndroidUnitTest
import com.android.builder.core.ComponentTypeImpl
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeCompatibilityRule
import org.gradle.api.attributes.AttributeDisambiguationRule
import org.gradle.api.attributes.AttributesSchema
import org.gradle.api.attributes.CompatibilityCheckDetails
import org.gradle.api.attributes.MultipleCandidatesDetails
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider

/*
 * Data that tests produce, such as their results, is published per test suite, so that a consumer only depends on the test tasks of the
 * suites that it selects, and Gradle only runs those.
 *
 * For each artifact type, a variant publishes:
 * - one secondary variant per test suite, with the results directory of each of the suite's test tasks (one per target), and
 *   [TEST_SUITE_ATTRIBUTE] set to the suite's name, as the tasks record it in the data (for example `UnitTest` or `androidTest`);
 * - one secondary variant with the directories of every test task, and [TEST_SUITE_ATTRIBUTE] set to [ALL_TEST_SUITES].
 *
 * Consumers request [TEST_SUITE_ATTRIBUTE] in their artifact views: a suite selects the variant of that suite, and modules without it
 * contribute nothing. The variant of all the suites has an explicit value, rather than no value at all: a variant without the attribute is
 * compatible with any requested suite, so a module without the requested suite would contribute the results of all its suites, and its
 * consumer would run all its test tasks.
 */

/** The attribute of the variants that publish data per test suite: the name of the test suite, or [ALL_TEST_SUITES]. */
@JvmField val TEST_SUITE_ATTRIBUTE: Attribute<String> = Attribute.of("com.android.build.gradle.internal.testSuite", String::class.java)

/** The value of [TEST_SUITE_ATTRIBUTE] for the variant with the data of every test suite of a module's variant. */
const val ALL_TEST_SUITES = "*"

/**
 * Matches the test suites that consumers request ignoring case, as the reports filter them. [ALL_TEST_SUITES] only matches itself, which
 * Gradle checks before calling the rule.
 */
class TestSuiteCompatibilityRule : AttributeCompatibilityRule<String> {
  override fun execute(details: CompatibilityCheckDetails<String>) =
    with(details) {
      val consumer = consumerValue
      val producer = producerValue
      if (consumer != null && producer != null && consumer != ALL_TEST_SUITES && producer != ALL_TEST_SUITES) {
        if (consumer.equals(producer, ignoreCase = true)) compatible()
      }
    }
}

/**
 * Selects the variant of the exact test suite when several match the requested one ignoring case.
 *
 * Intentionally leaves [consumerValue] == null undecided: selecting [ALL_TEST_SUITES] when a consumer does not request
 * [TEST_SUITE_ATTRIBUTE] causes Gradle's extra-attribute disambiguation on `runtimeElements` to eliminate all secondary variants that omit
 * this attribute (such as classes or manifests) and select `TEST_RESULTS` (`*`), pulling test tasks into unrelated builds.
 */
class TestSuiteDisambiguationRule : AttributeDisambiguationRule<String> {
  override fun execute(details: MultipleCandidatesDetails<String>) =
    with(details) {
      val consumer = consumerValue
      if (consumer != null && consumer in candidateValues) {
        closestMatch(consumer)
      }
    }
}

/**
 * Registers the rules of [TEST_SUITE_ATTRIBUTE] in [schema], if they aren't yet.
 *
 * Gradle uses the rules of both the consumer and the producer of a project dependency, so the modules that publish data per test suite
 * register them for their consumers, and the consumers that request a test suite register them too.
 */
fun registerTestSuiteAttributeRules(schema: AttributesSchema) {
  if (schema.hasAttribute(TEST_SUITE_ATTRIBUTE)) return
  schema.attribute(TEST_SUITE_ATTRIBUTE) { strategy ->
    strategy.compatibilityRules.add(TestSuiteCompatibilityRule::class.java)
    strategy.disambiguationRules.add(TestSuiteDisambiguationRule::class.java)
  }
}

/**
 * Publishes [artifactsBySuite] to [configuration] as [artifactType]: one variant per test suite, and one with the artifacts of all of them
 * (see the top of this file). Publishes nothing if [artifactsBySuite] is empty.
 */
fun publishArtifactsByTestSuite(
  configuration: Configuration,
  artifactType: AndroidArtifacts.ArtifactType,
  artifactsBySuite: Map<String, List<Any>>,
  isDirectory: Boolean = false,
) {
  if (artifactsBySuite.isEmpty()) return
  for ((testSuite, artifacts) in artifactsBySuite) {
    require(testSuite != ALL_TEST_SUITES) { "'$ALL_TEST_SUITES' isn't a valid test suite name." }
    publishArtifactsToConfiguration(
      configuration,
      artifacts,
      artifactType,
      AndroidAttributes(TEST_SUITE_ATTRIBUTE to testSuite),
      isDirectory = isDirectory,
    )
  }
  publishArtifactsToConfiguration(
    configuration,
    // Test suites can share an artifact, such as the classes that the coverage of each of them needs.
    artifactsBySuite.values.flatten().distinct(),
    artifactType,
    AndroidAttributes(TEST_SUITE_ATTRIBUTE to ALL_TEST_SUITES),
    isDirectory = isDirectory,
  )
}

/**
 * The test results of the variant of [creationConfig] by test suite: the results directory of each test task that produces them, with the
 * test suite that the task records in its results.
 *
 * It reads the test suite tasks from the qualifiers of [InternalMultipleArtifactType.TEST_SUITE_RESULTS], which are not lazy: only call it
 * once all the test tasks of the variant are registered.
 */
fun testResultsByTestSuite(creationConfig: ComponentCreationConfig): Map<String, List<Provider<Directory>>> {
  val artifacts = creationConfig.artifacts
  val results = linkedMapOf<String, MutableList<Provider<Directory>>>()
  fun add(testSuite: String, directory: Provider<Directory>) {
    results.getOrPut(testSuite) { mutableListOf() }.add(directory)
  }

  // Host tests: unit tests, and screenshot tests, which also record UnitTest.
  if (!artifacts.getArtifactContainer(InternalArtifactType.UNIT_TEST_RESULTS).needInitialProducer().get()) {
    add(AndroidUnitTest.CURRENT_TEST_SUITE, artifacts.get(InternalArtifactType.UNIT_TEST_RESULTS))
  }
  // Connected tests that don't run on the built-in test platform. On it, the connected task appends to TEST_SUITE_RESULTS, and
  // ANDROID_TEST_RESULTS holds the raw results of the task, as for TestResultsCollectionTask.
  if (
    !creationConfig.services.projectOptions[BooleanOption.ANDROID_BUILTIN_TEST_PLATFORM] &&
      !artifacts.getArtifactContainer(InternalArtifactType.ANDROID_TEST_RESULTS).needInitialProducer().get()
  ) {
    add(CONNECTED_TEST_TEST_SUITE_NAME, artifacts.get(InternalArtifactType.ANDROID_TEST_RESULTS))
  }
  // Test suites, and the connected and managed device tests that run on the built-in test platform, or on managed devices.
  val testSuiteResults = artifacts.getAllWithAttributes(InternalMultipleArtifactType.TEST_SUITE_RESULTS)
  val producerCount = artifacts.getArtifactContainer(InternalMultipleArtifactType.TEST_SUITE_RESULTS).getTaskProviders().size
  check(testSuiteResults.size == producerCount) {
    "${testSuiteResults.size} of the $producerCount tasks that produce the test results of variant '${creationConfig.name}' declare " +
      "their test suite. Append to TEST_SUITE_RESULTS with TestSuiteTestTask.testResultsQualifiers()."
  }
  testSuiteResults.forEach { add(it.qualifiers.getValue(TEST_SUITE_METADATA_SUITE_KEY), it.artifact) }
  return results
}

/**
 * The coverage data of the variant of [creationConfig] by test suite: the directory that each test task writes its coverage data to, with
 * the metadata file that identifies the task (see TestSuiteTestTask.writeCoverageMetadata). It's the data that the tests collect, before
 * any report is computed from it: JaCoCo's execution data, or the files of the on-device coverage agent.
 *
 * Like [testResultsByTestSuite], only call it once all the test tasks of the variant are registered.
 */
fun testCoverageDataByTestSuite(creationConfig: ComponentCreationConfig): Map<String, List<Any>> {
  val coverageData = linkedMapOf<String, MutableList<Any>>()
  fun add(testSuite: String, directory: Any) {
    coverageData.getOrPut(testSuite) { mutableListOf() }.add(directory)
  }

  // Host unit tests write a single file, which is alone with its metadata in its directory. The directory is what is published, built by
  // the task of the file: only the location of the file is mapped, because the mapped value of a task output can't be read before the task
  // runs (see ArtifactBuiltBy).
  val unitTest =
    (creationConfig as? HasHostTestsCreationConfig)?.hostTests?.values?.firstOrNull {
      it.componentType == ComponentTypeImpl.UNIT_TEST && it.codeCoverageEnabled
    }
  val coverageContainer = unitTest?.artifacts?.getArtifactContainer(InternalArtifactType.UNIT_TEST_CODE_COVERAGE)
  if (coverageContainer != null && !coverageContainer.needInitialProducer().get()) {
    val coverageFile = unitTest.artifacts.get(InternalArtifactType.UNIT_TEST_CODE_COVERAGE)
    val coverageDir = coverageContainer.locationOnly().map { it.asFile.parentFile }
    add(AndroidUnitTest.CURRENT_TEST_SUITE, ArtifactBuiltBy(coverageDir, coverageFile))
  }
  // Connected tests that don't run on the built-in test platform. On it, the connected task appends to TEST_SUITE_CODE_COVERAGE.
  if (!creationConfig.services.projectOptions[BooleanOption.ANDROID_BUILTIN_TEST_PLATFORM]) {
    val deviceTest =
      (creationConfig as? HasDeviceTestsCreationConfig)?.deviceTests?.values?.filterIsInstance<DeviceTestCreationConfig>()?.firstOrNull {
        it.codeCoverageEnabled && it.componentType.isApk
      }
    if (deviceTest != null && !deviceTest.artifacts.getArtifactContainer(InternalArtifactType.CODE_COVERAGE).needInitialProducer().get()) {
      add(CONNECTED_TEST_TEST_SUITE_NAME, deviceTest.artifacts.get(InternalArtifactType.CODE_COVERAGE))
    }
  }
  // Test suites, and the connected tests that run on the built-in test platform: those with code coverage, which are the qualified ones.
  creationConfig.artifacts.getAllWithAttributes(InternalMultipleArtifactType.TEST_SUITE_CODE_COVERAGE).forEach {
    add(it.qualifiers.getValue(TEST_SUITE_METADATA_SUITE_KEY), it.artifact)
  }
  return coverageData
}

/**
 * Returns the pair of (classes directory, coverage metadata file) providers for [creationConfig], or null if the variant doesn't produce
 * them.
 */
internal fun localCoverageClasses(creationConfig: ComponentCreationConfig): Pair<Provider<Directory>, Provider<RegularFile>>? {
  val artifacts = creationConfig.artifacts
  if (
    artifacts.getArtifactContainer(InternalArtifactType.COVERAGE_CLASSES).needInitialProducer().get() ||
      artifacts.getArtifactContainer(InternalArtifactType.COVERAGE_METADATA).needInitialProducer().get()
  ) {
    return null
  }
  return artifacts.get(InternalArtifactType.COVERAGE_CLASSES) to artifacts.get(InternalArtifactType.COVERAGE_METADATA)
}

/**
 * What computing the code coverage of the variant of [creationConfig] needs besides the coverage data of its test tasks: the directory of
 * the classes that the reports cover, and the file with its source directories. Empty if the variant doesn't produce them.
 */
private fun coverageClasses(creationConfig: ComponentCreationConfig): List<Any> {
  val (classesDir, metadataFile) = localCoverageClasses(creationConfig) ?: return emptyList()
  return listOf(classesDir, metadataFile)
}

/**
 * Returns the JaCoCo version configured for [testSuiteName] on [creationConfig], or null if the suite has mismatched host and device JaCoCo
 * versions or isn't associated with a known version.
 */
internal fun jacocoVersionForTestSuite(
  project: Project,
  creationConfig: ComponentCreationConfig,
  testSuiteName: String,
): String? =
  when (testSuiteName) {
    AndroidUnitTest.CURRENT_TEST_SUITE -> getUnitTestJacocoVersion(project, creationConfig)
    CONNECTED_TEST_TEST_SUITE_NAME -> JacocoTask.getAndroidTestJacocoVersion(creationConfig)
    else ->
      (creationConfig as? VariantCreationConfig)
        ?.testSuites
        ?.firstOrNull { it.name == testSuiteName }
        ?.let { getTestSuiteJacocoVersion(project, it) }
  }

/**
 * Registers, per distinct JaCoCo version used by the test suites of [creationConfig] that collect coverage:
 * - the configuration with its classpath, for the tasks that compute coverage;
 * - if the variant produces its coverage classes, a [CollectJacocoClasspathTask], storing the output directory provider per suite on
 *   `creationConfig.taskContainer.jacocoClasspathByTestSuite`.
 *
 * Call once all test tasks of [creationConfig] have been registered.
 */
internal fun registerJacocoClasspathByTestSuite(
  project: Project,
  taskFactory: TaskFactory,
  creationConfig: ComponentCreationConfig,
) {
  val coverageSuites = testCoverageDataByTestSuite(creationConfig).keys
  if (coverageSuites.isEmpty()) return
  val producesCoverageClasses = localCoverageClasses(creationConfig) != null
  val outputDirByVersion = linkedMapOf<String, Provider<Directory>>()
  for (suite in coverageSuites) {
    val jacocoVersion = jacocoVersionForTestSuite(project, creationConfig, suite) ?: continue
    // Tasks get this configuration when they're configured. It must exist by then: Gradle can be iterating over the configurations of the
    // project, such as for the outgoingVariants task, which fails if one is added.
    JacocoConfigurations.getJacocoAntTaskConfigurationForVersion(project, jacocoVersion)
    if (!producesCoverageClasses) continue
    val outputDir =
      outputDirByVersion.getOrPut(jacocoVersion) {
        CollectJacocoClasspathTask.registerOrGet(project, taskFactory, jacocoVersion).flatMap { it.outputDir }
      }
    creationConfig.taskContainer.jacocoClasspathByTestSuite[suite] = outputDir
  }
}

/**
 * Filters [artifactsBySuite] to the entries matching [selectedSuites] (case-insensitive), or returns all entries when [ALL_TEST_SUITES] is
 * in [selectedSuites].
 */
internal fun <T> filterByTestSuites(artifactsBySuite: Map<String, List<T>>, selectedSuites: Set<String>): List<T> {
  if (ALL_TEST_SUITES in selectedSuites) {
    return artifactsBySuite.values.flatten().distinct()
  }
  return artifactsBySuite.entries
    .filter { (suite, _) -> selectedSuites.any { requested -> requested.equals(suite, ignoreCase = true) } }
    .flatMap { it.value }
    .distinct()
}

/**
 * Publishes what the tests of the variant of [creationConfig] produce per test suite, to the configurations of [configTypes], and registers
 * the rules of [TEST_SUITE_ATTRIBUTE] in its project:
 * - the test results ([AndroidArtifacts.ArtifactType.TEST_RESULTS]);
 * - the coverage data ([AndroidArtifacts.ArtifactType.TEST_COVERAGE_DATA]);
 * - with the coverage data of each test suite, what computing code coverage from it needs
 *   ([AndroidArtifacts.ArtifactType.COVERAGE_CLASSES]) and the JaCoCo classpath for that suite's configured JaCoCo version
 *   ([AndroidArtifacts.ArtifactType.JACOCO_CLASSPATH]).
 *
 * Called when the variant publishes its artifacts, once all the test tasks of the variant are registered.
 */
fun publishTestDataByTestSuite(creationConfig: ComponentCreationConfig, configTypes: Collection<AndroidArtifacts.PublishedConfigType>) {
  registerTestSuiteAttributeRules(creationConfig.services.dependencies.attributesSchema)
  val resultsBySuite = testResultsByTestSuite(creationConfig)
  val coverageDataBySuite = testCoverageDataByTestSuite(creationConfig)
  val coverageClasses = coverageClasses(creationConfig)
  val jacocoClasspathBySuite =
    creationConfig.taskContainer.jacocoClasspathByTestSuite
      .filterKeys { it in coverageDataBySuite }
      .mapValues { (_, provider) -> listOf<Any>(provider) }
  for (configType in configTypes) {
    val configuration = creationConfig.variantDependencies.getElements(PublishedConfigSpec(configType)) ?: continue
    publishArtifactsByTestSuite(configuration, AndroidArtifacts.ArtifactType.TEST_RESULTS, resultsBySuite)
    if (coverageClasses.isNotEmpty()) {
      publishArtifactsByTestSuite(configuration, AndroidArtifacts.ArtifactType.TEST_COVERAGE_DATA, coverageDataBySuite)
      publishArtifactsByTestSuite(
        configuration,
        AndroidArtifacts.ArtifactType.COVERAGE_CLASSES,
        coverageDataBySuite.mapValues { coverageClasses },
      )
      publishArtifactsByTestSuite(
        configuration,
        AndroidArtifacts.ArtifactType.JACOCO_CLASSPATH,
        jacocoClasspathBySuite,
        isDirectory = true,
      )
    }
  }
}
