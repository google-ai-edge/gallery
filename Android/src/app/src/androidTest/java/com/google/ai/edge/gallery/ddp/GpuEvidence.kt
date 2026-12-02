/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.ai.edge.gallery.ddp

/**
 * Proof from the process's own logcat that a GPU run really ran on the GPU.
 *
 * When LiteRT-LM hands a subgraph to a GPU delegate, TFLite logs for example: `Replacing 1330 out
 * of 1330 node(s) with delegate (LITERT_CL) node, yielding 1 partitions for subgraph 0 (decode).`
 * "Created OpenCL device" alone is not enough: it is printed before any node is handed over, and a
 * partial delegation leaves the rest of the model on the CPU.
 */
object GpuEvidence {
  data class Delegation(
    val delegate: String,
    val subgraph: String,
    val delegated: Int,
    val total: Int,
  )

  private val REPLACING =
    Regex(
      """Replacing (\d+) out of (\d+) node\(s\) with delegate \((LITERT_CL|LITERT_WEBGPU|LITERT_OPENGL|LITERT_VULKAN)\) node, """ +
        """yielding \d+ partitions for subgraph \d+ \(([\w.-]+)\)"""
    )

  fun parse(logcat: String): List<Delegation> =
    REPLACING.findAll(logcat)
      .map {
        val (delegated, total, delegate, subgraph) = it.destructured
        Delegation(delegate, subgraph, delegated.toInt(), total.toInt())
      }
      .toList()

  /**
   * Returns null when every expected run of the decode subgraph ran fully on a GPU delegate,
   * otherwise why not. Decode is where the generated tokens come from, so it is the part that must
   * not fall back to CPU.
   */
  fun failureReason(delegations: List<Delegation>, expectedRuns: Int = 1): String? {
    require(expectedRuns >= 1) { "expectedRuns must be >= 1, got $expectedRuns" }
    val decode = delegations.filter { it.subgraph == "decode" }
    if (decode.isEmpty()) {
      return "no GPU delegate evidence for the decode subgraph in logcat"
    }
    decode
      .firstOrNull { it.total <= 0 || it.delegated != it.total }
      ?.let { partial ->
        return "decode only partly on GPU: ${partial.delegated} of ${partial.total} nodes (${partial.delegate})"
      }
    if (decode.size < expectedRuns) {
      return "only ${decode.size} of $expectedRuns decode runs delegated to GPU"
    }
    return null
  }
}
