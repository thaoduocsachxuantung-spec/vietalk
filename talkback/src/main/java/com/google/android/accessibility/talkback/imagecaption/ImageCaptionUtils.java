/*
 * Copyright (C) 2023 Google Inc.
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

import static com.google.android.accessibility.talkback.imagecaption.ImageCaptionConstants.AutomaticImageCaptioningState.OFF;
import static com.google.android.accessibility.talkback.imagecaption.ImageCaptionConstants.AutomaticImageCaptioningState.ON_ALL_IMAGES;
import static com.google.android.accessibility.talkback.imagecaption.ImageCaptionConstants.AutomaticImageCaptioningState.ON_UNLABELLED_ONLY;
import static com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils.CaptionType.ICON_LABEL;
import static com.google.android.accessibility.talkback.imagecaption.ImageCaptionUtils.CaptionType.IMAGE_DESCRIPTION;
import static java.lang.Math.max;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.text.TextUtils;
import android.widget.ImageButton;
import android.widget.ImageView;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import com.google.android.accessibility.talkback.R;
import com.google.android.accessibility.talkback.flags.FeatureFlagReader;
import com.google.android.accessibility.talkback.imagecaption.ImageCaptionConstants.AutomaticImageCaptioningState;
import com.google.android.accessibility.talkback.imagecaption.ImageCaptionConstants.FeatureSwitchDialogResources;
import com.google.android.accessibility.utils.AccessibilityNodeInfoUtils;
import com.google.android.accessibility.utils.ClassLoadingCache;
import com.google.android.accessibility.utils.FeatureSupport;
import com.google.android.accessibility.utils.Role;
import com.google.android.accessibility.utils.Role.RoleName;
import com.google.android.accessibility.utils.SharedPreferencesUtils;
import com.google.android.accessibility.utils.WebInterfaceUtils;
import com.google.android.accessibility.utils.WindowUtils;
import java.util.ArrayList;
import java.util.List;

/** Utils class for Image Caption feature. */
public class ImageCaptionUtils {

  /** Type of image caption. */
  public enum CaptionType {
    OCR,
    ICON_LABEL,
    IMAGE_DESCRIPTION,
    SCREEN_OVERVIEW,
  }

  /** The height restriction is used to avoid the cases when an OpenGL view is one big leaf node. */
  @VisibleForTesting static final int MAX_CAPTION_ABLE_LEAF_VIEW_HEIGHT_IN_DP = 150;

  /** Short tags that mark something new or promoted, not the name of a control. */
  private static final java.util.Set<String> BADGE_WORDS =
      new java.util.HashSet<>(java.util.Arrays.asList("new", "mới", "moi", "hot", "sale"));

  @VisibleForTesting static final int MIN_IMAGE_SIZE_FOR_AUTOMATIC_IMAGE_CAPTIONING_IN_DP = 60;

  private static final boolean ENABLE_CAPTION_FOR_LEAF_VIEW = true;

  /** Returns the state of automatic image captioning features. */
  public static AutomaticImageCaptioningState getAutomaticImageCaptioningState(
      Context context,
      SharedPreferences prefs,
      FeatureSwitchDialogResources switchDialogResources) {
    return SharedPreferencesUtils.getBooleanPref(
            prefs,
            context.getResources(),
            switchDialogResources.switchPreferenceKeys.switchKey,
            switchDialogResources.switchPreferenceKeys.switchDefaultValue)
        ? (!FeatureFlagReader.enableAutomaticCaptioningForAllImages(context)
                || SharedPreferencesUtils.getBooleanPref(
                    prefs,
                    context.getResources(),
                    switchDialogResources.switchPreferenceKeys.switchOnUnlabelledOnlyKey,
                    switchDialogResources.switchPreferenceKeys.switchOnUnlabelledOnlyDefaultValue))
            ? ON_UNLABELLED_ONLY
            : ON_ALL_IMAGES
        : OFF;
  }

