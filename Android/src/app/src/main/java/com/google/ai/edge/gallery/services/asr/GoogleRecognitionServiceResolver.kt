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

package com.google.ai.edge.gallery.services.asr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.speech.RecognitionService
import android.util.Log
import com.google.ai.edge.gallery.data.supplementary.SpeechServicesVersion

private const val TAG = "AGGoogleRecogResolver"

/**
 * Resolves Google's on-device [RecognitionService] component provided by Speech Services by Google
 * (`com.google.android.tts`).
 *
 * Pinning this component ensures `SpeechRecognizer.createSpeechRecognizer(context, component)`
 * binds exclusively to Google's local recognizer rather than falling back to a third-party or OEM
 * recognition service.
 */
object GoogleRecognitionServiceResolver {

  /**
   * Returns the [ComponentName] of an enabled [RecognitionService] in
   * [SpeechServicesVersion.PACKAGE_NAME] (`com.google.android.tts`), or `null` if Speech Services
   * by Google is absent, disabled, or does not advertise a [RecognitionService].
   */
  fun resolve(context: Context): ComponentName? {
    val packageManager = context.packageManager
    val intent = Intent(RecognitionService.SERVICE_INTERFACE)
    val resolveInfos =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION") packageManager.queryIntentServices(intent, 0)
      }
    for (resolveInfo in resolveInfos) {
      val serviceInfo = resolveInfo.serviceInfo ?: continue
      val serviceName = serviceInfo.name
      if (
        serviceInfo.packageName == SpeechServicesVersion.PACKAGE_NAME &&
          !serviceName.isNullOrEmpty() &&
          serviceInfo.enabled &&
          serviceInfo.applicationInfo?.enabled != false
      ) {
        return ComponentName(serviceInfo.packageName, serviceName)
      }
    }
    Log.w(TAG, "No enabled RecognitionService found in ${SpeechServicesVersion.PACKAGE_NAME}")
    return null
  }
}
