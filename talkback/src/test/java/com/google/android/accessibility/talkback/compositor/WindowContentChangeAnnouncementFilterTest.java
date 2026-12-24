package com.google.android.accessibility.talkback.compositor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.content.Context;
import android.content.res.Configuration;
import androidx.test.core.app.ApplicationProvider;
import com.google.android.accessibility.talkback.compositor.WindowContentChangeAnnouncementFilter.CallTimerDecision;
import java.util.Locale;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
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
}