  /**
   * Constructs the result text for manually triggered image caption. Returns empty string if all of
   * the arguments are empty or null.
   */
  public static String constructCaptionTextForManually(
      Context context,
      @Nullable Result imageDescriptionResult,
      @Nullable Result iconLabelResult,
      @Nullable Result ocrTextResult) {
    StringBuilder stringBuilder = new StringBuilder();
    // Order: Image -> Icon -> Text (OCR).
    if (!Result.isEmpty(imageDescriptionResult)) {
      stringBuilder.append(constructImageDescriptionText(context, imageDescriptionResult));
    }
    if (!Result.isEmpty(iconLabelResult)) {
      stringBuilder.append(context.getString(R.string.detected_icon_label, iconLabelResult.text()));
    }
    if (!Result.isEmpty(ocrTextResult)) {
      stringBuilder.append(
          context.getString(R.string.detected_recognized_text, ocrTextResult.text()));
    }
    return TextUtils.isEmpty(stringBuilder)
        ? context.getString(R.string.image_caption_no_result)
        : context.getString(R.string.detected_result, stringBuilder);
  }

  /**
   * Constructs the result text for auto triggered image caption. Returns empty string if all of the
   * arguments are empty or null.
   */
  public static String constructCaptionTextForAuto(
      Context context,
      @Nullable Result imageDescriptionResult,
      @Nullable Result iconLabelResult,
      @Nullable Result ocrTextResult) {
    // Automatic labels are read as plain names, without "Detected", "Icon", or "Text" wording.
    // Keep the order: Icon -> Image -> Text (OCR).
    return constructCaptionTextFromCache(imageDescriptionResult, iconLabelResult, ocrTextResult);
  }

  /**
   * Constructs plain text from cached caption results without repeating the "Detected" prefix.
   */
  public static String constructCaptionTextFromCache(
      @Nullable Result imageDescriptionResult,
      @Nullable Result iconLabelResult,
      @Nullable Result ocrTextResult) {
    List<CharSequence> parts = new ArrayList<>();
    if (!Result.isEmpty(iconLabelResult) && iconLabelResult.text() != null) {
      parts.add(iconLabelResult.text());
    }
    if (!Result.isEmpty(imageDescriptionResult) && imageDescriptionResult.text() != null) {
      parts.add(imageDescriptionResult.text());
    }
    if (!Result.isEmpty(ocrTextResult) && ocrTextResult.text() != null) {
      parts.add(ocrTextResult.text());
    }
    return TextUtils.join(", ", parts);
  }

  private static String constructImageDescriptionText(
      Context context, Result imageDescriptionResult) {
    String resultText =
        context.getString(R.string.detected_image_description, imageDescriptionResult.text());
    if (imageDescriptionResult.confidence()
        >= FeatureFlagReader.getImageDescriptionHighQualityThreshold(context)) {
      return resultText;
    } else if (imageDescriptionResult.confidence()
        >= FeatureFlagReader.getImageDescriptionLowQualityThreshold(context)) {
      return context.getString(R.string.medium_confidence_image_description, resultText);
    } else {
      return context.getString(R.string.low_confidence_image_description, resultText);
    }
  }

  /**
   * Checks if the node needs automatic image captioning.
   *
   * <p>The nodes without text and content description need image captioning.
   */
  @VisibleForTesting
  public static boolean needImageCaption(
      Context context, @Nullable AccessibilityNodeInfoCompat node) {
    return needImageCaption(
        context,
        node,
        /* enableAutomaticImageCaptionForAllImages= */ false,
        /* needSizeCheck= */ false);
  }

