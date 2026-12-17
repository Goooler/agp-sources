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

package com.android.tools.coverage.reporter

import com.android.tools.coverage.proto.CoverageMetadataProto.BlockMetadata
import com.android.tools.coverage.proto.CoverageMetadataProto.ClassMetadata
import com.android.tools.coverage.proto.CoverageMetadataProto.CoverageMetadata
import com.android.tools.coverage.proto.CoverageMetadataProto.LineMetadata
import com.android.tools.coverage.proto.CoverageMetadataProto.MethodMetadata
import java.util.BitSet

/**
 * Unions the coverage data of several test runs of the same code, such as one run per device or per target of a test suite: the union hits
 * a block when any of the runs did.
 *
 * The agent numbers the blocks in the order in which it instruments them, which follows the order in which the classes load. A block
 * therefore has a different id in each run, and the hits of two runs can't be combined bit by bit. The blocks of a method keep their order
 * though, so a block is identified by its class, its method and its position in the method, and the union numbers the blocks again.
 *
 * Runs of the same APK have the same code. If a method nevertheless has other blocks in one run than in another, their hits can't be
 * matched, and the union keeps the blocks and the hits of the run that covers the most instructions of the method.
 */
class CoverageDataMerger {

  /** Returns the union of [runs]. The data of a single run is returned as is. */
  fun merge(runs: List<CoverageData>): CoverageData {
    if (runs.size == 1) return runs.single()

    val classes = LinkedHashMap<String, MergedClass>()
    for (run in runs) {
      for (classMetadata in run.metadata.classesList) {
        val methods = classes.getOrPut(classMetadata.className) { MergedClass(classMetadata) }.methods
        for (methodMetadata in classMetadata.methodsList) {
          methods.merge(methodMetadata.name + methodMetadata.signature, MethodCoverage(methodMetadata, run.hits), MethodCoverage::union)
        }
      }
    }

    val metadata = CoverageMetadata.newBuilder()
    runs.firstOrNull()?.let { metadata.setVersion(it.metadata.version) }
    val hits = BitSet()
    var nextBlockId = 0
    for (mergedClass in classes.values) {
      val classMetadata =
        ClassMetadata.newBuilder().setClassName(mergedClass.className).setSourceFile(mergedClass.sourceFile).setSmap(mergedClass.smap)
      for (method in mergedClass.methods.values) {
        classMetadata.addMethods(method.toMetadata(nextBlockId))
        method.hits.forEachIndexed { position, hit -> if (hit) hits.set(nextBlockId + position) }
        nextBlockId += method.hits.size
      }
      metadata.addClasses(classMetadata)
    }
    return CoverageData(metadata.build(), hits)
  }

  /** A class of the union, with the source file and the SMAP of the first run that has it. */
  private class MergedClass(metadata: ClassMetadata) {
    val className: String = metadata.className
    val sourceFile: String = metadata.sourceFile
    val smap: String = metadata.smap

    /** The methods by name and signature, in the order in which the runs have them. */
    val methods = LinkedHashMap<String, MethodCoverage>()
  }

  /** A block of a method, with its own position and the positions of its successors instead of their ids. */
  private data class Block(val position: Int, val lines: List<LineMetadata>, val branchCount: Int, val successors: List<Int>)

  /**
   * The blocks of a method and the ones that a run hit, with each block identified by its position in the method. The ids of the blocks of
   * a method grow with their position, so the position of a block is the rank of its id among the ids that the method has. These include
   * the successors that the method doesn't list as blocks, whose hits count for the branches of the blocks that lead to them.
   */
  private class MethodCoverage(metadata: MethodMetadata, runHits: BitSet) {
    private val name: String = metadata.name
    private val signature: String = metadata.signature
    private val blocks: List<Block>

    /** Whether the block at each position was hit. */
    val hits: BooleanArray

    init {
      val ids = sortedSetOf<Int>()
      for (block in metadata.blocksList) {
        ids.add(block.blockId)
        ids.addAll(block.successorBlockIdsList)
      }
      val positions = HashMap<Int, Int>()
      ids.forEach { id -> positions[id] = positions.size }
      blocks =
        metadata.blocksList.map { block ->
          Block(positions.getValue(block.blockId), block.linesList, block.branchCount, block.successorBlockIdsList.map(positions::getValue))
        }
      hits = BooleanArray(ids.size)
      ids.forEachIndexed { position, id -> hits[position] = runHits.get(id) }
    }

    /** Adds the hits of [other], a run of the same method, or returns the one of the two that covers the most if their blocks differ. */
    fun union(other: MethodCoverage): MethodCoverage {
      if (blocks != other.blocks) {
        return if (other.coveredInstructions() > coveredInstructions()) other else this
      }
      for (position in hits.indices) {
        hits[position] = hits[position] || other.hits[position]
      }
      return this
    }

    private fun coveredInstructions(): Int =
      blocks.filter { hits[it.position] }.sumOf { block -> block.lines.sumOf { it.instructionCount } }

    /** Returns the metadata of the method with its blocks numbered from [firstBlockId], in the order of their positions. */
    fun toMetadata(firstBlockId: Int): MethodMetadata {
      val method = MethodMetadata.newBuilder().setName(name).setSignature(signature)
      for (block in blocks) {
        method.addBlocks(
          BlockMetadata.newBuilder()
            .setBlockId(firstBlockId + block.position)
            .addAllLines(block.lines)
            .setBranchCount(block.branchCount)
            .addAllSuccessorBlockIds(block.successors.map { firstBlockId + it })
        )
      }
      return method.build()
    }
  }
}
