package com.google.android.accessibility.talkback.updatetasks

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.TalkBackService
import com.google.android.accessibility.talkback.migration.ComponentLists
import java.util.Locale

/** Discovery, guidance, and multi-device UI node matching for startup screen-reader conflicts. */
object ConflictReaderFinder {
  private const val GOOGLE_TALKBACK_PKG = "com.google.android.marvin.talkback"
  private const val SAMSUNG_TALKBACK_PKG = "com.samsung.android.accessibility.talkback"
  private const val ACCESSIBILITY_BUTTON_TARGETS = "accessibility_button_targets"
  private const val ACCESSIBILITY_SHORTCUT_TARGET_SERVICE = "accessibility_shortcut_target_service"

  data class OtherReader(
    val componentName: String,
    val packageName: String,
    val label: String,
    val isTalkBack: Boolean,
  )

  private val CATEGORY_LABELS =
    listOf(
      "ứng dụng đã tải xuống",
      "dịch vụ đã tải xuống",
      "ứng dụng đã cài đặt",
      "dịch vụ đã cài đặt",
      "dịch vụ khác",
      "downloaded apps",
      "downloaded services",
      "installed apps",
      "installed services",
      "more downloaded services",
      "more services",
    )

  private val STOP_CONFIRM_LABELS =
    listOf("dừng", "tắt", "xác nhận", "đồng ý", "stop", "turn off", "disable", "ok", "yes")

  private val DENY_LABELS =
    listOf("hủy", "huỷ", "không", "giữ", "từ chối", "đóng", "cancel", "keep", "no", "deny", "close")

  private val EXCLUDE_ROW_LABELS =
    listOf("vietalk", "backtalk", "chuyển sang", "switch to", "lối tắt", "shortcut")

  private val PRIMARY_TOGGLE_HINTS =
    listOf("sử dụng", "use ", "dịch vụ", "service", "talkback", "bật", "on")

  @JvmStatic
  fun findOtherScreenReaders(context: Context): List<OtherReader> {
    val am =
      context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        ?: return emptyList()
    val fallbackLabel = context.getString(R.string.startup_other_screen_reader_fallback)
    val seen = mutableSetOf<String>()
    return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
      .mapNotNull { info ->
        val si = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
        val pkg = si.packageName ?: return@mapNotNull null
        if (pkg == context.packageName) return@mapNotNull null
        val component = ComponentName(pkg, si.name).flattenToString()
        if (!seen.add(ComponentLists.normalize(component))) return@mapNotNull null
        val label =
          runCatching { info.resolveInfo?.loadLabel(context.packageManager)?.toString() }
            .getOrNull()
            ?.trim()
            .orEmpty()
            .ifEmpty { fallbackLabel }
        val isTb =
          pkg == GOOGLE_TALKBACK_PKG ||
            pkg == SAMSUNG_TALKBACK_PKG ||
            label.contains("talkback", ignoreCase = true)
        OtherReader(component, pkg, label, isTb)
      }
  }

  @JvmStatic
  fun hasWriteSecureSettings(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
      PackageManager.PERMISSION_GRANTED

  @JvmStatic
  fun hasShortcutAssigned(context: Context, others: List<OtherReader>): Boolean {
    val cr = context.contentResolver
    val btnTargets =
      runCatching { Settings.Secure.getString(cr, ACCESSIBILITY_BUTTON_TARGETS) }.getOrNull()
    val volTargets =
      runCatching { Settings.Secure.getString(cr, ACCESSIBILITY_SHORTCUT_TARGET_SERVICE) }
        .getOrNull()
    return others.any {
      ComponentLists.contains(btnTargets, it.componentName) ||
        ComponentLists.contains(volTargets, it.componentName)
    }
  }

  @JvmStatic
  fun formatOtherNames(context: Context, others: List<OtherReader>): String =
    others
      .map { it.label }
      .distinct()
      .joinToString(", ")
      .ifEmpty { context.getString(R.string.startup_other_screen_reader_fallback) }

  @JvmStatic
  fun formatDisableOtherButton(context: Context, others: List<OtherReader>): String =
    when {
      others.size > 1 -> context.getString(R.string.conflict_action_disable_others)
      others.firstOrNull()?.isTalkBack == true ->
        context.getString(R.string.conflict_action_disable_talkback)
      else ->
        context.getString(R.string.conflict_action_disable_named, formatOtherNames(context, others))
    }

  @JvmStatic
  fun buildGuidanceMessage(context: Context, others: List<OtherReader>): String {
    val names = formatOtherNames(context, others)
    val disableBtn = formatDisableOtherButton(context, others)
    val intro = context.getString(R.string.conflict_guidance_intro, names)
    val detail =
      when {
        hasWriteSecureSettings(context) ->
          context.getString(R.string.conflict_guidance_direct, disableBtn)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasShortcutAssigned(context, others) ->
          context.getString(R.string.conflict_guidance_shortcut, disableBtn)
        else -> context.getString(R.string.conflict_guidance_settings, disableBtn, names)
      }
    val footer = context.getString(R.string.conflict_guidance_footer)
    return "$intro\n\n$detail\n\n$footer"
  }

  internal fun isServiceEnabled(context: Context, target: OtherReader): Boolean {
    val enabled =
      runCatching {
          Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
          )
        }
        .getOrNull()
    if (enabled != null) return ComponentLists.contains(enabled, target.componentName)
    return findOtherScreenReaders(context).any {
      ComponentLists.normalize(it.componentName) == ComponentLists.normalize(target.componentName)
    }
  }

