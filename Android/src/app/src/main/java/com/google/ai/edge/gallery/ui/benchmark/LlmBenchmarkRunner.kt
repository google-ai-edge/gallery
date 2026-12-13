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

package com.google.ai.edge.gallery.ui.benchmark

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.ai.edge.gallery.BuildConfig
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.proto.BenchmarkResult
import com.google.ai.edge.gallery.proto.ValueSeries
import com.google.ai.edge.gallery.proto.benchmarkResult
import com.google.ai.edge.gallery.proto.llmBenchmarkBasicInfo
import com.google.ai.edge.gallery.proto.llmBenchmarkResult
import com.google.ai.edge.gallery.proto.llmBenchmarkStats
import com.google.ai.edge.gallery.proto.valueSeries
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor

private const val TAG = "AGLlmBenchmarkRunner"

/**
 * Runs a LiteRT-LM LLM benchmark and aggregates its runs into a [BenchmarkResult].
 *
 * Kept separate from [BenchmarkViewModel] so benchmark execution, temporary cache directory
 * lifecycle, and result aggregation can be tested and reused without ViewModel or UI state.
 */
object LlmBenchmarkRunner {

  /**
   * Executes [runCount] LiteRT-LM benchmark iterations on [model] using [accelerator] and returns
   * the aggregated [BenchmarkResult].
   *
   * This method is blocking and should be called on a background thread. A temporary cache
   * directory is created under [Context.getCacheDir] for the duration of the benchmark and deleted
   * in `finally` even if a run fails or is interrupted.
   *
   * @param onRunDone invoked after each completed run with its 0-based run index and metrics.
   * @throws IllegalArgumentException if [model]'s resolved path is blank, [prefillTokens] or
   *   [decodeTokens] is not positive, or [runCount] is negative.
   * @throws InterruptedException if the calling thread is interrupted before, during, or after a
   *   benchmark iteration.
   */
  @OptIn(ExperimentalApi::class)
  fun run(
    context: Context,
    model: Model,
    accelerator: String,
    prefillTokens: Int,
    decodeTokens: Int,
    runCount: Int,
    onRunDone: (index: Int, info: BenchmarkInfo) -> Unit = { _, _ -> },
  ): BenchmarkResult {
    return runWithExecutor(
      context = context,
      modelPath = model.getPath(context = context),
      modelName = model.name,
      accelerator = accelerator,
      prefillTokens = prefillTokens,
      decodeTokens = decodeTokens,
      runCount = runCount,
      onRunDone = onRunDone,
      executeBenchmark = { modelPath, backend, prefill, decode, cacheDir ->
        benchmark(
          modelPath = modelPath,
          backend = backend,
          prefillTokens = prefill,
          decodeTokens = decode,
          cacheDir = cacheDir,
        )
      },
    )
  }

  @VisibleForTesting
  internal fun runWithExecutor(
    context: Context,
    modelPath: String,
    modelName: String,
    accelerator: String,
    prefillTokens: Int,
    decodeTokens: Int,
    runCount: Int,
    onRunDone: (index: Int, info: BenchmarkInfo) -> Unit = { _, _ -> },
    executeBenchmark:
      (
        modelPath: String, backend: Backend, prefillTokens: Int, decodeTokens: Int, cacheDir: String,
      ) -> BenchmarkInfo,
  ): BenchmarkResult {
    require(modelPath.isNotBlank()) { "modelPath must not be blank" }
    require(prefillTokens > 0) { "prefillTokens must be positive, got $prefillTokens" }
    require(decodeTokens > 0) { "decodeTokens must be positive, got $decodeTokens" }
    require(runCount >= 0) { "runCount must be non-negative, got $runCount" }
    if (Thread.interrupted()) {
      throw InterruptedException("Benchmark cancelled")
    }

    val startMs = System.currentTimeMillis()
    val prefillSpeeds = mutableListOf<Double>()
    val decodeSpeeds = mutableListOf<Double>()
    val timesToFirstToken = mutableListOf<Double>()
    var firstInitTimeMs = 0.0
    val nonFirstInitTimesMs = mutableListOf<Double>()

    if (runCount > 0) {
      val backend = backendForAccelerator(context = context, accelerator = accelerator)
      val benchmarkCacheDir = File(context.cacheDir, "benchmark_${startMs}_${UUID.randomUUID()}")
      val needCleanUpCacheDir = benchmarkCacheDir.mkdirs()
      try {
        val cacheDirPath =
          if (needCleanUpCacheDir) {
            benchmarkCacheDir.absolutePath
          } else {
            Log.e(
              TAG,
              "Failed to create benchmark cache directory: ${benchmarkCacheDir.absolutePath}",
            )
            context.cacheDir.absolutePath
          }
        Log.d(TAG, "Using benchmark cache dir: $cacheDirPath")

        for (i in 0 until runCount) {
          if (Thread.interrupted()) {
            throw InterruptedException("Benchmark cancelled")
          }
          Log.d(TAG, "Start running #$i...")
          val benchmarkInfo =
            executeBenchmark(modelPath, backend, prefillTokens, decodeTokens, cacheDirPath)
          if (Thread.interrupted()) {
            throw InterruptedException("Benchmark cancelled")
          }
          Log.d(TAG, "Done #$i")

          val initTimeMs = benchmarkInfo.initTimeInSecond * 1000.0
          if (i == 0) {
            firstInitTimeMs = initTimeMs
          } else {
            nonFirstInitTimesMs.add(initTimeMs)
          }
          prefillSpeeds.add(benchmarkInfo.lastPrefillTokensPerSecond)
          decodeSpeeds.add(benchmarkInfo.lastDecodeTokensPerSecond)
          timesToFirstToken.add(benchmarkInfo.timeToFirstTokenInSecond)
          onRunDone(i, benchmarkInfo)
          if (Thread.interrupted()) {
            throw InterruptedException("Benchmark cancelled")
          }
        }
      } finally {
        if (needCleanUpCacheDir) {
          if (benchmarkCacheDir.deleteRecursively()) {
            Log.d(TAG, "Cleaned up benchmark cache dir: ${benchmarkCacheDir.absolutePath}")
          } else {
            Log.w(TAG, "Failed to clean up benchmark cache dir: ${benchmarkCacheDir.absolutePath}")
          }
        }
      }
    }

    val endMs = System.currentTimeMillis()
    return buildResult(
      startMs = startMs,
      endMs = endMs,
      modelName = modelName,
      accelerator = accelerator,
      prefillTokens = prefillTokens,
      decodeTokens = decodeTokens,
      runCount = runCount,
      prefillSpeeds = prefillSpeeds,
      decodeSpeeds = decodeSpeeds,
      timesToFirstToken = timesToFirstToken,
      firstInitTimeMs = firstInitTimeMs,
      nonFirstInitTimesMs = nonFirstInitTimesMs,
    )
  }

