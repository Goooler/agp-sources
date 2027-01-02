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

package com.android.build.gradle.internal.r8

import com.android.build.gradle.internal.dependency.ShrinkerVersion
import com.android.build.gradle.internal.errors.SyncIssueReporterImpl
import com.android.build.gradle.internal.services.RunOnceBuildServiceImpl
import com.android.build.gradle.internal.services.getBuildServiceName
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.options.ProjectOptions
import com.android.build.gradle.options.StringOption
import com.android.builder.dexing.R8Version
import com.android.builder.errors.IssueReporter
import com.android.ide.common.gradle.Version
import com.google.common.annotations.VisibleForTesting
import java.util.Collections
import java.util.IdentityHashMap
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.FileCollection
import org.gradle.api.initialization.dsl.ScriptHandler

/**
 * The R8 jars downloaded from the project's repositories: `android { r8 { version = ... } }` in `settings.gradle` if set, then
 * [StringOption.R8_VERSION_OVERRIDE], otherwise [R8Version.VERSION_AGP_WAS_SHIPPED_WITH].
 */
class R8FromMaven(val r8Classpath: FileCollection, val version: String) {
  companion object {
    const val R8_GROUP: String = "com.android.tools"
    const val R8_MODULE: String = "r8"

    fun create(project: Project, projectOptions: ProjectOptions, settingsR8Version: String? = null): R8FromMaven =
      create(
        project,
        projectOptions::get,
        settingsR8Version,
        projectOptions.get(BooleanOption.R8_IGNORE_VERSION_COMPATIBILITY_CHECK),
      )

    fun create(project: Project, stringOption: (option: StringOption) -> String?): R8FromMaven = create(project, stringOption, null, false)

    /**
     * Returns R8 [R8Version.VERSION_AGP_WAS_SHIPPED_WITH] without reading any version override, so nothing is validated or logged.
     *
     * For plugins that don't run R8 but still need an [R8FromMaven] for their project services.
     */
    fun withDefaultVersion(project: Project): R8FromMaven = create(project, { null }, null, false)

    /**
     * Resolves the R8 compiler JARs, prioritizing [settingsR8Version] (from `android { r8 { version = ... } }` in `settings.gradle`) over
     * [StringOption.R8_VERSION_OVERRIDE], falling back to [R8Version.VERSION_AGP_WAS_SHIPPED_WITH].
     *
     * The returned [r8Classpath] is resolved lazily when read. If `com.android.tools:r8` cannot be resolved from the project's
     * repositories, reading [r8Classpath] fails with an [InvalidUserDataException] explaining where AGP downloads R8 from and how to
     * override the version.
     *
     * Same-major overrides (including downgrades) are allowed, unparseable versions skip validation, and a custom version is logged at info
     * level once per build. When [ignoreVersionCompatibilityCheck] is `true`, skips the major-version compatibility check (builds may still
     * fail at execution time if binary incompatible).
     *
     * @throws InvalidUserDataException if the override's major version differs from [R8Version.VERSION_AGP_WAS_SHIPPED_WITH] and
     *   [ignoreVersionCompatibilityCheck] is `false`
     */
    fun create(
      project: Project,
      stringOption: (option: StringOption) -> String?,
      settingsR8Version: String?,
      ignoreVersionCompatibilityCheck: Boolean,
    ): R8FromMaven {
      // A blank value means it isn't set, e.g. -Pandroid.r8.versionOverride= on the command line.
      val settingsVersion = settingsR8Version?.trim()?.ifEmpty { null }
      val propertyVersion = stringOption(StringOption.R8_VERSION_OVERRIDE)?.trim()?.ifEmpty { null }
      val version = settingsVersion ?: propertyVersion ?: R8Version.VERSION_AGP_WAS_SHIPPED_WITH
      // Where a custom version was set, for messages, or null for the default version.
      val overrideSource =
        when {
          settingsVersion != null -> "android { r8 { version = \"$settingsVersion\" } } in settings.gradle"
          propertyVersion != null -> "Gradle property ${StringOption.R8_VERSION_OVERRIDE.propertyName}=$propertyVersion"
          else -> null
        }
      if (overrideSource != null) {
        if (!ignoreVersionCompatibilityCheck) {
          checkR8VersionCompatibility(version, overrideSource)
        }
        // Once per build rather than once per project. Keyed by version in case included builds use different versions.
        RunOnceBuildServiceImpl.RegistrationAction(project).execute().get().runOnce(version, R8FromMaven::class.java.name) {
          project.logger.info("Using custom R8 version $version")
        }
      }

      val configuration = createDetachedConfiguration(project, version)
      // Lenient so resolution failures land in artifacts.failures and can be rethrown below with an actionable hint.
      val artifacts = configuration.incoming.artifactView { it.lenient(true) }.artifacts
      val r8Classpath =
        project.files(
          artifacts.resolvedArtifacts.map { resolvedArtifacts ->
            val failures = artifacts.failures
            if (failures.isNotEmpty()) {
              throw unresolvedR8Exception(version, failures)
            }
            resolvedArtifacts.map { it.file }
          }
        )

      return R8FromMaven(r8Classpath, version)
    }

    @VisibleForTesting
    internal fun createDetachedConfiguration(project: Project, version: String): Configuration =
      project.configurations.detachedConfiguration(project.dependencies.create("$R8_GROUP:$R8_MODULE:$version")).also {
        it.isTransitive = true
        it.isCanBeConsumed = false
        it.isCanBeResolved = true
        it.description = "Detached configuration for resolving R8 $version."
      }

    @VisibleForTesting
    internal fun unresolvedR8Exception(version: String, failures: Collection<Throwable>): InvalidUserDataException {
      val details = failures.joinToString("\n") { formatResolutionFailure(it) }
      // Attach the underlying failures as suppressed rather than cause: ModuleVersionResolveException is @Contextual in Gradle, whereas
      // InvalidUserDataException is not, so setting cause makes Gradle's ExceptionAnalyser skip our message in '* What went wrong:'.
      return InvalidUserDataException(
          "Could not resolve $R8_GROUP:$R8_MODULE:$version. The Android Gradle Plugin downloads R8 from your project's " +
            "repositories (usually google()); make sure it is available there, or configure " +
            "`android { r8 { version = ... } }` in settings.gradle (or ${StringOption.R8_VERSION_OVERRIDE.propertyName}) " +
            "to a version available in your repositories.\n$details"
        )
        .also { exception -> failures.forEach(exception::addSuppressed) }
    }

    private fun formatResolutionFailure(failure: Throwable): String {
      val messages = ArrayList<String>()
      val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
      var current: Throwable? = failure
      while (current != null && visited.add(current)) {
        val message = current.message?.trim()?.takeIf { it.isNotEmpty() } ?: current.toString()
        if (messages.none { it == message || it.contains(message) }) {
          messages.add(message)
        }
        current = current.cause
      }
      return messages.joinToString("\nCaused by: ")
    }

    private fun checkR8VersionCompatibility(versionOverride: String, overrideSource: String) {
      val shippedVersion = R8Version.VERSION_AGP_WAS_SHIPPED_WITH
      val shippedMajor = ShrinkerVersion.tryParse(shippedVersion)?.let { Version.parse(it.asString()).major } ?: return
      val overrideMajor = ShrinkerVersion.tryParse(versionOverride)?.let { Version.parse(it.asString()).major } ?: return
      if (overrideMajor != shippedMajor) {
        val direction = if (overrideMajor < shippedMajor) "older" else "newer"
        throw InvalidUserDataException(
          "$overrideSource uses R8 major version $overrideMajor, which is $direction than R8 $shippedVersion (major version " +
            "$shippedMajor) that this version of the Android Gradle Plugin was compiled against. Only $shippedMajor.x versions are " +
            "binary compatible; remove the override, use an R8 $shippedMajor.x version ($shippedVersion or newer for tested " +
            "compatibility), or set Gradle property ${BooleanOption.R8_IGNORE_VERSION_COMPATIBILITY_CHECK.propertyName}=true " +
            "(which may fail at execution time)."
        )
      }
    }
  }
}