  /**
   * Checks if the node needs automatic image captioning.
   *
   * <p>All image nodes need image captioning if {@code enableAutomaticImageCaptionForAllImages} is
   * true.
   *
   * <p>For non-image view, only the nodes without text and content description need image
   * captioning.
   */
  public static boolean needImageCaption(
      Context context,
      @Nullable AccessibilityNodeInfoCompat node,
      boolean enableAutomaticImageCaptionForAllImages,
      boolean needSizeCheck) {
    return needImageCaptionForUnlabelledView(context, node)
        || (enableAutomaticImageCaptionForAllImages
            && isCaptionable(context, node)
            && (!needSizeCheck || isLargeImage(context, node)));
  }

  /**
   * Checks if the node which has no text and context description needs automatic image captioning.
   */
  public static boolean needImageCaptionForUnlabelledView(
      Context context, @Nullable AccessibilityNodeInfoCompat node) {
    if (!isCaptionable(context, node)) {
      return false;
    }

    @RoleName int role = Role.getRole(node);
    // Do not perform image captions for the view which has slider percent or state description to
    // prevent the additional feedback, like the sign “-” for seekbars and the letter “O” for
    // radio buttons.
    if (role == Role.ROLE_SEEK_CONTROL
        || role == Role.ROLE_PROGRESS_BAR
        || !TextUtils.isEmpty(node.getStateDescription())
        || !TextUtils.isEmpty(node.getHintText())) {
      return false;
    }

    return TextUtils.isEmpty(AccessibilityNodeInfoUtils.getNodeText(node));
  }

  /**
   * Checks if the node can be captioned.
   *
   * <p>Both images and small leaf views can be captioned.
   */
  public static boolean isCaptionable(Context context, @Nullable AccessibilityNodeInfoCompat node) {
    if (node == null
        || !FeatureSupport.canTakeScreenShotByAccessibilityService()
        || isMediaOrVideoSurface(node)) {
      return false;
    }

    @RoleName int role = Role.getRole(node);
    // Checks if a view in WebView is an image by the AccessibilityNodeInfo.hasImage attribute
    // instead of a11y class name.
    if (isImageOrImageButton(role) || WebInterfaceUtils.containsImage(node)) {
      return true;
    } else if (ENABLE_CAPTION_FOR_LEAF_VIEW
        && isSmallSizeNode(context, node)
        && (node.getChildCount() == 0
            || ((AccessibilityNodeInfoUtils.isClickable(node) || node.isFocusable())
                && hasNoDescendantText(node)))) {
      return true;
    }
    // A large view that draws its own content (no children, no text) is described instead of
    // being skipped.
    return isLargeEmptyLeaf(context, node);
  }

  /** A clickable or focusable view with no text of its own or in its children. */
  private static boolean isLargeEmptyLeaf(Context context, AccessibilityNodeInfoCompat node) {
    if (!ENABLE_CAPTION_FOR_LEAF_VIEW
        || isMediaOrVideoSurface(node)
        || (node.getChildCount() != 0 && !hasNoDescendantText(node))) {
      return false;
    }
    if (!(AccessibilityNodeInfoUtils.isClickable(node)
        || node.isFocusable()
        || node.isLongClickable())) {
      return false;
    }
    Rect rect = new Rect();
    node.getBoundsInScreen(rect);
    return !rect.isEmpty() && TextUtils.isEmpty(AccessibilityNodeInfoUtils.getNodeText(node));
  }

