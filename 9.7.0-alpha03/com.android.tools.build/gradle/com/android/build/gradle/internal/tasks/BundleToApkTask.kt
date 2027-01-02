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
import com.android.utils.FileUtils
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.util.concurrent.ForkJoinPool
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider

/** Task that generates APKs from a bundle. All the APKs are bundled into a single zip file. */
@CacheableTask
@BuildAnalyzer(primaryTaskCategory = TaskCategory.APK_PACKAGING)
abstract class BundleToApkTask : NonIncrementalTask(), SigningInputs, UsesSigningConfigEncryptionBuildService {

  @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val bundle: RegularFileProperty

  @get:Nested abstract val aapt2: Aapt2Input

  @get:Nested
  lateinit var signingConfigData: SigningConfigDataProvider
    private set

  abstract override val signingKeystoreFile: ConfigurableFileCollection

  @get:OutputFile abstract val outputFile: RegularFileProperty

  @get:Input abstract val enableLocalTesting: Property<Boolean>

  @get:Internal abstract val suppressWeakSigningKeyWarning: Property<Boolean>

  @get:Internal abstract val errorFormatMode: Property<SyncOptions.ErrorFormatMode>

  override fun doTaskAction() {
    workerExecutor.noIsolation().submit(BundleToolRunnable::class.java) {
      it.initializeFromBaseTask(this)
      it.bundleFile.set(bundle)
      it.aapt2File.set(aapt2.getAapt2Executable().toFile())
      it.outputFile.set(outputFile)
      signingConfigData
        .resolve { signingConfigEncryptionService.orNull }
        ?.let { config ->
          it.signingConfigName.set(config.name)
          it.keystoreType.set(config.storeType)
          it.keystoreFile.set(config.storeFile)
          it.keystorePassword.set(config.storePassword)
          it.keyAlias.set(config.keyAlias)
          it.keyPassword.set(config.keyPassword)
        }
      it.enableLocalTesting.set(enableLocalTesting)
      it.suppressWeakSigningKeyWarning.set(suppressWeakSigningKeyWarning)
      it.errorFormatMode.set(errorFormatMode)
    }
  }

  abstract class Params : ProfileAwareWorkAction.Parameters() {

    abstract val bundleFile: RegularFileProperty
    abstract val aapt2File: Property<File>
    abstract val outputFile: RegularFileProperty
    abstract val signingConfigName: Property<String>
    abstract val keystoreType: Property<String>
    abstract val keystoreFile: Property<File>
    abstract val keystorePassword: Property<String>
    abstract val keyAlias: Property<String>
    abstract val keyPassword: Property<String>
    abstract val enableLocalTesting: Property<Boolean>
    abstract val suppressWeakSigningKeyWarning: Property<Boolean>
    abstract val errorFormatMode: Property<SyncOptions.ErrorFormatMode>
  }

  abstract class BundleToolRunnable : ProfileAwareWorkAction<Params>() {

    override fun run() {
      FileUtils.deleteIfExists(parameters.outputFile.asFile.get())

      val command =
        BuildApksCommand.builder()
          .setExecutorService(MoreExecutors.listeningDecorator(ForkJoinPool.commonPool()))
          .setBundlePath(parameters.bundleFile.asFile.get().toPath())
          .setOutputFile(parameters.outputFile.asFile.get().toPath())
          .setAapt2Command(Aapt2Command.createFromExecutablePath(parameters.aapt2File.get().toPath()))
          .setSigningConfiguration(
            keystoreFile = parameters.keystoreFile.orNull,
            keystorePassword = parameters.keystorePassword.orNull,
            keyAlias = parameters.keyAlias.orNull,
            keyPassword = parameters.keyPassword.orNull,
            signingConfigName = parameters.signingConfigName.orNull,
            suppressWeakSigningKeyWarning = parameters.suppressWeakSigningKeyWarning.get(),
            messageReceiver = MessageReceiverImpl(parameters.errorFormatMode.get(), Logging.getLogger(BundleToApkTask::class.java)),
          )
          .setLocalTestingMode(parameters.enableLocalTesting.get())
          .setEnableApkSerializerWithoutBundleRecompression(true)

      command.build().execute()
    }
  }

  class CreationAction(creationConfig: ApkCreationConfig) : VariantTaskCreationAction<BundleToApkTask, ApkCreationConfig>(creationConfig) {

    override val name: String
      get() = computeTaskName("makeApkFromBundleFor")

    override val type: Class<BundleToApkTask>
      get() = BundleToApkTask::class.java

    override fun handleProvider(taskProvider: TaskProvider<BundleToApkTask>) {
      super.handleProvider(taskProvider)
      creationConfig.artifacts
        .setInitialProvider(taskProvider, BundleToApkTask::outputFile)
        .withName("bundle.apks")
        .on(InternalArtifactType.APKS_FROM_BUNDLE)
    }

    override fun configure(task: BundleToApkTask) {
      super.configure(task)

      creationConfig.artifacts.setTaskInputToFinalProduct(InternalArtifactType.INTERMEDIARY_BUNDLE, task.bundle)
      creationConfig.services.initializeAapt2Input(task.aapt2, task)
      if (SigningConfigDataProvider.needsEncryptionService(creationConfig)) {
        UsesSigningConfigEncryptionBuildService.ConfigureAction.configure(task)
      }
      task.signingConfigData = SigningConfigDataProvider.create(creationConfig)
      creationConfig.signingConfig?.let { config -> task.signingKeystoreFile.from(config.storeFile.map { listOf(it) }.orElse(emptyList())) }
      task.signingKeystoreFile.disallowChanges()
      task.enableLocalTesting.set(creationConfig.services.projectOptions[BooleanOption.ENABLE_LOCAL_TESTING])
      task.suppressWeakSigningKeyWarning.setDisallowChanges(
        creationConfig.debuggable || creationConfig.services.projectOptions[BooleanOption.SUPPRESS_WEAK_SIGNING_KEY_WARNING]
      )
      task.errorFormatMode.setDisallowChanges(SyncOptions.getErrorFormatMode(creationConfig.services.projectOptions))
    }
  }
}
