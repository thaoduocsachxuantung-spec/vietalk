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
 * Manages the two requested offline translation pairs. ML Kit stores language packs individually;
 * Vietnamese is shared by both pairs, so deleting one pair removes only its source-language pack.
 */
internal class OfflineTranslationManager {
  private val models = RemoteModelManager.getInstance()
  private val conditions = DownloadConditions.Builder().requireWifi().build()

  enum class Pair(val source: String, val label: Int) {
    CHINESE_TO_VIETNAMESE(TranslateLanguage.CHINESE, R.string.offline_translate_chinese_vietnamese),
    ENGLISH_TO_VIETNAMESE(TranslateLanguage.ENGLISH, R.string.offline_translate_english_vietnamese),
  }

  fun isPairReady(pair: Pair, callback: (Boolean) -> Unit) {
    models.getDownloadedModels(TranslateRemoteModel::class.java)
      .addOnSuccessListener { downloaded ->
        val vietnameseModel = TranslateRemoteModel.Builder(TranslateLanguage.VIETNAMESE).build()
        val vietnameseReady = downloaded.contains(vietnameseModel)
        // English is built into ML Kit and must not be downloaded or deleted as a language pack.
        val sourceReady =
          pair == Pair.ENGLISH_TO_VIETNAMESE ||
            downloaded.contains(TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build())
        callback(vietnameseReady && sourceReady)
      }
      .addOnFailureListener { callback(false) }
  }

  /** Downloads only the packs that are not built into ML Kit; English itself is built in. */
  fun downloadPair(pair: Pair, callback: (Boolean) -> Unit) {
    val targetModel = TranslateRemoteModel.Builder(TranslateLanguage.VIETNAMESE).build()
    val downloadTarget = { models.download(targetModel, conditions) }
    if (pair == Pair.ENGLISH_TO_VIETNAMESE) {
      downloadTarget()
        .addOnSuccessListener { callback(true) }
        .addOnFailureListener { callback(false) }
      return
    }
    val sourceModel = TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
    models.download(sourceModel, conditions)
      .continueWithTask { task ->
        if (!task.isSuccessful) throw task.exception ?: IllegalStateException("Source model download failed")
        downloadTarget()
      }
      .addOnSuccessListener { callback(true) }
      .addOnFailureListener { callback(false) }
  }

  /**
   * Chinese-to-Vietnamese removes only its Chinese source pack because Vietnamese may be shared
   * with English-to-Vietnamese. English is built in; its only removable dependency is Vietnamese.
   * Do not remove that shared target pack while the Chinese pair is still installed.
   */
  fun deletePair(pair: Pair, callback: (Boolean) -> Unit) {
    val modelToDelete =
      if (pair == Pair.CHINESE_TO_VIETNAMESE) {
        TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
      } else {
        models.getDownloadedModels(TranslateRemoteModel::class.java)
          .addOnSuccessListener { downloaded ->
            val chineseModel = TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
            if (downloaded.contains(chineseModel)) {
              callback(false)
            } else {
              val vietnameseModel = TranslateRemoteModel.Builder(TranslateLanguage.VIETNAMESE).build()
              models.deleteDownloadedModel(vietnameseModel)
                .addOnSuccessListener { callback(true) }
                .addOnFailureListener { callback(false) }
            }
          }
          .addOnFailureListener { callback(false) }
        return
      }
    models.deleteDownloadedModel(modelToDelete)
      .addOnSuccessListener { callback(true) }
      .addOnFailureListener { callback(false) }
  }

  /**
   * Uses offline translation only when the detected source is one of the two configured pairs and
   * both packs are already present. Otherwise the caller can continue its existing provider chain.
   */
  fun translateIfReady(text: String, targetLanguage: String, callback: (String?) -> Unit) {
    if (targetLanguage != "vi" || text.isBlank()) {
      callback(null)
      return
    }
    val identifier = LanguageIdentification.getClient()
    identifier.identifyLanguage(text)
      .addOnSuccessListener { languageTag ->
        identifier.close()
        val pair = when {
          languageTag == "zh" || languageTag.startsWith("zh-") -> Pair.CHINESE_TO_VIETNAMESE
          languageTag == "en" || languageTag.startsWith("en-") -> Pair.ENGLISH_TO_VIETNAMESE
          else -> null
        }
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
}
