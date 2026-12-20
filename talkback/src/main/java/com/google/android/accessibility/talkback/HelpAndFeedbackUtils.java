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
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import androidx.core.content.FileProvider;
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONObject;

/** Launches VieTalk feedback and diagnostic email flows. */
public final class HelpAndFeedbackUtils {
  private static final String FEEDBACK_BASE_URL =
      "https://thaoduocsachxuantung-spec.github.io/vietalk-web/";
  private static final String FEEDBACK_EMAIL = "thaoduocsach.xuantung@gmail.com";
  private static final String PREF_ANON_UID = "pref_vietalk_anon_uid";
  // Hard cap for the uncompressed JSON attachment. This keeps mail handoff and AI ingestion light.
  private static final int MAX_REPORT_BYTES = 64 * 1024;
  private static final int MAX_CRASH_BYTES = 12 * 1024;
  private static final int MAX_ERROR_BYTES = 12 * 1024;
  private static final int MAX_WARNING_BYTES = 6 * 1024;
  private static final int MAX_ACTIVITY_BYTES = 6 * 1024;
  private static final int MAX_USAGE_BYTES = 4 * 1024;

  /** Opens a pre-addressed email with diagnostic records from the last 12 hours. */
  public static void launchDiagnosticEmail(Context context) {
    launchDiagnosticEmailRecent12h(context);
  }