  @VisibleForTesting
  internal fun backendForAccelerator(context: Context, accelerator: String): Backend {
    return when (accelerator.trim().lowercase(Locale.US)) {
      "gpu" -> Backend.GPU()
      "npu",
      "tpu" -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir.orEmpty())
      "cpu" -> Backend.CPU()
      else -> {
        Log.w(TAG, "Unrecognized accelerator '$accelerator', falling back to CPU")
        Backend.CPU()
      }
    }
  }

  internal fun buildResult(
    startMs: Long,
    endMs: Long,
    modelName: String,
    accelerator: String,
    prefillTokens: Int,
    decodeTokens: Int,
    runCount: Int,
    prefillSpeeds: List<Double>,
    decodeSpeeds: List<Double>,
    timesToFirstToken: List<Double>,
    firstInitTimeMs: Double,
    nonFirstInitTimesMs: List<Double>,
    appVersion: String = BuildConfig.VERSION_NAME,
  ): BenchmarkResult {
    val basicInfo = llmBenchmarkBasicInfo {
      this.startMs = startMs
      this.endMs = endMs
      this.modelName = modelName
      this.accelerator = accelerator
      this.prefillTokens = prefillTokens
      this.decodeTokens = decodeTokens
      numberOfRuns = runCount
      this.appVersion = appVersion
    }
    val stats = llmBenchmarkStats {
      prefillSpeed = calculateValueSeries(prefillSpeeds)
      decodeSpeed = calculateValueSeries(decodeSpeeds)
      timeToFirstToken = calculateValueSeries(timesToFirstToken)
      this.firstInitTimeMs = firstInitTimeMs
      nonFirstInitTimeMs = calculateValueSeries(nonFirstInitTimesMs)
    }
    return benchmarkResult {
      llmResult = llmBenchmarkResult {
        baiscInfo = basicInfo
        this.stats = stats
      }
    }
  }

  @VisibleForTesting
  internal fun calculateValueSeries(values: List<Double>): ValueSeries {
    if (values.isEmpty()) {
      return ValueSeries.getDefaultInstance()
    }

    val sortedValues = values.sorted()
    val size = sortedValues.size

    val min = sortedValues.first()
    val max = sortedValues.last()
    val avg = values.average()

    // Helper function to get the value at a specific percentile (0.0 to 1.0)
    fun getPercentile(p: Double): Double {
      if (size == 1) return sortedValues[0]
      val index = p * (size - 1)
      val lower = floor(index).toInt()
      val upper = ceil(index).toInt()
      if (lower == upper) {
        return sortedValues[lower]
      }
      val weight = index - lower
      return sortedValues[lower] * (1 - weight) + sortedValues[upper] * weight
    }

    val median = getPercentile(0.5)
    val pct25 = getPercentile(0.25)
    val pct75 = getPercentile(0.75)

    return valueSeries {
      value += values
      this.min = min
      this.max = max
      this.avg = avg
      medium = median // Proto field is named 'medium'
      this.pct25 = pct25
      this.pct75 = pct75
    }
  }
}
