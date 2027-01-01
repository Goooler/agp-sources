/*
 * Copyright (C) 2019 The Android Open Source Project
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

package com.android.build.gradle.internal.dexing

import com.android.build.gradle.internal.LoggerWrapper
import com.android.build.gradle.internal.errors.MessageReceiverImpl
import com.android.build.gradle.internal.profile.ProfileAwareWorkAction
import com.android.build.gradle.internal.services.R8D8ThreadPoolBuildService
import com.android.build.gradle.internal.tasks.DexArchiveBuilderTaskDelegate
import com.android.builder.dexing.ClassBucket
import com.android.builder.dexing.DependencyGraphUpdater
import com.android.builder.dexing.DexArchiveBuilder
import com.android.builder.dexing.DexArchiveBuilderException
import com.android.builder.dexing.MutableDependencyGraph
import com.android.ide.common.blame.MessageReceiver
import com.android.utils.FileUtils
import com.google.common.io.Closer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.util.Spliterator
import java.util.Spliterators
import java.util.stream.StreamSupport
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.tooling.BuildException

/** Work action to process a bucket of class files. */
abstract class DexWorkAction : ProfileAwareWorkAction<DexWorkActionParams>() {

  override fun run() {
    try {
      launchProcessing(
        parameters,
        MessageReceiverImpl(
          parameters.dexSpec.get().dexParams.errorFormatMode,
          Logging.getLogger(DexArchiveBuilderTaskDelegate::class.java),
        ),
      )
    } catch (e: Exception) {
      throw BuildException(e.message, e)
    }
  }
}

/** Parameters for running [DexWorkAction]. */
abstract class DexWorkActionParams : ProfileAwareWorkAction.Parameters() {
  abstract val dexSpec: Property<IncrementalDexSpec>
  abstract val r8D8ThreadPoolBuildService: Property<R8D8ThreadPoolBuildService>
}

fun launchProcessing(dexWorkActionParams: DexWorkActionParams, receiver: MessageReceiver) {
  val dexParams = dexWorkActionParams.dexSpec.get().dexParams
  val desugarBootclasspath = DexArchiveBuilderTaskDelegate.sharedState.getService(dexParams.desugarBootclasspath).service
  val desugarClasspath = DexArchiveBuilderTaskDelegate.sharedState.getService(dexParams.desugarClasspath).service
  // DexArchiveBuilderTaskDelegate created the class path providers with the isolated R8 ClassLoader of the task, and keeps that
  // ClassLoader open until all workers are done. The dex builder must come from the same ClassLoader as the providers.
  val r8ClassLoader = desugarBootclasspath.javaClass.classLoader
  val createDexArchiveBuilder = {
    createR8Tools(r8ClassLoader)
      .createD8DexBuilder(
        minSdkVersion = dexParams.minSdkVersion,
        debuggable = dexParams.debuggable,
        dexPerClass = dexParams.dexPerClass,
        withDesugaring = dexParams.withDesugaring,
        desugarBootclasspath = desugarBootclasspath,
        desugarClasspath = desugarClasspath,
        coreLibDesugarConfig = dexParams.coreLibDesugarConfig,
        enableApiModeling = dexParams.enableApiModeling,
        messageReceiver = receiver,
        useNoOpGlobalSyntheticsConsumer = dexParams.useNoOpGlobalSyntheticsConsumer,
        d8ExecutorService = dexWorkActionParams.r8D8ThreadPoolBuildService.orNull?.threadPool,
      )
  }
  wrapIsolatedR8Failures {
    if (dexWorkActionParams.dexSpec.get().isIncremental) {
      processIncrementally(createDexArchiveBuilder, dexWorkActionParams)
    } else {
      processNonIncrementally(createDexArchiveBuilder, dexWorkActionParams)
    }
  }
}

