/*
 * Copyright (C) 2024 The Android Open Source Project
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

@file:JvmName("L8Tool")

package com.android.builder.dexing

import com.android.tools.r8.ByteDataView
import com.android.tools.r8.ClassFileConsumer
import com.android.tools.r8.CompilationMode
import com.android.tools.r8.DexIndexedConsumer
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.L8
import com.android.tools.r8.L8Command
import com.android.tools.r8.PartitionMapConsumer
import com.android.tools.r8.origin.Origin
import com.android.tools.r8.retrace.MappingPartition
import com.android.tools.r8.retrace.MappingPartitionFromKeySupplier
import com.android.tools.r8.retrace.MappingPartitionMetadata
import com.android.tools.r8.retrace.Partition
import com.android.tools.r8.retrace.PartitionCommand
import com.android.tools.r8.retrace.PartitionMappingSupplier
import com.android.utils.FileUtils
import com.google.common.util.concurrent.MoreExecutors
import java.io.BufferedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists

// Starting index to make sure output dex files' names differ from classes.dex
internal const val START_CLASSES_DEX_INDEX = 1000

internal const val L8_MAPPING_HEADER = "# L8 Desugaring Mapping"

enum class L8OutputMode {
  DexIndexed,
  ClassFile,
}

/**
 * Process desugar library jars with L8 for library desugaring.
 *
 * The processing can be run in two modes based on the [outputMode]. With [L8OutputMode.ClassFile], the desugar library jars are desugared
 * into class files which will be used as input for trace reference tool (see [runTraceReferenceTool]). With [L8OutputMode.DexIndexed], the
 * desugar library jars are processed into a dex file which will be packaged into apk/aab.
 *
 * @param inputClasses the class files to be desugared
 * @param output the output directory where the dex files will be written
 * @param libConfiguration the configuration of the desugared library
 * @param libraries the library dependencies
 * @param minSdkVersion the minimum sdk version
 * @param keepRules the keep rules to use for shrinking
 * @param isDebuggable whether the build is debuggable
 * @param outputMode the output mode of the dex files
 * @param inputArtProfile the input art profile to be rewritten (optional)
 * @param outputArtProfile the output art profile path (optional)
 * @param inputMappingFile the existing mapping file (e.g. from R8) to be merged with L8's mapping (optional)
 * @param outputMappingFile the path where the final merged mapping file should be written (optional)
 * @param inputPartitionMappingFile the existing partition mapping file (e.g. from R8) to be merged with L8's partition mapping (optional)
 * @param outputPartitionMappingFile the path where the final merged partition mapping file should be written (optional)
 * @param tempDir temporary directory for intermediate L8 mapping files (optional)
 * @param l8ExecutorService the [ExecutorService] L8 runs its work on. It is never shut down by this function; the caller owns its lifecycle
 */
