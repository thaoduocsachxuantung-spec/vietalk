/*
 * Copyright 2026 Backtalk contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at http://www.apache.org/licenses/LICENSE-2.0
 */

package com.google.android.accessibility.talkback.translate

import com.google.android.accessibility.talkback.R
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions

/**
 * Manages source-to-Vietnamese offline translation pairs. ML Kit stores language packs individually;
 * Vietnamese is shared by every pair, so it is removed only after no configured source pack remains.
 */
internal class OfflineTranslationManager {
  private val models = RemoteModelManager.getInstance()
  private val conditions = DownloadConditions.Builder().requireWifi().build()

  enum class Pair(val source: String, val label: Int) {
    CHINESE_TO_VIETNAMESE(TranslateLanguage.CHINESE, R.string.offline_translate_chinese_vietnamese),
    ENGLISH_TO_VIETNAMESE(TranslateLanguage.ENGLISH, R.string.offline_translate_english_vietnamese),
    JAPANESE_TO_VIETNAMESE(TranslateLanguage.JAPANESE, R.string.offline_translate_japanese_vietnamese),
    KOREAN_TO_VIETNAMESE(TranslateLanguage.KOREAN, R.string.offline_translate_korean_vietnamese),
  }

  private fun model(language: String) = TranslateRemoteModel.Builder(language).build()

  fun isPairReady(pair: Pair, callback: (Boolean) -> Unit) {
    models.getDownloadedModels(TranslateRemoteModel::class.java)
      .addOnSuccessListener { downloaded ->
        callback(downloaded.contains(model(pair.source)) &&
          downloaded.contains(model(TranslateLanguage.VIETNAMESE)))
      }
      .addOnFailureListener { callback(false) }
  }

  /** Both source and target language packs are downloaded; neither is assumed to be built in. */
  fun downloadPair(pair: Pair, callback: (Boolean) -> Unit) {
    val sourceModel = model(pair.source)
    val targetModel = model(TranslateLanguage.VIETNAMESE)
    models.download(sourceModel, conditions)
      .continueWithTask { sourceTask ->
        if (!sourceTask.isSuccessful) {
          throw sourceTask.exception ?: IllegalStateException("Source model download failed")
        }
        models.download(targetModel, conditions)
      }
      .addOnSuccessListener { callback(true) }
      .addOnFailureListener { callback(false) }
  }

  /**
   * Delete the selected source pack first. Keep Vietnamese while the other source pack remains,
   * because it is the shared target model for both configured translation pairs.
   */
  fun deletePair(pair: Pair, callback: (Boolean) -> Unit) {
    models.deleteDownloadedModel(model(pair.source))
      .addOnSuccessListener {
        models.getDownloadedModels(TranslateRemoteModel::class.java)
          .addOnSuccessListener { downloaded ->
            val anotherSourcePackRemains =
              Pair.values().any { candidate ->
                candidate != pair && downloaded.contains(model(candidate.source))
              }
            if (anotherSourcePackRemains) {
              callback(true)
            } else {
              models.deleteDownloadedModel(model(TranslateLanguage.VIETNAMESE))
                .addOnSuccessListener { callback(true) }
                .addOnFailureListener { callback(false) }
            }
          }
          .addOnFailureListener { callback(false) }
      }
      .addOnFailureListener { callback(false) }
  }

  /**
   * Uses offline translation only when the detected source is one of the two configured pairs and
   * both packs are already present. Otherwise the caller can continue its existing provider chain.
   */
  fun translateIfReady(text: String, targetLanguage: String, callback: (String?) -> Unit) {
    if (!(targetLanguage == "vi" || targetLanguage.startsWith("vi-")) || text.isBlank()) {
      callback(null)
      return
    }
    val identifier = LanguageIdentification.getClient()
    identifier.identifyLanguage(text)
      .addOnSuccessListener { languageTag ->
        identifier.close()
        val pair = pairForDetectedLanguage(languageTag)
        if (pair == null) {
          callback(null)
        } else {
          isPairReady(pair) { ready ->
            if (!ready) {
              callback(null)
            } else {
              val options = TranslatorOptions.Builder()
                .setSourceLanguage(pair.source)
                .setTargetLanguage(TranslateLanguage.VIETNAMESE)
                .build()
              val translator = Translation.getClient(options)
              translator.translate(text)
                .addOnSuccessListener { translated ->
                  translator.close()
                  callback(translated.takeIf { it.isNotBlank() })
                }
                .addOnFailureListener {
                  translator.close()
                  callback(null)
                }
            }
          }
        }
      }
      .addOnFailureListener {
        identifier.close()
        callback(null)
      }
  }

  internal companion object {
    /** Resolve ML Kit language identifiers, including regional variants, to supported pairs. */
    fun pairForDetectedLanguage(languageTag: String): Pair? =
      when {
        languageTag == "zh" || languageTag.startsWith("zh-") -> Pair.CHINESE_TO_VIETNAMESE
        languageTag == "en" || languageTag.startsWith("en-") -> Pair.ENGLISH_TO_VIETNAMESE
        languageTag == "ja" || languageTag.startsWith("ja-") -> Pair.JAPANESE_TO_VIETNAMESE
        languageTag == "ko" || languageTag.startsWith("ko-") -> Pair.KOREAN_TO_VIETNAMESE
        else -> null
      }
  }
}
