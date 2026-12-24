package com.google.android.accessibility.talkback.compositor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.res.Configuration;
import android.media.AudioManager;
import androidx.test.core.app.ApplicationProvider;
import com.google.android.accessibility.talkback.compositor.WindowContentChangeAnnouncementFilter.CallTimerDecision;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import java.util.Locale;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** Unit tests for call-timer filtering and duration speech formatting. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34})
public class WindowContentChangeAnnouncementFilterTest {

  private Context vietnameseContext;

  @Before
  public void setUp() {
    WindowContentChangeAnnouncementFilter.resetCallTimerStateForTest();
    Context base = ApplicationProvider.getApplicationContext();
    Configuration config = new Configuration(base.getResources().getConfiguration());
    config.setLocale(new Locale("vi", "VN"));
    vietnameseContext = base.createConfigurationContext(config);
  }

  @Test
  public void formatCallTimerSpeech_readsMinutesInsteadOfHours() {
    assertEquals("1 phút", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "01:00"));
    assertEquals("1 phút", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "1:00"));
    assertEquals("2 phút", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "02:00"));
    assertEquals("1 phút", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "00:01:00"));
    assertEquals("12 phút", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "12:00"));
    assertEquals("1 giờ", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "01:00:00"));
    assertEquals("1 giờ 5 phút", WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "01:05:00"));
    assertNull(WindowContentChangeAnnouncementFilter.formatCallTimerSpeech(vietnameseContext, "00:00"));
  }

  @Test
  public void evaluateCallTimerText_allowsRoundMinutesAndSuppressesSeconds() {
    assertEquals(
        CallTimerDecision.SUPPRESS,
        WindowContentChangeAnnouncementFilter.evaluateCallTimerText("00:59", 1000L));
    assertEquals(
        CallTimerDecision.ALLOW_ROUND_MINUTE,
        WindowContentChangeAnnouncementFilter.evaluateCallTimerText("01:00", 2000L));
    assertEquals(
        CallTimerDecision.SUPPRESS,
        WindowContentChangeAnnouncementFilter.evaluateCallTimerText("01:00", 3000L));
    assertEquals(
        CallTimerDecision.ALLOW_ROUND_MINUTE,
        WindowContentChangeAnnouncementFilter.evaluateCallTimerText("02:00", 62000L));
  }

  @Test
  public void filterCallTimer_respectsMuteCallDurationPreference() {
    Context context = ApplicationProvider.getApplicationContext();
    AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    Shadows.shadowOf(audioManager).setMode(AudioManager.MODE_IN_COMMUNICATION);

    // Existing users without the key default to false (keep round-minute announcements).
    assertFalse(WindowContentChangeAnnouncementFilter.isMuteCallDurationEnabled(context));
    assertEquals(
        CallTimerDecision.ALLOW_ROUND_MINUTE,
        WindowContentChangeAnnouncementFilter.filterCallTimer(context, "01:00"));

    // When muted (true), round minutes are suppressed completely while non-timers pass through.
    SharedPreferencesUtils.getSharedPreferences(context)
        .edit()
        .putBoolean("pref_mute_call_duration", true)
        .commit();
    assertTrue(WindowContentChangeAnnouncementFilter.isMuteCallDurationEnabled(context));
    assertEquals(
        CallTimerDecision.SUPPRESS,
        WindowContentChangeAnnouncementFilter.filterCallTimer(context, "02:00"));
    assertEquals(
        CallTimerDecision.NOT_CALL_TIMER,
        WindowContentChangeAnnouncementFilter.filterCallTimer(context, "Đang gọi"));
  }
}