fun runL8(
  inputClasses: Collection<Path>,
  output: Path,
  libConfiguration: String,
  libraries: Collection<Path>,
  minSdkVersion: Int,
  keepRules: KeepRulesConfig,
  isDebuggable: Boolean,
  outputMode: L8OutputMode,
  inputArtProfile: Path? = null,
  outputArtProfile: Path? = null,
  inputMappingFile: Path? = null,
  outputMappingFile: Path? = null,
  inputPartitionMappingFile: Path? = null,
  outputPartitionMappingFile: Path? = null,
  tempDir: Path? = null,
  l8ExecutorService: ExecutorService = MoreExecutors.newDirectExecutorService(),
) {
  val logger: Logger = Logger.getLogger("L8")
  if (logger.isLoggable(Level.FINE)) {
    logger.fine("*** Using L8 to process code ***")
    logger.fine("Program classes: $inputClasses")
    logger.fine("Special library configuration: $libConfiguration")
    logger.fine("Library classes: $libraries")
    logger.fine("Min Api level: $minSdkVersion")
    logger.fine("Is debuggable: $isDebuggable")
    keepRules.keepRulesFiles.forEach { logger.fine("Keep rules file: $it") }
    keepRules.keepRulesConfigurations.forEach { logger.fine("Keep rules configuration: $it") }
    logger.fine("Output mode: $outputMode")
  }
  FileUtils.cleanOutputDir(output.toFile())

  val programConsumer =
    when (outputMode) {
      // Create our own consumer to write out dex files. We do not want them to be named
      // classes.dex because it confuses the packager in legacy multidex mode.
      // See b/142452386.
      L8OutputMode.DexIndexed ->
        object : DexIndexedConsumer.ForwardingConsumer(null) {
          override fun accept(fileIndex: Int, data: ByteDataView?, descriptors: MutableSet<String>?, handler: DiagnosticsHandler?) {
            data ?: return

            val outputFile = output.resolve("classes${START_CLASSES_DEX_INDEX + fileIndex}.dex").toFile()
            outputFile.outputStream().buffered().use { it.write(data.buffer, data.offset, data.length) }
          }
        }
      L8OutputMode.ClassFile -> ClassFileConsumer.ArchiveConsumer(output.resolve("desugared-desugar-lib.jar"))
    }

  val l8CommandBuilder =
    L8Command.builder().addProgramFiles(inputClasses).addSpecialLibraryConfiguration(libConfiguration).addLibraryFiles(libraries)

  if (inputArtProfile != null && inputArtProfile.exists() && outputArtProfile != null) {
    wireArtProfileRewriting(l8CommandBuilder, inputArtProfile, outputArtProfile)
  }

  var r8MapId: String? = null
  if (inputMappingFile != null && Files.exists(inputMappingFile)) {
    r8MapId = extractMapId(inputMappingFile)
    if (r8MapId != null) {
      if (logger.isLoggable(Level.FINE)) {
        logger.fine("Stamping L8 Dex with R8 Map ID: $r8MapId")
      }

      l8CommandBuilder.addProguardConfiguration(
        listOf("-keepattributes SourceFile", "-renamesourcefileattribute \"r8-map-id-$r8MapId\""),
        Origin.unknown(),
      )
    } else {
      logger.warning("Could not find 'pg_map_id' in R8 mapping file at $inputMappingFile. L8 Dex will not be stamped with an ID.")
    }
  }

  val tempL8Mapping: Path? =
    if (outputMappingFile != null) {
      if (tempDir != null) Files.createTempFile(tempDir, "l8_map", ".txt") else Files.createTempFile("l8_map", ".txt")
    } else null

  if (tempL8Mapping != null) {
    l8CommandBuilder.setProguardMapOutputPath(tempL8Mapping)
  }

  val tempL8PartitionMapping: Path? =
    if (outputPartitionMappingFile != null) {
      if (tempDir != null) Files.createTempFile(tempDir, "l8_map", ".prt") else Files.createTempFile("l8_map", ".prt")
    } else null

  if (tempL8PartitionMapping != null) {
    runIfR8ApiSupported("partition map output") { l8CommandBuilder.setPartitionMapOutputPath(tempL8PartitionMapping) }
  }

  l8CommandBuilder
    .setMinApiLevel(minSdkVersion)
    .setMode(if (isDebuggable) CompilationMode.DEBUG else CompilationMode.RELEASE)
    .setProgramConsumer(programConsumer)

  if (keepRules.keepRulesFiles.isNotEmpty()) {
    l8CommandBuilder.addProguardConfigurationFiles(keepRules.keepRulesFiles)
  }

  if (keepRules.keepRulesConfigurations.isNotEmpty()) {
    l8CommandBuilder.addProguardConfiguration(keepRules.keepRulesConfigurations, Origin.unknown())
  }

  try {
    // Threading is controlled by the caller (e.g., R8D8ThreadPoolBuildService for tasks, or a
    // direct executor for artifact transforms and unit tests). Wrap the caller-owned executor
    // because L8.run(L8Command, ExecutorService) unconditionally calls ExecutorService.shutdown()
    // before returning, which would shut down a shared build-service thread pool and cause
    // RejectedExecutionException in subsequent D8/R8/L8 work in the same build.
    L8.run(l8CommandBuilder.build(), NonShuttingDownExecutorService(l8ExecutorService))

    if (outputMappingFile != null) {
      // Initialize Output with R8's mapping
      if (inputMappingFile != null && Files.exists(inputMappingFile)) {
        inputMappingFile.toFile().copyTo(outputMappingFile.toFile(), overwrite = true)
      } else {
        // R8 didn't produce a map (e.g. -dontobfuscate), but L8 might have.
        // Or neither did. We must ensure the output file exists.
        Files.createFile(outputMappingFile)
      }

      // Append L8's mapping
      if (tempL8Mapping != null && Files.exists(tempL8Mapping)) {
        if (logger.isLoggable(Level.FINE)) {
          logger.fine("Merging L8 mapping into main mapping file")
        }

        // Append L8 content to the output file
        Files.newOutputStream(outputMappingFile, StandardOpenOption.APPEND).use { outputStream ->
          Files.newBufferedReader(tempL8Mapping).use { reader ->
            outputStream.write("\n$L8_MAPPING_HEADER\n".toByteArray(StandardCharsets.UTF_8))

            // Strip headers (#) from the appended file.
            reader
              .lineSequence()
              .dropWhile { it.trimStart().startsWith("#") }
              .forEach { line ->
                outputStream.write(line.toByteArray(StandardCharsets.UTF_8))
                outputStream.write("\n".toByteArray(StandardCharsets.UTF_8))
              }
          }
        }
      }
    }
    if (outputPartitionMappingFile != null) {
      mergePartitionMappings(inputPartitionMappingFile, tempL8PartitionMapping, outputPartitionMappingFile, r8MapId, logger)
    }
  } finally {
    if (tempL8Mapping != null) {
      Files.deleteIfExists(tempL8Mapping)
    }
    if (tempL8PartitionMapping != null) {
      Files.deleteIfExists(tempL8PartitionMapping)
    }
  }
}

