/*
 * Copyright (C) 2015 Google Inc.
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

package com.google.android.accessibility.talkback.gesture;

import static android.accessibilityservice.AccessibilityService.GESTURE_DOUBLE_TAP_AND_HOLD;
import static android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS;
import static com.google.android.accessibility.talkback.Feedback.AdjustVolume.Action.DECREASE_VOLUME;
import static com.google.android.accessibility.talkback.Feedback.AdjustVolume.Action.INCREASE_VOLUME;
import static com.google.android.accessibility.talkback.Feedback.AdjustVolume.StreamType.STREAM_TYPE_ACCESSIBILITY;
import static com.google.android.accessibility.talkback.Feedback.BrailleDisplay.Action.TOGGLE_BRAILLE_DISPLAY_ON_OR_OFF;
import static com.google.android.accessibility.talkback.Feedback.ContinuousRead.Action.START_AT_CURSOR;
import static com.google.android.accessibility.talkback.Feedback.ContinuousRead.Action.START_AT_TOP;
import static com.google.android.accessibility.talkback.Feedback.DimScreen.Action.BRIGHTEN;
import static com.google.android.accessibility.talkback.Feedback.DimScreen.Action.DIM;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.CLEAR_SELECTION;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.COPY;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.CURSOR_TO_BEGINNING;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.CURSOR_TO_END;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.CUT;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.END_SELECT;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.PASTE;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.SELECT_ALL;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.START_SELECT;
import static com.google.android.accessibility.talkback.Feedback.EditText.Action.TOGGLE_VOICE_DICTATION;
import static com.google.android.accessibility.talkback.Feedback.Focus.Action.CLICK_CURRENT;
import static com.google.android.accessibility.talkback.Feedback.Focus.Action.DOUBLE_CLICK_CURRENT;
import static com.google.android.accessibility.talkback.Feedback.Focus.Action.LONG_CLICK_CURRENT;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.NEXT_GRANULARITY;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.NEXT_PAGE;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.PREVIOUS_GRANULARITY;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.PREVIOUS_PAGE;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.SCROLL_DOWN;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.SCROLL_LEFT;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.SCROLL_RIGHT;
import static com.google.android.accessibility.talkback.Feedback.FocusDirection.Action.SCROLL_UP;
import static com.google.android.accessibility.talkback.Feedback.PassThroughMode.Action.PASSTHROUGH_CONFIRM_DIALOG;
import static com.google.android.accessibility.talkback.Feedback.Speech.Action.APPEND_LAST;
import static com.google.android.accessibility.talkback.Feedback.Speech.Action.COPY_LAST;
import static com.google.android.accessibility.talkback.Feedback.Speech.Action.REPEAT_LAST;
import static com.google.android.accessibility.talkback.Feedback.Speech.Action.SPELL_LAST;
import static com.google.android.accessibility.talkback.Feedback.Speech.Action.TOGGLE_VOICE_FEEDBACK;
import static com.google.android.accessibility.talkback.Feedback.UniversalSearch.Action.CANCEL_SEARCH;
import static com.google.android.accessibility.talkback.Feedback.UniversalSearch.Action.TOGGLE_SEARCH;
import static com.google.android.accessibility.talkback.Feedback.VoiceRecognition.Action.START_LISTENING_IF_SCREEN_NOT_LOCKED;
import static com.google.android.accessibility.talkback.actor.SystemActionPerformer.GLOBAL_ACTION_ACCESSIBILITY_BUTTON;
import static com.google.android.accessibility.talkback.actor.SystemActionPerformer.GLOBAL_ACTION_ACCESSIBILITY_BUTTON_CHOOSER;
import static com.google.android.accessibility.talkback.actor.SystemActionPerformer.GLOBAL_ACTION_KEYCODE_HEADSETHOOK;
import static com.google.android.accessibility.talkback.actor.TalkBackUIActor.Type.GESTURE_OR_KEYBOARD_ACTION_OVERLAY;
import static com.google.android.accessibility.talkback.contextmenu.ListMenuManager.MenuId.CONTEXT;
import static com.google.android.accessibility.talkback.contextmenu.ListMenuManager.MenuId.CUSTOM_ACTION;
import static com.google.android.accessibility.talkback.contextmenu.ListMenuManager.MenuId.LANGUAGE;
import static com.google.android.accessibility.talkback.contextmenu.ListMenuManager.MenuId.VOICE_PROFILE;
import static com.google.android.accessibility.talkback.trainingcommon.PageConfig.ANNOUNCE_REAL_ACTION;
import static com.google.android.accessibility.talkback.trainingcommon.PageConfig.UNKNOWN_ANNOUNCEMENT;
import static com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED;
import static com.google.android.accessibility.utils.gestures.GestureManifold.GESTURE_FAKED_SPLIT_TYPING_AND_HOLD;
import static com.google.android.accessibility.utils.input.CursorGranularity.DEFAULT;
import static com.google.android.accessibility.utils.monitor.InputModeTracker.INPUT_MODE_TOUCH;
import static com.google.android.accessibility.utils.output.SpeechController.QUEUE_MODE_UNINTERRUPTIBLE_BY_NEW_SPEECH;
import static com.google.android.accessibility.utils.traversal.TraversalStrategy.SEARCH_FOCUS_BACKWARD;
import static com.google.android.accessibility.utils.traversal.TraversalStrategy.SEARCH_FOCUS_FORWARD;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.FingerprintGestureController;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.ActorState;
import com.google.android.accessibility.talkback.Feedback;
import com.google.android.accessibility.talkback.Feedback.GeminiRequest;
import com.google.android.accessibility.talkback.Feedback.TalkBackUI;
import com.google.android.accessibility.talkback.Feedback.TalkBackUI.Item;
import com.google.android.accessibility.talkback.Feedback.TriggerIntent.Action;
import com.google.android.accessibility.talkback.Pipeline;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.TalkBackService;
import com.google.android.accessibility.talkback.actor.SpeechRateAndPitchActor;
import com.google.android.accessibility.talkback.actor.SystemActionPerformer;
import com.google.android.accessibility.talkback.analytics.TalkBackAnalytics;
import com.google.android.accessibility.talkback.contextmenu.ListMenuManager;
import com.google.android.accessibility.talkback.eventprocessor.ProcessorPhoneticLetters;
import com.google.android.accessibility.talkback.flags.FeatureFlagReader;
import com.google.android.accessibility.talkback.focusmanagement.AccessibilityFocusMonitor;
import com.google.android.accessibility.talkback.focusmanagement.NavigationTarget;
import com.google.android.accessibility.talkback.focusmanagement.interpreter.ScreenStateMonitor;
import com.google.android.accessibility.talkback.gesture.GestureShortcutMapping.TalkbackAction;
import com.google.android.accessibility.talkback.interpreters.AccessibilityFocusInterpreter;
import com.google.android.accessibility.talkback.menurules.RuleTextFormatting;
import com.google.android.accessibility.talkback.monitor.BatteryMonitor;
import com.google.android.accessibility.talkback.monitor.VolumeMonitor;
import com.google.android.accessibility.talkback.monitor.VolumeMonitor.VolumeChangedListener;
import com.google.android.accessibility.talkback.scripting.ItemInspector;
import com.google.android.accessibility.talkback.scripting.Scripts;
import com.google.android.accessibility.talkback.selector.MediaAction;
import com.google.android.accessibility.talkback.selector.MediaControls;
import com.google.android.accessibility.talkback.aiassistant.AiAssistantActivity;
import com.google.android.accessibility.talkback.aiassistant.AiAssistantSession;
import com.google.android.accessibility.talkback.macro.Macro;
import com.google.android.accessibility.talkback.macro.MacroMenuHelper;
import com.google.android.accessibility.talkback.macro.MacroRunner;
import com.google.android.accessibility.talkback.macro.MacroStore;
import com.google.android.accessibility.talkback.selector.SelectorController;
import com.google.android.accessibility.talkback.speech.ClipboardReader;
import com.google.android.accessibility.talkback.virtualscreen.VirtualScreenManager;
import com.google.android.accessibility.talkback.selector.SelectorController.AnnounceType;
import com.google.android.accessibility.talkback.selector.SelectorController.Setting;
import com.google.android.accessibility.talkback.status.StatusReader;
import com.google.android.accessibility.talkback.trainingcommon.TrainingActivity;
import com.google.android.accessibility.talkback.trainingcommon.content.TutorialGestureUses;
import com.google.android.accessibility.talkback.translate.FocusTranslator;
import com.google.android.accessibility.talkback.utils.DateTimeUtils;
import com.google.android.accessibility.talkback.utils.DebugProperties;
import com.google.android.accessibility.talkback.utils.FocusIndicatorUtils;
import com.google.android.accessibility.talkback.utils.GeminiCommandUtils;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import com.google.android.accessibility.utils.AccessibilityServiceCompatUtils;
import com.google.android.accessibility.utils.monitor.RecentUserInput;
import com.google.android.accessibility.utils.KeyboardUtils;
import com.google.android.accessibility.utils.Performance;
import com.google.android.accessibility.utils.Performance.EventId;
import com.google.android.accessibility.utils.Role;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.StringBuilderUtils;
import com.google.android.accessibility.utils.TreeDebug;
import com.google.android.accessibility.utils.TreeDebugRenderer;
import com.google.android.accessibility.utils.WindowUtils;
import com.google.android.accessibility.utils.input.CursorGranularity;
import com.google.android.accessibility.utils.output.FeedbackItem;
import com.google.android.accessibility.utils.output.SpeechController;
import com.google.android.accessibility.utils.output.SpeechController.SpeakOptions;
import com.google.android.accessibility.utils.output.SpeechControllerImpl;
import com.google.android.libraries.accessibility.utils.log.LogUtils;
import com.google.common.collect.ImmutableMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Class to handle incoming gestures to TalkBack. Make sure tutorial still works TODO: Map
 * actions to ints, and store in a map that changes with prefs
 */
