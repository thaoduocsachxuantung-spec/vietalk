package com.google.android.accessibility.talkback.compositor;

import static android.view.View.ACCESSIBILITY_LIVE_REGION_NONE;

import android.content.Context;
import android.media.AudioManager;
import android.os.SystemClock;
import android.text.TextUtils;
import androidx.annotation.Nullable;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * This utility class implements a latest updated data which contain the source node of window
 * content change event, and the associated rate-limitation setting.
 */
public final class WindowContentChangeAnnouncementFilter {
  /** Decision for call-timer content change filtering while in a voice or video call. */
  public enum CallTimerDecision {
    NOT_CALL_TIMER,
    SUPPRESS,
    ALLOW_ROUND_MINUTE
  }

  // The default time (in millisecond) when the update node does not tag with any value.
  private static final long CONTENT_CHANGE_MINIMUM_CYCLE = 30000;
  // The time (in millisecond) for the short duration of specific apps.
  private static final long SHORT_DURATION = 5000;
  // The time (in millisecond) for the long duration of specific apps.
  private static final long LONG_DURATION = 10000;
  // Suppress duplicate events fired within the same round-minute second.
  private static final long CALL_TIMER_DEDUP_WINDOW_MS = 5000;
  private static final int MAX_CALL_TIMER_TEXT_LENGTH = 32;
  private static final Pattern CALL_TIMER_PATTERN =
      Pattern.compile("(?:\\b(\\d{1,2}):)?(\\d{1,2}):(\\d{2})\\b");

  // Matches standalone ticking media/call timers like "0:05", "12:34", "1:02:03"
  private static final Pattern TICKING_TIMER_PATTERN =
      Pattern.compile("^\\d{1,2}:\\d{2}(:\\d{2})?$");

  // The recorded node which content is the last one ever changed.
  private static AccessibilityNodeInfoCompat lastUpdatedNode;
  // This records the time of TalkBack's announcement of window content change event.
  private static long timeStamp;
  // Last round-minute call timer value announced (in total seconds) and timestamp.
  private static int lastCallTimerSeconds = -1;
  private static long lastCallTimerTimeMs;

  private WindowContentChangeAnnouncementFilter() {}

  /**
   * Filters continuously ticking call timers during active voice or video calls
   * ({@link AudioManager#MODE_IN_CALL} or {@link AudioManager#MODE_IN_COMMUNICATION}) so only
   * exact round-minute boundaries ({@code :00}, excluding {@code 00:00}) are announced.
   *
   * <p>Outside of calls, always returns {@link CallTimerDecision#NOT_CALL_TIMER} so apps like
   * Stopwatch are unaffected.
   */
  public static CallTimerDecision filterCallTimer(Context context, CharSequence ttsOutput) {
    if (context == null || TextUtils.isEmpty(ttsOutput) || !isInCallAudioMode(context)) {
      return CallTimerDecision.NOT_CALL_TIMER;
    }
    int totalSeconds = parseCallTimerSeconds(ttsOutput);
    if (totalSeconds < 0) {
      return CallTimerDecision.NOT_CALL_TIMER;
    }
    if (isMuteCallDurationEnabled(context)) {
      return CallTimerDecision.SUPPRESS;
    }
    return evaluateCallTimerSeconds(totalSeconds, SystemClock.uptimeMillis());
  }

  static boolean isMuteCallDurationEnabled(Context context) {
    return SharedPreferencesUtils.getBooleanPref(
        SharedPreferencesUtils.getSharedPreferences(context),
        context.getResources(),
        R.string.pref_mute_call_duration_key,
        R.bool.pref_mute_call_duration_default);
  }

  static CallTimerDecision evaluateCallTimerText(CharSequence ttsOutput, long nowUptimeMs) {
    int totalSeconds = parseCallTimerSeconds(ttsOutput);
    if (totalSeconds < 0) {
      return CallTimerDecision.NOT_CALL_TIMER;
    }
    return evaluateCallTimerSeconds(totalSeconds, nowUptimeMs);
  }

  private static CallTimerDecision evaluateCallTimerSeconds(int totalSeconds, long nowUptimeMs) {
    if (totalSeconds == 0 || (totalSeconds % 60) != 0) {
      return CallTimerDecision.SUPPRESS;
    }
    if (totalSeconds == lastCallTimerSeconds
        && (nowUptimeMs - lastCallTimerTimeMs) < CALL_TIMER_DEDUP_WINDOW_MS) {
      return CallTimerDecision.SUPPRESS;
    }
    lastCallTimerSeconds = totalSeconds;
    lastCallTimerTimeMs = nowUptimeMs;
    return CallTimerDecision.ALLOW_ROUND_MINUTE;
  }

  static int parseCallTimerSeconds(CharSequence text) {
    if (TextUtils.isEmpty(text)) {
      return -1;
    }
    String trimmed = text.toString().trim();
    if (trimmed.isEmpty() || trimmed.length() > MAX_CALL_TIMER_TEXT_LENGTH) {
      return -1;
    }
    Matcher matcher = CALL_TIMER_PATTERN.matcher(trimmed);
    if (!matcher.find()) {
      return -1;
    }
    String hoursStr = matcher.group(1);
    int minutes = Integer.parseInt(matcher.group(2));
    int seconds = Integer.parseInt(matcher.group(3));
    if (seconds >= 60) {
      return -1;
    }
    int hours = 0;
    if (hoursStr != null) {
      if (minutes >= 60) {
        return -1;
      }
      hours = Integer.parseInt(hoursStr);
    }
    return hours * 3600 + minutes * 60 + seconds;
  }

