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

package com.android.build.gradle.internal.component

import com.android.build.api.artifact.impl.ArtifactsImpl
import com.android.build.api.dsl.TestTaskContext
import com.android.build.api.variant.JUnitEngineSpec
import com.android.build.api.variant.TestSuite
import com.android.build.api.variant.impl.TestSuiteSourceContainer
import com.android.build.gradle.internal.manifest.ManifestDataProvider
import com.android.build.gradle.internal.services.TaskCreationServices
import com.android.build.gradle.internal.services.VariantServices
import com.android.build.gradle.internal.tasks.factory.GlobalTaskCreationConfig
import java.io.File
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test

interface TestSuiteCreationConfig : TestSuite {

  /** Returns whether the code coverage support is enabled for this test suite. */
  override val codeCoverageEnabled: Boolean

  val global: GlobalTaskCreationConfig

  /** Runs all the registered config actions on the test tasks for this suite. */
  fun runTestTaskConfigurationActions(context: TestTaskContext, testTaskProvider: TaskProvider<out Test>)

  /** Returns information on the junit engines to run the tests with or null if no junit test engine needs to be configured. */
  override val junitEngineSpec: JUnitEngineSpec

  // Internal delegates.
  val services: TaskCreationServices

  /** Tested variant, should be only read-only at this point. */
  val testedVariant: VariantCreationConfig

  /** Returns the sources for this test suite. */
  val sourceContainers: Collection<TestSuiteSourceContainer>

  /** Artifacts specific to this Test suite. */
  val artifacts: ArtifactsImpl

  /** Target of this test suite. */
  override val targets: Map<String, TestSuiteTargetCreationConfig>

  val variantServices: VariantServices

  val manifestDataProviderBuilder: (File) -> ManifestDataProvider

  /** Returns whether the Android Resources should be included in the test suite. */
  val androidResourcesIncluded: Boolean

  /** Package name of the test APK. */
  val testApplicationId: Provider<String>

  /** Package name of the app the test APK instruments: the tested app, or the test APK itself for libraries. */
  val instrumentationTargetPackageId: Provider<String>

  /** Instrumentation runner arguments declared on the suite. Command-line arguments take precedence over these. */
  val instrumentationRunnerArguments: Provider<Map<String, String>>

  /** On-device execution mode for this suite (the suite's `execution` for `androidTestSuites`, or `testOptions.execution` otherwise). */
  val androidTestExecution: Provider<String>

  /**
   * Whether animations are disabled while this suite runs (the suite's `animationsDisabled` for `androidTestSuites`, or
   * `testOptions.animationsDisabled` otherwise).
   */
  val animationsDisabled: Provider<Boolean>
}