private fun extractMapId(mappingFile: Path): String? {
  if (!Files.exists(mappingFile)) return null

  Files.newBufferedReader(mappingFile, StandardCharsets.UTF_8).use { reader ->
    var line = reader.readLine()
    while (line != null) {
      val trimmed = line.trim()

      if (trimmed.startsWith("# pg_map_id:")) {
        return trimmed.substringAfter(":").trim()
      }

      if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
        return null
      }

      line = reader.readLine()
    }
  }
  return null
}

data class KeepRulesConfig(val keepRulesFiles: List<Path>, val keepRulesConfigurations: List<String>)

/**
 * A view of a caller-owned [delegate] that forwards task submissions but never shuts the delegate down, because `L8.run(L8Command,
 * ExecutorService)` calls [shutdown] on the executor it is given before returning.
 *
 * [shutdown] and [shutdownNow] only mark this view as shut down, and [isShutdown], [isTerminated] and [awaitTermination] then report it as
 * terminated, so callers that wait for termination (including the default `ExecutorService.close()` on JDK 19+) return immediately instead
 * of waiting for the still-running [delegate].
 */
internal class NonShuttingDownExecutorService(private val delegate: ExecutorService) : ExecutorService by delegate {
  @Volatile private var shutdownRequested = false

  override fun shutdown() {
    shutdownRequested = true
  }

  override fun shutdownNow(): List<Runnable> {
    shutdownRequested = true
    return emptyList()
  }

  override fun isShutdown(): Boolean = shutdownRequested || delegate.isShutdown

  override fun isTerminated(): Boolean = shutdownRequested || delegate.isTerminated

  override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = shutdownRequested || delegate.awaitTermination(timeout, unit)
}

/**
 * Merges R8's minified app partition mappings with L8's desugared library partition mappings. If both inputs are valid, merges them with
 * [PartitionCommand] when supported and `r8MapId` is present, or omits `outputPartitionMappingFile` so consumers fall back to `mapping.txt`
 * rather than dropping L8 mappings. Otherwise copies the sole valid input, or deletes any stale output when neither exists.
 */
