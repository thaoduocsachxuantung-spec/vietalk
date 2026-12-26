/*
 * Copyright 2010 Google Inc.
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
package com.google.android.accessibility.talkback.preference.base;

import static com.google.android.accessibility.talkback.trainingcommon.TrainingUtils.GUP_SUPPORT_PORTAL_URL;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.lifecycle.ViewModelProvider;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.Preference.OnPreferenceChangeListener;
import androidx.preference.PreferenceGroup;
import androidx.preference.TwoStatePreference;
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger;
import com.google.android.accessibility.talkback.preference.PreferencesActivityUtils;
import com.google.android.accessibility.talkback.preference.TalkBackPreferencesActivity.HatsRequesterViewModel;
import com.google.android.accessibility.talkback.HatsSurveyRequester;
import com.google.android.accessibility.talkback.HelpAndFeedbackUtils;
import com.google.android.accessibility.talkback.NotificationActivity;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.TalkBackExitController;
import com.google.android.accessibility.talkback.TalkBackService;
import com.google.android.accessibility.talkback.actor.ImageCaptioner;
import com.google.android.accessibility.talkback.preference.base.PreferenceActionHelper.WebPage;
import com.google.android.accessibility.talkback.training.OnboardingInitiator;
import com.google.android.accessibility.talkback.training.TutorialInitiator;
import com.google.android.accessibility.talkback.trainingcommon.tv.TvTutorialInitiator;
import com.google.android.accessibility.talkback.trainingcommon.tv.VendorConfigReader;
import com.google.android.accessibility.talkback.update.Updater;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.FormFactorUtils;
import com.google.android.accessibility.utils.NetworkUtils;
import com.google.android.accessibility.utils.PreferenceSettingsUtils;
import com.google.android.accessibility.utils.SettingsUtils;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.material.A11yAlertDialogWrapper;
import com.google.android.accessibility.utils.monitor.InputDeviceMonitor;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/** Fragment that holds the preference of Talkback settings. */
public class TalkBackPreferenceFragment extends TalkbackBaseFragment {
  private Context context;
  private SharedPreferences prefs;
  private SettingsMetricStore settingsMetricStore;

  private Optional<HatsSurveyRequester> hatsSurveyRequester;

  public TalkBackPreferenceFragment() {
    super(R.xml.preferences);
  }

  @Override
  public CharSequence getTitle() {
    return getText(R.string.talkback_preferences_title);
  }

  /**
   * Loads the preferences from the XML preference definition and defines an
   * onPreferenceChangeListener
   */
  @Override
  public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
    super.onCreatePreferences(savedInstanceState, rootKey);

    context = getContext();
    if (context == null) {
      return;
    }

    prefs = SharedPreferencesUtils.getSharedPreferences(context);
    settingsMetricStore = new SettingsMetricStore(context);

    fixListSummaries(getPreferenceScreen());

    HatsRequesterViewModel viewModel =
        new ViewModelProvider(getActivity()).get(HatsRequesterViewModel.class);
    hatsSurveyRequester = Optional.ofNullable(viewModel.getHatsSurveyRequester());
    hatsSurveyRequester.ifPresent(
        listener -> listener.setOnSurveyAvailableListener(() -> updateSurveyOption()));

    assignNewFeaturesIntent();

    // Changes title from Sound and Vibration to Sound if this device doesn't support vibration.
    if (!FeatureSupport.isVibratorSupported(context)) {
      Preference preference = findPreferenceByResId(R.string.pref_sound_and_vibration_key);
      if (preference != null) {
        preference.setTitle(R.string.title_pref_sound);
      }
    }

    updatePhysicalKeyboardPreference();

