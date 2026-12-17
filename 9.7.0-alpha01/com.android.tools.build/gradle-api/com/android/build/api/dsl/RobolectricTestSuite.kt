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
 * A test suite to run Robolectric tests.
 *
 * A [RobolectricTestSuite] configures tests that use the Android framework and run with Robolectric on the JVM of the host machine, without
 * a device or an emulator. The tests are in `src/<suite name>/java`, `src/<suite name>/kotlin` and `src/<suite name>/resources`, and run
 * against the classes of each variant in [targetVariants]. To add manifest entries for the tests, such as test activities, use `src/<suite
 * name>/AndroidManifest.xml`.
 *
 * Runs JUnit 4 and JUnit 5 tests using the JUnit Vintage and JUnit Jupiter engines (`5.13.3` by default, with JUnit Platform launcher
 * `1.13.3`). To use a newer JUnit version, add `implementation(project.dependencies.platform("org.junit:junit-bom:<version>"))` (or
 * `runtimeOnly(...)`) in [dependencies].
 *
 * Example usage:
 * ```
 * android {
 *     testOptions {
 *         robolectricTests {
 *             create("robolectric") {
 *                 robolectricVersion = "4.16"
 *                 targetVariants.add("debug")
 *                 dependencies {
 *                     implementation("junit:junit:4.13.2")
 *                     implementation("androidx.test:core:1.7.0")
 *                 }
 *             }
 *         }
 *     }
 * }
 * ```
 */
@Suppress("UnstableApiUsage")
@Incubating
interface RobolectricTestSuite : Named {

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
   * By default, code coverage is disabled. When it is on, each test task writes a coverage report for the classes of the tested variant to
   * `build/reports/coverage/testSuites/<suite name>/<variant>/<target>`.
   */
  @get:Incubating @set:Incubating var codeCoverage: Boolean

  /**
   * Configures the dependencies for this test suite.
   *
   * Dependencies are added to the test suite's compile and runtime classpaths. This enables the tests to use test frameworks such as JUnit,
   * assertion libraries (e.g., Google Truth), and mock frameworks.
   *
   * @param action Lambda to configure the [AgpTestSuiteDependencies].
   */
  @Incubating fun dependencies(action: AgpTestSuiteDependencies.() -> Unit)

  /**
   * The targets this test suite runs on.
   *
   * If no target is declared, the test suite implicitly runs on a single target named `default`. Declared targets replace the implicit
   * `default` target. Each target gets one test task per variant in [targetVariants], named `test<Variant><Suite name><Target
   * name>TestSuite`, for example `testDebugRobolectricDefaultTestSuite`.
   */
  @get:Incubating val targets: NamedDomainObjectContainer<AgpTestSuiteTarget>

  /**
   * The version of Robolectric.
   *
   * Specifies the version of the `org.robolectric:robolectric` artifact that is added to the `implementation` dependencies of this test
   * suite, for example `"4.16"`.
   *
   * This property is mandatory. A version must be provided; otherwise, a Gradle sync error will be reported.
   */
  @get:Incubating @set:Incubating var robolectricVersion: String?
}
