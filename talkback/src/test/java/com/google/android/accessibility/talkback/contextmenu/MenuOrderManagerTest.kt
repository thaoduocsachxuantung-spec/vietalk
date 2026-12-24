package com.google.android.accessibility.talkback.contextmenu

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MenuOrderManagerTest {
  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    MenuOrderManager.resetOrder(context)
  }

  @Test
  fun freshInstallPlacesHiddenButtonsRightAboveVirtualScreen() {
    val keys = MenuOrderManager.getOrderedEntries(context).map { it.key }
    val hiddenIdx = keys.indexOf("hidden_buttons")
    val virtualIdx = keys.indexOf("virtual_screen")
    assertTrue(hiddenIdx >= 0)
    assertEquals(virtualIdx - 1, hiddenIdx)
  }
}