  /**
   * Avoid treating video renderers and media-caption surfaces as unlabeled images or icons.
   *
   * <p>Some players expose a large, empty accessibility node around a SurfaceView or TextureView.
   * A small bounded traversal catches those surfaces without treating unrelated background audio
   * playback as evidence that the currently focused view is media.
   */
  private static boolean isMediaOrVideoSurface(@Nullable AccessibilityNodeInfoCompat root) {
    if (root == null) {
      return false;
    }
    java.util.ArrayDeque<AccessibilityNodeInfoCompat> queue = new java.util.ArrayDeque<>();
    queue.add(root);
    int visited = 0;
    while (!queue.isEmpty() && visited < 24) {
      AccessibilityNodeInfoCompat current = queue.removeFirst();
      visited++;
      if (Role.getRole(current) == Role.ROLE_AUDIO_CAPTION) {
        return true;
      }
      CharSequence className = current.getClassName();
      String classValue = className == null ? "" : className.toString();
      if (classValue.contains("SurfaceView")
          || classValue.contains("TextureView")
          || classValue.contains("VideoView")
          || classValue.contains("PlayerView")
          || classValue.contains("SubtitleView")) {
        return true;
      }
      String viewId = current.getViewIdResourceName();
      if (viewId != null) {
        String id = viewId.toLowerCase(java.util.Locale.ROOT);
        if (id.contains("video")
            || id.contains("player")
            || id.contains("media_surface")
            || id.contains("surface_view")
            || id.contains("subtitle")) {
          return true;
        }
      }
      int childCount = Math.min(current.getChildCount(), 24 - visited);
      for (int i = 0; i < childCount; i++) {
        AccessibilityNodeInfoCompat child = current.getChild(i);
        if (child != null) {
          queue.addLast(child);
        }
      }
    }
    return false;
  }

  /** Longest side, in dp, above which an unlabeled interactive element is an image, not an icon. */
  @VisibleForTesting static final int LARGE_IMAGE_LONG_SIDE_DP = 150;

  /** Shortest side, in dp, above which a long element is an image, not a thin strip. */
  @VisibleForTesting static final int LARGE_IMAGE_SHORT_SIDE_DP = 48;

  /**
   * Whether the node is large enough to be treated as an image rather than an icon or button.
   * It must be interactive, have no label in itself or its descendants, and exceed both size limits.
   */
  public static boolean isLargeImageNode(
      Context context, @Nullable AccessibilityNodeInfoCompat node) {
    if (node == null || !isLargeEmptyLeaf(context, node)) {
      return false;
    }
    Rect rect = new Rect();
    node.getBoundsInScreen(rect);
    if (rect.isEmpty()) {
      return false;
    }
    float density = context.getResources().getDisplayMetrics().density;
    float longSide = Math.max(rect.width(), rect.height()) / density;
    float shortSide = Math.min(rect.width(), rect.height()) / density;
    return longSide > LARGE_IMAGE_LONG_SIDE_DP && shortSide > LARGE_IMAGE_SHORT_SIDE_DP;
  }

  /**
   * Whether the node can be used in some way: clicked, long-clicked, focused, checked, edited,
   * scrolled, or supports one of those actions.
   */
  public static boolean isInteractive(@Nullable AccessibilityNodeInfoCompat node) {
    if (node == null) {
      return false;
    }
    if (AccessibilityNodeInfoUtils.isClickable(node)
        || node.isLongClickable()
        || node.isFocusable()
        || node.isCheckable()
        || node.isEditable()
        || node.isScrollable()
        || node.isScreenReaderFocusable()) {
      return true;
    }
    for (AccessibilityNodeInfoCompat.AccessibilityActionCompat action : node.getActionList()) {
      int id = action.getId();
      if (id == AccessibilityNodeInfoCompat.ACTION_CLICK
          || id == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK
          || id == AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD
          || id == AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD) {
        return true;
      }
    }
    return false;
  }

  /** Cuts text longer than {@code maxChars} at a word boundary and adds an ellipsis. */
  public static String truncateAtWord(String text, int maxChars) {
    String value = text.trim();
    if (value.length() <= maxChars) {
      return value;
    }
    int cut = value.lastIndexOf(' ', maxChars);
    if (cut < maxChars / 2) {
      cut = maxChars;
    }
    return value.substring(0, cut).trim() + "…";
  }

  /** A short changing badge (see {@link #isSupplementaryText}) found on a descendant. */
  public static final class BadgeInfo {
    public final String text;
    public final Rect boundsInScreen;

