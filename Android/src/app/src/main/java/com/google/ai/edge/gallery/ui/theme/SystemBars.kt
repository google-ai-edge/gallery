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

package com.google.ai.edge.gallery.ui.theme

import android.content.res.Configuration
import android.graphics.Color
import android.view.Window
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.core.view.WindowCompat

/** Helpers for configuring edge-to-edge display and system bar icon contrast on API 31+. */
object SystemBars {
  private const val SYSTEM_BARS_LIGHT_APPEARANCE_MASK =
    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
      WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS

  /**
   * Configures edge-to-edge display on API 31+ without instantiating
   * `WindowInsetsControllerCompat`.
   *
   * Avoids `ComponentActivity.enableEdgeToEdge()`, whose `WindowInsetsControllerCompat`
   * construction triggers an Android 12/12L ART partial load/store elimination bug on unpatched OEM
   * builds where `mImpl` is left null after AOT compilation.
   */
  fun configureEdgeToEdge(window: Window) {
    // Ensure the decor view is installed before accessing window.insetsController.
    val decorView = window.decorView
    WindowCompat.setDecorFitsSystemWindows(window, false)
    clearLegacySystemBarScrims(window)
    val attrs = window.attributes
    if (
      attrs.layoutInDisplayCutoutMode !=
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    ) {
      attrs.layoutInDisplayCutoutMode =
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      window.attributes = attrs
    }
    // Fix for three-button nav not properly going edge-to-edge.
    // See: https://issuetracker.google.com/issues/298296168
    window.isNavigationBarContrastEnforced = false

    val isDarkMode =
      (decorView.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    applySystemBarsAppearance(window = window, useDarkTheme = isDarkMode)
  }

  /**
   * Updates light/dark foreground icon contrast for status and navigation bars using the platform
   * [WindowInsetsController] directly (API 31+).
   */
  fun applySystemBarsAppearance(window: Window, useDarkTheme: Boolean) {
    // Ensure the decor view exists so PhoneWindow returns a non-null InsetsController.
    window.decorView
    val appearance = if (useDarkTheme) 0 else SYSTEM_BARS_LIGHT_APPEARANCE_MASK
    window.insetsController?.setSystemBarsAppearance(appearance, SYSTEM_BARS_LIGHT_APPEARANCE_MASK)
  }

  // statusBarColor, navigationBarColor, and isStatusBarContrastEnforced are deprecated in API 35+
  // (where edge-to-edge is enforced automatically), but remain required on API 31-34.
  @Suppress("DEPRECATION")
  private fun clearLegacySystemBarScrims(window: Window) {
    window.statusBarColor = Color.TRANSPARENT
    window.navigationBarColor = Color.TRANSPARENT
    window.isStatusBarContrastEnforced = false
  }
}