private fun mergePartitionMappings(inputPrt: Path?, tempL8Prt: Path?, outputPartitionMappingFile: Path, r8MapId: String?, logger: Logger) {
  val validInputPrt = inputPrt?.takeIf { it.exists() && Files.size(it) > 0 }
  val validTempL8Prt = tempL8Prt?.takeIf { it.exists() && Files.size(it) > 0 }

  if (validInputPrt != null && validTempL8Prt != null) {
    val merged =
      r8MapId != null &&
        runIfR8ApiSupported("partition map merging") {
          if (logger.isLoggable(Level.FINE)) {
            logger.fine("Merging L8 partition mapping into main partition mapping file")
          }
          PartitionMapMergeHelper.merge(validInputPrt, validTempL8Prt, outputPartitionMappingFile, r8MapId)
        }
    if (!merged) {
      // Omit @Optional output instead of dropping L8 mappings or writing an empty ZIP without METADATA.
      Files.deleteIfExists(outputPartitionMappingFile)
    }
    return
  }

  val fallbackPrt = validInputPrt ?: validTempL8Prt
  if (fallbackPrt != null) {
    fallbackPrt.toFile().copyTo(outputPartitionMappingFile.toFile(), overwrite = true)
  } else {
    // Omit @Optional output instead of writing an empty ZIP without METADATA, so Studio falls back to mapping.txt (matching R8Task).
    Files.deleteIfExists(outputPartitionMappingFile)
  }
}

// Separate class defers JVM bytecode verification of optional R8 partition-merge APIs until invoked inside the catch.
private object PartitionMapMergeHelper {
  fun merge(inputPrt: Path, tempL8Prt: Path, outputPartitionMappingFile: Path, r8MapId: String) {
    ZipOutputStream(BufferedOutputStream(Files.newOutputStream(outputPartitionMappingFile))).use { zos ->
      ZipFile(inputPrt.toFile()).use { inputZip ->
        ZipFile(tempL8Prt.toFile()).use { l8Zip ->
          val partitionCommand =
            PartitionCommand.builder()
              .addPartitionMapSupplier(createLazyPartitionMappingSupplier(inputZip, true))
              .addPartitionMapSupplier(createLazyPartitionMappingSupplier(l8Zip, true))
              .setPartitionMapId(r8MapId)
              .setPartitionMapConsumer(
                object : PartitionMapConsumer {
                  override fun acceptMappingPartition(partition: MappingPartition) {
                    val payload = partition.payload ?: ByteArray(0)
                    synchronized(zos) {
                      zos.putNextEntry(ZipEntry(partition.key))
                      zos.write(payload)
                      zos.closeEntry()
                    }
                  }

                  override fun acceptMappingPartitionMetadata(metadata: MappingPartitionMetadata) {
                    val bytes = metadata.bytes ?: ByteArray(0)
                    synchronized(zos) {
                      zos.putNextEntry(ZipEntry("METADATA"))
                      zos.write(bytes)
                      zos.closeEntry()
                    }
                  }

                  override fun finished(handler: DiagnosticsHandler?) {
                    // Stream is safely closed by the surrounding 'use' block.
                  }
                }
              )
              .build()
          Partition.run(partitionCommand)
        }
      }
    }
  }

  /**
   * Wraps an open [ZipFile] and returns a [PartitionMappingSupplier] that lazily reads partition payloads. The caller is responsible for
   * ensuring the [ZipFile] is closed after use. This avoids OOMs on large mapping files while ensuring file handles are not leaked by R8
   * internals.
   */
  private fun createLazyPartitionMappingSupplier(zipFile: ZipFile, includeMetadata: Boolean): PartitionMappingSupplier {
    val keySupplier = MappingPartitionFromKeySupplier { key ->
      zipFile.getEntry(key)?.let { entry -> zipFile.getInputStream(entry).use { it.readBytes() } }
    }

    val metadataBytes =
      if (includeMetadata) {
        zipFile.getEntry("METADATA")?.let { entry -> zipFile.getInputStream(entry).use { it.readBytes() } }
      } else {
        null
      }

    return if (metadataBytes != null) {
      PartitionMappingSupplier.builder()
        .setMetadata(metadataBytes)
        .setRegisterMappingPartitionCallback { _ -> }
        .setPrepareMappingPartitionsCallback {}
        .setMappingPartitionFromKeySupplier(keySupplier)
        .build()
    } else {
      PartitionMappingSupplier.noMetadataBuilder(com.android.tools.r8.naming.MapVersion.MAP_VERSION_NONE)
        .setRegisterMappingPartitionCallback { _ -> }
        .setPrepareMappingPartitionsCallback {}
        .setMappingPartitionFromKeySupplier(keySupplier)
        .build()
    }
  }
}