/**
 * The [ShrinkerVersion] the build runs, for filtering version-targeted consumer rules (`META-INF/com.android.tools/r8-from-...`).
 *
 * Falls back to [ShrinkerVersion.R8] when the version override cannot be parsed as a version (for example, a dynamic version), matching the
 * leniency of [R8FromMaven.create].
 */
fun effectiveShrinkerVersion(r8FromMaven: R8FromMaven): ShrinkerVersion =
  ShrinkerVersion.tryParse(r8FromMaven.version) ?: ShrinkerVersion.R8

/**
 * Warns once per build if `com.android.tools:r8` is declared directly in the project's (or root project's, when Project Isolation is off)
 * `buildscript` classpath configuration.
 *
 * Only direct dependencies are inspected (without resolving the configuration) so third-party plugins that pull R8 transitively for their
 * own use do not trigger false warnings.
 */
internal fun checkForBuildscriptR8Dependency(
  project: Project,
  globalIssueReporter: () -> IssueReporter,
  isProjectIsolationActive: Boolean,
) {
  val projectsToCheck = buildList {
    add(project)
    if (!isProjectIsolationActive && project.path != Project.PATH_SEPARATOR) {
      // IsolatedProject does not expose buildscript; guarded by !isProjectIsolationActive.
      @Suppress("GradleProjectIsolation") val rootProject = project.rootProject
      add(rootProject)
    }
  }
  // Key runOnce on GlobalSyncIssueService's per-classloader name so that if subprojects load AGP in distinct classloaders, each
  // classloader's GlobalSyncIssueService still records the warning for its ModelBuilder to drain.
  val classLoaderScopeKey = getBuildServiceName(SyncIssueReporterImpl.GlobalSyncIssueService::class.java)
  for (targetProject in projectsToCheck) {
    val r8Dependency =
      targetProject.buildscript.configurations.findByName(ScriptHandler.CLASSPATH_CONFIGURATION)?.dependencies?.firstOrNull {
        it.group == R8FromMaven.R8_GROUP && it.name == R8FromMaven.R8_MODULE
      } ?: continue
    RunOnceBuildServiceImpl.RegistrationAction(project).execute().get().runOnce(
      "$classLoaderScopeKey:${targetProject.path}",
      "BuildscriptR8DependencyCheck",
    ) {
      val version = r8Dependency.version?.takeIf { it.isNotBlank() } ?: "<version>"
      val buildscriptLocation =
        if (targetProject.path == Project.PATH_SEPARATOR) {
          "the root project's buildscript"
        } else {
          "project '${targetProject.path}' buildscript"
        }
      // Route both root and subproject warnings through GlobalSyncIssueService so plugins without a ModelBuilder (e.g.
      // FusedLibraryPlugin or KotlinMultiplatformAndroidPlugin) do not silently drop warnings during IDE sync.
      globalIssueReporter()
        .reportWarning(
          IssueReporter.Type.R8_VERSION_MISMATCH,
          """
            |Adding ${R8FromMaven.R8_GROUP}:${R8FromMaven.R8_MODULE} directly to $buildscriptLocation classpath no longer overrides the R8 version used by the Android Gradle Plugin.
            |Remove it from buildscript dependencies and configure the R8 version using the Android Settings plugin (`com.android.settings`) in settings.gradle(.kts) instead:
            |  android {
            |    r8 {
            |      version = "$version"
            |    }
            |  }
            """
            .trimMargin(),
        )
    }
  }
}
