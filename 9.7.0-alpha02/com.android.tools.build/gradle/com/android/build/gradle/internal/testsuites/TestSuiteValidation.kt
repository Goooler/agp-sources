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

package com.android.build.gradle.internal.testsuites

import com.android.build.api.dsl.AgpTestSuite
import com.android.build.gradle.internal.dsl.AndroidAgpTestSuiteImpl
import com.android.build.gradle.internal.dsl.HostJarAgpTestSuiteImpl
import com.android.build.gradle.internal.dsl.RobolectricAgpTestSuiteImpl
import com.android.builder.errors.IssueReporter

/**
 * Reports a configuration error for each host or Android test suite ([HostJarAgpTestSuiteImpl], [AndroidAgpTestSuiteImpl]) that lists no
 * target variants, or lists a name that is not in [variantNames].
 */
internal fun validateTestSuiteTargetVariants(suites: Collection<AgpTestSuite>, variantNames: Set<String>, issueReporter: IssueReporter) {
  for (suite in suites) {
    if (suite !is HostJarAgpTestSuiteImpl && suite !is AndroidAgpTestSuiteImpl) continue
    if (suite.targetVariants.isEmpty()) {
      issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Test suite '${suite.name}' must list at least one variant in targetVariants. " +
          "Known variants: ${variantNames.sorted().joinToString()}.",
      )
      continue
    }
    val unknownVariants = suite.targetVariants.filterNot { it in variantNames }.distinct()
    if (unknownVariants.isNotEmpty()) {
      issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Test suite '${suite.name}' targets unknown variant(s) ${unknownVariants.joinToString { "'$it'" }}. " +
          "Known variants: ${variantNames.sorted().joinToString()}.",
      )
    }
  }
}

/** Reports a configuration error for each `testOptions.robolectricTests` suite that does not set `robolectricVersion`. */
internal fun validateRobolectricTestSuites(suites: Collection<AgpTestSuite>, issueReporter: IssueReporter) {
  for (suite in suites) {
    if (suite is RobolectricAgpTestSuiteImpl && suite.robolectricVersion == null) {
      issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Robolectric test suite '${suite.name}' must set robolectricVersion, for example robolectricVersion = \"4.16\".",
      )
    }
  }
}
