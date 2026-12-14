/*
 * Copyright 2026 VieTalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.android.accessibility.talkback.utils

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.util.Locale

/** Launches Activities from the accessibility service with Android 14+ BAL opt-in. */
object BackgroundActivityLauncher {

  @JvmStatic
  fun startActivity(context: Context, intent: Intent) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      val options =
        ActivityOptions.makeBasic()
          .setPendingIntentBackgroundActivityStartMode(
            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
          )
      context.startActivity(intent, options.toBundle())
    } else {
      context.startActivity(intent)
    }
  }

  @JvmStatic
  fun isXiaomiDevice(): Boolean {
    val m = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
    val b = Build.BRAND.orEmpty().lowercase(Locale.ROOT)
    return m.contains("xiaomi") ||
      m.contains("redmi") ||
      m.contains("poco") ||
      b.contains("xiaomi") ||
      b.contains("redmi") ||
      b.contains("poco")
  }

  @JvmStatic
  fun openXiaomiOtherPermissions(context: Context, newTask: Boolean): Boolean {
    val miuiIntent =
      Intent("miui.intent.action.APP_PERM_EDITOR").apply {
        setClassName(
          "com.miui.securitycenter",
          "com.miui.permcenter.permissions.PermissionsEditorActivity",
        )
        putExtra("extra_pkgname", context.packageName)
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    if (runCatching { startActivity(context, miuiIntent) }.isSuccess) {
      return true
    }

    val genericMiui =
      Intent("miui.intent.action.APP_PERM_EDITOR").apply {
        putExtra("extra_pkgname", context.packageName)
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    if (runCatching { startActivity(context, genericMiui) }.isSuccess) {
      return true
    }

    val fallback =
      Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.parse("package:${context.packageName}")
        if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    return runCatching { startActivity(context, fallback) }.isSuccess
  }
}
