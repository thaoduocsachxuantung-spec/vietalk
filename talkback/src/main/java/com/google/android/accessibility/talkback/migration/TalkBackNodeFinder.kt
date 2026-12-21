package com.google.android.accessibility.talkback.migration

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.talkback.TalkBackService

/** Multi-device UI node & component discovery helpers for [TalkBackSwitcher]. */
internal object TalkBackNodeFinder {
  private const val GOOGLE_TALKBACK_PKG = "com.google.android.marvin.talkback"
  private const val SAMSUNG_TALKBACK_PKG = "com.samsung.android.accessibility.talkback"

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

  private val ALLOW_LABELS =
    listOf(
      "cho phép",
      "đồng ý",
      "xác nhận",
      "bật",
      "sử dụng",
      "allow",
      "turn on",
      "confirm",
      "enable",
      "ok",
      "yes",
      "use",
    )

  private val DENY_LABELS =
    listOf(
      "hủy",
      "huỷ",
      "không",
      "từ chối",
      "dừng",
      "tắt",
      "đóng",
      "cancel",
      "deny",
      "stop",
      "turn off",
      "close",
      "no",
    )

  private val EXCLUDE_ROW_LABELS =
    listOf("vietalk", "backtalk", "chuyển sang", "switch to", "lối tắt", "shortcut")

  fun externalRoots(service: TalkBackService): List<AccessibilityNodeInfo> {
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

  fun findTalkBackRow(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var fallback: AccessibilityNodeInfo? = null
    walk(root) { node ->
      val label = nodeLabel(node)
      if (label.isEmpty() || !label.contains("talkback")) return@walk false
      if (EXCLUDE_ROW_LABELS.any { label.contains(it) }) return@walk false
      if (label == "talkback" || label == "google talkback" || label == "samsung talkback") {
        fallback = node
        return@walk true
      }
      if (fallback == null && !label.contains("?") && label.length <= 42) {
        fallback = node
      }
      false
    }
    return fallback
  }

  fun findCategoryRow(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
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

  fun findTalkBackToggle(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    if (!containsText(root, "talkback")) return null
    val isDetailScreen =
      containsText(root, "use talkback") ||
        containsText(root, "sử dụng talkback") ||
        containsText(root, "bật talkback") ||
        containsText(root, "turn on talkback")
    var uncheckedSwitch: AccessibilityNodeInfo? = null
    walk(root) { node ->
      val label = nodeLabel(node)
      if ((label.contains("use talkback") || label.contains("sử dụng talkback")) &&
        (!node.isCheckable || !node.isChecked)
      ) {
        uncheckedSwitch = node
        return@walk true
      }
      if (isDetailScreen && node.isCheckable && !node.isChecked) {
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("Switch") || cls.contains("Toggle") || cls.contains("CompoundButton")) {
          uncheckedSwitch = node
          return@walk true
        }
      }
      false
    }
    return uncheckedSwitch
  }

  fun findPositiveDialogButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    root.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()?.let { btn ->
      val label = nodeLabel(btn)
      if (btn.isEnabled && DENY_LABELS.none { label.contains(it) }) return btn
    }
    var match: AccessibilityNodeInfo? = null
    walk(root) { node ->
      if (!node.isClickable && !node.className?.toString().orEmpty().contains("Button")) {
        return@walk false
      }
      val label = nodeLabel(node)
      if (label.isEmpty() || label.length > 24) return@walk false
      if (DENY_LABELS.any { label.contains(it) }) return@walk false
      if (ALLOW_LABELS.any { label == it }) {
        match = node
        return@walk true
      }
      false
    }
    return match
  }

  fun findLargestScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    var best: AccessibilityNodeInfo? = null
    var bestArea = 0
    val bounds = Rect()
    walk(root) { node ->
      if (node.isScrollable) {
        node.getBoundsInScreen(bounds)
        val area = bounds.width().coerceAtLeast(0) * bounds.height().coerceAtLeast(0)
        if (area > bestArea) {
          bestArea = area
          best = node
        }
      }
      false
    }
    return best
  }

  fun containsText(root: AccessibilityNodeInfo, needle: String): Boolean {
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

  fun nodeLabel(node: AccessibilityNodeInfo?): String {
    if (node == null) return ""
    val text = node.text?.toString()?.trim().orEmpty()
    val desc = node.contentDescription?.toString()?.trim().orEmpty()
    return (if (text.isNotEmpty()) text else desc).lowercase()
  }

  fun clickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
    var cur: AccessibilityNodeInfo? = node
    var depth = 0
    while (cur != null && depth < 5) {
      if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
      cur = cur.parent
      depth++
    }
    return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
  }

  fun findSystemTalkBack(context: Context): String? {
    val am = context.getSystemService(AccessibilityManager::class.java) ?: return null
    val pm = context.packageManager
    val myPkg = context.packageName
    var bestGoogle: String? = null
    var bestSamsung: String? = null
    var bestOther: String? = null

    for (info in am.installedAccessibilityServiceList) {
      val si = info.resolveInfo?.serviceInfo ?: continue
      val pkg = si.packageName ?: continue
      if (pkg == myPkg || pkg == AppIdMove.OLD_PACKAGE) continue
      val cls = si.name ?: continue
      val comp = "$pkg/$cls"
      val label = info.resolveInfo.loadLabel(pm)?.toString()?.lowercase().orEmpty()
      if (label.contains("vietalk") || label.contains("backtalk")) continue

      if (pkg == GOOGLE_TALKBACK_PKG && cls.contains("TalkBackService")) {
        bestGoogle = comp
        break
      } else if (pkg == SAMSUNG_TALKBACK_PKG && cls.contains("TalkBackService")) {
        bestSamsung = comp
      } else if (bestOther == null && (cls.contains("TalkBackService") || label.contains("talkback"))) {
        bestOther = comp
      }
    }
    return bestGoogle ?: bestSamsung ?: bestOther
  }

  fun isServiceEnabled(context: Context, targetComponent: String): Boolean {
    val targetNorm = ComponentLists.normalize(targetComponent)
    val enabled =
      Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
      )
    if (ComponentLists.contains(enabled, targetNorm)) return true
    val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
    return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).any {
      val si = it.resolveInfo?.serviceInfo ?: return@any false
      ComponentLists.normalize("${si.packageName}/${si.name}") == targetNorm
    }
  }

  private fun walk(node: AccessibilityNodeInfo, visitor: (AccessibilityNodeInfo) -> Boolean): Boolean {
    if (visitor(node)) return true
    for (i in 0 until node.childCount) {
      val child = node.getChild(i) ?: continue
      if (walk(child, visitor)) return true
    }
    return false
  }
}
