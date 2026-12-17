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

package com.android.build.api.dsl

import org.gradle.api.Incubating
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer

/**
 * A test suite to run instrumented tests on Android devices.
 *
 * An [AndroidTestSuite] configures tests that are packaged into a test APK and run on Android devices with an instrumentation runner, such
 * as `androidx.test.runner.AndroidJUnitRunner`. In an application module, the tests run against the tested variant's APK. In a library
 * module, the test APK packages the library and tests it directly.
 *
 * The suite's sources are in `src/<suite name>/java`, `src/<suite name>/kotlin`, `src/<suite name>/resources`, `src/<suite name>/res`, and
 * `src/<suite name>/AndroidManifest.xml`, shared by all [targetVariants].
 *
 * The test APK's application ID is `<tested applicationId>.test.<suite name>`, or `<namespace>.test.<suite name>` in a library module. The
 * suite name must therefore be a valid package name segment (starting with a letter and containing only letters, digits, and `_`);
 * otherwise, a Gradle sync error will be reported.
 *
 * Managed devices configured in [TestOptions] and `androidTestUtil` dependencies are shared by all test suites of the module. Android test
 * suites are not supported in `com.android.test` or `com.android.dynamic-feature` modules.
 *
 * Example usage:
 * ```
 * android {
 *     testOptions {
 *         androidTestSuites {
 *             create("device") {
 *                 targetVariants.add("debug")
 *                 instrumentationRunner {
 *                     className = "com.example.HiltTestRunner"
 *                     arguments += mapOf("clearPackageData" to "true")
 *                 }
 *                 execution = "ANDROIDX_TEST_ORCHESTRATOR"
 *                 dependencies {
 *                     implementation("androidx.test:runner:1.6.2")
 *                     implementation("androidx.test.ext:junit:1.2.1")
 *                 }
 *                 targets {
 *                     create("phone") { targetDevices += "pixel6api34" }
 *                 }
 *             }
 *         }
 *     }
 * }
 * ```
 */
@Suppress("UnstableApiUsage")
@Incubating
interface AndroidTestSuite : Named {

  /**
   * Defines which build variants this test suite targets.
   *
   * At least one variant is required. If the list is empty, or contains a name that is not a variant of this module, a Gradle sync error
   * will be reported.
   */
  @get:Incubating val targetVariants: MutableList<String>

  /**
   * Turns on or off JaCoCo code coverage for this test suite.
   *
   * By default, code coverage is disabled. When it is on for a debuggable variant, the tested variant's classes are also instrumented, and
   * each test task writes a coverage report for the classes of the tested variant to `build/reports/coverage/testSuites/<suite
   * name>/<variant>/<target>`. Non-debuggable variants log a warning and skip instrumentation and coverage reporting.
   */
  @get:Incubating @set:Incubating var codeCoverage: Boolean

  /**
   * The instrumentation runner configuration for this test suite.
   *
   * By default, tests run with `androidx.test.runner.AndroidJUnitRunner` (or `<instrumentation android:name>` from the suite's manifest if
   * declared) and no extra runner arguments.
   */
  @get:Incubating val instrumentationRunner: InstrumentationRunner

  /**
   * Configures the instrumentation runner for this test suite.
   *
   * @param action Lambda to configure the [InstrumentationRunner].
   */
  @Incubating fun instrumentationRunner(action: InstrumentationRunner.() -> Unit)

  /**
   * The on-device test execution mode for this test suite: `"HOST"` or `"ANDROIDX_TEST_ORCHESTRATOR"` (the legacy
   * `"ANDROID_TEST_ORCHESTRATOR"` is also accepted). Values are case-insensitive, and an unknown value is a configuration error, as for
   * [TestOptions.execution].
   *
   * Defaults to `"HOST"`, independent of [TestOptions.execution]. Using an orchestrator requires adding the orchestrator and test services
   * APKs to `androidTestUtil`.
   */
  @get:Incubating @set:Incubating var execution: String

  /**
   * Whether to disable animations on the device while this test suite runs. The original animation settings are restored after the run.
   *
   * Defaults to `false`, independent of [TestOptions.animationsDisabled].
   */
  @get:Incubating @set:Incubating var animationsDisabled: Boolean

  /**
   * Configures the dependencies for this test suite.
   *
   * Dependencies are packaged into the suite's test APK. No test library is added automatically: declare the instrumentation runner (e.g.,
   * `androidx.test:runner`) and any test libraries your tests use.
   *
   * @param action Lambda to configure the [AgpTestSuiteDependencies].
   */
  @Incubating fun dependencies(action: AgpTestSuiteDependencies.() -> Unit)

  /**
   * The targets this test suite runs on.
   *
   * If no target is declared, the test suite implicitly runs on a single target named `default` on adb-connected devices. Declared targets
   * replace the implicit `default` target; targets with `targetDevices` run on those managed devices or device groups. Each target gets one
   * test task per variant in [targetVariants], for example `testDebugDeviceDefaultTestSuite`.
   */
  @get:Incubating val targets: NamedDomainObjectContainer<AgpTestSuiteTarget>
}
