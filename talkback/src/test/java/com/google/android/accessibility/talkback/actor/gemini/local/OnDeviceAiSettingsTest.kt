/*
 * Copyright 2026 Backtalk contributors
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

package com.google.android.accessibility.talkback.actor.gemini.local

import com.google.android.accessibility.talkback.actor.gemini.local.OnDeviceAiSettings.Support
import com.google.android.accessibility.talkback.directtouch.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class OnDeviceAiSettingsTest {
  private val gib = 1024L * 1024L * 1024L
  private val arm64 = listOf("arm64-v8a", "armeabi-v7a")

  @Test
  fun everyCatalogModelHasCompleteUniqueCompatibilityMetadata() {
    val models = LocalModel.entries

    assertEquals(models.size, models.map { it.id }.toSet().size)
    assertEquals(models.size, models.map { it.localFileName }.toSet().size)
    models.forEach { model ->
      assertTrue(model.sizeBytes > 0)
      assertTrue(model.minTotalRamGib > 0)
      assertTrue(model.minAndroidApi >= 26)
      assertTrue(model.requiredAbis.isNotEmpty())
      assertTrue(model.requiredAbis.none { it.isBlank() })
      assertTrue(model.sha256.matches(Regex("[0-9a-fA-F]{64}")))
    }
  }

  @Test
  fun cloudIsTheDefaultProvider() {
    assertFalse(OnDeviceAiSettings.isOnDevice(FakeSharedPreferences()))
  }

  @Test
  fun providerModelAndGpuAreRemembered() {
    val prefs = FakeSharedPreferences()
    OnDeviceAiSettings.setOnDevice(prefs, true)
    OnDeviceAiSettings.setPreferredModel(prefs, LocalModel.E4B)
    OnDeviceAiSettings.setUseGpu(prefs, true)
    assertTrue(OnDeviceAiSettings.isOnDevice(prefs))
    assertEquals(LocalModel.E4B, OnDeviceAiSettings.preferredModel(prefs))
    assertTrue(OnDeviceAiSettings.useGpu(prefs))
    OnDeviceAiSettings.setOnDevice(prefs, false)
    assertFalse(OnDeviceAiSettings.isOnDevice(prefs))
  }

  @Test
  fun smallerModelIsTheDefault() {
    assertEquals(LocalModel.E2B, OnDeviceAiSettings.preferredModel(FakeSharedPreferences()))
  }

  @Test
  fun incompatibleModelsRemainVisibleInTheCatalogue() {
    val models = OnDeviceAiSettings.modelsFor(8 * gib) { false }
    assertTrue(LocalModel.E4B in models)
    assertTrue(models.any { it.id == "gemma4-12b" })
    assertEquals(LocalModel.entries, models)
  }

  @Test
  fun installedAndUninstalledModelsAreBothVisibleRegardlessOfRam() {
    val models = OnDeviceAiSettings.modelsFor(4 * gib) { it == LocalModel.E4B }
    assertTrue(LocalModel.E4B in models)
    assertTrue(LocalModel.E2B in models)
    assertEquals(LocalModel.entries, models)
  }

  @Test
  fun defaultIsE2bFromTwelveGig() {
    // A 12 GB phone reports about 10.9 GB.
    assertEquals(LocalModel.E2B, OnDeviceAiSettings.defaultModel((10.9 * gib).toLong()))
    assertEquals(
      LocalModel.E2B,
      OnDeviceAiSettings.preferredModel(FakeSharedPreferences(), 16 * gib),
    )
  }

  @Test
  fun defaultOnAnEightGigPhoneIsAFifthOfItsRamAtMost() {
    // An 8 GB phone, such as a Pixel 9a, reports about 7.4 GB.
    val ram = (7.4 * gib).toLong()
    val model = OnDeviceAiSettings.defaultModel(ram)
    assertNotEquals(LocalModel.E2B, model)
    assertTrue(OnDeviceAiSettings.fits(model, ram))
    assertTrue(model.sizeBytes <= ram / 5)
    val largest =
      LocalModel.entries
        .filter { OnDeviceAiSettings.fits(it, ram) && it.sizeBytes <= ram / 5 }
        .maxOf { it.sizeBytes }
    assertEquals(largest, model.sizeBytes)
  }

  @Test
  fun defaultOnSmallPhonesStillFits() {
    val model = OnDeviceAiSettings.defaultModel(4 * gib)
    assertTrue(OnDeviceAiSettings.fits(model, 4 * gib))
    assertTrue(model.sizeBytes <= 4 * gib / 5)
  }

  @Test
  fun theLargestModelNeedsASixteenGigPhone() {
    val gemma12b = LocalModel.entries.single { it.id == "gemma4-12b" }
    // A 12 GB phone reports about 10.9 GB, and was stopped by Android loading this model.
    assertEquals(
      Support.NOT_ENOUGH_RAM,
      OnDeviceAiSettings.support(gemma12b, (10.9 * gib).toLong(), arm64),
    )
    assertEquals(Support.OK, OnDeviceAiSettings.support(gemma12b, (14.8 * gib).toLong(), arm64))
  }

  @Test
  fun ramOverrideAllowsAnOtherwiseTooLargeModel() {
    val model = LocalModel.E4B
    val ram = 4 * gib

    assertEquals(
      Support.NOT_ENOUGH_RAM,
      OnDeviceAiSettings.support(model, ram, arm64),
    )
    assertEquals(
      Support.OK,
      OnDeviceAiSettings.support(model, ram, arm64, ignoreRamLimit = true),
    )
  }

  @Test
  fun ramOverrideDoesNotBypassCpuAndroidOrStorageRequirements() {
    val model = LocalModel.E4B

    assertEquals(
      Support.UNSUPPORTED_CPU,
      OnDeviceAiSettings.support(
        model,
        4 * gib,
        listOf("armeabi-v7a"),
        ignoreRamLimit = true,
      ),
    )
    assertEquals(
      Support.UNSUPPORTED_ANDROID,
      OnDeviceAiSettings.support(
        model,
        4 * gib,
        arm64,
        androidApi = 25,
        ignoreRamLimit = true,
      ),
    )
    assertEquals(
      Support.NOT_ENOUGH_STORAGE,
      OnDeviceAiSettings.support(
        model,
        4 * gib,
        arm64,
        availableStorageBytes = 1L,
        ignoreRamLimit = true,
      ),
    )
  }

  @Test
  fun aModelLoadsOnlyWhenTheFreeMemoryHoldsIt() {
    val model = 3 * gib
    assertTrue(OnDeviceAiSettings.hasFreeMemoryFor(model, 4 * gib, lowMemory = false))
    assertTrue(OnDeviceAiSettings.hasFreeMemoryFor(model, model, lowMemory = false))
    assertFalse(OnDeviceAiSettings.hasFreeMemoryFor(model, 2 * gib, lowMemory = false))
  }

  @Test
  fun aModelDoesNotLoadWhenAndroidIsLowOnMemory() {
    assertFalse(OnDeviceAiSettings.hasFreeMemoryFor(gib, 8 * gib, lowMemory = true))
  }

  @Test
  fun insufficientStorageHasItsOwnCompatibilityReason() {
    assertEquals(
      Support.NOT_ENOUGH_STORAGE,
      OnDeviceAiSettings.support(LocalModel.E2B, 12 * gib, arm64, LocalModel.E2B.sizeBytes),
    )
  }

  @Test
  fun resumedDownloadNeedsSpaceOnlyForTheRemainingBytes() {
    val model = LocalModel.E2B
    val remaining = model.sizeBytes / 4
    assertTrue(OnDeviceAiSettings.hasStorageFor(model, remaining + remaining / 10, remaining))
    assertFalse(OnDeviceAiSettings.hasStorageFor(model, remaining, remaining))
  }

  @Test
  fun olderAndroidHasItsOwnCompatibilityReason() {
    assertEquals(
      Support.UNSUPPORTED_ANDROID,
      OnDeviceAiSettings.support(LocalModel.E2B, 12 * gib, arm64, Long.MAX_VALUE, 25),
    )
    assertEquals(
      Support.OK,
      OnDeviceAiSettings.support(LocalModel.E2B, 12 * gib, arm64, Long.MAX_VALUE, 26),
    )
  }

  @Test
  fun a32BitPhoneIsUnsupported() {
    assertEquals(
      Support.UNSUPPORTED_CPU,
      OnDeviceAiSettings.support(LocalModel.E2B, 12 * gib, listOf("armeabi-v7a")),
    )
  }

  @Test
  fun anEightGigPhoneThatReportsLessRamStillRunsBothModels() {
    // An 8 GB phone reports about 7.3 GB to Android.
    val reported = (7.3 * gib).toLong()
    assertEquals(Support.OK, OnDeviceAiSettings.support(LocalModel.E2B, reported, arm64))
    assertEquals(Support.OK, OnDeviceAiSettings.support(LocalModel.E4B, reported, arm64))
  }

  @Test
  fun aFourGigPhoneIsTooSmall() {
    assertEquals(
      Support.NOT_ENOUGH_RAM,
      OnDeviceAiSettings.support(LocalModel.E2B, (3.7 * gib).toLong(), arm64),
    )
  }

  @Test
  fun aSixGigPhoneRunsTheSmallModelButNotTheLargeOne() {
    val reported = (5.5 * gib).toLong()
    assertEquals(Support.OK, OnDeviceAiSettings.support(LocalModel.E2B, reported, arm64))
    assertEquals(Support.NOT_ENOUGH_RAM, OnDeviceAiSettings.support(LocalModel.E4B, reported, arm64))
  }

  @Test
  fun timeoutDefaultsToThreeMinutesAndKeepsAValidChoice() {
    val prefs = FakeSharedPreferences()
    assertEquals(180, OnDeviceAiSettings.timeoutSeconds(prefs))
    OnDeviceAiSettings.setTimeoutSeconds(prefs, 300)
    assertEquals(300, OnDeviceAiSettings.timeoutSeconds(prefs))
  }

  @Test
  fun anUnknownTimeoutFallsBackToTheDefault() {
    val prefs = FakeSharedPreferences()
    OnDeviceAiSettings.setTimeoutSeconds(prefs, 7)
    assertEquals(180, OnDeviceAiSettings.timeoutSeconds(prefs))
  }

  @Test
  fun shortPromptsAreOffUntilTheUserTurnsThemOn() {
    val prefs = FakeSharedPreferences()
    assertFalse(OnDeviceAiSettings.shortPrompts(prefs))
    OnDeviceAiSettings.setShortPrompts(prefs, true)
    assertTrue(OnDeviceAiSettings.shortPrompts(prefs))
  }

  @Test
  fun downloadedModelsAreEnabledByDefaultAndCanBeDisabledIndividually() {
    val prefs = FakeSharedPreferences()
    assertTrue(OnDeviceAiSettings.isModelEnabled(prefs, LocalModel.E2B))
    assertTrue(OnDeviceAiSettings.isModelEnabled(prefs, LocalModel.E4B))

    OnDeviceAiSettings.setModelEnabled(prefs, LocalModel.E2B, false)

    assertFalse(OnDeviceAiSettings.isModelEnabled(prefs, LocalModel.E2B))
    assertTrue(OnDeviceAiSettings.isModelEnabled(prefs, LocalModel.E4B))

    OnDeviceAiSettings.setModelEnabled(prefs, LocalModel.E2B, true)
    assertTrue(OnDeviceAiSettings.isModelEnabled(prefs, LocalModel.E2B))
  }

  @Test
  fun visionModelsAreMappedToVisualTasksButNotTranslation() {
    val smallVision = LocalModel.fromId("smolvlm2-500m")!!
    val ocr = LocalModel.fromId("paddleocr-vl")!!

    assertTrue(smallVision.supports(LocalModelTask.IMAGE_DESCRIPTION))
    assertTrue(smallVision.supports(LocalModelTask.ICON_DESCRIPTION))
    assertFalse(smallVision.supports(LocalModelTask.TRANSLATION))
    assertFalse(ocr.supports(LocalModelTask.IMAGE_DESCRIPTION))
    assertFalse(ocr.supports(LocalModelTask.ICON_DESCRIPTION))
    assertFalse(ocr.supports(LocalModelTask.TRANSLATION))
  }

  @Test
  fun translationHasNoUnverifiedLocalModel() {
    assertTrue(LocalModel.entries.none { it.supports(LocalModelTask.TRANSLATION) })
  }

}
