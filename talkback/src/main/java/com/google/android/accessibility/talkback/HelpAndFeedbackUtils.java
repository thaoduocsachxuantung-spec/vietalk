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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See
 * the License for the specific language governing permissions and limitations
 * under the License.
 */

package com.google.android.accessibility.talkback;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONObject;

/** Launches VieTalk feedback using a prefilled plain-text email or the public web form. */
public final class HelpAndFeedbackUtils {
  private static final String FEEDBACK_BASE_URL =
      "https://thaoduocsachxuantung-spec.github.io/vietalk-web/";
  private static final String FEEDBACK_EMAIL = "thaoduocsach.xuantung@gmail.com";
  private static final String PREF_ANON_UID = "pref_vietalk_anon_uid";
  // Keep the email body small enough for reliable handoff to Gmail and other mail clients.
  private static final int MAX_LOG_CHARS_PER_CATEGORY = 4500;

  public static void launchHelpAndFeedback(Activity activity) {
    if (activity == null || activity.isFinishing()) {
      return;
    }
    A11yAlertDialogWrapper.materialDialogBuilder(activity)
        .setTitle(R.string.feedback_chooser_title)
        .setMessage(activity.getString(R.string.feedback_chooser_message, FEEDBACK_EMAIL))
        .setPositiveButton(R.string.feedback_send_gmail, (dialog, which) -> confirmDiagnostics(activity, true))
        .setNeutralButton(R.string.feedback_send_web, (dialog, which) -> confirmDiagnostics(activity, false))
        .setNegativeButton(android.R.string.cancel, null)
        .create()
        .show();
  }

  public static void launchFeedbackViaKeyboard(Context context) {
    if (context == null) {
      return;
    }
    if (context instanceof Activity && !((Activity) context).isFinishing()) {
      confirmDiagnostics((Activity) context, false);
    } else {
      launchWebFeedback(context, false);
    }
  }

  private static void confirmDiagnostics(Activity activity, boolean useEmail) {
    A11yAlertDialogWrapper.materialDialogBuilder(activity)
        .setMessage(R.string.feedback_attach_diagnostics)
        .setPositiveButton(android.R.string.yes, (dialog, which) -> {
          if (useEmail) launchGmailFeedback(activity, true);
          else launchWebFeedback(activity, true);
        })
        .setNegativeButton(android.R.string.no, (dialog, which) -> {
          if (useEmail) launchGmailFeedback(activity, false);
          else launchWebFeedback(activity, false);
        })
        .setNeutralButton(android.R.string.cancel, null)
        .create()
        .show();
  }

  private static void launchWebFeedback(Context context, boolean includeDiagnostics) {
    Uri url = buildFeedbackUri(context).buildUpon()
        .appendQueryParameter("diagnostics", includeDiagnostics ? "1" : "0")
        .build();
    Intent intent = new Intent(Intent.ACTION_VIEW, url);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    try {
      context.startActivity(intent);
    } catch (Exception ignored) {
      // Device has no browser able to handle the link.
    }
  }

  private static void launchGmailFeedback(Context context, boolean includeDiagnostics) {
    String device = (Build.MANUFACTURER + " " + Build.MODEL).trim();
    String androidVersion = Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")";
    String version = getAppVersionLabel(context);
    String subject = "[VieTalk " + version + "] Báo cáo lỗi / Phản hồi";
    String body = buildEmailBody(context, device, androidVersion, version, includeDiagnostics);

    // Send the report as ordinary text in the email body. No ZIP or other attachment is created.
    Intent emailIntent = new Intent(Intent.ACTION_SENDTO);
    emailIntent.setData(Uri.parse("mailto:"));
    emailIntent.putExtra(Intent.EXTRA_EMAIL, new String[] {FEEDBACK_EMAIL});
    emailIntent.putExtra(Intent.EXTRA_SUBJECT, subject);
    emailIntent.putExtra(Intent.EXTRA_TEXT, body);
    emailIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    emailIntent.setPackage("com.google.android.gm");
    try {
      context.startActivity(emailIntent);
    } catch (Exception e) {
      emailIntent.setPackage(null);
      try {
        context.startActivity(Intent.createChooser(
            emailIntent, context.getString(R.string.feedback_send_gmail))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      } catch (Exception ignored) {
        launchWebFeedback(context, false);
      }
    }
  }

  private static String buildEmailBody(
      Context context, String device, String androidVersion, String version,
      boolean includeDiagnostics) {
    JSONObject report = new JSONObject();
    try {
      report.put("report_type", "vietalk_feedback");
      report.put("created_at", new SimpleDateFormat(
          "yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(new Date()));
      report.put("app", "VieTalk");
      report.put("app_version", version);
      report.put("device", device);
      report.put("android", androidVersion);
      report.put("install_id", getOrCreateAnonUid(context));
      if (includeDiagnostics) {
        JSONObject logs = new JSONObject();
        logs.put("crash", trimLog(DiagnosticLogger.readLogs(context, "crash.log")));
        logs.put("error", trimLog(DiagnosticLogger.readLogs(context, "error.log")));
        logs.put("warning", trimLog(DiagnosticLogger.readLogs(context, "warning.log")));
        logs.put("recent_activity", trimLog(DiagnosticLogger.readLogs(context, "activity.log")));
        report.put("diagnostics", logs);
        report.put("usage_summary_30_days", DiagnosticLogger.getUsageSummary(context));
      } else {
        report.put("diagnostics_included", false);
      }
    } catch (Exception e) {
      report.put("report_generation_note", "Some diagnostic fields could not be collected.");
    }
    return "VieTalk diagnostic report (plain text JSON)\n"
        + "Please keep the JSON content below when forwarding this report.\n\n"
        + report.toString(2);
  }

  private static String trimLog(String value) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    if (value.length() <= MAX_LOG_CHARS_PER_CATEGORY) {
      return value;
    }
    return "[Older entries omitted; showing latest entries]\n"
        + value.substring(value.length() - MAX_LOG_CHARS_PER_CATEGORY);
  }

  public static boolean supportsHelpAndFeedback(Context context) {
    return true;
  }

  private static Uri buildFeedbackUri(Context context) {
    String device = (Build.MANUFACTURER + " " + Build.MODEL).trim();
    String version = getAppVersionLabel(context);
    String androidVersion = Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")";
    String uid = getOrCreateAnonUid(context);
    return Uri.parse(FEEDBACK_BASE_URL)
        .buildUpon()
        .appendQueryParameter("feedback", "1")
        .appendQueryParameter("device", device)
        .appendQueryParameter("version", version)
        .appendQueryParameter("android", androidVersion)
        .appendQueryParameter("uid", uid)
        .build();
  }

  private static String getAppVersionLabel(Context context) {
    try {
      PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
      String name = info.versionName != null ? info.versionName : "unknown";
      long code =
          Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
              ? info.getLongVersionCode()
              : info.versionCode;
      return name + " (build " + code + ")";
    } catch (Exception e) {
      return "unknown";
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
