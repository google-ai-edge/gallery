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

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.gallery.data.Accelerator
import java.io.File
import java.util.Locale

/**
 * Arguments of the DDP benchmark test, passed as instrumentation arguments (`am instrument -e <key>
 * <value>`).
 *
 * - `modelPath` (required): absolute path of a local `.litertlm` file on the device.
 * - `modelName`: name used in the report, defaults to the file name without extension.
 * - `accelerators`: `cpu` and/or `gpu`, separated by `+` (or `,`), run one after another; defaults
 *   to `cpu`. Use `+` with gcloud, whose `--additional-test-options` splits on commas.
 * - `prefillTokens` (256), `decodeTokens` (256), `runs` (3): benchmark parameters, the same
 *   defaults as the app's benchmark screen.
 * - `minRamGb` (0): the model's minimum device memory; the test is skipped on devices the app would
 *   refuse the model on. 0 turns the check off.
 */
data class TestArgs(
  val modelPath: String,
  val modelName: String,
  val accelerators: List<Accelerator>,
  val prefillTokens: Int,
  val decodeTokens: Int,
  val runs: Int,
  val minRamGb: Int,
) {
  companion object {
    private val SUPPORTED_ACCELERATORS = mapOf("cpu" to Accelerator.CPU, "gpu" to Accelerator.GPU)

    fun fromInstrumentation(): TestArgs = fromBundle(InstrumentationRegistry.getArguments())

    fun fromBundle(args: Bundle): TestArgs {
      val modelPath = args.getString("modelPath")?.trim().orEmpty()
      require(modelPath.isNotEmpty()) {
        "Missing instrumentation argument 'modelPath' (absolute path of a .litertlm file)."
      }
      val modelName =
        args.getString("modelName")?.trim()?.takeIf { it.isNotEmpty() }
          ?: File(modelPath).nameWithoutExtension.ifEmpty {
            File(modelPath).name.ifEmpty { "model" }
          }
      val rawAccelerators = args.getString("accelerators")
      val acceleratorTokens =
        (rawAccelerators ?: "cpu")
          .split('+', ',')
          .map { it.trim().lowercase(Locale.US) }
          .filter { it.isNotEmpty() }
          .distinct()
      require(
        acceleratorTokens.isNotEmpty() && acceleratorTokens.all { it in SUPPORTED_ACCELERATORS }
      ) {
        "Invalid 'accelerators': '$rawAccelerators', expected some of ${SUPPORTED_ACCELERATORS.keys}."
      }
      val accelerators = acceleratorTokens.map { SUPPORTED_ACCELERATORS.getValue(it) }
      return TestArgs(
        modelPath = modelPath,
        modelName = modelName,
        accelerators = accelerators,
        prefillTokens = args.int("prefillTokens", default = 256, min = 1),
        decodeTokens = args.int("decodeTokens", default = 256, min = 1),
        runs = args.int("runs", default = 3, min = 1),
        minRamGb = args.int("minRamGb", default = 0, min = 0),
      )
    }

    private fun Bundle.int(key: String, default: Int, min: Int): Int {
      val raw = getString(key) ?: return default
      val value = raw.trim().toIntOrNull()
      require(value != null && value >= min) {
        "Invalid '$key': '$raw', expected an integer >= $min."
      }
      return value
    }
  }
}