private fun processIncrementally(createDexArchiveBuilder: () -> DexArchiveBuilder, dexWorkActionParams: DexWorkActionParams) {
  with(dexWorkActionParams.dexSpec.get()) {
    val desugarGraph = desugarGraphFile?.let {
      try {
        readDesugarGraph(desugarGraphFile)
      } catch (e: Exception) {
        loggerWrapper.warning(
          "Failed to read desugaring graph." +
            " Cause: ${e.javaClass.simpleName}, message: ${e.message}.\n" +
            "Fall back to non-incremental mode."
        )
        processNonIncrementally(createDexArchiveBuilder, dexWorkActionParams)
        return@processIncrementally
      }
    }

    // Compute impacted files based on the changed files and the desugaring graph (if
    // desugaring is enabled)
    val unchangedButImpactedFiles = desugarGraph?.getAllDependents(changedFiles) ?: emptySet()
    val changedOrImpactedFiles = changedFiles + unchangedButImpactedFiles

    // Remove stale nodes in the desugaring graph (stale dex outputs have been removed earlier
    // before the workers are launched)
    desugarGraph?.let { graph ->
      // Note that the `changedOrImpactedFiles` set may contain added files, which should not
      // exist in the graph and will be ignored.
      changedOrImpactedFiles.forEach { graph.removeNode(it) }
    }

    // Process only input files that are modified, added, or unchanged-but-impacted
    val filter: (File, String) -> Boolean = { rootPath: File, relativePath: String ->
      // Note that the `changedOrImpactedFiles` set may contain removed files, but those files
      // will not be selected as candidates in the process() method and therefore will not
      // make it to this filter.
      rootPath in changedOrImpactedFiles /* for jars (we don't track class files in jars) */ ||
        rootPath.resolve(relativePath) in changedOrImpactedFiles /* for class files in dirs */
    }
    process(
      createDexArchiveBuilder = createDexArchiveBuilder,
      inputClassFiles = inputClassFiles,
      inputFilter = filter,
      dexOutputPath = dexOutputPath,
      globalSyntheticsOutput = globalSyntheticsOutput,
      desugarGraphUpdater = desugarGraph,
    )

    // Store the desugaring graph for use in the next build. If dexing failed earlier, it is
    // intended that we will not store the graph as the graph is only meant to contain info
    // about a previous successful build.
    desugarGraphFile?.let { writeDesugarGraph(it, desugarGraph!!) }
  }
}

private fun processNonIncrementally(createDexArchiveBuilder: () -> DexArchiveBuilder, dexWorkActionParams: DexWorkActionParams) {
  // Dex outputs have been removed earlier before the workers are launched)

  with(dexWorkActionParams.dexSpec.get()) {
    val desugarGraph = desugarGraphFile?.let { MutableDependencyGraph<File>() }

    process(
      createDexArchiveBuilder = createDexArchiveBuilder,
      inputClassFiles = inputClassFiles,
      inputFilter = { _, _ -> true },
      dexOutputPath = dexOutputPath,
      globalSyntheticsOutput = globalSyntheticsOutput,
      desugarGraphUpdater = desugarGraph,
    )

    // Store the desugaring graph for use in the next build. If dexing failed earlier, it is
    // intended that we will not store the graph as the graph is only meant to contain info
    // about a previous successful build.
    desugarGraphFile?.let {
      FileUtils.mkdirs(it.parentFile)
      writeDesugarGraph(it, desugarGraph!!)
    }
  }
}

private fun process(
  createDexArchiveBuilder: () -> DexArchiveBuilder,
  inputClassFiles: ClassBucket,
  inputFilter: (File, String) -> Boolean,
  dexOutputPath: File,
  globalSyntheticsOutput: File?,
  desugarGraphUpdater: DependencyGraphUpdater<File>?,
) {
  val inputRoots = inputClassFiles.bucketGroup.getRoots()
  inputRoots.forEach { loggerWrapper.verbose("Dexing '${it.path}' to '${dexOutputPath.path}'") }
  try {
    Closer.create().use { closer ->
      inputClassFiles.getClassFiles(filter = inputFilter, closer = closer).use { classFiles ->
        val iterator = classFiles.iterator()
        if (!iterator.hasNext()) {
          return
        }
        val entries = StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED), false)
        createDexArchiveBuilder().convert(entries, dexOutputPath.toPath(), globalSyntheticsOutput?.toPath(), desugarGraphUpdater)
      }
    }
  } catch (ex: DexArchiveBuilderException) {
    throw DexArchiveBuilderException("Failed to process: ${inputRoots.joinToString(", ") { it.path }}", ex)
  }
}

fun readDesugarGraph(desugarGraphFile: File): MutableDependencyGraph<File> {
  return ObjectInputStream(FileInputStream(desugarGraphFile).buffered()).use {
    @Suppress("UNCHECKED_CAST")
    it.readObject() as MutableDependencyGraph<File>
  }
}

fun writeDesugarGraph(desugarGraphFile: File, desugarGraph: MutableDependencyGraph<File>) {
  ObjectOutputStream(FileOutputStream(desugarGraphFile).buffered()).use { it.writeObject(desugarGraph) }
}

private val loggerWrapper = LoggerWrapper.getLogger(DexWorkAction::class.java)
