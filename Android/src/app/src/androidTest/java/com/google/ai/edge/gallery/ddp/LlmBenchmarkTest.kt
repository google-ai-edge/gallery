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

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.ui.common.isMemoryLow
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.AssumptionViolatedException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

// Parsed by external DDP CI tooling; do not rename.
private const val TAG = "DDPBENCH"
private val UNSAFE_FILE_CHARS = Regex("[^A-Za-z0-9._-]")

/**
 * Runs LiteRT-LM's LLM benchmark ([benchmark]) directly on a local `.litertlm` model using the
 * Gallery benchmark screen's settings, once per accelerator, and reports the metrics.
 *
 * Arguments are described in [TestArgs]. Each run writes one JSON report to
 * `getExternalFilesDir("ddp-bench")/<modelName>_benchmark.json`, with one entry in `results` per
 * accelerator, and logs the same JSON on one line under the `DDPBENCH` tag. The report is written
 * before the benchmark starts and after every run, so a crash or a timeout still leaves one.
 */
@RunWith(AndroidJUnit4::class)
class LlmBenchmarkTest {
  // Shorter than the farm's instrumentation timeout, so this test can still write its report.
  @get:Rule val timeout: Timeout = Timeout(15, TimeUnit.MINUTES)

  private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

  @Test
  fun benchmark_reportsMetrics() {
    val report = JSONObject()
    var reportFile: File? = null
    var failure: Throwable? = null
    try {
      putDeviceInfo(report)
      val args = TestArgs.fromInstrumentation()
      val resolvedReportFile = reportFile(modelName = args.modelName)
      reportFile = resolvedReportFile
      putArgs(report, args)
      report.put("status", "failed").put("reason", "did not finish (crash or timeout)")
      writeReport(report, resolvedReportFile)

      if (args.minRamGb > 0) {
        val probe =
          TestModels.fromFile(
            path = args.modelPath,
            accelerator = args.accelerators.first(),
            name = args.modelName,
            minDeviceMemoryInGb = args.minRamGb,
          )
        assumeFalse(
          "Device memory is below the model's minimum of ${args.minRamGb} GB; the app refuses it",
          isMemoryLow(context, probe),
        )
      }
      val modelFile = File(args.modelPath)
      assertTrue(
        "App cannot read ${args.modelPath}; push the model to /data/local/tmp",
        modelFile.isFile && modelFile.canRead(),
      )

      val results = JSONArray()
      report.put("results", results)
      for (accelerator in args.accelerators) {
        val result = JSONObject()
        results.put(result)
        runOneAccelerator(args, accelerator, result) { writeReport(report, resolvedReportFile) }
      }
      val firstFailure =
        (0 until results.length())
          .map { results.getJSONObject(it) }
          .firstOrNull { it.optString("status") != "passed" }
      if (firstFailure == null) {
        report.put("status", "passed").put("reason", "")
      } else {
        val reason = "${firstFailure.optString("accelerator")}: ${firstFailure.optString("reason")}"
        report.put("status", "failed").put("reason", reason)
        throw AssertionError(reason)
      }
    } catch (e: AssumptionViolatedException) {
      failure = e
      report.put("status", "skipped").put("reason", e.message.orEmpty())
      throw e
    } catch (t: Throwable) {
      failure = t
      val existing = report.optString("reason")
      if (existing.isEmpty() || existing.startsWith("did not finish")) {
        report.put("status", "failed").put("reason", "${t.javaClass.name}: ${t.message}")
      }
      throw t
    } finally {
      report.put("peakRssMb", peakRssMb() ?: JSONObject.NULL)
      Log.i(TAG, report.toString())
      try {
        val file = reportFile ?: reportFile(modelName = "unknown")
        writeReport(report, file)
        Log.i(TAG, "Report written to ${file.absolutePath}")
      } catch (e: Throwable) {
        // Keep the test's own failure as the primary one.
        val primaryFailure = failure
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(e)
        } else {
          throw e
        }
      }
    }
  }

  /**
   * Benchmarks one accelerator into [result]. Failures are recorded in [result] instead of being
   * thrown, except for [InterruptedException] and [VirtualMachineError], which are rethrown.
   */
  private fun runOneAccelerator(
    args: TestArgs,
    accelerator: Accelerator,
    result: JSONObject,
    save: () -> Unit,
  ) {
    val acceleratorName = accelerator.label.lowercase(Locale.US)
    val runs = JSONArray()
    val delegations = mutableListOf<GpuEvidence.Delegation>()
    result
      .put("accelerator", acceleratorName)
      .put("status", "failed")
      .put("reason", "did not finish (crash or timeout)")
      .put("thermalStart", thermalStatus())
      .put("runs", runs)
    save()
    try {
      val model =
        TestModels.fromFile(path = args.modelPath, accelerator = accelerator, name = args.modelName)
      val stats =
        runLiteRtLmBenchmark(
          modelPath = model.getPath(context = context),
          accelerator = accelerator,
          args = args,
          result = result,
          runs = runs,
          delegations = delegations,
          save = save,
        )
      putMetrics(result, stats)
      if (accelerator == Accelerator.GPU) {
        putGpuBackend(result, delegations)
      } else {
        result.put("backend", JSONObject().put("kind", accelerator.label))
      }
      assertMetrics(stats)
      assertTokenCounts(runs, args)
      if (accelerator == Accelerator.GPU) {
        GpuEvidence.failureReason(delegations, expectedRuns = args.runs)?.let {
          throw AssertionError(it)
        }
      }
      result.put("status", "passed").put("reason", "")
    } catch (t: Throwable) {
      result.put("status", "failed").put("reason", "${t.javaClass.simpleName}: ${t.message}")
      if (t is InterruptedException) {
        Thread.currentThread().interrupt()
        throw t
      }
      if (t is VirtualMachineError) {
        throw t
      }
    } finally {
      result.put("thermalEnd", thermalStatus())
      save()
    }
  }

  @OptIn(ExperimentalApi::class)
  private fun runLiteRtLmBenchmark(
    modelPath: String,
    accelerator: Accelerator,
    args: TestArgs,
    result: JSONObject,
    runs: JSONArray,
    delegations: MutableList<GpuEvidence.Delegation>,
    save: () -> Unit,
  ): BenchmarkStats {
    val backend: Backend =
      when (accelerator) {
        Accelerator.GPU -> Backend.GPU()
        Accelerator.CPU -> Backend.CPU()
        else -> throw IllegalArgumentException("Unsupported accelerator: $accelerator")
      }
    val benchmarkCacheDir =
      File(
        context.cacheDir,
        "benchmark_${accelerator.label.lowercase(Locale.US)}_${System.currentTimeMillis()}",
      )
    val needCleanUpCacheDir = benchmarkCacheDir.mkdirs()

    var firstInitTimeMs = 0.0
    val nonFirstInitTimesMs = mutableListOf<Double>()
    val timesToFirstToken = mutableListOf<Double>()
    val prefillSpeeds = mutableListOf<Double>()
    val decodeSpeeds = mutableListOf<Double>()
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
      for (i in 0 until args.runs) {
        if (Thread.interrupted()) {
          throw InterruptedException("Benchmark cancelled")
        }
        val runStartEpochSec = System.currentTimeMillis() / 1000.0
        val info =
          try {
            benchmark(
              modelPath = modelPath,
              backend = backend,
              prefillTokens = args.prefillTokens,
              decodeTokens = args.decodeTokens,
              cacheDir = cacheDirPath,
            )
          } catch (t: Throwable) {
            if (
              accelerator == Accelerator.GPU &&
                t !is VirtualMachineError &&
                !Thread.currentThread().isInterrupted
            ) {
              recordGpuEvidenceBestEffort(runStartEpochSec, delegations, result)
            }
            throw t
          }
        if (Thread.interrupted()) {
          throw InterruptedException("Benchmark cancelled")
        }
        if (accelerator == Accelerator.GPU) {
          delegations.addAll(GpuEvidence.parse(ownLogcatSince(runStartEpochSec)))
          putGpuBackend(result, delegations)
        }
        val initTimeMs = info.initTimeInSecond * 1000.0
        if (i == 0) {
          firstInitTimeMs = initTimeMs
        } else {
          nonFirstInitTimesMs.add(initTimeMs)
        }
        timesToFirstToken.add(info.timeToFirstTokenInSecond)
        prefillSpeeds.add(info.lastPrefillTokensPerSecond)
        decodeSpeeds.add(info.lastDecodeTokensPerSecond)
        runs.put(
          JSONObject()
            .put("run", i)
            .put("initMs", jsonNumber(initTimeMs))
            .put("timeToFirstTokenSec", jsonNumber(info.timeToFirstTokenInSecond))
            .put("prefillTokensPerSec", jsonNumber(info.lastPrefillTokensPerSecond))
            .put("decodeTokensPerSec", jsonNumber(info.lastDecodeTokensPerSecond))
            .put("prefillTokenCount", info.lastPrefillTokenCount)
            .put("decodeTokenCount", info.lastDecodeTokenCount)
        )
        Log.d(TAG, "$accelerator: finished run ${i + 1} of ${args.runs}")
        save()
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
    return BenchmarkStats(
      firstInitTimeMs = firstInitTimeMs,
      nonFirstInitTimesMs = nonFirstInitTimesMs,
      timesToFirstToken = timesToFirstToken,
      prefillSpeeds = prefillSpeeds,
      decodeSpeeds = decodeSpeeds,
    )
  }

  private fun putGpuBackend(result: JSONObject, delegations: List<GpuEvidence.Delegation>) {
    result.put(
      "backend",
      JSONObject()
        .put("kind", delegations.firstOrNull()?.delegate ?: JSONObject.NULL)
        .put(
          "decode",
          delegations
            .filter { it.subgraph == "decode" }
            .joinToString { "${it.delegated}/${it.total}" },
        ),
    )
  }

  private fun recordGpuEvidenceBestEffort(
    sinceEpochSec: Double,
    delegations: MutableList<GpuEvidence.Delegation>,
    result: JSONObject,
  ) {
    try {
      delegations.addAll(GpuEvidence.parse(ownLogcatSince(sinceEpochSec)))
      putGpuBackend(result, delegations)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to capture GPU logcat evidence after benchmark error", e)
    }
  }

  private fun assertMetrics(stats: BenchmarkStats) {
    assertPositive("first init time (ms)", stats.firstInitTimeMs)
    for (value in stats.nonFirstInitTimesMs) {
      assertPositive("non-first init time (ms)", value)
    }
    assertPositive("TTFT (s)", stats.timesToFirstToken)
    assertPositive("prefill speed (tok/s)", stats.prefillSpeeds)
    assertPositive("decode speed (tok/s)", stats.decodeSpeeds)
  }

  /** Speeds are only comparable if every run processed exactly the requested number of tokens. */
  private fun assertTokenCounts(runs: JSONArray, args: TestArgs) {
    assertTrue("Expected ${args.runs} runs, got ${runs.length()}", runs.length() == args.runs)
    for (i in 0 until runs.length()) {
      val run = runs.getJSONObject(i)
      val prefill = run.getInt("prefillTokenCount")
      val decode = run.getInt("decodeTokenCount")
      assertTrue(
        "Run $i processed $prefill/$decode tokens, expected ${args.prefillTokens}/${args.decodeTokens}",
        prefill == args.prefillTokens && decode == args.decodeTokens,
      )
    }
  }

  private fun assertPositive(name: String, values: List<Double>) {
    assertTrue("No values for $name", values.isNotEmpty())
    for (value in values) {
      assertPositive(name, value)
    }
  }

  private fun assertPositive(name: String, value: Double) {
    assertTrue("Expected $name to be finite and > 0, got $value", value.isFinite() && value > 0)
  }

  /** This process's logcat since [epochSec]. The shell call takes no quoting, so no spaces. */
  private fun ownLogcatSince(epochSec: Double): String {
    val since = String.format(Locale.US, "%.3f", epochSec)
    val command = "logcat -d --pid=${Process.myPid()} -T $since"
    val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
    return ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand(command)).use {
      it.readBytes().toString(Charsets.UTF_8)
    }
  }

  private fun putDeviceInfo(report: JSONObject) {
    val memoryInfo = ActivityManager.MemoryInfo()
    checkNotNull(context.getSystemService(ActivityManager::class.java)) {
        "ActivityManager unavailable"
      }
      .getMemoryInfo(memoryInfo)
    val device =
      JSONObject()
        // Device Run names phones <device>-<API level>, for example shiba-35.
        .put("ddpId", "${Build.DEVICE.lowercase(Locale.US)}-${Build.VERSION.SDK_INT}")
        .put("manufacturer", Build.MANUFACTURER)
        .put("model", Build.MODEL)
        .put("socModel", Build.SOC_MODEL)
        .put("sdkInt", Build.VERSION.SDK_INT)
        .put("totalMemBytes", memoryInfo.totalMem)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      device.put("advertisedMemBytes", memoryInfo.advertisedMem)
    }
    report.put("device", device)
    val packageInfo =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
          context.packageName,
          PackageManager.PackageInfoFlags.of(0),
        )
      } else {
        @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0)
      }
    report.put("appVersion", packageInfo.versionName.orEmpty())
  }

  private fun putArgs(report: JSONObject, args: TestArgs) {
    report
      .put(
        "model",
        JSONObject()
          .put("name", args.modelName)
          .put("file", args.modelPath)
          .put("sizeBytes", File(args.modelPath).length()),
      )
      .put(
        "settings",
        JSONObject()
          .put("prefillTokens", args.prefillTokens)
          .put("decodeTokens", args.decodeTokens)
          .put("runs", args.runs)
          .put("minRamGb", args.minRamGb),
      )
  }

  private fun putMetrics(result: JSONObject, stats: BenchmarkStats) {
    result
      .put("coldInitMs", jsonNumber(stats.firstInitTimeMs))
      .put("warmInitMs", seriesJson(stats.nonFirstInitTimesMs))
      .put("timeToFirstTokenSec", seriesJson(stats.timesToFirstToken))
      .put("prefillTokensPerSec", seriesJson(stats.prefillSpeeds))
      .put("decodeTokensPerSec", seriesJson(stats.decodeSpeeds))
  }

  private fun seriesJson(values: List<Double>): JSONObject {
    if (values.isEmpty()) {
      return JSONObject()
        .put("median", 0.0)
        .put("min", 0.0)
        .put("max", 0.0)
        .put("values", JSONArray())
    }
    val sorted = values.sorted()
    val index = 0.5 * (sorted.size - 1)
    val lower = floor(index).toInt()
    val upper = ceil(index).toInt()
    val median =
      if (lower == upper) {
        sorted[lower]
      } else {
        val weight = index - lower
        sorted[lower] * (1 - weight) + sorted[upper] * weight
      }
    return JSONObject()
      .put("median", jsonNumber(median))
      .put("min", jsonNumber(sorted.first()))
      .put("max", jsonNumber(sorted.last()))
      .put("values", JSONArray(values.map { jsonNumber(it) }))
  }

  /** org.json rejects NaN and infinities; report them as strings instead of losing the report. */
  private fun jsonNumber(value: Double): Any = if (value.isFinite()) value else value.toString()

  /** Peak resident memory of this process so far, CPU side only (GPU driver memory not counted). */
  private fun peakRssMb(): Long? {
    return try {
      File("/proc/self/status")
        .readLines()
        .firstOrNull { it.startsWith("VmHWM:") }
        ?.filter { it.isDigit() }
        ?.toLongOrNull()
        ?.div(1024)
    } catch (e: IOException) {
      Log.w(TAG, "Failed to read /proc/self/status", e)
      null
    } catch (e: SecurityException) {
      Log.w(TAG, "Not permitted to read /proc/self/status", e)
      null
    }
  }

  private fun thermalStatus(): String =
    when (context.getSystemService(PowerManager::class.java)?.currentThermalStatus) {
      PowerManager.THERMAL_STATUS_NONE -> "none"
      PowerManager.THERMAL_STATUS_LIGHT -> "light"
      PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
      PowerManager.THERMAL_STATUS_SEVERE -> "severe"
      PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
      PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
      PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
      else -> "unknown"
    }

  private fun reportFile(modelName: String): File {
    val dir = checkNotNull(context.getExternalFilesDir("ddp-bench")) { "No external files dir" }
    val safeName = modelName.replace(UNSAFE_FILE_CHARS, "_")
    return File(dir, "${safeName}_benchmark.json")
  }

  private fun writeReport(report: JSONObject, file: File) {
    val content = report.toString()
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeText(content)
    if (!tmp.renameTo(file)) {
      try {
        file.writeText(content)
      } finally {
        if (!tmp.delete()) {
          Log.w(TAG, "Failed to delete ${tmp.absolutePath}")
        }
      }
    }
  }

  private data class BenchmarkStats(
    val firstInitTimeMs: Double,
    val nonFirstInitTimesMs: List<Double>,
    val timesToFirstToken: List<Double>,
    val prefillSpeeds: List<Double>,
    val decodeSpeeds: List<Double>,
  )
}
