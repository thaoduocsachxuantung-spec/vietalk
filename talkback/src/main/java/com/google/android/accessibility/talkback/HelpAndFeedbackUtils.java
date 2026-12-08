/*
 * Copyright (C) 2016 The Android Open Source Project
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

package com.google.android.accessibility.talkback;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import java.util.UUID;

/** Launches Vietalk's public feedback web page with anonymous device/install metadata. */
public final class HelpAndFeedbackUtils {
  private static final String FEEDBACK_BASE_URL =
      "https://thaoduocsachxuantung-spec.github.io/vietalk-web/";
  private static final String PREF_ANON_UID = "pref_vietalk_anon_uid";

  public static void launchHelpAndFeedback(Activity activity) {
    if (activity == null) {
      return;
    }
    Uri url = buildFeedbackUri(activity);
    Intent intent = new Intent(Intent.ACTION_VIEW, url);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    activity.startActivity(intent);
  }

  public static void launchFeedbackViaKeyboard(Context context) {
    if (context == null) {
      return;
    }
    Uri url = buildFeedbackUri(context);
    Intent intent = new Intent(Intent.ACTION_VIEW, url);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    context.startActivity(intent);
  }

  public static boolean supportsHelpAndFeedback(Context context) {
    return true;
  }

  private static Uri buildFeedbackUri(Context context) {
    String device = (Build.MANUFACTURER + " " + Build.MODEL).trim();
    String version = getAppVersionName(context);
    String uid = getOrCreateAnonUid(context);
    return Uri.parse(FEEDBACK_BASE_URL)
        .buildUpon()
        .appendQueryParameter("feedback", "1")
        .appendQueryParameter("device", device)
        .appendQueryParameter("version", version)
        .appendQueryParameter("uid", uid)
        .build();
  }

  private static String getAppVersionName(Context context) {
    try {
      PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
      return info.versionName != null ? info.versionName : "v1.1206";
    } catch (Exception e) {
      return "v1.1206";
    }
  }

  private static String getOrCreateAnonUid(Context context) {
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(context);
    String existing = prefs.getString(PREF_ANON_UID, null);
    if (existing != null && !existing.isEmpty()) {
      return existing;
    }
    String created = UUID.randomUUID().toString().substring(0, 8);
    prefs.edit().putString(PREF_ANON_UID, created).apply();
    return created;
  }
}