    BadgeInfo(String text, Rect boundsInScreen) {
      this.text = text;
      this.boundsInScreen = boundsInScreen;
    }
  }

  /** Finds a descendant whose only text is a badge such as "N" or "3", with its bounds. */
  @Nullable
  public static BadgeInfo findBadge(@Nullable AccessibilityNodeInfoCompat root) {
    if (root == null || root.getChildCount() == 0) {
      return null;
    }
    java.util.ArrayDeque<AccessibilityNodeInfoCompat> queue = new java.util.ArrayDeque<>();
    int childCount = Math.min(root.getChildCount(), 8);
    for (int i = 0; i < childCount; i++) {
      AccessibilityNodeInfoCompat child = root.getChild(i);
      if (child != null) {
        queue.addLast(child);
      }
    }
    int visited = 0;
    while (!queue.isEmpty() && visited < 12) {
      AccessibilityNodeInfoCompat cur = queue.removeFirst();
      visited++;
      CharSequence text = AccessibilityNodeInfoUtils.getNodeText(cur);
      if (!TextUtils.isEmpty(text) && isSupplementaryText(text)) {
        Rect bounds = new Rect();
        cur.getBoundsInScreen(bounds);
        if (!bounds.isEmpty()) {
          return new BadgeInfo(text.toString().trim(), bounds);
        }
      }
      int nestedCount = Math.min(cur.getChildCount(), 6);
      for (int i = 0; i < nestedCount; i++) {
        AccessibilityNodeInfoCompat nested = cur.getChild(i);
        if (nested != null) {
          queue.addLast(nested);
        }
      }
    }
    return null;
  }

  /**
   * A short English note for the model about the control: its internal view id name (for example
   * "maintab_timeline") and whether a badge was hidden from the image. Null when there is nothing.
   */
  @Nullable
  public static String buildContextHint(
      @Nullable AccessibilityNodeInfoCompat node, @Nullable BadgeInfo badge) {
    StringBuilder hint = new StringBuilder();
    String id = node == null ? null : node.getViewIdResourceName();
    if (!TextUtils.isEmpty(id)) {
      int slash = id.indexOf('/');
      String entry = slash >= 0 ? id.substring(slash + 1) : id;
      if (!entry.isEmpty()) {
        hint.append("the internal name of this control is '").append(entry).append("'");
      }
    }
    if (badge != null) {
      if (hint.length() > 0) {
        hint.append("; ");
      }
      hint.append("a small badge was hidden from the image");
    }
    return hint.length() == 0 ? null : hint.toString();
  }