  internal fun externalRoots(service: TalkBackService): List<AccessibilityNodeInfo> {
    val result = mutableListOf<AccessibilityNodeInfo>()
    val myPkg = service.packageName
    service.windows?.forEach { win ->
      val root = win.root ?: return@forEach
      if (root.packageName?.toString() != myPkg) result.add(root)
    }
    if (result.isEmpty()) {
      service.rootInActiveWindow?.let { root ->
        if (root.packageName?.toString() != myPkg) result.add(root)
      }
    }
    return result
  }

  internal fun findTargetRow(
    root: AccessibilityNodeInfo,
    target: OtherReader,
  ): AccessibilityNodeInfo? {
    val keywords = targetKeywords(target)
    var fallback: AccessibilityNodeInfo? = null
    walk(root) { node ->
      val label = nodeLabel(node)
      if (label.isEmpty() || EXCLUDE_ROW_LABELS.any { label.contains(it) }) return@walk false
      if (keywords.none { label.contains(it) }) return@walk false
      if (
        label == "talkback" ||
          label == "google talkback" ||
          label == "samsung talkback" ||
          keywords.any { label == it }
      ) {
        fallback = node
        return@walk true
      }
      if (fallback == null && !label.contains("?") && label.length <= 48) fallback = node
      false
    }
    return fallback
  }

  internal fun findCategoryRow(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var match: AccessibilityNodeInfo? = null
    walk(root) { node ->
      val label = nodeLabel(node)
      if (label.isNotEmpty() && CATEGORY_LABELS.any { label == it || label.contains(it) }) {
        match = node
        return@walk true
      }
      false
    }
    return match
  }

  internal fun findCheckedToggle(
    root: AccessibilityNodeInfo,
    target: OtherReader,
  ): AccessibilityNodeInfo? {
    if (!matchesTarget(root, target)) return null
    val keywords = targetKeywords(target)
    var fallback: AccessibilityNodeInfo? = null
    var preferred: AccessibilityNodeInfo? = null
    walk(root) { node ->
      if (node.isCheckable && node.isChecked) {
        val label = nodeLabel(node)
        val parentLabel = node.parent?.let { combinedChildText(it) }.orEmpty()
        val combined = "$label $parentLabel"
        if (EXCLUDE_ROW_LABELS.any { combined.contains(it) }) return@walk false
        if (
          keywords.any { combined.contains(it) } || PRIMARY_TOGGLE_HINTS.any { combined.contains(it) }
        ) {
          preferred = node
          return@walk true
        }
        if (fallback == null) fallback = node
      }
      false
    }
    return preferred ?: fallback
  }

  internal fun findStopConfirmButton(
    root: AccessibilityNodeInfo,
    target: OtherReader,
  ): AccessibilityNodeInfo? {
    val looksLikeStopDialog =
      containsText(root, "dừng") ||
        containsText(root, "tắt") ||
        containsText(root, "stop") ||
        containsText(root, "turn off") ||
        matchesTarget(root, target)
    if (!looksLikeStopDialog) return null

    var button1: AccessibilityNodeInfo? = null
    var match: AccessibilityNodeInfo? = null
    walk(root) { node ->
      val cls = node.className?.toString().orEmpty()
      val isButton =
        node.isClickable && (cls.contains("Button") || node.viewIdResourceName == "android:id/button1")
      if (!isButton) return@walk false
      val label = nodeLabel(node)
      if (label.isEmpty() || DENY_LABELS.any { label == it || label.startsWith("$it ") }) {
        return@walk false
      }
      if (STOP_CONFIRM_LABELS.any { label == it || (it.length >= 3 && label.contains(it)) }) {
        match = node
        return@walk true
      }
      if (node.viewIdResourceName == "android:id/button1") button1 = node
      false
    }
    return match ?: button1
  }

  internal fun findLargestScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var best: AccessibilityNodeInfo? = null
    var bestArea = 0
    walk(root) { node ->
      if (node.isScrollable) {
        val a = area(node)
        if (a > bestArea) {
          bestArea = a
          best = node
        }
      }
      false
    }
    return best
  }

  internal fun nodeLabel(node: AccessibilityNodeInfo): String =
    (node.text?.toString() ?: node.contentDescription?.toString())
      .orEmpty()
      .trim()
      .lowercase(Locale.ROOT)

  internal fun area(node: AccessibilityNodeInfo): Int {
    val r = Rect()
    node.getBoundsInScreen(r)
    return r.width().coerceAtLeast(0) * r.height().coerceAtLeast(0)
  }

  private fun targetKeywords(target: OtherReader): List<String> =
    buildList {
      if (target.isTalkBack) {
        add("talkback")
      } else {
        val clean = target.label.trim().lowercase(Locale.ROOT)
        if (clean.length >= 2) add(clean)
      }
    }

  private fun matchesTarget(root: AccessibilityNodeInfo, target: OtherReader): Boolean =
    targetKeywords(target).any { containsText(root, it) }

  private fun combinedChildText(node: AccessibilityNodeInfo): String {
    val sb = StringBuilder()
    val count = node.childCount.coerceAtMost(8)
    for (i in 0 until count) {
      node.getChild(i)?.let { sb.append(' ').append(nodeLabel(it)) }
    }
    return sb.toString()
  }

  private fun containsText(root: AccessibilityNodeInfo, needle: String): Boolean {
    var found = false
    walk(root) { node ->
      if (nodeLabel(node).contains(needle)) {
        found = true
        return@walk true
      }
      false
    }
    return found
  }

  private fun walk(root: AccessibilityNodeInfo, visitor: (AccessibilityNodeInfo) -> Boolean) {
    val stack = ArrayDeque<AccessibilityNodeInfo>()
    stack.add(root)
    var visited = 0
    while (stack.isNotEmpty() && visited < 400) {
      val node = stack.removeLast()
      visited++
      if (visitor(node)) return
      for (i in node.childCount - 1 downTo 0) {
        node.getChild(i)?.let { stack.add(it) }
      }
    }
  }
}