public class GestureController {

  private static final String LOG_TAG = "GestureController";

  ////////////////////////////////////////////////////////////////////////////////////////////////
  // Member variables

  private final TalkBackService service;
  private final Pipeline.FeedbackReturner pipeline;
  private final ActorState actorState;
  private final ListMenuManager menuManager;
  private final SelectorController selectorController;
  private final AccessibilityFocusMonitor accessibilityFocusMonitor;
  private final AccessibilityFocusInterpreter accessibilityFocusInterpreter;
  private final GestureShortcutMapping gestureShortcutMapping;
  private final TalkBackAnalytics analytics;
  private final VolumeMonitor volumeMonitor;
  private final BatteryMonitor batteryMonitor;
  private final StatusReader statusReader;
  private final SpeechRateAndPitchActor speechRateAndPitchActor;
  private final SpeechControllerImpl speaker;
  private final ScreenStateMonitor.State screenState;
  private final ProcessorPhoneticLetters processorPhoneticLetters;
  private final ListEdgeScroller listEdgeScroller;

  private final @NonNull Map<Integer, Integer> captureGestureIdToAnnouncements = new HashMap<>();
  private final @NonNull Map<Integer, Integer> captureFingerprintGestureIdToAnnouncements =
      new HashMap<>();

  ////////////////////////////////////////////////////////////////////////////////////////////////
  // Constructor methods

  public GestureController(
      TalkBackService service,
      Pipeline.FeedbackReturner pipeline,
      ActorState actorState,
      ListMenuManager menuManager,
      SelectorController selectorController,
      AccessibilityFocusMonitor accessibilityFocusMonitor,
      AccessibilityFocusInterpreter accessibilityFocusInterpreter,
      GestureShortcutMapping gestureShortcutMapping,
      TalkBackAnalytics analytics,
      VolumeMonitor volumeMonitor,
      BatteryMonitor batteryMonitor,
      StatusReader statusReader,
      SpeechRateAndPitchActor speechRateAndPitchActor,
      SpeechControllerImpl speaker,
      ScreenStateMonitor.State screenState,
      ProcessorPhoneticLetters processorPhoneticLetters) {
    if (pipeline == null) {
      throw new IllegalStateException();
    }
    if (menuManager == null) {
      throw new IllegalStateException();
    }
    if (selectorController == null) {
      throw new IllegalStateException();
    }

    this.pipeline = pipeline;
    this.actorState = actorState;
    this.menuManager = menuManager;
    this.service = service;
    this.selectorController = selectorController;
    this.accessibilityFocusMonitor = accessibilityFocusMonitor;
    this.accessibilityFocusInterpreter = accessibilityFocusInterpreter;
    this.gestureShortcutMapping = gestureShortcutMapping;
    this.analytics = analytics;
    this.volumeMonitor = volumeMonitor;
    this.batteryMonitor = batteryMonitor;
    this.statusReader = statusReader;
    this.speechRateAndPitchActor = speechRateAndPitchActor;
    this.speaker = speaker;
    this.screenState = screenState;
    this.processorPhoneticLetters = processorPhoneticLetters;
    listEdgeScroller = new ListEdgeScroller(service, pipeline, accessibilityFocusMonitor);
  }

  /** Stops what gestures started that is still going on. */
  public void shutdown() {
    listEdgeScroller.cancel();
  }

  /** Stops scrolling to the top or bottom when the user touches the screen or presses a key. */
  public void onUserInputStarted() {
    listEdgeScroller.cancel();
  }

  ////////////////////////////////////////////////////////////////////////////////////////////////
  // Screen-swipe-shortcut methods

  /**
   * Maps fingerprint gesture Id to TalkBack action.
   *
   * @param gesture Fingerprint gesture Id
   * @return Mapped action shortcut
   */
  private String actionFromFingerprintGesture(int gesture) {
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
    return switch (gesture) {
      case FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_UP ->
          prefs.getString(
              service.getString(R.string.pref_shortcut_fingerprint_up_key),
              service.getString(R.string.pref_shortcut_fingerprint_up_default));
      case FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_DOWN ->
          prefs.getString(
              service.getString(R.string.pref_shortcut_fingerprint_down_key),
              service.getString(R.string.pref_shortcut_fingerprint_down_default));
      case FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_LEFT ->
          prefs.getString(
              service.getString(R.string.pref_shortcut_fingerprint_left_key),
              service.getString(R.string.pref_shortcut_fingerprint_left_default));
      case FingerprintGestureController.FINGERPRINT_GESTURE_SWIPE_RIGHT ->
          prefs.getString(
              service.getString(R.string.pref_shortcut_fingerprint_right_key),
              service.getString(R.string.pref_shortcut_fingerprint_right_default));
      default -> service.getString(R.string.shortcut_value_unassigned);
    };
  }

  public void performAction(String action, EventId eventId) {
    RecentUserInput.mark();
    com.google.android.accessibility.talkback.macro.MacroRecorder.onGestureAction(
        service,
        action,
        accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ false));
    Performance.getInstance().onPerformAction(eventId, action);
    TalkbackAction actionEvent = gestureShortcutMapping.getActionEvent(action);
    if (actionEvent != null) {
      analytics.onShortcutActionEvent(actionEvent);
    }