    // Remove braille settings if none of braille feature supported.
    if (!FeatureSupport.supportBrailleDisplay(context)
        && !FeatureSupport.supportBrailleKeyboard(context)) {
      removePreference(R.string.pref_category_typing_key, R.string.pref_brailleime_key);
      removePreference(R.string.pref_category_typing_key, R.string.pref_brailledisplay_key);
    } else {
      boolean isMultiTouchSupported =
          context
              .getPackageManager()
              .hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN_MULTITOUCH_JAZZHAND);
      if (!isMultiTouchSupported) {
        final Preference brailleKeyboardCategory =
            findPreferenceByResId(R.string.pref_brailleime_key);
        if (brailleKeyboardCategory != null) {
          brailleKeyboardCategory.setEnabled(false);
          brailleKeyboardCategory.setSummary(R.string.summary_pref_brailleime_disabled);
        }
      }
    }

    if (FormFactorUtils.isAndroidTv()) {
      Preference preference = findPreferenceByResId(R.string.pref_tutorial_and_help_key);
      if (preference != null) {
        preference.setTitle(
            TvTutorialInitiator.shouldShowTraining(VendorConfigReader.retrieveConfig(context))
                ? R.string.title_pref_category_tutorial
                : R.string.title_pref_category_help_no_tutorial);
        preference.setFragment(TutorialAndHelpFragment.class.getName());
      }
    } else {
      updateTutorialAndHelpPreferencesForPhoneOrTablet();
    }

    // During setup, do not allow user access below settings.
    if (!SettingsUtils.allowLinksOutOfSettings(context)) {
      removePreference(R.string.pref_category_apps_key, R.string.pref_manage_labels_key);
    }

    if (!ImageCaptioner.supportsImageCaption(context)) {
      removePreference(R.string.pref_category_audio_key, R.string.pref_auto_image_captioning_key);
    }
    updateGeminiPreferenceState();
    Updater.setUpPreferences(this);
    setUpRestartVietTalkPreference();
  }

  private void setUpRestartVietTalkPreference() {
    Preference restartPref = findPreferenceByResId(R.string.pref_restart_vietalk_key);
    if (restartPref == null) {
      return;
    }
    restartPref.setOnPreferenceClickListener(
        p -> {
          A11yAlertDialogWrapper.materialDialogBuilder(getContext())
              .setTitle(R.string.title_pref_restart_vietalk)
              .setMessage(R.string.message_restart_vietalk_confirm)
              .setPositiveButton(
                  android.R.string.ok,
                  (dialog, which) -> {
                    Context appCtx = requireContext();
                    if (!TalkBackService.isServiceActive()) {
                      DiagnosticLogger.logEventSync(
                          appCtx, "app", "manual_restart_redirect_accessibility_settings");
                      Toast.makeText(
                              appCtx,
                              R.string.toast_restart_vietalk_service_inactive,
                              Toast.LENGTH_LONG)
                          .show();
                      try {
                        Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(intent);
                      } catch (Exception ignored) {
                        DiagnosticLogger.restartProcess(appCtx);
                      }
                      return;
                    }
                    DiagnosticLogger.restartProcess(appCtx);
                  })
              .setNegativeButton(android.R.string.cancel, null)
              .create()
              .show();
          return true;
        });
  }

  private void updateGeminiPreferenceState() {
    Preference geminiSupport = findPreferenceByResId(R.string.pref_gemini_settings_key);
    if (geminiSupport != null) {
      boolean hasOptIn =
          SharedPreferencesUtils.getBooleanPref(
              prefs,
              context.getResources(),
              R.string.pref_gemini_enabled_key,
              R.bool.pref_gemini_opt_in_default);
      geminiSupport.setSummary(
          hasOptIn
              ? R.string.summary_pref_gemini_support_enabled
              : R.string.summary_pref_gemini_support_disabled);
    } else {
      removePreference(R.string.pref_category_controls_key, R.string.pref_gemini_settings_key);
    }
  }

  private void updateTutorialAndHelpPreferencesForPhoneOrTablet() {
    Preference preference = findPreferenceByResId(R.string.pref_tutorial_and_help_key);
    if (preference != null) {
      preference.setIntent(TutorialInitiator.createTutorialIntent(getActivity()));
    }
    Preference feedbackPref = findPreferenceByResId(R.string.pref_vietalk_feedback_key);
    if (feedbackPref != null) {
      feedbackPref.setOnPreferenceClickListener(
          clicked -> {
            HelpAndFeedbackUtils.launchHelpAndFeedback(getActivity());
            return true;
          });
    }
    Preference sharePref = findPreferenceByResId(R.string.pref_share_app_key);
    if (sharePref != null) {
      sharePref.setOnPreferenceClickListener(
          p -> {
            showShareAppDialog();
            return true;
          });
    }
    preference = findPreferenceByResId(R.string.pref_help_and_feedback_key);
    if (preference != null) {
      if (HelpAndFeedbackUtils.supportsHelpAndFeedback(context)) {
        preference.setOnPreferenceClickListener(
            preference1 -> {
              HelpAndFeedbackUtils.launchHelpAndFeedback(getActivity());
              return true;
            });
      } else {
        preference.setTitle(R.string.title_pref_help);
        PreferenceActionHelper.assignWebIntentToPreference(this, preference, WebPage.WEB_PAGE_HELP);
      }
    }
    preference = findPreferenceByResId(R.string.pref_gup_key);
    if (preference != null) {
      preference.setOnPreferenceClickListener(
          gUpPreference -> {
            if (NetworkUtils.isNetworkConnected(context)) {
              settingsMetricStore.onGupPreferenceClicked();
            }
            return false;
          });
      Intent intent = new Intent(Intent.ACTION_VIEW);
      intent.setData(Uri.parse(GUP_SUPPORT_PORTAL_URL));
      preference.setIntent(intent);
    }
  }

  private void showShareAppDialog() {
    float density = context.getResources().getDisplayMetrics().density;
    int pad = (int) (20 * density);
    int qrSizePx = (int) (220 * density);

    LinearLayout container = new LinearLayout(context);
    container.setOrientation(LinearLayout.VERTICAL);
    container.setGravity(Gravity.CENTER_HORIZONTAL);
    container.setPadding(pad, pad, pad, pad / 2);

    Bitmap qrBitmap = generateQrBitmap(context.getString(R.string.share_app_qr_url), qrSizePx);
    if (qrBitmap != null) {
      ImageView qrView = new ImageView(context);
      qrView.setImageBitmap(qrBitmap);
      qrView.setContentDescription(context.getString(R.string.share_app_qr_content_desc));
      LinearLayout.LayoutParams imgParams = new LinearLayout.LayoutParams(qrSizePx, qrSizePx);
      imgParams.bottomMargin = (int) (16 * density);
      container.addView(qrView, imgParams);
    }

    TextView captionView = new TextView(context);
    captionView.setText(R.string.share_app_qr_caption);
    captionView.setGravity(Gravity.CENTER);
    captionView.setTextSize(16f);
    captionView.setFocusable(true);
    captionView.setFocusableInTouchMode(true);
    LinearLayout.LayoutParams textParams =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    textParams.bottomMargin = (int) (12 * density);
    container.addView(captionView, textParams);

    Button shareButton = new Button(context);
    shareButton.setText(R.string.share_app_via_button);
    LinearLayout.LayoutParams btnParams =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    btnParams.bottomMargin = (int) (8 * density);
    container.addView(shareButton, btnParams);

    Button closeButton = new Button(context);
    closeButton.setText(R.string.close_string);
    LinearLayout.LayoutParams closeParams =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    container.addView(closeButton, closeParams);

    A11yAlertDialogWrapper wrapper =
        A11yAlertDialogWrapper.materialDialogBuilder(context)
            .setTitle(R.string.title_pref_share_app)
            .setView(container)
            .create();

    shareButton.setOnClickListener(
        v -> {
          wrapper.dismiss();
          Intent shareIntent = new Intent(Intent.ACTION_SEND);
          shareIntent.setType("text/plain");
          shareIntent.putExtra(
              Intent.EXTRA_SUBJECT, context.getString(R.string.share_app_subject));
          shareIntent.putExtra(
              Intent.EXTRA_TEXT, context.getString(R.string.share_app_message));
          startActivity(
              Intent.createChooser(
                  shareIntent, context.getString(R.string.title_pref_share_app)));
        });
    closeButton.setOnClickListener(v -> wrapper.dismiss());

    Dialog dialog = wrapper.getDialog();
    if (dialog != null) {
      dialog.setOnShowListener(
          d ->
              captionView.post(
                  () -> {
                    captionView.requestFocus();
                    captionView.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
                  }));
      dialog.show();
    } else {
      wrapper.show();
    }
  }

  private static Bitmap generateQrBitmap(String content, int sizePx) {
    try {
      Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
      hints.put(EncodeHintType.MARGIN, 1);
      BitMatrix matrix =
          new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints);
      int width = matrix.getWidth();
      int height = matrix.getHeight();
      int[] pixels = new int[width * height];
      for (int y = 0; y < height; y++) {
        int offset = y * width;
        for (int x = 0; x < width; x++) {
          pixels[offset + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
        }
      }
      Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
      bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
      return bitmap;
    } catch (WriterException e) {
      return null;
    }
  }

  private void updatePhysicalKeyboardPreference() {
    Preference preference = findPreferenceByResId(R.string.pref_physical_keyboard_key);
    if (preference == null) {
      return;
    }

    // Assign physical keyboard settings if it is available.
    InputDeviceMonitor inputDeviceMonitor = new InputDeviceMonitor(context);
    if (inputDeviceMonitor.hasPhysicalKeyboard()) {
      Intent intent = new Intent(Settings.ACTION_HARD_KEYBOARD_SETTINGS);
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
      if (PreferenceSettingsUtils.canHandleIntent(context, intent)) {
        preference.setIntent(intent);
      }
    } else {
      removePreference(R.string.pref_category_typing_key, R.string.pref_physical_keyboard_key);
    }
  }

  @Override
  public void onResume() {
    super.onResume();
    updateSurveyOption();
    updateGeminiPreferenceState();
    updatePhysicalKeyboardPreference();
    updateTtsOverlay();

    // Disable watermark when user enters TalkBack settings.
    disableTalkBackExitWatermark();
  }

  @Override
  public void onDestroyView() {
    super.onDestroyView();
    hatsSurveyRequester.ifPresent(requester -> requester.setOnSurveyAvailableListener(null));
  }

  private void removePreference(int categoryKeyId, int preferenceKeyId) {
    final PreferenceGroup category = (PreferenceGroup) findPreferenceByResId(categoryKeyId);
    if (category != null) {
      PreferenceSettingsUtils.hidePreference(context, category, preferenceKeyId);
    }
  }

  private void assignNewFeaturesIntent() {
    final Preference prefNewFeatures =
        findPreferenceByResId(R.string.pref_new_feature_in_talkback_entry_point_key);

    if (prefNewFeatures == null) {
      return;
    }

    if (FormFactorUtils.isAndroidTv() || FormFactorUtils.isAndroidXr()) {
      return;
    }

    Intent newFeatureIntent;
    if (FormFactorUtils.isAndroidWear()) {
      newFeatureIntent =
          NotificationActivity.createStartIntent(
              context,
              R.string.wear_new_feature_page_title,
              R.string.wear_new_feature_page_content,
              Integer.MIN_VALUE,
              R.string.wear_new_feature_page_button_content_description,
              /* url= */ null);
    } else {
      newFeatureIntent = OnboardingInitiator.createOnboardingIntentForSettings(context);
    }
    prefNewFeatures.setIntent(newFeatureIntent);
  }

  private void updateSurveyOption() {
    final Preference prefSurvey =
        findPreferenceByResId(R.string.pref_survey_setting_entry_point_key);

    if (prefSurvey == null) {
      return;
    }

    if (hatsSurveyRequester.isEmpty()) {
      prefSurvey.setVisible(false);
      return;
    }

    if (!hatsSurveyRequester.get().isSurveyAvailable()) {
      prefSurvey.setVisible(false);
      return;
    }

    prefSurvey.setVisible(true);
    prefSurvey.setOnPreferenceClickListener(
        preference -> {
          hatsSurveyRequester.ifPresent(
              requester -> {
                boolean unused = requester.presentCachedSurvey();
              });
          prefSurvey.setVisible(false);
          return true;
        });
  }

  private void updateTtsOverlay() {
    final TwoStatePreference preference =
        (TwoStatePreference) findPreferenceByResId(R.string.pref_tts_overlay_key);
    if (preference == null) {
      return;
    }
    boolean prefValue =
        SharedPreferencesUtils.getBooleanPref(
            prefs,
            context.getResources(),
            R.string.pref_tts_overlay_key,
            context.getResources().getBoolean(R.bool.pref_tts_overlay_default));
    if (prefValue == preference.isChecked()) {
      return;
    }
    preference.setChecked(prefValue);
  }

  /**
   * Since the "%s" summary is currently broken, this sets the preference change listener for all
   * {@link ListPreference} views to fill in the summary with the current entry value.
   */
  private void fixListSummaries(PreferenceGroup group) {
    if (group == null) {
      return;
    }

    final int count = group.getPreferenceCount();

    for (int i = 0; i < count; i++) {
      final Preference preference = group.getPreference(i);

      if (preference instanceof PreferenceGroup) {
        fixListSummaries((PreferenceGroup) preference);
      } else if (preference instanceof ListPreference) {
        // First make sure the current summary is correct, then set the
        // listener. This is necessary for summaries to show correctly
        // on SDKs < 14.
        preferenceChangeListener.onPreferenceChange(
            preference, ((ListPreference) preference).getValue());

        preference.setOnPreferenceChangeListener(preferenceChangeListener);
      }
    }
  }

  private void disableTalkBackExitWatermark() {
    TalkBackService service = TalkBackService.getInstance();
    if (service == null) {
      return;
    }
    TalkBackExitController talkBackExitController = service.getTalkBackExitController();
    if (talkBackExitController != null && talkBackExitController.isTalkBackExitWatermarkShown()) {
      talkBackExitController.disableTalkBackExitWatermark(service);
    }
  }

  /**
   * Listens for preference changes and updates the summary to reflect the current setting. This
   * shouldn't be necessary, since preferences are supposed to automatically do this when the
   * summary is set to "%s".
   */
  private final OnPreferenceChangeListener preferenceChangeListener =
      new OnPreferenceChangeListener() {
        @Override
        public boolean onPreferenceChange(Preference preference, Object newValue) {
          if (preference instanceof ListPreference && newValue instanceof String) {
            final ListPreference listPreference = (ListPreference) preference;
            final int index = listPreference.findIndexOfValue((String) newValue);
            final CharSequence[] entries = listPreference.getEntries();

            // Ignore Setting speech rate summary.
            if (listPreference
                .getKey()
                .equals(getContext().getString(R.string.pref_speech_rate_key))) {
              return true;
            }

            if (index >= 0 && index < entries.length) {
              preference.setSummary(entries[index].toString().replaceAll("%", "%%"));
            } else {
              preference.setSummary("");
            }
          }

          return true;
        }
      };
}
