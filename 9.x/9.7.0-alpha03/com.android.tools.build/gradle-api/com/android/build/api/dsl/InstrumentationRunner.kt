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

/**
 * Configures the instrumentation runner class and arguments for an [AndroidTestSuite].
 *
 * Example usage:
 * ```
 * instrumentationRunner {
 *     className = "com.example.HiltTestRunner"
 *     arguments += mapOf("clearPackageData" to "true")
 * }
 * ```
 */
@Suppress("UnstableApiUsage")
@Incubating
interface InstrumentationRunner {

  /**
   * The fully qualified class name of the instrumentation runner.
   *
   * If set and non-blank, it takes precedence over `<instrumentation android:name>` in `src/<suite name>/AndroidManifest.xml`, and a
   * warning is logged if the two differ.
   *
   * If `null` or blank, the runner declared in the suite's manifest is used, or `androidx.test.runner.AndroidJUnitRunner` if none is
   * declared.
   */
  @get:Incubating @set:Incubating var className: String?

  /**
   * Arguments passed to the instrumentation runner as `-e <key> <value>`.
   *
   * Command-line `-Pandroid.testInstrumentationRunnerArguments.<key>=<value>` takes precedence over these values, and Gradle `--tests`
   * filters are passed as `tests_regex`.
   */
  @get:Incubating val arguments: MutableMap<String, String>
}
