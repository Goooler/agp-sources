/*
 * Copyright (C) 2018 The Android Open Source Project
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

package com.android.build.gradle.internal.tasks

import com.android.SdkConstants
import com.android.build.api.artifact.SingleArtifact
import com.android.build.gradle.internal.component.ApkCreationConfig
import com.android.build.gradle.internal.errors.MessageReceiverImpl
import com.android.build.gradle.internal.profile.ProfileAwareWorkAction
import com.android.build.gradle.internal.scope.InternalArtifactType
import com.android.build.gradle.internal.services.Aapt2Input
import com.android.build.gradle.internal.services.getAapt2Executable
import com.android.build.gradle.internal.signing.SigningConfigDataProvider
import com.android.build.gradle.internal.signing.SigningInputs
import com.android.build.gradle.internal.tasks.factory.VariantTaskCreationAction
import com.android.build.gradle.internal.utils.setDisallowChanges
import com.android.build.gradle.options.BooleanOption
import com.android.build.gradle.options.SyncOptions
import com.android.buildanalyzer.common.TaskCategory
import com.android.tools.build.bundletool.androidtools.Aapt2Command
import com.android.tools.build.bundletool.commands.BuildApksCommand
import com.android.tools.build.bundletool.commands.BuildApksCommand.ApkBuildMode
import com.android.utils.FileUtils
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ForkJoinPool
import java.util.zip.ZipInputStream
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider

/** Task that generates the standalone from a bundle. */
@CacheableTask
@BuildAnalyzer(primaryTaskCategory = TaskCategory.APK_PACKAGING)
abstract class BundleToStandaloneApkTask : NonIncrementalTask(), SigningInputs, UsesSigningConfigEncryptionBuildService {

  @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val bundle: RegularFileProperty

  @get:Nested abstract val aapt2: Aapt2Input

  @get:OutputFile abstract val outputFile: RegularFileProperty

  private lateinit var tempDirectory: File

  @get:Nested
  lateinit var signingConfigData: SigningConfigDataProvider
    private set

  abstract override val signingKeystoreFile: ConfigurableFileCollection

  @get:Internal abstract val suppressWeakSigningKeyWarning: Property<Boolean>

  @get:Internal abstract val errorFormatMode: Property<SyncOptions.ErrorFormatMode>

  override fun doTaskAction() {
    workerExecutor.noIsolation().submit(BundleToolRunnable::class.java) {
      it.initializeFromBaseTask(this)
      it.bundleFile.set(bundle)
      it.aapt2File.set(aapt2.getAapt2Executable().toFile())
      it.outputFile.set(outputFile)
      it.temporaryDir.set(tempDirectory)
      signingConfigData
        .resolve { signingConfigEncryptionService.orNull }
        ?.let { config ->
          it.signingConfigName.set(config.name)
          it.keystoreFile.set(config.storeFile)
          it.keystorePassword.set(config.storePassword)
          it.keyAlias.set(config.keyAlias)
          it.keyPassword.set(config.keyPassword)
        }
      it.suppressWeakSigningKeyWarning.set(suppressWeakSigningKeyWarning)
      it.errorFormatMode.set(errorFormatMode)
    }
  }

  abstract class Params : ProfileAwareWorkAction.Parameters() {
    abstract val bundleFile: RegularFileProperty
    abstract val aapt2File: Property<File>
    abstract val outputFile: RegularFileProperty
    abstract val temporaryDir: Property<File>
    abstract val signingConfigName: Property<String>
    abstract val keystoreFile: Property<File>
    abstract val keystorePassword: Property<String>
    abstract val keyAlias: Property<String>
    abstract val keyPassword: Property<String>
    abstract val suppressWeakSigningKeyWarning: Property<Boolean>
    abstract val errorFormatMode: Property<SyncOptions.ErrorFormatMode>
  }

  abstract class BundleToolRunnable : ProfileAwareWorkAction<Params>() {
    override fun run() {
      FileUtils.deleteIfExists(parameters.outputFile.asFile.get())
      FileUtils.cleanOutputDir(parameters.temporaryDir.get())

      val outputApksBundle = parameters.temporaryDir.get().toPath().resolve("universal_bundle.apks")

      generateUniversalApkBundle(outputApksBundle)
      extractUniversalApk(outputApksBundle)
    }