  private static boolean isInCallAudioMode(Context context) {
    AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    if (audioManager == null) {
      return false;
    }
    int mode = audioManager.getMode();
    return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
  }

  /**
   * Formats a round-minute call timer string (such as {@code "01:00"} or {@code "00:02:00"}) with
   * explicit duration units (e.g. {@code "1 phút"}, {@code "2 phút"}, {@code "1 giờ 5 phút"}) so
   * TTS engines do not misread {@code "01:00"} as the clock time {@code "1 giờ"} (1 o'clock).
   */
  @Nullable
  public static String formatCallTimerSpeech(Context context, CharSequence ttsOutput) {
    if (context == null || TextUtils.isEmpty(ttsOutput)) {
      return null;
    }
    int totalSeconds = parseCallTimerSeconds(ttsOutput);
    if (totalSeconds <= 0) {
      return null;
    }
    int hours = totalSeconds / 3600;
    int minutes = (totalSeconds % 3600) / 60;
    if (hours > 0 && minutes > 0) {
      String hoursPart = context.getResources().getQuantityString(R.plurals.call_timer_hours, hours, hours);
      String minutesPart =
          context.getResources().getQuantityString(R.plurals.call_timer_minutes, minutes, minutes);
      return context.getString(R.string.call_timer_hours_minutes, hoursPart, minutesPart);
    }
    if (hours > 0) {
      return context.getResources().getQuantityString(R.plurals.call_timer_hours, hours, hours);
    }
    return context.getResources().getQuantityString(R.plurals.call_timer_minutes, minutes, minutes);
  }

  /** Resets round-minute deduplication state (for tests). */
  static void resetCallTimerStateForTest() {
    lastCallTimerSeconds = -1;
    lastCallTimerTimeMs = 0L;
  }

  /**
   * Return {@code true} if the window content changed event with the source node should be
   * announced.
   */
  public static boolean shouldAnnounce(
      AccessibilityNodeInfoCompat node,
      boolean rateUnlimited,
      boolean enableShortAndLongDurationsForSpecificApps) {
    long time = AccessibilityNodeInfoUtils.getMinDurationBetweenContentChangesMillis(node);
    if (node == null) {
      return false;
    }

    if (isTickingTimerText(node)) {
      return false;
    }

    if (enableShortAndLongDurationsForSpecificApps && time == 0) {
      boolean isShort = isShortDuration(node);
      boolean isLong = isLongDuration(node);

      if (isShort) {
        time = SHORT_DURATION;
      } else if (isLong) {
        time = LONG_DURATION;
      }
    }

    if (time == 0) {
      if (rateUnlimited) {
        return true;
      } else {
        // When the verbosity item "limit-text-change-rate" is on, uses default value.
        time = CONTENT_CHANGE_MINIMUM_CYCLE;
      }
    }

    long now = SystemClock.uptimeMillis();
    if (node.equals(lastUpdatedNode)) {
      if ((now - timeStamp) >= time) {
        timeStamp = now;
        return true;
      } else {
        return false;
      }
    } else {
      lastUpdatedNode = node;
      timeStamp = now;
      if (enableShortAndLongDurationsForSpecificApps) {
        if (node.getLiveRegion() == ACCESSIBILITY_LIVE_REGION_NONE) {
          // Skip the first announcement, to avoid two announcements in quick succession: one from
          // accessibility focus and the other from this window content change. Live regions should
          // not be skipped.
          return false;
        }
      }
      return true;
    }
  }

  /** Return {@code true} if the node's text is purely a ticking timer like mm:ss or h:mm:ss. */
  private static boolean isTickingTimerText(AccessibilityNodeInfoCompat node) {
    CharSequence text = node.getText();
    if (text == null) {
      return false;
    }
    String trimmed = text.toString().trim();
    return !trimmed.isEmpty() && TICKING_TIMER_PATTERN.matcher(trimmed).matches();
  }

  /** Return {@code true} if source node is a timer of Clock. */
  private static boolean isShortDuration(AccessibilityNodeInfoCompat node) {
    CharSequence packageName = node.getPackageName();
    String resourceId = node.getViewIdResourceName();
    if (packageName == null || resourceId == null) {
      return false;
    }

    if (packageName.toString().equals("com.google.android.deskclock")
        && resourceId.contains("timer_text")) {
      return true;
    }
    return false;
  }

  /** Return {@code true} if source node is a stopwatch or video player of Clock or Photos. */
  private static boolean isLongDuration(AccessibilityNodeInfoCompat node) {
    CharSequence packageName = node.getPackageName();
    String resourceId = node.getViewIdResourceName();
    if (packageName == null || resourceId == null) {
      return false;
    }
    if (packageName.toString().equals("com.google.android.deskclock")
        && resourceId.contains("stopwatch_time_text")) {
      return true;
    }

    if (packageName.toString().equals("com.google.android.apps.photos")
        && resourceId.contains("video_player_progress")) {
      return true;
    }

    return false;
  }

  /**
   * To support the feedback of content change event which might triggered by user (touch)
   * operation; TalkBack will invalidate the cached node when touch interaction start event comes.
   */
  public static void invalidateRecordNode() {
    lastUpdatedNode = null;
  }
}
