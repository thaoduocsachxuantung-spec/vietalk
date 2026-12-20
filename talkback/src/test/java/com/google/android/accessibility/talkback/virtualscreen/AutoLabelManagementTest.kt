/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License.
 */

package com.google.android.accessibility.talkback.virtualscreen

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Tests editing and deleting saved labels. */
@RunWith(RobolectricTestRunner::class)
class AutoLabelManagementTest {

  private val context: Context = RuntimeEnvironment.getApplication()
  private val pkg = "com.example.shop"
  private val hash = "00000000000000ff"
  private val key = "$pkg:$hash"

  @Before
  fun setUp() {
    IconLabelCache.clearMemoryCache()
  }

  private fun entry() = IconLabelCache.listEntries(context).firstOrNull { it.key == key }

  @Test
  fun savedLabelIsListedAsAutomatic() {
    IconLabelCache.putWithHash(context, pkg, hash, "Giỏ hàng")
    assertEquals("Giỏ hàng", entry()?.label)
    assertEquals(IconLabelCache.SOURCE_AUTO, entry()?.source)
  }

  @Test
  fun editedLabelIsKeptWhenRecognitionRunsAgain() {
    IconLabelCache.putWithHash(context, pkg, hash, "Giỏ hàng")
    assertTrue(IconLabelCache.updateLabel(context, key, "Mở giỏ hàng của tôi"))
    IconLabelCache.putWithHash(context, pkg, hash, "Khác")
    assertEquals("Mở giỏ hàng của tôi", entry()?.label)
    assertEquals(IconLabelCache.SOURCE_USER, entry()?.source)
  }

  @Test
  fun deletedLabelIsNotCreatedAgain() {
    IconLabelCache.putWithHash(context, pkg, hash, "Giỏ hàng")
    IconLabelCache.deleteEntry(context, key)
    assertEquals(null, entry())
    IconLabelCache.putWithHash(context, pkg, hash, "Giỏ hàng")
    assertEquals(null, entry())
  }

  @Test
  fun failureIsRememberedUntilALabelIsSaved() {
    val failPkg = "com.example.failing"
    val failHash = "0000000000000f0f"
    assertFalse(IconLabelCache.recentlyFailed(failPkg, failHash))
    IconLabelCache.markFailed(failPkg, failHash)
    assertTrue(IconLabelCache.recentlyFailed(failPkg, failHash))
    IconLabelCache.putWithHash(context, failPkg, failHash, "Chia sẻ")
    assertFalse(IconLabelCache.recentlyFailed(failPkg, failHash))
  }

  @Test
  fun purgeRemovesAutomaticLabelsOnceAndKeepsEditedOnes() {
    val purgePkg = "com.example.purge"
    val autoKey = "$purgePkg:00000000000000a1"
    val userKey = "$purgePkg:00000000000000a2"
    IconLabelCache.putWithHash(context, purgePkg, "00000000000000a1", "Tìm kiếm")
    IconLabelCache.putWithHash(context, purgePkg, "00000000000000a2", "Cài đặt")
    assertTrue(IconLabelCache.updateLabel(context, userKey, "Cài đặt của tôi"))
    IconLabelCache.purgeAutoEntriesOnce(context)
    val keys = IconLabelCache.listEntries(context).map { it.key }
    assertFalse(keys.contains(autoKey))
    assertTrue(keys.contains(userKey))
    // The purge runs only once: a label saved afterwards stays.
    IconLabelCache.putWithHash(context, purgePkg, "00000000000000a1", "Tìm kiếm")
    IconLabelCache.purgeAutoEntriesOnce(context)
    assertTrue(IconLabelCache.listEntries(context).map { it.key }.contains(autoKey))
  }

  @Test
  fun promotedFlagIsKeptWhenTheLabelIsRefreshed() {
    val promotePkg = "com.example.promote"
    val promoteHash = "00000000000000b1"
    IconLabelCache.putWithHash(context, promotePkg, promoteHash, "Giỏ hàng")
    assertFalse(IconLabelCache.isPromoted(context, promotePkg, promoteHash))
    IconLabelCache.markPromoted(context, promotePkg, promoteHash)
    assertTrue(IconLabelCache.isPromoted(context, promotePkg, promoteHash))
    IconLabelCache.putWithHash(context, promotePkg, promoteHash, "Giỏ hàng")
    assertTrue(IconLabelCache.isPromoted(context, promotePkg, promoteHash))
  }

  @Test
  fun listedEntryShowsThePromotedState() {
    val listPkg = "com.example.listed"
    IconLabelCache.putWithHash(context, listPkg, "00000000000000c1", "Thông báo")
    val before = IconLabelCache.listEntries(context).first { it.packageName == listPkg }
    assertFalse(before.promoted)
    IconLabelCache.markPromoted(context, listPkg, "00000000000000c1")
    val after = IconLabelCache.listEntries(context).first { it.packageName == listPkg }
    assertTrue(after.promoted)
  }

  @Test
  fun tooShortLabelIsRejectedOnEdit() {
    IconLabelCache.putWithHash(context, pkg, hash, "Giỏ hàng")
    assertFalse(IconLabelCache.updateLabel(context, key, "a"))
    assertEquals("Giỏ hàng", entry()?.label)
  }
}
