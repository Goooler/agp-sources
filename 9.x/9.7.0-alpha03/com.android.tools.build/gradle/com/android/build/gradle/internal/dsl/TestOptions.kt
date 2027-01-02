/*
 * Copyright (C) 2013 The Android Open Source Project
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

package com.android.build.gradle.internal.dsl

import com.android.build.api.dsl.AgpTestSuite
import com.android.build.api.dsl.AndroidTestSuite
import com.android.build.api.dsl.BackupTestSuite
import com.android.build.api.dsl.RobolectricTestSuite
import com.android.build.api.dsl.ScreenshotTestSuite
import com.android.build.api.dsl.TargetSdkSpec
import com.android.build.api.dsl.TargetSdkVersion
import com.android.build.api.dsl.UnitTestSuite
import com.android.build.gradle.internal.services.DslServices
import com.android.build.gradle.internal.utils.updateIfChanged
import com.android.build.gradle.options.BooleanOption
import com.android.builder.errors.IssueReporter
import com.android.builder.model.TestOptions.Execution
import com.android.builder.model.v2.ide.ProjectType
import com.android.utils.HelpfulEnumConverter
import com.google.common.base.Preconditions
import com.google.common.base.Verify
import java.util.IdentityHashMap
import javax.inject.Inject
import org.gradle.api.Action
import org.gradle.api.Incubating
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.PolymorphicDomainObjectContainer
import org.gradle.api.tasks.testing.Test

abstract class TestOptions @Inject constructor(private val dslServices: DslServices) : com.android.build.api.dsl.TestOptions {

  private val executionConverter = HelpfulEnumConverter<Execution>(Execution::class.java)

  private var _execution = Execution.HOST

  override val unitTests: UnitTestOptions = dslServices.newInstance(UnitTestOptions::class.java, dslServices)

  override var resultsDir: String? = null
  override var reportDir: String? = null
  override var animationsDisabled: Boolean = false

  override val managedDevices: ManagedDevices = dslServices.newInstance(ManagedDevices::class.java, dslServices)

  // (Implementing interface for kotlin)
  override val screenshotTests: NamedDomainObjectContainer<ScreenshotTestSuite> =
    dslServices.domainObjectContainer(ScreenshotTestSuite::class.java) { name ->
      checkScreenshotTestEnabled()
      dslServices.newDecoratedInstance(ScreenshotTestSuiteImpl::class.java, name, dslServices)
    }

  // (Implementing interface for kotlin)
  override val backupTests: NamedDomainObjectContainer<BackupTestSuite> =
    dslServices.domainObjectContainer(BackupTestSuite::class.java) { name ->
      checkBackupTestEnabled()
      dslServices.newDecoratedInstance(BackupTestSuiteImpl::class.java, name, dslServices)
    }

  // (Implementing interface for kotlin)
  override val unitTestSuites: NamedDomainObjectContainer<UnitTestSuite> =
    dslServices.domainObjectContainer(UnitTestSuite::class.java) { name ->
      checkTestSuiteContainerSupported("unitTestSuites")
      dslServices.newDecoratedInstance(UnitTestSuiteImpl::class.java, name, dslServices)
    }

  // (Implementing interface for kotlin)
  override val robolectricTests: NamedDomainObjectContainer<RobolectricTestSuite> =
    dslServices.domainObjectContainer(RobolectricTestSuite::class.java) { name ->
      checkTestSuiteContainerSupported("robolectricTests")
      dslServices.newDecoratedInstance(RobolectricTestSuiteImpl::class.java, name, dslServices)
    }

  // (Implementing interface for kotlin)
  override val androidTestSuites: NamedDomainObjectContainer<AndroidTestSuite> =
    dslServices.domainObjectContainer(AndroidTestSuite::class.java) { name ->
      if (checkTestSuiteContainerSupported("androidTestSuites", allowDynamicFeature = false)) {
        checkAndroidTestSuiteName(name)
      }
      dslServices.newDecoratedInstance(AndroidTestSuiteImpl::class.java, name, dslServices)
    }

  // (Implementing interface for kotlin)
  override fun managedDevices(action: com.android.build.api.dsl.ManagedDevices.() -> Unit) {
    action.invoke(managedDevices)
  }

  // Runtime only for groovy decorator to generate the closure based block
  fun managedDevices(action: Action<com.android.build.api.dsl.ManagedDevices>) {
    action.execute(managedDevices)
  }

  override var execution: String
    get() = Verify.verifyNotNull(executionConverter.reverse().convert(_execution), "No string representation for enum.")
    set(value) {
      @Suppress("NULLABILITY_MISMATCH_BASED_ON_JAVA_ANNOTATIONS")
      _execution = Preconditions.checkNotNull(executionConverter.convert(value), "The value of `execution` cannot be null.")
    }

  @Incubating
  override val emulatorControl: com.android.build.api.dsl.EmulatorControl =
    dslServices.newDecoratedInstance(EmulatorControl::class.java, dslServices)

  @Incubating override var instrumentInPrivateComputeCore: Boolean = false

  override fun unitTests(action: com.android.build.api.dsl.UnitTestOptions.() -> Unit) {
    action.invoke(unitTests)
  }

  /**
   * Configures unit test options.
   *
   * @since 1.2.0
   */
  fun unitTests(action: Action<UnitTestOptions>) {
    action.execute(unitTests)
  }

  fun getExecutionEnum(): Execution = _execution

  abstract class UnitTestOptions @Inject constructor(dslServices: DslServices) : com.android.build.api.dsl.UnitTestOptions {
    // Used by testTasks.all below, DSL docs generator can't handle diamond operator.
    private val testTasks = dslServices.domainObjectSet(Test::class.java)

    override var isReturnDefaultValues: Boolean = false
    override var isIncludeAndroidResources: Boolean = false

    fun all(configAction: Action<Test>) {
      testTasks.configureEach(configAction)
    }

    override fun all(configAction: (Test) -> Unit) {
      testTasks.configureEach(configAction)
    }

    /**
     * Configures a given test task. The configuration closures that were passed to {@link #all(Closure)} will be applied to it.
     *
     * <p>Not meant to be called from build scripts. The reason it exists is that tasks are created after the build scripts are evaluated,
     * so users have to "register" their configuration closures first and we can only apply them later.
     *
     * @since 1.2.0
     */
    fun applyConfiguration(task: Test) {
      testTasks.add(task)
    }
  }

  // (Implementing interface for kotlin)
  override fun emulatorControl(action: com.android.build.api.dsl.EmulatorControl.() -> Unit) {
    action.invoke(emulatorControl)
  }

  // Runtime only for groovy decorator to generate the closure based block
  fun emulatorControl(action: Action<com.android.build.api.dsl.EmulatorControl>) {
    action.execute(emulatorControl)
  }

  private var targetSdkVersion: TargetSdkVersion? = null

  override var targetSdk: Int?
    get() = targetSdkVersion?.apiLevel
    set(value) {
      if (dslServices.projectType != ProjectType.LIBRARY) {
        dslServices.issueReporter.reportError(
          IssueReporter.Type.GENERIC,
          RuntimeException("targetSdk is set as $value in testOptions for non library module"),
        )
      }
      targetSdk { version = value?.let { release(it) } }
    }

  override var targetSdkPreview: String?
    get() = targetSdkVersion?.codeName
    set(value) {
      if (dslServices.projectType != ProjectType.LIBRARY) {
        dslServices.issueReporter.reportError(
          IssueReporter.Type.GENERIC,
          RuntimeException("targetSdkPreview is set as $value in testOptions for non library module"),
        )
      }
      targetSdk { version = value?.let { preview(it) } }
    }

  // TODO(b/421964815): remove the support for groovy space assignment(e.g `targetSdk 24`).
  @Deprecated("To be removed after Gradle drops space assignment support", ReplaceWith("targetSdk { version = release(value) }"))
  open fun targetSdk(version: Int?) {
    this.targetSdk = version
  }

  override fun targetSdk(action: TargetSdkSpec.() -> Unit) {
    createTargetSdkSpec().also {
      action.invoke(it)
      updateIfChanged(targetSdkVersion, it.version) { version ->
        checkNonLibraryModule(version)
        targetSdkVersion = version
      }
    }
  }

  open fun targetSdk(action: Action<TargetSdkSpec>) {
    createTargetSdkSpec().also {
      action.execute(it)
      updateIfChanged(targetSdkVersion, it.version) { version ->
        checkNonLibraryModule(version)
        targetSdkVersion = version
      }
    }
  }

  @get:Deprecated("use customSuites")
  override val suites: PolymorphicDomainObjectContainer<AgpTestSuite> =
    dslServices.polymorphicDomainObjectContainer(AgpTestSuite::class.java).apply {
      registerFactory(AgpTestSuite::class.java) { name ->
        // Custom suites start with Android resources off. A suite opts in with hostJar { enableAndroidResources = true }.
        dslServices.newInstance(AgpTestSuiteImpl::class.java, name, dslServices, false)
      }
      addSuitesFrom(
        screenshotTests,
        "screenshot",
        ScreenshotAgpTestSuiteImpl::class.java,
        enabled = dslServices.projectOptions.get(BooleanOption.ENABLE_SCREENSHOT_TEST),
      )
      addSuitesFrom(
        backupTests,
        "backup",
        BackupAgpTestSuiteImpl::class.java,
        enabled = dslServices.projectOptions.get(BooleanOption.ENABLE_BACKUP_TEST) && isBackupTestSupported(),
      )
      addSuitesFrom(
        unitTestSuites,
        "unit",
        UnitAgpTestSuiteImpl::class.java,
        enabled = dslServices.projectOptions.get(BooleanOption.TEST_SUITE_SUPPORT) && dslServices.projectType != ProjectType.TEST,
      )
      addSuitesFrom(
        robolectricTests,
        "robolectric",
        RobolectricAgpTestSuiteImpl::class.java,
        enabled = dslServices.projectOptions.get(BooleanOption.TEST_SUITE_SUPPORT) && dslServices.projectType != ProjectType.TEST,
      )
      addSuitesFrom(
        androidTestSuites,
        "android",
        AndroidAgpTestSuiteImpl::class.java,
        enabled =
          dslServices.projectOptions.get(BooleanOption.TEST_SUITE_SUPPORT) &&
            dslServices.projectType != ProjectType.TEST &&
            dslServices.projectType != ProjectType.DYNAMIC_FEATURE,
        shouldBridge = { AndroidTestSuiteImpl.isValidSuiteName(it.name) },
      )
    }

  @Suppress("DEPRECATION") override val customSuites: NamedDomainObjectContainer<AgpTestSuite> = suites

  /**
   * Realizes suites registered in [source] so factory validation checks always run, and when [enabled] and [shouldBridge] allow, adds an
   * [implClass] suite to this container unless a suite with the same name already exists. Removing a suite from [source] removes its
   * bridged counterpart.
   */
  private fun <T : Any> NamedDomainObjectContainer<AgpTestSuite>.addSuitesFrom(
    source: NamedDomainObjectContainer<T>,
    kind: String,
    implClass: Class<out AgpTestSuite>,
    enabled: Boolean,
    shouldBridge: (T) -> Boolean = { true },
  ) {
    val bridgedBySource = IdentityHashMap<T, AgpTestSuite>()
    @Suppress("EagerGradleConfiguration") // Realizes registered suites so flag checks run and enabled suites are bridged into customSuites.
    source.all { suite ->
      if (!enabled || !shouldBridge(suite)) return@all
      val name = source.namer.determineName(suite)
      if (name in names) {
        dslServices.issueReporter.reportError(
          IssueReporter.Type.GENERIC,
          "Cannot add $kind test suite '$name' because a test suite with that name already exists. " +
            "Choose a unique name for each test suite.",
        )
      } else {
        val agpTestSuite = dslServices.newInstance(implClass, suite, dslServices)
        bridgedBySource[suite] = agpTestSuite
        add(agpTestSuite)
      }
    }
    source.whenObjectRemoved { suite ->
      val bridged = bridgedBySource.remove(suite) ?: return@whenObjectRemoved
      if (findByName(bridged.name) === bridged) {
        remove(bridged)
      }
    }
  }

  private fun checkScreenshotTestEnabled() {
    if (!dslServices.projectOptions.get(BooleanOption.ENABLE_SCREENSHOT_TEST)) {
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Compose Preview Screenshot Testing is an experimental feature. " +
          "To enable it, add 'android.experimental.enableScreenshotTest=true' to your gradle.properties file.",
      )
    }
  }

  private fun checkBackupTestEnabled() {
    if (!dslServices.projectOptions.get(BooleanOption.ENABLE_BACKUP_TEST)) {
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Automated Backup and Restore Testing is an experimental feature. " +
          "To enable it, add 'android.experimental.enableBackupTest=true' to your gradle.properties file.",
      )
    }
    if (!isBackupTestSupported()) {
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Automated Backup and Restore Testing is only supported in application modules ('com.android.application'). " +
          "Move this backup test suite to an application module.",
      )
    }
  }

  /** Reports an error and returns false if the test suites of [containerName] cannot be used in this module. */
  private fun checkTestSuiteContainerSupported(containerName: String, allowDynamicFeature: Boolean = true): Boolean {
    if (!allowDynamicFeature && dslServices.projectType == ProjectType.DYNAMIC_FEATURE) {
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "testOptions.$containerName is not supported in dynamic feature modules ('com.android.dynamic-feature').",
      )
      return false
    }
    if (dslServices.projectType == ProjectType.TEST) {
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "testOptions.$containerName is not supported in test modules ('com.android.test'). " +
          "Declare the test suite in the module under test.",
      )
      return false
    }
    if (!dslServices.projectOptions.get(BooleanOption.TEST_SUITE_SUPPORT)) {
      dslServices.issueReporter.reportError(
        IssueReporter.Type.TEST_SUITE_SUPPORT_EXPERIMENTAL,
        "Test suites are an experimental feature. To use testOptions.$containerName, " +
          "add '${BooleanOption.TEST_SUITE_SUPPORT.propertyName}=true' to your gradle.properties file.",
      )
      return false
    }
    return true
  }

  /** Reports an error if [name] cannot be used in the test application ID of an Android test suite. */
  private fun checkAndroidTestSuiteName(name: String) {
    if (!AndroidTestSuiteImpl.isValidSuiteName(name)) {
      val idTemplate = if (dslServices.projectType == ProjectType.LIBRARY) "<namespace>.test.$name" else "<tested applicationId>.test.$name"
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        "Android test suite name '$name' is not a valid package name segment. It is used in the test application ID " +
          "'$idTemplate', so it must start with a letter and contain only letters, digits and '_'.",
      )
    }
  }

  /** Backup tests need an app APK under test. */
  private fun isBackupTestSupported() = dslServices.projectType.let { it == null || it == ProjectType.APPLICATION }

  private fun createTargetSdkSpec(): TargetSdkSpecImpl {
    return dslServices.newDecoratedInstance(TargetSdkSpecImpl::class.java, dslServices).also { it.version = targetSdkVersion }
  }

  private fun checkNonLibraryModule(version: TargetSdkVersion?) {
    if (dslServices.projectType != ProjectType.LIBRARY && version != null) {
      val representation = if (version.codeName != null) "preview(\"${version.codeName}\")" else "release(${version.apiLevel})"
      dslServices.issueReporter.reportError(
        IssueReporter.Type.GENERIC,
        RuntimeException("targetSdk is set as version = $representation in testOptions for non library module"),
      )
    }
  }
}
