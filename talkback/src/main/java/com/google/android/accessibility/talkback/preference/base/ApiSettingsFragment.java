/*
 * Copyright 2026 Backtalk contributors
 * Licensed under the Apache License, Version 2.0.
 */
package com.google.android.accessibility.talkback.preference.base;

import android.os.Bundle;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.actor.gemini.AiServicePreference;
import com.google.android.accessibility.talkback.actor.gemini.AiSystemInstructionPreference;
import com.google.android.accessibility.talkback.actor.gemini.GeminiApiKeyPreference;
import com.google.android.accessibility.talkback.actor.gemini.GeminiModelPreference;
import com.google.android.accessibility.talkback.actor.gemini.OpenRouterTranslationKeyPreference;

/** Central settings page for user-provided AI API credentials and related options. */
public class ApiSettingsFragment extends TalkbackBaseFragment {

  public ApiSettingsFragment() {
    super(R.xml.api_preferences);
  }

  @Override
  protected CharSequence getTitle() {
    return getText(R.string.title_pref_api_settings);
  }

  @Override
  public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
    super.onCreatePreferences(savedInstanceState, rootKey);
    GeminiApiKeyPreference.setUp(this);
    OpenRouterTranslationKeyPreference.setUp(this);
    GeminiModelPreference.setUp(this);
    AiServicePreference.setUp(this);
    AiSystemInstructionPreference.setUp(this);
  }
}
