package com.google.android.accessibility.talkback.actor;

import static com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;

import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import com.google.android.accessibility.talkback.Feedback;
import com.google.android.accessibility.talkback.Pipeline.FeedbackReturner;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.TalkBackService;
import com.google.android.accessibility.talkback.monitor.CallStateMonitor;
import com.google.android.accessibility.talkback.monitor.DeviceConfigurationMonitor.OnConfigurationChangedListener;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.FormFactorUtils;
import com.google.android.accessibility.utils.monitor.ScreenMonitor;
import com.google.android.accessibility.utils.output.FeedbackItem;
import com.google.android.accessibility.utils.output.SpeechController;
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions;
import com.google.android.accessibility.utils.widget.DialogUtils;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Simulated screen lock for pocket use while video apps keep playing: covers the display with an
 * opaque black overlay that swallows all touches, drops overlay brightness to 1% immediately, keeps
 * the app wake lock alive (height - 1px), guards gesture unlock with proximity, and auto-exits on
 * screen-off or incoming calls (cellular and VoIP).
 */
public class SimulatedScreenLockActor implements OnConfigurationChangedListener {
  private static final String TAG = "SimulatedScreenLock";
  private static final float LOCK_BRIGHTNESS = 0.01f;
  private static final long CALL_POLL_INTERVAL_MS = 500L;
  private static final Set<String> KNOWN_CALL_PACKAGES =
      new HashSet<>(
          Arrays.asList(
              "com.zing.zalo",
              "com.facebook.orca",
              "com.facebook.mlite",
              "org.telegram.messenger",
              "com.whatsapp",
              "com.viber.voip",
              "com.skype.raider",
              "com.android.dialer",
              "com.google.android.dialer",
              "com.samsung.android.incallui",
              "com.android.incallui",
              "com.android.server.telecom"));

  public enum UnlockReason {
    USER_GESTURE,
    INCOMING_CALL,
    SCREEN_OFF,
    SHUTDOWN
  }

