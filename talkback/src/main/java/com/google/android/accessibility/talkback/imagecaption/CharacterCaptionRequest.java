/*
 * Copyright (C) 2021 Google Inc.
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

package com.google.android.accessibility.talkback.imagecaption;

import static com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils.CaptionType.OCR;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.text.TextUtils;
import androidx.annotation.NonNull;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger;
import com.google.android.accessibility.utils.Filter;
import com.google.android.accessibility.utils.StringBuilderUtils;
import com.google.android.accessibility.utils.ocr.OcrController;
import com.google.android.accessibility.utils.ocr.OcrController.OcrListener;
import com.google.android.accessibility.utils.ocr.OcrInfo;
import com.google.mlkit.vision.text.Text.Line;
import com.google.mlkit.vision.text.Text.TextBlock;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@link CaptionRequest} for performing OCR (optical character recognition) to recognize text
 * from the screenshot.
 */
public class CharacterCaptionRequest extends CaptionRequest implements OcrListener {

  private final AccessibilityService service;
  private final OcrController ocrController;
  private final Bitmap screenCapture;
  private final float threshold = 0.3f;

  /** This object takes ownership of node, caller should not recycle. */
  public CharacterCaptionRequest(
      int requestId,
      AccessibilityService service,
      AccessibilityNodeInfoCompat node,
      Bitmap screenCapture,
      @NonNull OnFinishListener onFinishListener,
      @NonNull OnErrorListener onErrorListener,
      boolean isUserRequested) {
    super(requestId, node, onFinishListener, onErrorListener, isUserRequested);
    this.service = service;
    ocrController = new OcrController(this, /* needCropScreenshot= */ false);
    this.screenCapture = screenCapture;
  }

  /**
   * Captures screen and performs ocr(optical character recognition) to recognize text for the given
   * node.
   */
  @Override
  public void perform() {
    final List<OcrInfo> ocrInfos = new ArrayList<>();
    ocrInfos.add(new OcrInfo(node));
    onCaptionStart();
    ocrController.recognizeTextForNodes(
        screenCapture, ocrInfos, /* selectionBounds= */ null, Filter.node(node -> true));

    runTimeoutRunnable();
  }

  @Override
  public void onOcrStarted() {}

  @Override
  public void onOcrFinished(List<OcrInfo> ocrResults) {
    stopTimeoutRunnable();
    if (ocrResults == null) {
      onError(ERROR_TEXT_RECOGNITION_NO_RESULT);
      return;
    }

    List<CharSequence> texts = new ArrayList<>();
    List<Float> lineConfidences = new ArrayList<>();
    for (OcrInfo ocrResult : ocrResults) {
      if (ocrResult == null) {
        continue;
      }

      List<TextBlock> textBlocks = ocrResult.getTextBlocks();
      if (textBlocks != null) {
        // Include every detected line, including lines filtered out of the returned text below.
        // Otherwise, low-confidence lines could disappear before the quality check sees them.
        for (TextBlock textBlock : textBlocks) {
          if (textBlock == null) {
            continue;
          }
          for (Line line : textBlock.getLines()) {
            lineConfidences.add(line.getConfidence());
          }
        }
      }

      String text = OcrController.getTextFromBlocks(textBlocks, threshold);
      if (TextUtils.isEmpty(text)) {
        continue;
      }
      texts.add(text);
    }

    CharSequence aggregateText = StringBuilderUtils.getAggregateText(texts);
    // No detected text is a normal OCR outcome. The aggregate helper returns null for an empty
    // list, so normalize it before the quality check rather than dereferencing null.
    String recognizedText = aggregateText == null ? "" : aggregateText.toString();
    if (OcrController.isLowQualityResult(recognizedText, lineConfidences)) {
      // Only counts are logged, never the recognized text, so thresholds can be tuned from logs.
      DiagnosticLogger.logEvent(
          service,
          "ocr",
          "discarded chars=" + recognizedText.length() + " lines=" + lineConfidences.size());
      // Report unreliable OCR as a failed OCR result. ImageCaptioner can then finish this
      // component as unavailable while any separately scheduled, consented image-description
      // request continues through its existing path.
      onError(ERROR_TEXT_RECOGNITION_NO_RESULT);
      return;
    }

    onCaptionFinish(Result.create(OCR, recognizedText));
  }
}
