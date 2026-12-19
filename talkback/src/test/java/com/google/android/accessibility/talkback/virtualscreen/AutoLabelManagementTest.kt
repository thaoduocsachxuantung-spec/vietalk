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
  fun tooShortLabelIsRejectedOnEdit() {
    IconLabelCache.putWithHash(context, pkg, hash, "Giỏ hàng")
    assertFalse(IconLabelCache.updateLabel(context, key, "a"))
    assertEquals("Giỏ hàng", entry()?.label)
  }
}