  private final TalkBackService service;
  private final FeedbackReturner pipeline;
  @Nullable private final DimScreenActor dimScreenActor;
  @Nullable private final Runnable beforeLockCallback;
  private final WindowManager windowManager;
  @Nullable private final SensorManager sensorManager;
  @Nullable private final Sensor proximitySensor;
  @Nullable private final AudioManager audioManager;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());

  @Nullable private View overlayView;
  @Nullable private LayoutParams viewParams;
  private boolean isLocked = false;
  private boolean isProximityNear = false;
  private boolean wasInActiveCommAtLock = false;
  private boolean screenOffReceiverRegistered = false;
  private boolean proximityListenerRegistered = false;
  @Nullable private Object audioModeListenerHandle;

  private final SensorEventListener proximityListener =
      new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
          if (event == null || event.sensor == null || event.values == null
              || event.values.length == 0) {
            return;
          }
          float distance = event.values[0];
          isProximityNear = distance >= 0f && distance < event.sensor.getMaximumRange();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
      };

  private final BroadcastReceiver screenOffReceiver =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
          if (isLocked && intent != null && Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
            unlock(UnlockReason.SCREEN_OFF);
          }
        }
      };

  private final Runnable callPollRunnable =
      new Runnable() {
        @Override
        public void run() {
          if (!isLocked) {
            return;
          }
          checkAudioModeForCall();
          if (isLocked) {
            mainHandler.postDelayed(this, CALL_POLL_INTERVAL_MS);
          }
        }
      };

  public SimulatedScreenLockActor(
      TalkBackService service,
      FeedbackReturner pipeline,
      @Nullable DimScreenActor dimScreenActor,
      @Nullable CallStateMonitor callStateMonitor,
      @Nullable Runnable beforeLockCallback) {
    this.service = service;
    this.pipeline = pipeline;
    this.dimScreenActor = dimScreenActor;
    this.beforeLockCallback = beforeLockCallback;
    this.windowManager = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
    this.sensorManager = (SensorManager) service.getSystemService(Context.SENSOR_SERVICE);
    this.proximitySensor =
        sensorManager == null ? null : sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
    this.audioManager = (AudioManager) service.getSystemService(Context.AUDIO_SERVICE);

    if (callStateMonitor != null) {
      callStateMonitor.addCallStateChangedListener(
          (oldState, newState) -> {
            if (!isLocked) {
              return;
            }
            if (newState == TelephonyManager.CALL_STATE_RINGING
                || (newState == TelephonyManager.CALL_STATE_OFFHOOK && !wasInActiveCommAtLock)) {
              unlock(UnlockReason.INCOMING_CALL);
            }
          });
    }
  }

  public static boolean isSupportedByPlatform(Context context) {
    return !FormFactorUtils.isAndroidWear()
        && !FormFactorUtils.isAndroidTv()
        && !FormFactorUtils.isAndroidXr()
        && !ScreenMonitor.isDeviceLocked(context);
  }

  public boolean isLocked() {
    return isLocked;
  }

  public void toggleFromUser() {
    if (isLocked) {
      if (isProximityNear) {
        return;
      }
      unlock(UnlockReason.USER_GESTURE);
    } else {
      lock();
    }
  }

  public void lock() {
    if (isLocked || !isSupportedByPlatform(service)) {
      return;
    }
    if (dimScreenActor != null && dimScreenActor.isDimmingEnabled()) {
      dimScreenActor.disableDimming();
    }
    if (beforeLockCallback != null) {
      beforeLockCallback.run();
    }
    AccessibilityNodeInfo focus = service.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
    if (focus != null) {
      focus.performAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS);
    }
    wasInActiveCommAtLock = isAudioInActiveComm();
    isProximityNear = false;

    initView();
    try {
      windowManager.addView(overlayView, viewParams);
    } catch (RuntimeException e) {
      LogUtils.e(TAG, "Failed to add simulated screen lock overlay: %s", e);
      overlayView = null;
      viewParams = null;
      return;
    }
    isLocked = true;
    registerProximitySensor();
    registerScreenOffReceiver();
    registerAudioModeListener();
    mainHandler.removeCallbacks(callPollRunnable);
    mainHandler.postDelayed(callPollRunnable, CALL_POLL_INTERVAL_MS);
    playStateFeedback(R.raw.chime_down, R.string.simulated_screen_lock_enabled);
  }

  public void unlock(UnlockReason reason) {
    if (!isLocked) {
      return;
    }
    isLocked = false;
    isProximityNear = false;
    wasInActiveCommAtLock = false;
    mainHandler.removeCallbacks(callPollRunnable);
    unregisterAudioModeListener();
    unregisterScreenOffReceiver();
    unregisterProximitySensor();
    removeOverlaySafely();
    if (reason == UnlockReason.USER_GESTURE || reason == UnlockReason.INCOMING_CALL) {
      playStateFeedback(R.raw.chime_up, R.string.simulated_screen_lock_disabled);
    }
  }

  public void shutdown() {
    unlock(UnlockReason.SHUTDOWN);
    overlayView = null;
    viewParams = null;
  }

  public void onAccessibilityEvent(AccessibilityEvent event) {
    if (!isLocked || event == null) {
      return;
    }
    int eventType = event.getEventType();
    if (eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
      if (isIncomingCallNotification(event)) {
        unlock(UnlockReason.INCOMING_CALL);
      }
    } else if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      checkAudioModeForCall();
    }
  }

  @Override
  public void onConfigurationChanged(Configuration newConfig) {
    if (!isLocked) {
      return;
    }
    removeOverlaySafely();
    overlayView = null;
    viewParams = null;
    initView();
    try {
      windowManager.addView(overlayView, viewParams);
    } catch (RuntimeException e) {
      LogUtils.e(TAG, "Failed to re-add overlay after rotation: %s", e);
      unlock(UnlockReason.SHUTDOWN);
    }
  }

  private void initView() {
    if (viewParams == null || overlayView == null) {
      viewParams = new LayoutParams();
      viewParams.type = DialogUtils.getDialogType();
      // Omit FLAG_NOT_TOUCHABLE so the overlay swallows all touches.
      viewParams.flags =
          LayoutParams.FLAG_NOT_FOCUSABLE
              | LayoutParams.FLAG_FULLSCREEN
              | LayoutParams.FLAG_LAYOUT_NO_LIMITS;
      viewParams.flags &= ~LayoutParams.FLAG_TURN_SCREEN_ON;
      viewParams.flags &= ~LayoutParams.FLAG_KEEP_SCREEN_ON;
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        viewParams.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
      } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        viewParams.layoutInDisplayCutoutMode =
            LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
      }
      viewParams.format = PixelFormat.OPAQUE;
      viewParams.dimAmount = 1.0f;
      viewParams.screenBrightness = LOCK_BRIGHTNESS;
      viewParams.buttonBrightness = LOCK_BRIGHTNESS;

      View view = new View(service);
      view.setBackgroundColor(Color.BLACK);
      view.setClickable(true);
      view.setFocusable(false);
      view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
      view.setOnTouchListener((v, event) -> true);
      view.setOnHoverListener((v, event) -> true);
      view.setOnGenericMotionListener((v, event) -> true);
      overlayView = view;
    }
    initOverlaySize();
  }

  private void initOverlaySize() {
    if (viewParams == null) {
      return;
    }
    int width;
    int height;
    if (FeatureSupport.supportWindowMetrics()) {
      WindowMetrics metrics = windowManager.getCurrentWindowMetrics();
      width = metrics.getBounds().width();
      height = metrics.getBounds().height();
    } else {
      Point point = new Point();
      windowManager.getDefaultDisplay().getRealSize(point);
      width = point.x;
      height = point.y;
    }
    // Leave 1px uncovered so Android keeps the underlying video app's wake lock (b/404312072).
    viewParams.width = width;
    viewParams.height = Math.max(1, height - 1);
  }

  private void removeOverlaySafely() {
    if (overlayView != null) {
      try {
        windowManager.removeViewImmediate(overlayView);
      } catch (RuntimeException ignored) {
      }
    }
  }

  private void registerProximitySensor() {
    if (sensorManager != null && proximitySensor != null && !proximityListenerRegistered) {
      proximityListenerRegistered =
          sensorManager.registerListener(
              proximityListener, proximitySensor, SensorManager.SENSOR_DELAY_NORMAL);
    }
  }

  private void unregisterProximitySensor() {
    if (sensorManager != null && proximityListenerRegistered) {
      sensorManager.unregisterListener(proximityListener);
      proximityListenerRegistered = false;
    }
  }

  private void registerScreenOffReceiver() {
    if (!screenOffReceiverRegistered) {
      ContextCompat.registerReceiver(
          service,
          screenOffReceiver,
          new IntentFilter(Intent.ACTION_SCREEN_OFF),
          ContextCompat.RECEIVER_NOT_EXPORTED);
      screenOffReceiverRegistered = true;
    }
  }

  private void unregisterScreenOffReceiver() {
    if (screenOffReceiverRegistered) {
      try {
        service.unregisterReceiver(screenOffReceiver);
      } catch (IllegalArgumentException ignored) {
      }
      screenOffReceiverRegistered = false;
    }
  }

  private void registerAudioModeListener() {
    if (audioManager != null
        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        && audioModeListenerHandle == null) {
      audioModeListenerHandle =
          Api31AudioModeHelper.register(
              audioManager,
              service,
              mode -> {
                if (isLocked) {
                  handleAudioMode(mode);
                }
              });
    }
  }

  private void unregisterAudioModeListener() {
    if (audioManager != null
        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        && audioModeListenerHandle != null) {
      Api31AudioModeHelper.unregister(audioManager, audioModeListenerHandle);
      audioModeListenerHandle = null;
    }
  }

  private boolean isAudioInActiveComm() {
    if (audioManager == null) {
      return false;
    }
    int mode = audioManager.getMode();
    return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
  }

  private void checkAudioModeForCall() {
    if (audioManager != null) {
      handleAudioMode(audioManager.getMode());
    }
  }

  private void handleAudioMode(int mode) {
    if (!isLocked) {
      return;
    }
    if (mode == AudioManager.MODE_RINGTONE
        || (!wasInActiveCommAtLock
            && (mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION))) {
      unlock(UnlockReason.INCOMING_CALL);
    }
  }

  private boolean isIncomingCallNotification(AccessibilityEvent event) {
    if (!(event.getParcelableData() instanceof Notification notification)) {
      return false;
    }
    if (Notification.CATEGORY_CALL.equals(notification.category)) {
      return true;
    }
    CharSequence pkgCs = event.getPackageName();
    String pkg = pkgCs == null ? "" : pkgCs.toString();
    return notification.fullScreenIntent != null && KNOWN_CALL_PACKAGES.contains(pkg);
  }

  private void playStateFeedback(int soundResId, int textResId) {
    SpeakOptions options =
        SpeakOptions.create()
            .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
            .setFlags(FeedbackItem.FLAG_FORCE_FEEDBACK_ALL);
    pipeline.returnFeedback(
        EVENT_ID_UNTRACKED,
        Feedback.sound(soundResId).speech(service.getString(textResId), options));
  }

  @RequiresApi(Build.VERSION_CODES.S)
  private static final class Api31AudioModeHelper {
    interface ModeCallback {
      void onModeChanged(int mode);
    }

    static Object register(AudioManager audioManager, Context context, ModeCallback callback) {
      AudioManager.OnModeChangedListener listener = callback::onModeChanged;
      audioManager.addOnModeChangedListener(context.getMainExecutor(), listener);
      return listener;
    }

    static void unregister(AudioManager audioManager, Object handle) {
      if (handle instanceof AudioManager.OnModeChangedListener listener) {
        audioManager.removeOnModeChangedListener(listener);
      }
    }
  }
}