  /**
   * Whether text is only a changing badge and not the name of a control: a count such as "3", "12",
   * "99+" or "1k", a single letter such as "N", or a short tag such as "Mới", "New", "Hot" or "Sale".
   * Short words such as "Lưu" or "OK" are names, so they are not matched.
   */
  public static boolean isSupplementaryText(@Nullable CharSequence text) {
    if (text == null) {
      return false;
    }
    String value = text.toString().trim();
    if (value.isEmpty() || value.length() > 4) {
      return false;
    }
    if (value.codePointCount(0, value.length()) == 1 && Character.isLetter(value.codePointAt(0))) {
      return true;
    }
    if (BADGE_WORDS.contains(value.toLowerCase(java.util.Locale.ROOT))) {
      return true;
    }
    int digits = 0;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isDigit(c)) {
        digits++;
      } else if (c != '+' && c != 'k' && c != 'K' && c != 'm' && c != 'M' && c != '.' && c != ',') {
        return false;
      }
    }
    return digits > 0;
  }

  /** Common one-word controls, compared without case or Vietnamese marks. */
  private static final java.util.Set<String> CONTROL_WORDS =
      new java.util.HashSet<>(
          java.util.Arrays.asList(
              // Vietnamese
              "ok", "huy", "xong", "xoa", "gui", "dan", "cat", "bat", "tat", "luu", "sua", "mo",
              "dong", "xem", "co", "khong", "tiep", "ve", "them", "mua", "di", "tim",
              // English
              "yes", "no", "back", "next", "skip", "save", "edit", "open", "close", "send",
              "copy", "paste", "cut", "add", "buy", "pay", "go", "menu", "more", "home", "call",
              "done", "share", "delete", "search", "submit", "reset", "undo", "redo", "on", "off",
              "cancel", "allow", "deny", "accept",
              // Chinese (simplified and traditional)
              "确定", "確定", "取消", "完成", "复制", "複製", "粘贴", "貼上", "剪切", "剪下", "分享",
              "删除", "刪除", "搜索", "搜尋", "提交", "重置", "重設", "开启", "開啟", "关闭", "關閉",
              "允许", "允許", "拒绝", "拒絕", "接受", "撤消", "復原", "重做", "是", "否", "好",
              "保存", "发送", "發送", "返回", "更多", "首页", "首頁", "我的", "购买", "購買",
              "下一步", "编辑", "編輯"));

  /** Lowercase, without Vietnamese tone and letter marks, for comparing with the word list. */
  private static String normalizeWord(CharSequence text) {
    String lower = text.toString().trim().toLowerCase(java.util.Locale.ROOT);
    String decomposed = java.text.Normalizer.normalize(lower, java.text.Normalizer.Form.NFD);
    return decomposed.replaceAll("\\p{M}+", "").replace('đ', 'd');
  }

  /** Whether the whole text is one of the common one-word controls such as OK, Hủy or 取消. */
  public static boolean isControlWord(@Nullable CharSequence text) {
    if (text == null || text.toString().trim().isEmpty()) {
      return false;
    }
    return CONTROL_WORDS.contains(normalizeWord(text));
  }

  private static boolean isCjk(int codePoint) {
    Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
    return script == Character.UnicodeScript.HAN
        || script == Character.UnicodeScript.HIRAGANA
        || script == Character.UnicodeScript.KATAKANA
        || script == Character.UnicodeScript.HANGUL;
  }

  /**
   * Whether the text is too short to name a control by itself: fewer than 4 letters or digits, or
   * a single Chinese, Japanese or Korean character (two such characters are already a word).
   */
  public static boolean isShortText(@Nullable CharSequence text) {
    if (text == null) {
      return false;
    }
    String value = text.toString().trim();
    if (value.isEmpty()) {
      return false;
    }
    int cjk = 0;
    int other = 0;
    for (int i = 0; i < value.length(); ) {
      int codePoint = value.codePointAt(i);
      i += Character.charCount(codePoint);
      if (isCjk(codePoint)) {
        cjk++;
      } else if (Character.isLetterOrDigit(codePoint)) {
        other++;
      }
    }
    if (cjk > 0) {
      return cjk + other <= 1;
    }
    return other < 4;
  }

  /**
   * Whether the text read from an element should be combined with recognizing its icon: it is a
   * changing badge, or it is too short to name a control and is not a common control word.
   */
  public static boolean needsIconWithText(@Nullable CharSequence text) {
    return isSupplementaryText(text) || (isShortText(text) && !isControlWord(text));
  }

  private static boolean hasNoDescendantText(AccessibilityNodeInfoCompat root) {
    java.util.ArrayDeque<AccessibilityNodeInfoCompat> queue = new java.util.ArrayDeque<>();
    int childCount = Math.min(root.getChildCount(), 8);
    for (int i = 0; i < childCount; i++) {
      AccessibilityNodeInfoCompat child = root.getChild(i);
      if (child != null) {
        queue.addLast(child);
      }
    }
    int visited = 0;
    while (!queue.isEmpty() && visited < 12) {
      AccessibilityNodeInfoCompat cur = queue.removeFirst();
      visited++;
      // A short changing count (a cart badge "3") does not name the control, so the icon next
      // to it still needs recognizing.
      CharSequence curText = AccessibilityNodeInfoUtils.getNodeText(cur);
      if ((!TextUtils.isEmpty(curText) && !needsIconWithText(curText))
          || !TextUtils.isEmpty(cur.getStateDescription())
          || !TextUtils.isEmpty(cur.getHintText())) {
        return false;
      }
      int nestedCount = Math.min(cur.getChildCount(), 6);
      for (int i = 0; i < nestedCount; i++) {
        AccessibilityNodeInfoCompat nested = cur.getChild(i);
        if (nested != null) {
          queue.addLast(nested);
        }
      }
    }
    return true;
  }

  /**
   * Returns the preferred image caption module for the given node.
   *
   * @return returns icon-detection module is the node size is small. Otherwise, returns
   *     image-description module.
   */
  public static CaptionType getPreferredModuleOnNode(
      Context context, AccessibilityNodeInfoCompat node) {
    return isSmallSizeNode(context, node) ? ICON_LABEL : IMAGE_DESCRIPTION;
  }

  private static boolean isImageOrImageButton(@RoleName int role) {
    return role == Role.ROLE_IMAGE || role == Role.ROLE_IMAGE_BUTTON;
  }

  /**
   * Checks whether the image needs image description by determining if the node meets all the
   * following criteria:
   *
   * <ul>
   *   <li>It is not a small image which means (i.e. its height or width is larger than {@link
   *       #MIN_IMAGE_SIZE_FOR_AUTOMATIC_IMAGE_CAPTIONING_IN_DP}).
   *   <li>It is not a button on the navigation bar.
   * </ul>
   *
   * <p>OCR and icon detection don't follow the rules.
   */
  private static boolean isLargeImage(Context context, @Nullable AccessibilityNodeInfoCompat node) {
    if (node == null) {
      return false;
    }

    // It's unnecessary to check the size of non-image views.
    CharSequence className = node.getClassName();
    if (className == null
        // Navigation bar shouldn't been performed auto-captioning.
        || WindowUtils.isNavigationBar(context, node.unwrap().getWindow())
        // IMAGE_BUTTON shouldn't been performed auto-captioning but it's difficult to distinguish
        // between ImageView and ImageButton by the Role.java, because in TalkBack ImageButton just
        // means the image is clickable. So instead of using Role.java, here the code checks the
        // class name directly.
        || ((!ClassLoadingCache.checkInstanceOf(className, ImageView.class)
                || ClassLoadingCache.checkInstanceOf(className, ImageButton.class))
            // "android.widget.Image" plays as an image which is applicable for image description.
            && !className.toString().equals("android.widget.Image")
            // Checks if a view in WebView is an image by the AccessibilityNodeInfo.hasImage
            // attribute instead of a11y class name.
            && !WebInterfaceUtils.containsImage(node))) {

      return false;
    }

    Rect rect = new Rect();
    node.getBoundsInScreen(rect);
    return !rect.isEmpty()
        && max(rect.height(), rect.width())
            > context.getResources().getDisplayMetrics().density
                * MIN_IMAGE_SIZE_FOR_AUTOMATIC_IMAGE_CAPTIONING_IN_DP;
  }

  /** Returns {@code true} if the size of the given node is small. */
  private static boolean isSmallSizeNode(Context context, AccessibilityNodeInfoCompat node) {
    Rect rect = new Rect();
    node.getBoundsInScreen(rect);
    return !rect.isEmpty()
        // Refer b/111422024: For TextView or some custom views which may contain unlabelled icon.
        // Here we allow the image/icon description only for view node which does not have
        // text/content description.
        && TextUtils.isEmpty(AccessibilityNodeInfoUtils.getNodeText(node))
        && rect.height()
            <= context.getResources().getDisplayMetrics().density
                * MAX_CAPTION_ABLE_LEAF_VIEW_HEIGHT_IN_DP;
  }

  private ImageCaptionUtils() {}
}