  /** Builds the compact recent report off the caller thread before opening the email app. */
  public static void launchDiagnosticEmailRecent12h(Context context) {
    if (context == null) {
      return;
    }
    Context appContext = context.getApplicationContext();
    new Thread(
        () -> {
          try {
            String json = DiagnosticLogger.buildRecentReportJson(appContext);
            String subject = "[VieTalk " + getAppVersionLabel(appContext) + "] Báo cáo chẩn đoán 12 giờ";
            Intent emailIntent = new Intent(Intent.ACTION_SEND);
            emailIntent.setType("message/rfc822");
            emailIntent.putExtra(Intent.EXTRA_EMAIL, new String[] {FEEDBACK_EMAIL});
            emailIntent.putExtra(Intent.EXTRA_SUBJECT, subject);
            emailIntent.putExtra(
                Intent.EXTRA_TEXT,
                "BÁO CÁO CHẨN ĐOÁN VIETALK – 12 GIỜ GẦN NHẤT\\n"
                    + "Báo cáo chỉ chứa các bản ghi chẩn đoán trong 12 giờ gần đây.\\n\\n"
                    + json);
            emailIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            emailIntent.setPackage("com.google.android.gm");
            try {
              appContext.startActivity(emailIntent);
            } catch (Exception noGmail) {
              emailIntent.setPackage(null);
              appContext.startActivity(
                  Intent.createChooser(emailIntent, appContext.getString(R.string.diagnostics_send_title))
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
          } catch (Exception error) {
            android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            main.post(() -> android.widget.Toast.makeText(
                appContext, R.string.diagnostics_email_failed, android.widget.Toast.LENGTH_LONG).show());
          }
        },
        "VieTalk-RecentDiagnosticEmail")
        .start();
  }

  /** Opens an email with the complete bounded diagnostic JSON as a FileProvider attachment. */
  public static void launchDiagnosticEmailFullAttachment(Context context) {
    if (context == null) {
      return;
    }
    Context appContext = context.getApplicationContext();
    new Thread(
        () -> launchGmailFeedback(appContext, true),
        "VieTalk-FullDiagnosticEmail")
        .start();
  }

  public static void launchHelpAndFeedback(Activity activity) {
    if (activity == null || activity.isFinishing()) {
      return;
    }
    A11yAlertDialogWrapper.materialDialogBuilder(activity)
        .setTitle(R.string.feedback_chooser_title)
        .setMessage(activity.getString(R.string.feedback_chooser_message, FEEDBACK_EMAIL))
        .setPositiveButton(R.string.feedback_send_gmail, (dialog, which) -> confirmDiagnostics(activity, true))
        .setNeutralButton(R.string.feedback_send_web, (dialog, which) -> launchWebFeedback(activity, false))
        .setNegativeButton(android.R.string.cancel, null)
        .create()
        .show();
  }

  public static void launchFeedbackViaKeyboard(Context context) {
    if (context == null) {
      return;
    }
    if (context instanceof Activity && !((Activity) context).isFinishing()) {
      launchWebFeedback(context, false);
    } else {
      launchWebFeedback(context, false);
    }
  }

  private static void confirmDiagnostics(Activity activity, boolean useEmail) {
    A11yAlertDialogWrapper.materialDialogBuilder(activity)
        .setMessage(R.string.feedback_attach_diagnostics)
        .setPositiveButton(
            android.R.string.yes, (dialog, which) -> launchGmailFeedback(activity, true))
        .setNegativeButton(
            android.R.string.no, (dialog, which) -> launchGmailFeedback(activity, false))
        .setNeutralButton(android.R.string.cancel, null)
        .create()
        .show();
  }

  private static void launchWebFeedback(Context context, boolean includeDiagnostics) {
    Uri url = buildFeedbackUri(context);
    Intent intent = new Intent(Intent.ACTION_VIEW, url);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    try {
      context.startActivity(intent);
    } catch (Exception ignored) {
      // Device has no browser able to handle the link.
    }
  }

  private static void launchGmailFeedback(Context context, boolean includeDiagnostics) {
    String version = getAppVersionLabel(context);
    String subject = "[VieTalk " + version + "] Báo cáo lỗi / Phản hồi";
    try {
      File reportFile = createDiagnosticJsonFile(context, includeDiagnostics);
      Uri reportUri = FileProvider.getUriForFile(
          context, context.getPackageName() + ".providers.FileProvider", reportFile);

      Intent emailIntent = new Intent(Intent.ACTION_SEND);
      emailIntent.setType("application/json");
      emailIntent.putExtra(Intent.EXTRA_EMAIL, new String[] {FEEDBACK_EMAIL});
      emailIntent.putExtra(Intent.EXTRA_SUBJECT, subject);
      emailIntent.putExtra(
          Intent.EXTRA_TEXT,
          "VieTalk gửi kèm báo cáo chẩn đoán dạng JSON. "
              + (includeDiagnostics
                  ? "Nhật ký lỗi đã được đưa vào tệp đính kèm."
                  : "Người dùng không đồng ý chia sẻ nhật ký lỗi."));
      emailIntent.putExtra(Intent.EXTRA_STREAM, reportUri);
      emailIntent.setClipData(
          ClipData.newUri(context.getContentResolver(), "VieTalk diagnostic JSON", reportUri));
      emailIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
      emailIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      emailIntent.setPackage("com.google.android.gm");
      try {
        context.startActivity(emailIntent);
      } catch (Exception noGmail) {
        emailIntent.setPackage(null);
        context.startActivity(Intent.createChooser(
            emailIntent, context.getString(R.string.feedback_send_gmail))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      }
    } catch (Exception e) {
      launchWebFeedback(context, false);
    }
  }

  private static File createDiagnosticJsonFile(Context context, boolean includeDiagnostics)
      throws Exception {
    String device = (Build.MANUFACTURER + " " + Build.MODEL).trim();
    String androidVersion = Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")";
    String version = getAppVersionLabel(context);
    JSONObject report = new JSONObject();
    putJson(report, "report_type", "vietalk_feedback");
    putJson(report, "created_at",
        new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(new Date()));
    putJson(report, "app", "VieTalk");
    putJson(report, "app_version", version);
    putJson(report, "device", device);
    putJson(report, "android", androidVersion);
    putJson(report, "install_id", getOrCreateAnonUid(context));
    putJson(report, "diagnostics_included", includeDiagnostics);

    if (includeDiagnostics) {
      JSONObject logs = new JSONObject();
      putJson(logs, "crash", trimLog(DiagnosticLogger.readLogs(context, "crash.log"), MAX_CRASH_BYTES));
      putJson(logs, "error", trimLog(DiagnosticLogger.readLogs(context, "error.log"), MAX_ERROR_BYTES));
      putJson(logs, "warning", trimLog(DiagnosticLogger.readLogs(context, "warning.log"), MAX_WARNING_BYTES));
      putJson(logs, "recent_activity", trimLog(DiagnosticLogger.readLogs(context, "activity.log"), MAX_ACTIVITY_BYTES));
      putJson(report, "diagnostics", logs);
      putJson(report, "usage_summary_30_days",
          trimLog(DiagnosticLogger.getUsageSummary(context), MAX_USAGE_BYTES));
    }

    JSONObject logs = logsOrEmpty(report);
    String json = report.toString();
    // Enforce the total serialized size, accounting for JSON escaping and UTF-8 expansion.
    String[] shrinkOrder = {"recent_activity", "warning", "error", "crash"};
    int index = 0;
    while (json.getBytes(StandardCharsets.UTF_8).length > MAX_REPORT_BYTES
        && index < shrinkOrder.length) {
      String key = shrinkOrder[index++];
      String current = logs.optString(key, "");
      if (!current.isEmpty()) {
        int halfBytes = current.getBytes(StandardCharsets.UTF_8).length / 2;
        putJson(logs, key, trimLog(current, halfBytes));
      }
      json = report.toString();
    }
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_REPORT_BYTES) {
      String usage = report.optString("usage_summary_30_days", "");
      putJson(report, "usage_summary_30_days",
          trimLog(usage, Math.max(0, usage.getBytes(StandardCharsets.UTF_8).length / 2)));
      json = report.toString();
    }
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_REPORT_BYTES) {
      throw new IllegalStateException("Diagnostic JSON exceeded the 64 KiB safety limit.");
    }

    File directory = new File(context.getCacheDir(), "feedback-reports");
    if (!directory.exists() && !directory.mkdirs()) {
      throw new IllegalStateException("Cannot create feedback report cache.");
    }
    pruneReportFiles(directory);
    File output = new File(directory, "vietalk-diagnostic-" + System.currentTimeMillis() + ".json");
    try (FileOutputStream stream = new FileOutputStream(output)) {
      stream.write(json.getBytes(StandardCharsets.UTF_8));
      stream.flush();
    }
    return output;
  }

  private static JSONObject logsOrEmpty(JSONObject report) {
    JSONObject logs = report.optJSONObject("diagnostics");
    return logs == null ? new JSONObject() : logs;
  }

  private static void putJson(JSONObject object, String key, Object value) {
    try {
      object.put(key, value);
    } catch (org.json.JSONException ignored) {
      // A single optional field must not prevent the feedback report from being generated.
    }
  }

  private static String trimLog(String value, int maxUtf8Bytes) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= maxUtf8Bytes) {
      return value;
    }
    String marker = "[Older entries omitted; latest entries follow]\\n";
    if (maxUtf8Bytes <= marker.getBytes(StandardCharsets.UTF_8).length) return "";
    int low = 0;
    int high = value.length();
    while (low < high) {
      int mid = (low + high + 1) >>> 1;
      String candidate = marker + value.substring(value.length() - mid);
      if (candidate.getBytes(StandardCharsets.UTF_8).length <= maxUtf8Bytes) {
        low = mid;
      } else {
        high = mid - 1;
      }
    }
    return marker + value.substring(value.length() - low);
  }

  private static void pruneReportFiles(File directory) {
    File[] files = directory.listFiles();
    if (files == null) return;
    long cutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L;
    for (File file : files) {
      if (file.isFile() && file.lastModified() < cutoff) {
        file.delete();
      }
    }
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
