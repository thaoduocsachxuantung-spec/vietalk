/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.actor.gemini

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class IconAiLabelerTest {
  @Test
  fun cleanLabelAcceptsShortVietnameseButtonNames() {
    assertThat(IconAiLabeler.cleanLabel("Tải xuống")).isEqualTo("Tải xuống")
    assertThat(IconAiLabeler.cleanLabel("\"Lưu ảnh.\"")).isEqualTo("Lưu ảnh")
  }

  @Test
  fun cleanLabelRejectsUncertainOrVerboseAnswers() {
    assertThat(IconAiLabeler.cleanLabel("UNKNOWN")).isNull()
    assertThat(IconAiLabeler.cleanLabel("Không rõ")).isNull()
    assertThat(IconAiLabeler.cleanLabel("Không thể xác định biểu tượng này")).isNull()
    assertThat(IconAiLabeler.cleanLabel("")).isNull()
  }

  @Test
  fun cleanLabelRejectsMultilineAndOverlongAnswers() {
    assertThat(IconAiLabeler.cleanLabel("Tải xuống\nMở tệp")).isNull()
    assertThat(IconAiLabeler.cleanLabel("Đây là nút dùng để tải xuống")).isNull()
  }
}