    private fun generateUniversalApkBundle(outputApksBundle: Path) {
      val command =
        BuildApksCommand.builder()
          .setExecutorService(MoreExecutors.listeningDecorator(ForkJoinPool.commonPool()))
          .setBundlePath(parameters.bundleFile.asFile.get().toPath())
          .setOutputFile(outputApksBundle)
          .setAapt2Command(Aapt2Command.createFromExecutablePath(parameters.aapt2File.get().toPath()))
          .setSigningConfiguration(
            keystoreFile = parameters.keystoreFile.orNull,
            keystorePassword = parameters.keystorePassword.orNull,
            keyAlias = parameters.keyAlias.orNull,
            keyPassword = parameters.keyPassword.orNull,
            signingConfigName = parameters.signingConfigName.orNull,
            suppressWeakSigningKeyWarning = parameters.suppressWeakSigningKeyWarning.get(),
            messageReceiver =
              MessageReceiverImpl(parameters.errorFormatMode.get(), Logging.getLogger(BundleToStandaloneApkTask::class.java)),
          )

      command.setApkBuildMode(ApkBuildMode.UNIVERSAL)

      command.build().execute()
    }

    private fun extractUniversalApk(outputApksBundle: Path) {
      ZipInputStream(Files.newInputStream(outputApksBundle).buffered()).use { zipInputStream ->
        var found = false
        while (true) {
          val entry = zipInputStream.nextEntry ?: break
          if (entry.name.endsWith(".apk")) {
            if (found) {
              throw IOException("Expected bundle to contain the single universal apk, but contained multiple: $outputApksBundle")
            }
            Files.copy(zipInputStream, parameters.outputFile.asFile.get().toPath(), StandardCopyOption.REPLACE_EXISTING)
            found = true
          }
        }
        if (!found) {
          throw IOException("Expected bundle to contain the single universal apk, but contained none: $outputApksBundle")
        }
      }
    }
  }

  class CreationAction(creationConfig: ApkCreationConfig) :
    VariantTaskCreationAction<BundleToStandaloneApkTask, ApkCreationConfig>(creationConfig) {

    override val name: String
      get() = computeTaskName("package", "UniversalApk")

    override val type: Class<BundleToStandaloneApkTask>
      get() = BundleToStandaloneApkTask::class.java

    override fun handleProvider(taskProvider: TaskProvider<BundleToStandaloneApkTask>) {
      super.handleProvider(taskProvider)
      // Mirrors logic in OutputFactory.getOutputFileName, but without splits.
      val suffix = if (creationConfig.signingConfig?.hasConfig() == true) SdkConstants.DOT_ANDROID_PACKAGE else "-unsigned.apk"
      creationConfig.artifacts
        .setInitialProvider(taskProvider, BundleToStandaloneApkTask::outputFile)
        .withName(creationConfig.services.projectInfo.getProjectBaseName().map { "$it-${creationConfig.baseName}-universal$suffix" })
        .on(SingleArtifact.APK_FROM_BUNDLE)
    }

    override fun configure(task: BundleToStandaloneApkTask) {
      super.configure(task)

      creationConfig.artifacts.setTaskInputToFinalProduct(InternalArtifactType.INTERMEDIARY_BUNDLE, task.bundle)
      creationConfig.services.initializeAapt2Input(task.aapt2, task)
      if (SigningConfigDataProvider.needsEncryptionService(creationConfig)) {
        UsesSigningConfigEncryptionBuildService.ConfigureAction.configure(task)
      }
      task.tempDirectory = creationConfig.paths.getIncrementalDir(name)
      task.signingConfigData = SigningConfigDataProvider.create(creationConfig)
      creationConfig.signingConfig?.let { config -> task.signingKeystoreFile.from(config.storeFile.map { listOf(it) }.orElse(emptyList())) }
      task.signingKeystoreFile.disallowChanges()
      task.suppressWeakSigningKeyWarning.setDisallowChanges(
        creationConfig.debuggable || creationConfig.services.projectOptions[BooleanOption.SUPPRESS_WEAK_SIGNING_KEY_WARNING]
      )
      task.errorFormatMode.setDisallowChanges(SyncOptions.getErrorFormatMode(creationConfig.services.projectOptions))
    }
  }
}
