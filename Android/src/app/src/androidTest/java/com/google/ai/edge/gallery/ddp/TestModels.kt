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

import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.BackendSpec
import com.google.ai.edge.gallery.data.LlmProfile
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadInfo
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.createLlmChatConfigs
import java.io.File

/** Builds [Model]s for tests from local files, the same way the app builds LLM models. */
object TestModels {
  /**
   * Returns a LiteRT-LM LLM [Model] for the local `.litertlm` file at [path] that runs on
   * [accelerator] only. [minDeviceMemoryInGb] is the model's minimum device memory, as in the model
   * allowlist (null: no minimum).
   *
   * [Model.getPath] returns [path] unchanged through
   * [ModelDownloadInfo.localModelFilePathOverride], so nothing is downloaded or copied.
   */
  fun fromFile(
    path: String,
    accelerator: Accelerator,
    name: String = File(path).name,
    minDeviceMemoryInGb: Int? = null,
  ): Model {
    require(path.isNotBlank()) { "Model path must not be blank." }
    val file = File(path)
    val accelerators = listOf(accelerator)
    val model =
      Model(
        name = name,
        configs = createLlmChatConfigs(accelerators = accelerators),
        showRunAgainButton = false,
        downloadInfo =
          ModelDownloadInfo(
            sizeInBytes = file.length(),
            downloadFileName = file.name,
            localModelFilePathOverride = path,
          ),
        backendSpec = BackendSpec(runtimeType = RuntimeType.LITERT_LM, accelerators = accelerators),
        llmProfile = LlmProfile(),
        minDeviceMemoryInGb = minDeviceMemoryInGb,
      )
    // Fills configValues from the config defaults, so the ACCELERATOR config is [accelerator].
    model.preProcess()
    check(model.currentAccelerator == accelerator) {
      "ACCELERATOR config is ${model.currentAccelerator}, expected $accelerator."
    }
    return model
  }
}