    String simulatedLockAction = service.getString(R.string.shortcut_value_simulated_screen_lock);
    if (service.getSimulatedScreenLockActor() != null
        && service.getSimulatedScreenLockActor().isLocked()
        && !action.equals(simulatedLockAction)) {
      return;
    }
    maybeInterruptAllFeedback(action);
    boolean result = true;
    if (action.equals(service.getString(R.string.switch_gesture_set))) {
      speak(
          service.getString(
              R.string.switch_gesture_set_to,
              gestureShortcutMapping.switchGestureSet(/* isNext= */ true)));
    } else if (action.equals(service.getString(R.string.shortcut_value_split_typing))) {
      accessibilityFocusInterpreter.performSplitTap(EVENT_ID_UNTRACKED);
    } else if (action.equals(service.getString(R.string.shortcut_value_unassigned))) {
      // Do Nothing
    } else if (action.equals(service.getString(R.string.shortcut_value_previous))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.focusDirection(SEARCH_FOCUS_BACKWARD)
                  // Sets granularity to default because "Previous item" action always moves at
                  // default granularity.
                  .setGranularity(DEFAULT)
                  .setInputMode(INPUT_MODE_TOUCH)
                  .setDefaultToInputFocus(true)
                  .setScroll(true)
                  .setWrap(true));
    } else if (action.equals(service.getString(R.string.shortcut_value_next))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.focusDirection(SEARCH_FOCUS_FORWARD)
                  // Sets granularity to default because "Next item" action always moves at default
                  // granularity.
                  .setGranularity(DEFAULT)
                  .setInputMode(INPUT_MODE_TOUCH)
                  .setDefaultToInputFocus(true)
                  .setScroll(true)
                  .setWrap(true));
    } else if (NavigationGestureActions.isAction(action)) {
      result =
          NavigationGestureActions.perform(
              service,
              action,
              pipeline,
              actorState.getDirectionNavigation().hasNavigableWebContent(),
              eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_back))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(PREVIOUS_PAGE));
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_forward))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(NEXT_PAGE));
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_up))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(SCROLL_UP));
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_down))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(SCROLL_DOWN));
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_left))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(SCROLL_LEFT));
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_right))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(SCROLL_RIGHT));
    } else if (action.equals(service.getString(R.string.shortcut_value_first_in_screen))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusTop(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_last_in_screen))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusBottom(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_to_top))) {
      result = listEdgeScroller.scroll(/* toStart= */ true, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_scroll_to_bottom))) {
      result = listEdgeScroller.scroll(/* toStart= */ false, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_media_control))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(GLOBAL_ACTION_KEYCODE_HEADSETHOOK));
    } else if (action.equals(service.getString(R.string.shortcut_value_voice_input))) {
      result = false;
      AccessibilityNodeInfoCompat editor = getEditTextInputFocus();
      boolean keyboardOpen = AccessibilityServiceCompatUtils.isInputWindowOnScreen(service);
      if (keyboardOpen
          && FeatureFlagReader.enableVoiceDictationShortcut(service)) {
        result = pipeline.returnFeedback(eventId, Feedback.edit(editor, TOGGLE_VOICE_DICTATION));
        if (result && SpellingVoiceInputHelper.isActive()) {
          finishSpellingSession();
        }
      }
      if (!result) {
        speak(service.getString(R.string.announcement_voice_input_when_gboard_not_onscreen));
      }
    } else if (action.equals(
        service.getString(R.string.shortcut_value_focus_edit_box_or_voice_input))) {
      result = false;
      boolean imeOnScreen = AccessibilityServiceCompatUtils.isInputWindowOnScreen(service);
      if (imeOnScreen) {
        AccessibilityNodeInfoCompat editor = getEditTextInputFocus();
        if (FeatureFlagReader.enableVoiceDictationShortcut(service)) {
          result = pipeline.returnFeedback(eventId, Feedback.edit(editor, TOGGLE_VOICE_DICTATION));
          if (result && SpellingVoiceInputHelper.isActive()) {
            finishSpellingSession();
          }
        }
        if (!result) {
          speak(service.getString(R.string.announcement_voice_input_when_gboard_not_onscreen));
        }
      } else {
        AccessibilityNodeInfoCompat focused =
            accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ false);
        AccessibilityNodeInfoCompat editBox =
            (focused != null
                    && focused.isEditable()
                    && focused.isEnabled()
                    && focused.isVisibleToUser())
                ? focused
                : EditBoxFocusFinder.findBestEditBox(service);
        if (editBox == null) {
          speak(service.getString(R.string.announcement_focus_edit_box_not_found));
        } else if (editBox.isAccessibilityFocused()) {
          result = editBox.performAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
          if (!result) {
            result = editBox.performAction(AccessibilityNodeInfoCompat.ACTION_FOCUS);
          }
        } else {
          result =
              editBox.performAction(AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS);
          if (!result) {
            // Avoid announcing "not found" when the edit box exists but refused focus change.
            result = editBox.performAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
            if (!result) {
              result = editBox.performAction(AccessibilityNodeInfoCompat.ACTION_FOCUS);
            }
          }
        }
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_voice_spelling_input))) {
      result = false;
      AccessibilityNodeInfoCompat editor = getEditTextInputFocus();
      if (FeatureFlagReader.enableVoiceDictationShortcut(service)
          && (editor != null || AccessibilityServiceCompatUtils.isInputWindowOnScreen(service))) {
        if (!SpellingVoiceInputHelper.isActive()) {
          final AccessibilityNodeInfoCompat targetEditor = editor;
          final EventId targetEventId = eventId;
          boolean shownGuide =
              SpellingVoiceInputHelper.maybeShowFirstTimeGuide(
                  service,
                  () -> {
                    // Speak before toggling dictation so it stays on the accessibility audio stream
                    // instead of USAGE_MEDIA (which can have a different volume level).
                    speak(service.getString(R.string.voice_spelling_started));
                    SpellingVoiceInputHelper.startSession(targetEditor);
                    boolean started =
                        pipeline.returnFeedback(
                            targetEventId, Feedback.edit(targetEditor, TOGGLE_VOICE_DICTATION));
                    if (!started) {
                      SpellingVoiceInputHelper.cancelSession();
                      speak(
                          service.getString(
                              R.string.announcement_voice_input_when_gboard_not_onscreen));
                    }
                    return kotlin.Unit.INSTANCE;
                  });
          if (shownGuide) {
            result = true;
          } else {
            speak(service.getString(R.string.voice_spelling_started));
            SpellingVoiceInputHelper.startSession(editor);
            result = pipeline.returnFeedback(eventId, Feedback.edit(editor, TOGGLE_VOICE_DICTATION));
            if (!result) {
              SpellingVoiceInputHelper.cancelSession();
            }
          }
        } else {
          result = pipeline.returnFeedback(eventId, Feedback.edit(editor, TOGGLE_VOICE_DICTATION));
          finishSpellingSession();
        }
      }
      if (!result && !keyboardOpen) {
        AccessibilityNodeInfoCompat targetEditBox = findEditableTargetForVoiceInput(editor);
        if (targetEditBox != null) {
          targetEditBox.performAction(AccessibilityNodeInfoCompat.ACTION_ACCESSIBILITY_FOCUS);
          boolean focused = targetEditBox.performAction(AccessibilityNodeInfoCompat.ACTION_FOCUS);
          boolean clicked = targetEditBox.performAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
          result = clicked || focused;
        }
      }
      if (!result) {
        speak(service.getString(R.string.announcement_voice_input_when_gboard_not_onscreen));
      }
    } else if (action.equals(
        service.getString(R.string.shortcut_value_media_control_or_voice_input))) {
      result = false;
      AccessibilityNodeInfoCompat editor = getEditTextInputFocus();
      if (FeatureFlagReader.enableVoiceDictationShortcut(service)
          && !service.isPhoneCallActive()
          && (editor != null || AccessibilityServiceCompatUtils.isInputWindowOnScreen(service))) {
        result = pipeline.returnFeedback(eventId, Feedback.edit(editor, TOGGLE_VOICE_DICTATION));
        if (result && SpellingVoiceInputHelper.isActive()) {
          finishSpellingSession();
        }
      }
      if (!result) {
        LogUtils.d(LOG_TAG, "Voice input failed, try media control instead.");
        result =
            pipeline.returnFeedback(
                eventId, Feedback.systemAction(GLOBAL_ACTION_KEYCODE_HEADSETHOOK));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_increase_volume))) {
      changeAccessibilityVolume(eventId, /* decrease= */ false);
    } else if (action.equals(service.getString(R.string.shortcut_value_decrease_volume))) {
      changeAccessibilityVolume(eventId, /* decrease= */ true);
    } else if (action.equals(
        service.getString(R.string.shortcut_value_increase_volume_or_answer_call))) {
      if (isCallRingingOrActive()) {
        Macro answerMacro = MacroStore.getById(service, "default_answer_call");
        if (answerMacro != null) {
          MacroRunner.run(service, pipeline, accessibilityFocusMonitor, answerMacro);
        } else {
          changeAccessibilityVolume(eventId, /* decrease= */ false);
        }
      } else {
        changeAccessibilityVolume(eventId, /* decrease= */ false);
      }
    } else if (action.equals(
        service.getString(R.string.shortcut_value_decrease_volume_or_end_call))) {
      if (isCallRingingOrActive()) {
        Macro endMacro = MacroStore.getById(service, "default_end_call");
        if (endMacro != null) {
          MacroRunner.run(service, pipeline, accessibilityFocusMonitor, endMacro);
        } else {
          changeAccessibilityVolume(eventId, /* decrease= */ true);
        }
      } else {
        changeAccessibilityVolume(eventId, /* decrease= */ true);
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_media_stop))) {
      result = MediaControls.dispatch(service, MediaAction.MEDIA_STOP);
    } else if (action.equals(service.getString(R.string.shortcut_value_media_previous))) {
      result = MediaControls.dispatch(service, MediaAction.MEDIA_PREVIOUS);
    } else if (action.equals(service.getString(R.string.shortcut_value_media_next))) {
      result = MediaControls.dispatch(service, MediaAction.MEDIA_NEXT);
    } else if (action.equals(service.getString(R.string.shortcut_value_media_rewind))) {
      result = MediaControls.dispatch(service, MediaAction.MEDIA_REWIND);
    } else if (action.equals(service.getString(R.string.shortcut_value_media_fast_forward))) {
      result = MediaControls.dispatch(service, MediaAction.MEDIA_FAST_FORWARD);
    } else if (action.equals(service.getString(R.string.shortcut_value_back))) {
      if (VirtualScreenManager.isActive()) {
        result = VirtualScreenManager.closeAndSpeak(service, pipeline);
      } else {
        result =
            pipeline.returnFeedback(
                eventId, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_BACK));
      }
    } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
        && action.equals(service.getString(R.string.shortcut_value_take_screenshot))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT));
    } else if (action.equals(service.getString(R.string.shortcut_value_home))) {
      // Dismiss overlays such as TalkBack menu, Gemini bottom sheet dialog and screen search.
      menuManager.dismissAll();
      VirtualScreenManager.dismiss();
      pipeline.returnFeedback(
          eventId, Feedback.geminiAction(GeminiRequest.Action.DISMISS_BOTTOM_SHEET));
      pipeline.returnFeedback(eventId, Feedback.universalSearch(CANCEL_SEARCH));

      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_HOME));
    } else if (action.equals(service.getString(R.string.shortcut_value_voice_commands))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.voiceRecognition(
                  START_LISTENING_IF_SCREEN_NOT_LOCKED,
                  /* checkDialog= */ true,
                  gestureShortcutMapping.nodeMenuShortcut() != null
                      ? gestureShortcutMapping.nodeMenuShortcut().toString()
                      : ""));
    } else if (action.equals(service.getString(R.string.shortcut_value_overview))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_RECENTS));
    } else if (action.equals(service.getString(R.string.shortcut_value_notifications))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS));
    } else if (action.equals(service.getString(R.string.shortcut_value_system_notifications))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.systemAction(SystemActionPerformer.GLOBAL_ACTION_SYSTEM_NOTIFICATIONS));
    } else if (action.equals(service.getString(R.string.shortcut_value_quick_settings))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS));
    } else if (action.equals(service.getString(R.string.shortcut_value_all_apps))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS));
    } else if (action.equals(service.getString(R.string.shortcut_value_talkback_breakout))) {
      result = menuManager.showMenu(CONTEXT, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_local_breakout))) {
      result = menuManager.showMenu(CONTEXT, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_show_custom_actions))) {
      result = menuManager.showMenu(CUSTOM_ACTION, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_editing))) {
      // Combines editing menu and custom action menu. If user set the gesture to editing menu, it
      // will launch custom action menu.
      result = menuManager.showMenu(CUSTOM_ACTION, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_show_language_options))) {
      result = menuManager.showMenu(LANGUAGE, eventId);
    } else if (action.equals(service.getString(R.string.shortcut_value_voice_profiles))) {
      result = menuManager.showMenu(VOICE_PROFILE, eventId, R.string.no_voice_profiles);
    } else if (action.equals(service.getString(R.string.shortcut_value_previous_voice_profile))) {
      selectorController.changeVoiceProfile(eventId, /* isNext= */ false);
    } else if (action.equals(service.getString(R.string.shortcut_value_next_voice_profile))) {
      selectorController.changeVoiceProfile(eventId, /* isNext= */ true);
    } else if (action.equals(service.getString(R.string.shortcut_value_previous_granularity))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(PREVIOUS_GRANULARITY));
    } else if (action.equals(service.getString(R.string.shortcut_value_next_granularity))) {
      result = pipeline.returnFeedback(eventId, Feedback.focusDirection(NEXT_GRANULARITY));
    } else if (action.equals(service.getString(R.string.shortcut_value_previous_window))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.previousWindow(INPUT_MODE_TOUCH).setDefaultToInputFocus(true));
    } else if (action.equals(service.getString(R.string.shortcut_value_next_window))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.nextWindow(INPUT_MODE_TOUCH).setDefaultToInputFocus(true));
    } else if (action.equals(service.getString(R.string.shortcut_value_prev_container))) {
      result = pipeline.returnFeedback(eventId, Feedback.prevContainer(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_next_container))) {
      result = pipeline.returnFeedback(eventId, Feedback.nextContainer(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_read_from_top))) {
      result = pipeline.returnFeedback(eventId, Feedback.continuousRead(START_AT_TOP));
    } else if (action.equals(service.getString(R.string.shortcut_value_read_from_current))) {
      result = pipeline.returnFeedback(eventId, Feedback.continuousRead(START_AT_CURSOR));
    } else if (action.equals(service.getString(R.string.shortcut_value_print_node_tree))) {
      TreeDebugRenderer.FocusIndicatorSpec focusIndicatorSpec = null;
      if (DebugProperties.includeScreenshotWithTreeDebug(service)) {
        SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
        int color =
            FocusIndicatorUtils.getTalkBackFocusColor(service, prefs, service.getResources());
        float strokeWidth =
            FocusIndicatorUtils.getTalkBackFocusStrokeWidth(prefs, service.getResources());
        focusIndicatorSpec = new TreeDebugRenderer.FocusIndicatorSpec(color, strokeWidth);
      }
      TreeDebug.logNodeTreesOnAllDisplaysAndWriteScreenshot(service, focusIndicatorSpec);
      pipeline.returnFeedback(
          eventId, Feedback.speech(service.getString(R.string.dump_node_tree_description)));
    } else if (action.equals(service.getString(R.string.shortcut_value_print_performance_stats))) {
      Performance.getInstance().displayLabelToStats();
      Performance.getInstance().displayStatToLabelCompare();
      Performance.getInstance().displayAllEventStats();
    } else if (action.equals(
        service.getString(R.string.shortcut_value_perform_long_click_action))) {
      result = pipeline.returnFeedback(eventId, Feedback.focus(LONG_CLICK_CURRENT));
    } else if (action.equals(service.getString(R.string.shortcut_value_select_previous_setting))) {
      selectorController.selectPreviousOrNextSetting(
          eventId, AnnounceType.DESCRIPTION_AND_HINT, false);
    } else if (action.equals(service.getString(R.string.shortcut_value_select_next_setting))) {
      selectorController.selectPreviousOrNextSetting(
          eventId, AnnounceType.DESCRIPTION_AND_HINT, true);
    } else if (action.equals(
        service.getString(R.string.shortcut_value_selected_setting_previous_action))) {
      selectorController.adjustSelectedSetting(eventId, false);
    } else if (action.equals(
        service.getString(R.string.shortcut_value_selected_setting_next_action))) {
      selectorController.adjustSelectedSetting(eventId, true);
    } else if (action.equals(
            service.getString(R.string.shortcut_value_action_setting_activate_current_action))
        || action.equals(service.getString(R.string.shortcut_value_perform_click_action))) {
      // For customized gesture(s) which perform the "Activate"/click action, they are regarded
      // the same behavior as the native "Double-Tap" gesture.
      Setting currentSetting = selectorController.getCurrentSettingForClick();
      if (currentSetting.equals(Setting.ACTIONS)) {
        selectorController.activateCurrentAction(eventId);
      } else if (currentSetting.equals(Setting.MEDIA_CONTROLS)) {
        selectorController.activateCurrentMediaAction(eventId);
      } else {
        result = pipeline.returnFeedback(eventId, Feedback.focus(CLICK_CURRENT));
      }
    } else if (FeatureFlagReader.enableDoubleClickKeyboard(service)
        && action.equals(service.getString(R.string.shortcut_value_perform_double_click_action))) {
      result = pipeline.returnFeedback(eventId, Feedback.focus(DOUBLE_CLICK_CURRENT));
    } else if (action.equals(service.getString(R.string.shortcut_value_screen_search))) {
      result = pipeline.returnFeedback(eventId, Feedback.universalSearch(TOGGLE_SEARCH));
    } else if (action.equals(simulatedLockAction)) {
      if (service.getSimulatedScreenLockActor() != null) {
        service.getSimulatedScreenLockActor().toggleFromUser();
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_show_hide_screen))) {
      if (actorState.getDimScreen().isDimmingEnabled()) {
        result = pipeline.returnFeedback(eventId, Feedback.dimScreen(BRIGHTEN));
      } else {
        result = pipeline.returnFeedback(eventId, Feedback.dimScreen(DIM));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_pause_backtalk))) {
      if (service.getPauseController() != null) {
        service.getPauseController().requestPause();
      }
    } else if (action.equals(
        service.getString(R.string.shortcut_value_pass_through_next_gesture))) {
      result =
          pipeline.returnFeedback(eventId, Feedback.passThroughMode(PASSTHROUGH_CONFIRM_DIALOG));
    } else if (action.equals(service.getString(R.string.shortcut_value_a11y_button))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(GLOBAL_ACTION_ACCESSIBILITY_BUTTON));
    } else if (action.equals(service.getString(R.string.shortcut_value_a11y_button_long_press))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.systemAction(GLOBAL_ACTION_ACCESSIBILITY_BUTTON_CHOOSER));
    } else if (action.equals(service.getString(R.string.shortcut_value_pause_or_resume_feedback))) {
      pipeline.returnFeedback(eventId, Feedback.speech(Feedback.Speech.Action.PAUSE_OR_RESUME));
    } else if (action.equals(service.getString(R.string.shortcut_value_start_selection_mode))) {
      if (actorState.getDirectionNavigation().isSelectionModeActive()) {
        // Copying mode can be ended with nothing focused, as it goes from window to window.
        result =
            pipeline.returnFeedback(
                eventId, Feedback.edit(getSelectTextFocus(/* speakIfNone= */ false), END_SELECT));
      } else {
        AccessibilityNodeInfoCompat node = getSelectTextFocus(/* speakIfNone= */ true);
        // Editable or non-editable selectable text found.
        result = node != null && pipeline.returnFeedback(eventId, Feedback.edit(node, START_SELECT));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_move_cursor_to_beginning))) {
      AccessibilityNodeInfoCompat node = getEditTextFocus();
      if (node == null) {
        result = false;
      } else {
        pipeline.returnFeedback(eventId, Feedback.edit(node, CURSOR_TO_BEGINNING));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_move_cursor_to_end))) {
      AccessibilityNodeInfoCompat node = getEditTextFocus();
      if (node == null) {
        result = false;
      } else {
        pipeline.returnFeedback(eventId, Feedback.edit(node, CURSOR_TO_END));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_select_all))) {
      AccessibilityNodeInfoCompat node = getSelectTextFocus(/* speakIfNone= */ true);
      if (node == null) {
        result = false;
      } else {
        pipeline.returnFeedback(eventId, Feedback.edit(node, SELECT_ALL));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_clear_selection))) {
      AccessibilityNodeInfoCompat node =
          accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ true);
      result = pipeline.returnFeedback(eventId, Feedback.edit(node, CLEAR_SELECTION));
    } else if (action.equals(service.getString(R.string.shortcut_value_copy))) {
      AccessibilityNodeInfoCompat node =
          accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ true);
      result = pipeline.returnFeedback(eventId, Feedback.edit(node, COPY));
    } else if (action.equals(service.getString(R.string.shortcut_value_cut))) {
      AccessibilityNodeInfoCompat node = getEditTextFocus();
      if (node == null) {
        result = false;
      } else {
        // Edit text found.
        result = pipeline.returnFeedback(eventId, Feedback.edit(node, CUT));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_paste))) {
      AccessibilityNodeInfoCompat node = getEditTextFocus();
      if (node == null) {
        result = false;
      } else {
        // Edit text found.
        result = pipeline.returnFeedback(eventId, Feedback.edit(node, PASTE));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_toggle_voice_feedback))) {
      pipeline.returnFeedback(eventId, Feedback.speech(TOGGLE_VOICE_FEEDBACK));
    } else if (action.equals(service.getString(R.string.shortcut_value_copy_last_spoken_phrase))) {
      pipeline.returnFeedback(
          eventId, Feedback.part().setSpeech(Feedback.Speech.create(COPY_LAST)));
    } else if (action.equals(
        service.getString(R.string.shortcut_value_append_last_spoken_phrase))) {
      pipeline.returnFeedback(
          eventId, Feedback.part().setSpeech(Feedback.Speech.create(APPEND_LAST)));
    } else if (action.equals(service.getString(R.string.shortcut_value_braille_keyboard))) {
      String inputMethodInfoId = KeyboardUtils.getEnabledImeId(service, service.getPackageName());
      if (!TextUtils.isEmpty(inputMethodInfoId)) {
        result = service.getSoftKeyboardController().switchToInputMethod(inputMethodInfoId);
      } else {
        result =
            pipeline.returnFeedback(
                eventId,
                Feedback.speech(
                    service.getString(R.string.switch_to_braille_keyboard_failure_msg)));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_braille_display_settings))) {
      pipeline.returnFeedback(
          eventId, Feedback.triggerIntent(Action.TRIGGER_BRAILLE_DISPLAY_SETTINGS));
    } else if (action.equals(service.getString(R.string.shortcut_value_tutorial))) {
      pipeline.returnFeedback(eventId, Feedback.triggerIntent(Action.TRIGGER_TUTORIAL));
    } else if (action.equals(service.getString(R.string.shortcut_value_practice_gestures))) {
      pipeline.returnFeedback(eventId, Feedback.triggerIntent(Action.TRIGGER_PRACTICE_GESTURE));
    } else if (action.equals(service.getString(R.string.shortcut_value_report_gesture))) {
      result = pipeline.returnFeedback(eventId, Feedback.reportGesture());
    } else if (action.equals(service.getString(R.string.shortcut_value_toggle_braille_display))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.performBrailleDisplayAction(TOGGLE_BRAILLE_DISPLAY_ON_OR_OFF));
    } else if (action.equals(service.getString(R.string.shortcut_value_screen_overview))) {
      AiAssistantSession.captureFromService(service, pipeline, accessibilityFocusMonitor);
      AiAssistantActivity.launch(service, true);
      result = true;
    } else if (action.equals(service.getString(R.string.shortcut_value_describe_image))) {
      result =
          pipeline.returnFeedback(
              EVENT_ID_UNTRACKED,
              GeminiCommandUtils.feedbackForDescribeImage(
                  service,
                  accessibilityFocusMonitor.getAccessibilityFocus(
                      /* useInputFocusIfEmpty= */ false),
                  actorState));
    } else if (action.equals(service.getString(R.string.shortcut_value_row_up))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.navigateTable(SEARCH_FOCUS_BACKWARD, NavigationTarget.TARGET_ROW)
                  .setInputMode(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_row_down))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.navigateTable(SEARCH_FOCUS_FORWARD, NavigationTarget.TARGET_ROW)
                  .setInputMode(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_column_left))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.navigateTable(SEARCH_FOCUS_BACKWARD, NavigationTarget.TARGET_COLUMN)
                  .setInputMode(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_column_right))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.navigateTable(SEARCH_FOCUS_FORWARD, NavigationTarget.TARGET_COLUMN)
                  .setInputMode(INPUT_MODE_TOUCH));
    } else if (action.equals(service.getString(R.string.shortcut_value_control_telling_time))) {
      SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
      boolean enabledTellTime =
          SharedPreferencesUtils.getBooleanPref(
              prefs,
              service.getResources(),
              R.string.pref_speak_time_key,
              R.bool.pref_tell_time_default);
      analytics.onManuallyChangeSetting(
          service.getString(R.string.pref_speak_time_key), TalkBackAnalytics.TYPE_GESTURE);
      SharedPreferencesUtils.putBooleanPref(
          prefs, service.getResources(), R.string.pref_speak_time_key, !enabledTellTime);
      pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.sound(R.raw.complete));
    } else if (action.equals(service.getString(R.string.shortcut_value_control_text_formatting))) {
      SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(service);
      boolean enabledTextFormatting =
          SharedPreferencesUtils.getBooleanPref(
              prefs,
              service.getResources(),
              R.string.pref_formatting_inline_key,
              R.bool.pref_formatting_inline_default);
      boolean toggleTextFormatting = !enabledTextFormatting;
      analytics.onManuallyChangeSetting(
          service.getString(R.string.pref_formatting_inline_key), TalkBackAnalytics.TYPE_GESTURE);
      SharedPreferencesUtils.putBooleanPref(
          prefs, service.getResources(), R.string.pref_formatting_inline_key, toggleTextFormatting);
      pipeline.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.speech(
              service.getString(
                  R.string.text_formatting_state,
                  toggleTextFormatting
                      ? service.getString(R.string.value_on)
                      : service.getString(R.string.value_off))));
    } else if (action.equals(service.getString(R.string.shortcut_value_describe_text_formatting))) {
      result =
          RuleTextFormatting.describeTextFormatting(
              service,
              accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ false),
              pipeline);
    } else if (FeatureFlagReader.enableAnnounceCurrentTimeAndDate(service)
        && action.equals(
            service.getString(R.string.shortcut_value_announce_current_time_and_date))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.requestedSpeech(DateTimeUtils.getCurrentTimeAndDate(service)));
    } else if (FeatureFlagReader.enableAnnounceBatteryState(service)
        && action.equals(service.getString(R.string.shortcut_value_announce_battery_state))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.requestedSpeech(batteryMonitor.getBatteryStateDescription()));
    } else if (action.equals(service.getString(R.string.shortcut_value_announce_status))) {
      result =
          pipeline.returnFeedback(eventId, Feedback.requestedSpeech(statusReader.describe()));
    } else if (action.equals(service.getString(R.string.shortcut_value_inspect_item))) {
      AccessibilityNodeInfoCompat focused =
          accessibilityFocusMonitor.getAccessibilityFocus(false);
      result =
          pipeline.returnFeedback(
              eventId, Feedback.requestedSpeech(ItemInspector.inspect(service, focused)));
    } else if (action.equals(service.getString(R.string.shortcut_value_copy_screen_tree))) {
      AccessibilityNodeInfoCompat focused =
          accessibilityFocusMonitor.getAccessibilityFocus(false);
      ItemInspector.copyScreenTree(
          service,
          focused,
          message ->
              pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(message)));
    } else if (action.equals(service.getString(R.string.shortcut_value_toggle_scripts))) {
      @Nullable Boolean scriptsOn = Scripts.toggleAll();
      int message =
          scriptsOn == null
              ? R.string.scripts_unavailable
              : scriptsOn ? R.string.scripts_now_on : R.string.scripts_now_off;
      result =
          pipeline.returnFeedback(eventId, Feedback.requestedSpeech(service.getString(message)));
    } else if (action.equals(service.getString(R.string.shortcut_value_translate_focus))) {
      String lastSpoken = FocusTranslator.extractLastSpokenText(service);
      FocusTranslator.get(service).translateTextAndSpeak(lastSpoken, pipeline);
    } else if (action.equals(service.getString(R.string.shortcut_value_open_macros))) {
      MacroMenuHelper.showPickerDialog(service, pipeline, accessibilityFocusMonitor);
    } else if (action.startsWith("MACRO:")) {
      String macroId = action.substring("MACRO:".length());
      Macro macro = MacroStore.getById(service, macroId);
      CharSequence activePkg =
          service.getRootInActiveWindow() != null
              ? service.getRootInActiveWindow().getPackageName()
              : null;
      if (macro != null) {
        if (macro.matchesPackage(activePkg)) {
          MacroRunner.run(service, pipeline, accessibilityFocusMonitor, macro);
        }
      } else {
        pipeline.returnFeedback(
            EVENT_ID_UNTRACKED,
            Feedback.requestedSpeech(service.getString(R.string.macro_unavailable)));
      }
    } else if (action.startsWith("OPEN_APP:")) {
      String pkg = action.substring("OPEN_APP:".length());
      android.content.Intent launchIntent =
          service.getPackageManager().getLaunchIntentForPackage(pkg);
      if (launchIntent != null) {
        launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        com.google.android.accessibility.talkback.utils.BackgroundActivityLauncher.startActivity(
            service, launchIntent);
      } else {
        pipeline.returnFeedback(
            EVENT_ID_UNTRACKED,
            Feedback.requestedSpeech(service.getString(R.string.shortcut_open_app_unavailable)));
      }
    } else if (action.equals(service.getString(R.string.shortcut_value_read_clipboard))) {
      ClipboardReader.readLatest(service, pipeline);
    } else if (action.equals(service.getString(R.string.shortcut_value_ai_assistant))) {
      AiAssistantSession.captureFromService(service, pipeline, accessibilityFocusMonitor);
      AiAssistantActivity.launch(service, false);
    } else if (action.equals(service.getString(R.string.shortcut_value_virtual_screen))) {
      VirtualScreenManager.toggle(service, pipeline);
    } else if (action.equals(service.getString(R.string.shortcut_value_expand_see_more))) {
      AccessibilityNodeInfoCompat focused =
          accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ false);
      com.google.android.accessibility.talkback.actor.ExpandSeeMoreHelper.expand(
          service, pipeline, focused);
    } else if (action.equals(service.getString(R.string.shortcut_value_direct_click_focused))) {
      AccessibilityNodeInfoCompat focused =
          accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ false);
      if (focused != null) {
        android.graphics.Rect bounds = new android.graphics.Rect();
        focused.getBoundsInScreen(bounds);
        if (!bounds.isEmpty()) {
          VirtualScreenManager.clickAt(service, bounds);
        }
      }
    } else if (FeatureFlagReader.enableAnnounceCurrentTitle(service)
        && action.equals(service.getString(R.string.shortcut_value_announce_current_title))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.requestedSpeech(screenState.getActiveWindowTitle()));
    } else if (FeatureFlagReader.enableAnnouncePhoneticPronunciation(service)
        && action.equals(
            service.getString(R.string.shortcut_value_announce_phonetic_pronunciation))) {
      result =
          pipeline.returnFeedback(
              eventId,
              Feedback.requestedSpeech(
                  processorPhoneticLetters.getPhoneticText(
                      AccessibilityNodeInfoUtils.getNodeText(
                          accessibilityFocusMonitor.getAccessibilityFocus(
                              /* useInputFocusIfEmpty= */ false)))));
    } else if (action.equals(
        service.getString(R.string.shortcut_value_repeat_last_spoken_phrase))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.part().setSpeech(Feedback.Speech.create(REPEAT_LAST)));
    } else if (action.equals(service.getString(R.string.shortcut_value_spell_last_spoken_phrase))) {
      result =
          pipeline.returnFeedback(
              eventId, Feedback.part().setSpeech(Feedback.Speech.create(SPELL_LAST)));
    } else if (FeatureFlagReader.enableSpeechPitchKeyboard(service)
        && action.equals(service.getString(R.string.shortcut_value_speech_pitch_decrease))) {
      result = speechRateAndPitchActor.changeSpeechPitch(false);
    } else if (FeatureFlagReader.enableSpeechPitchKeyboard(service)
        && action.equals(service.getString(R.string.shortcut_value_speech_pitch_increase))) {
      result = speechRateAndPitchActor.changeSpeechPitch(true);
    } else if (FeatureFlagReader.enableSpeechRateKeyboard(service)
        && action.equals(service.getString(R.string.shortcut_value_speech_rate_decrease))) {
      selectorController.changeSpeechRate(eventId, false);
    } else if (FeatureFlagReader.enableSpeechRateKeyboard(service)
        && action.equals(service.getString(R.string.shortcut_value_speech_rate_increase))) {
      selectorController.changeSpeechRate(eventId, true);
    } else if (action.equals(service.getString(R.string.shortcut_long_press_talkback_exit))) {
      service.requestDisableTalkBackByTalkBackExitBanner();
    }

    if (!result) {
      // Show failure hint if perform action fail.
      pipeline.returnFeedback(eventId, Feedback.sound(R.raw.complete));
    }
  }

  public boolean isFingerprintGestureAssigned(int fingerprintGestureId) {
    return !TextUtils.equals(
        service.getString(R.string.shortcut_value_unassigned),
        actionFromFingerprintGesture(fingerprintGestureId));
  }

  @SuppressWarnings("NewApi")
  public void onGesture(int gestureId, EventId eventId) {
    RecentUserInput.mark();
    if (gestureId == GESTURE_FAKED_SPLIT_TYPING_AND_HOLD) {
      // The intended behavior is simulating the non-customizable gesture "double-tap-and-hold".
      gestureId = GESTURE_DOUBLE_TAP_AND_HOLD;
    }
    if (gestureHandledByTraining(gestureId, /* isFingerprintGesture= */ false)) {
      return;
    }
    if (disabledGestures.contains(gestureId)) {
      return;
    }
    if (menuManager.consumeGestureForRadialMenu()) {
      return;
    }

    String action = gestureShortcutMapping.getActionKeyFromGestureId(gestureId);
    if (action.startsWith("MACRO:")) {
      String macroId = action.substring("MACRO:".length());
      Macro macro = MacroStore.getById(service, macroId);
      CharSequence activePkg =
          service.getRootInActiveWindow() != null
              ? service.getRootInActiveWindow().getPackageName()
              : null;
      if (macro != null && !macro.matchesPackage(activePkg)) {
        action = gestureShortcutMapping.getFallbackActionKeyFromGestureId(gestureId);
      }
    }
    // Override the action if the current granularity is row/column.
    if (actorState.getDirectionNavigation().getCurrentGranularity()
        == CursorGranularity.ROW_COLUMN) {
      if (gestureId == AccessibilityService.GESTURE_SWIPE_LEFT) {
        action = service.getString(R.string.shortcut_value_column_left);
      } else if (gestureId == AccessibilityService.GESTURE_SWIPE_RIGHT) {
        action = service.getString(R.string.shortcut_value_column_right);
      }
    }
    LogUtils.v(
        LOG_TAG,
        "Recognized gesture id: %d [%s] , action: [%s]",
        gestureId,
        GestureShortcutMapping.getGestureString(service, gestureId),
        action);
    String fallbackAction = action;
    if (!turnsScriptsOff(action)
        && Scripts.onGesture(gestureId, () -> performAction(fallbackAction, eventId))) {
      return;
    }
    performAction(action, eventId);
  }

  public void setCaptureGestureIdToAnnouncements(
      @NonNull ImmutableMap<Integer, Integer> captureGestureIdToAnnouncements,
      @NonNull ImmutableMap<Integer, Integer> captureFingerprintGestureIdToAnnouncements) {
    this.captureGestureIdToAnnouncements.clear();
    if (!captureGestureIdToAnnouncements.isEmpty()) {
      this.captureGestureIdToAnnouncements.putAll(captureGestureIdToAnnouncements);
    }

    this.captureFingerprintGestureIdToAnnouncements.clear();
    if (!captureFingerprintGestureIdToAnnouncements.isEmpty()) {
      this.captureFingerprintGestureIdToAnnouncements.putAll(
          captureFingerprintGestureIdToAnnouncements);
    }
  }

  /**
   * Whether the action is the one that turns all scripts off. Scripts are never offered the gesture
   * it is assigned to, so a script that takes over gestures can't take that one.
   */
  private boolean turnsScriptsOff(@Nullable String action) {
    return service.getString(R.string.shortcut_value_toggle_scripts).equals(action);
  }

  public boolean isCapturedOrDisabled(int gestureId) {
    return captureGestureIdToAnnouncements.containsKey(gestureId)
        || disabledGestures.contains(gestureId);
  }

  private boolean gestureHandledByTraining(int gestureId, boolean isFingerprintGesture) {
    // TalkBack can ignore the gesture, which is handled by OnGestureListener.onCaptureGesture(), if
    // captured gesture list exists and the current window is training.
    @Nullable Integer feedbackResId =
        isFingerprintGesture
            ? captureFingerprintGestureIdToAnnouncements.get(gestureId)
            : captureGestureIdToAnnouncements.get(gestureId);
    if (feedbackResId == null || feedbackResId == UNKNOWN_ANNOUNCEMENT) {
      return false;
    }
    // Checked last: it asks the app for the window's nodes, which holds up every gesture.
    if (!isOnTrainingPage()) {
      return false;
    }

    // An announcement says what the gesture does by default. If the user gave the gesture another
    // action, say the gesture and that action instead.
    if (!isFingerprintGesture
        && feedbackResId != ANNOUNCE_REAL_ACTION
        && !TutorialGestureUses.announcementStillTrue(
            service, feedbackResId, gestureShortcutMapping.getActionKeyFromGestureId(gestureId))) {
      feedbackResId = ANNOUNCE_REAL_ACTION;
    }

    String feedbackString;
    if (feedbackResId == ANNOUNCE_REAL_ACTION) {
      SpannableStringBuilder gestureAndAction = new SpannableStringBuilder();
      if (isFingerprintGesture) {
        StringBuilderUtils.appendWithSeparator(
            gestureAndAction,
            GestureShortcutMapping.getFingerprintGestureString(service, gestureId),
            GestureShortcutMapping.getActionString(
                service, gestureShortcutMapping.getActionKeyFromFingerprintGestureId(gestureId)));
      } else {
        StringBuilderUtils.appendWithSeparator(
            gestureAndAction,
            GestureShortcutMapping.getGestureString(service, gestureId),
            GestureShortcutMapping.getActionString(
                service, gestureShortcutMapping.getActionKeyFromGestureId(gestureId)));
      }
      feedbackString = gestureAndAction.toString();
    } else {
      feedbackString = service.getString(feedbackResId);
    }
    pipeline.returnFeedback(
        /* eventId= */ null,
        Feedback.speech(
            feedbackString,
            SpeakOptions.create().setQueueMode(QUEUE_MODE_UNINTERRUPTIBLE_BY_NEW_SPEECH)));
    return true;
  }

  /** Returns true if the active window is training activity. */
  private boolean isOnTrainingPage() {
    // Compares resource ID with all child nodes on the active window if navigate-up arrow is
    // shown because the first child node is the navigate-up arrow which is no resource ID.
    return WindowUtils.rootChildMatchesResId(service, TrainingActivity.ROOT_RES_ID);
  }

  /**
   * The interruptAllFeedback inside performAction is effective only when CRM is active.. Here to
   * perform an equivalent logic(by interruptGentle) to interrupt feedback when CRM is inactive.
   */
  public void onFingerprintGesture(int fingerprintGestureId, EventId eventId) {
    if (gestureHandledByTraining(fingerprintGestureId, /* isFingerprintGesture= */ true)) {
      return;
    }
    pipeline.returnFeedback(eventId, Feedback.part().setInterruptGentle(true));
    String action = actionFromFingerprintGesture(fingerprintGestureId);

    LogUtils.v(
        LOG_TAG,
        "Recognized fingerprint gesture id: %d [%s] , action: [%s]",
        fingerprintGestureId,
        GestureShortcutMapping.getFingerprintGestureString(service, fingerprintGestureId),
        action);
    if (!turnsScriptsOff(action)
        && Scripts.onFingerprintGesture(
            fingerprintGestureId, () -> performAction(action, eventId))) {
      return;
    }
    performAction(action, eventId);
  }

  /**
   * Change the action if it's not allowed in continuous reading mode.
   *
   * @param action the action mapping from preference
   */
  private void maybeInterruptAllFeedback(String action) {
    if (action.equals(service.getString(R.string.shortcut_value_previous))
        || action.equals(service.getString(R.string.shortcut_value_next))
        || action.equals(service.getString(R.string.shortcut_value_unassigned))) {
      return;
    }
    if (!actorState.getContinuousRead().isActive()) {
      if (action.equals(service.getString(R.string.shortcut_value_pause_or_resume_feedback))
          && speaker.readyToPause()) {
        // When the pause gesture is triggered in non CRM, the FullScreenReadActor must be informed
        // to reset the pause record for pending CRM.
        service.interruptFullScreenReadActor();
      }
      return;
    }

    service.interruptAllFeedback(false);
  }

  /** Checks if users have changed gestures manually. */
  public static boolean isAnyGestureChanged(Context context) {
    SharedPreferences prefs = SharedPreferencesUtils.getSharedPreferences(context);
    String[] gestureKeys = context.getResources().getStringArray(R.array.pref_shortcut_keys);
    for (String key : gestureKeys) {
      if (prefs.contains(key)) {
        return true;
      }
    }
    return false;
  }

  private @Nullable AccessibilityNodeInfoCompat getSelectTextFocus(boolean speakIfNone) {
    @Nullable AccessibilityNodeInfoCompat node =
        accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ true);
    if (AccessibilityNodeInfoUtils.isTextSelectable(node)) {
      return node;
    }
    @Nullable AccessibilityNodeInfoCompat editingNode =
        accessibilityFocusMonitor.getEditingNodeFromFocusedKeyboard(node);
    if (editingNode != null) {
      return editingNode;
    }
    // Other text is selected for copying by Backtalk; it speaks if there is none.
    if (node != null) {
      return node;
    }
    if (speakIfNone) {
      speak(service.getString(R.string.not_selectable));
    }
    return null;
  }

  private @Nullable AccessibilityNodeInfoCompat getEditTextFocus() {
    @Nullable AccessibilityNodeInfoCompat node =
        accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ true);
    if (Role.getRole(node) == Role.ROLE_EDIT_TEXT) {
      return node;
    } else {
      speak(service.getString(R.string.not_editable));
      return null;
    }
  }

  private @Nullable AccessibilityNodeInfoCompat getEditTextInputFocus() {
    @Nullable AccessibilityNodeInfoCompat node = accessibilityFocusMonitor.getInputFocus();
    if (Role.getRole(node) == Role.ROLE_EDIT_TEXT) {
      return node;
    } else {
      return null;
    }
  }

  private void finishSpellingSession() {
    SpellingVoiceInputHelper.finishSession(
        service,
        this::getEditTextInputFocus,
        msg -> {
          speak(msg);
          return kotlin.Unit.INSTANCE;
        });
  }

  private @Nullable AccessibilityNodeInfoCompat findEditableTargetForVoiceInput(
      @Nullable AccessibilityNodeInfoCompat inputFocusedEditor) {
    if (inputFocusedEditor != null && inputFocusedEditor.isVisibleToUser()) {
      return inputFocusedEditor;
    }
    AccessibilityNodeInfoCompat a11yFocus =
        accessibilityFocusMonitor.getAccessibilityFocus(/* useInputFocusIfEmpty= */ false);
    if (a11yFocus != null
        && a11yFocus.isVisibleToUser()
        && (a11yFocus.isEditable() || Role.getRole(a11yFocus) == Role.ROLE_EDIT_TEXT)) {
      return a11yFocus;
    }
    AccessibilityNodeInfo root = service.getRootInActiveWindow();
    if (root == null) {
      return null;
    }
    return findFirstVisibleEditText(AccessibilityNodeInfoCompat.wrap(root), 0);
  }

  private static @Nullable AccessibilityNodeInfoCompat findFirstVisibleEditText(
      @Nullable AccessibilityNodeInfoCompat node, int depth) {
    if (node == null || depth > 25 || !node.isVisibleToUser()) {
      return null;
    }
    if (node.isEditable() || Role.getRole(node) == Role.ROLE_EDIT_TEXT) {
      return node;
    }
    int count = node.getChildCount();
    for (int i = 0; i < count; i++) {
      AccessibilityNodeInfoCompat found = findFirstVisibleEditText(node.getChild(i), depth + 1);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /** voice feedback function */
  private void speak(String text) {
    SpeakOptions speakOptions =
        SpeakOptions.create()
            .setFlags(
                FeedbackItem.FLAG_NO_HISTORY
                    | FeedbackItem.FLAG_FORCE_FEEDBACK_ALL);
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.speech(text, speakOptions));
  }

  private EventId lastChangeAccessibilityEventId;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final VolumeChangedListener a11yVolumeChangedListener =
      new VolumeChangedListener() {

        // Backtalk: this listener says the new accessibility volume, so VolumeMonitor doesn't.
        @Override
        public boolean announcesVolume(int type) {
          return type == AudioManager.STREAM_ACCESSIBILITY;
        }

        @Override
        public void onVolumeChanged(int type, int value, int prevValue, int percent) {
          if (type != AudioManager.STREAM_ACCESSIBILITY) {
            return;
          }

          String volumeText =
              service.getString(
                  value < prevValue
                      ? R.string.template_accessibility_volume_change_decrease
                      : R.string.template_accessibility_volume_change_increase,
                  percent);
          TalkBackUI.Item item =
              value < prevValue
                  ? Item.ITEM_ACCESSIBILITY_VOLUME_DECREASE
                  : Item.ITEM_ACCESSIBILITY_VOLUME_INCREASE;
          announceChangedAccessibilityVolume(lastChangeAccessibilityEventId, volumeText, item);

          handler.post(() -> volumeMonitor.removeVolumeChangedListener(a11yVolumeChangedListener));
        }
      };

  private boolean isCallRingingOrActive() {
    if (service.isPhoneCallActive()) {
      return true;
    }
    android.media.AudioManager audioManager =
        (android.media.AudioManager) service.getSystemService(Context.AUDIO_SERVICE);
    if (audioManager == null) {
      return false;
    }
    int mode = audioManager.getMode();
    return mode == android.media.AudioManager.MODE_RINGTONE
        || mode == android.media.AudioManager.MODE_IN_CALL
        || mode == android.media.AudioManager.MODE_IN_COMMUNICATION;
  }

  private void changeAccessibilityVolume(EventId eventId, boolean decrease) {
    boolean result =
        pipeline.returnFeedback(
            eventId,
            Feedback.adjustVolume(
                decrease ? DECREASE_VOLUME : INCREASE_VOLUME, STREAM_TYPE_ACCESSIBILITY));
    if (result) {
      refreshVolumeChangedListener(eventId);
    } else {
      String volumeText =
          service.getString(
              decrease
                  ? R.string.template_volume_change_minimum
                  : R.string.template_volume_change_maximum);
      TalkBackUI.Item item =
          decrease
              ? Item.ITEM_ACCESSIBILITY_VOLUME_MINIMUM
              : Item.ITEM_ACCESSIBILITY_VOLUME_MAXIMUM;
      announceChangedAccessibilityVolume(eventId, volumeText, item);
    }
  }

  private void refreshVolumeChangedListener(EventId eventId) {
    lastChangeAccessibilityEventId = eventId;
    // Just in case that we get interrupted in VolumeChangedListener#onVolumeChanged so we failed to
    // remove this listener when the callback is finished.
    volumeMonitor.removeVolumeChangedListener(a11yVolumeChangedListener);
    volumeMonitor.addVolumeChangedListener(a11yVolumeChangedListener);
  }

  private void announceChangedAccessibilityVolume(
      EventId eventId, String volumeText, TalkBackUI.Item item) {
    pipeline.returnFeedback(
        eventId,
        Feedback.speech(
            volumeText,
            SpeakOptions.create()
                .setQueueMode(SpeechController.QUEUE_MODE_INTERRUPT)
                .setFlags(
                    FeedbackItem.FLAG_NO_HISTORY
                        | FeedbackItem.FLAG_FORCE_FEEDBACK_ALL
                        | FeedbackItem.FLAG_SKIP_DUPLICATE)));

    pipeline.returnFeedback(
        eventId,
        Feedback.talkBackUI(
            TalkBackUI.Action.SHOW_GESTURE_OR_KEYBOARD_ACTION_UI,
            GESTURE_OR_KEYBOARD_ACTION_OVERLAY,
            volumeText,
            /* showIcon= */ false,
            item));
  }

  private final HashSet<Integer> disabledGestures = new HashSet<>();

  public void disableGestures(int... gestures) {
    for (int gesture : gestures) {
      disabledGestures.add(gesture);
    }
  }

  public void enabledGestures(int... gestures) {
    for (int gesture : gestures) {
      disabledGestures.remove(gesture);
    }
  }
}
