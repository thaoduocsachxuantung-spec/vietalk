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

package com.google.android.accessibility.talkback.aiassistant

import android.content.Context
import android.content.SharedPreferences
import com.google.android.accessibility.talkback.BuildConfig
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.actor.gemini.AiRequestController
import com.google.android.accessibility.talkback.actor.gemini.DataFieldUtils.GeminiResponse
import com.google.android.accessibility.talkback.actor.gemini.GeminiApiKey
import com.google.android.accessibility.talkback.actor.gemini.GeminiConfiguration
import com.google.android.accessibility.talkback.actor.gemini.GeminiFailure
import com.google.android.accessibility.talkback.actor.gemini.GeminiRestRequestPerformer.GeminiRestResponseCallback
import com.google.android.accessibility.talkback.actor.gemini.LocalGemmaRequestPerformer
import com.google.android.accessibility.talkback.actor.gemini.local.LocalModelTask
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/** Sends chat + screen context + optional image/text attachments to the configured AI backend. */
class AiAssistantClient(context: Context) {
  private val appContext = context.applicationContext
  private val prefs: SharedPreferences = SharedPreferencesUtils.getSharedPreferences(appContext)
  private val performer = LocalGemmaRequestPerformer(appContext)
  private val fastTextPerformer =
    LocalGemmaRequestPerformer(
      appContext,
      AiRequestController.policy(AiRequestController.Task.TRANSLATION_SEGMENT).timeoutMs,
      AiRequestController.policy(AiRequestController.Task.TRANSLATION_SEGMENT).maxBusyRetries,
      LocalModelTask.TRANSLATION,
    )

  fun ask(
    userMessage: String,
    screenContext: String,
    packageName: String,
    attachedText: String?,
    attachedImageBase64: String?,
    attachedImageMime: String?,
    historyText: String,
    onResult: (Result<AiPlanResponse>) -> Unit,
  ) {
    val resultDelivered = AtomicBoolean(false)
    fun deliver(result: Result<AiPlanResponse>) {
      if (resultDelivered.compareAndSet(false, true)) {
        onResult(result)
      }
    }

    try {
      val apiKey = GeminiApiKey.effectiveKey(prefs, BuildConfig.GEMINI_API_KEY)
      val isFastTextChat = attachedImageBase64.isNullOrBlank() && screenContext.isBlank()
      val activePerformer = if (isFastTextChat) fastTextPerformer else performer
      if (apiKey.isEmpty() && !activePerformer.isKeylessInitialized) {
        deliver(
          Result.failure(
            IllegalStateException(appContext.getString(R.string.translate_ai_not_configured))
          )
        )
        return
      }

      val model = GeminiConfiguration.getGeminiModel(appContext)
      val url = GEMINI_URL + model + GEMINI_URL_SUFFIX

      val prompt = buildString {
        appendLine("Bạn là Trợ lý AI thông minh và điều khiển điện thoại tích hợp trong trình đọc màn hình VieTalk.")
        appendLine("Hãy trả lời bằng tiếng Việt rõ ràng, tự nhiên và thân thiện với người khiếm thị.")
        appendLine("Nếu người dùng hỏi thông tin, trò chuyện, tra cứu kiến thức hoặc nhờ mô tả/phân tích, hãy trả lời đầy đủ, chính xác trong 'reply' và để 'steps' rỗng [].")
        appendLine("Nếu người dùng yêu cầu thao tác trên điện thoại, hãy lập kế hoạch ngắn gọn thành các bước trong 'steps'.")
        appendLine("QUY TẮC NHẠY CẢM: Đánh dấu 'sensitive': true và 'needsConfirmation': true nếu bước có liên quan đến: (1) tài chính/thanh toán/chuyển khoản/mua hàng, (2) xóa dữ liệu/gỡ cài đặt/đăng xuất, (3) gửi tin nhắn/email/đăng bài/gọi điện, (4) mật khẩu/PIN/quyền hệ thống nhạy cảm, (5) thiếu thông tin hoặc mơ hồ.")
        appendLine("Đặt 'isSimple': true CHỈ KHI có 1-2 bước rõ ràng và KHÔNG nhạy cảm.")
        appendLine("Trả về ĐÚNG 1 JSON object theo mẫu:")
        appendLine("""{"reply":"...","needsConfirmation":false,"confirmationReason":"","isSimple":false,"steps":[{"action":"click|long_click|set_text|scroll_forward|scroll_backward|back|home|speak","target":"nhãn nút","text":"nội dung nhập/đọc","sensitive":false}]}""")
        appendLine()
        if (packageName.isNotEmpty()) appendLine("Ứng dụng đang mở: $packageName")
        if (screenContext.isNotEmpty()) {
          appendLine("Các phần tử trên màn hình:")
          appendLine(screenContext)
        }
        if (!attachedText.isNullOrBlank()) {
          appendLine("Tài liệu đính kèm:")
          appendLine(attachedText.take(8000))
        }
        if (historyText.isNotBlank()) {
          appendLine("Lịch sử trao đổi gần đây:")
          appendLine(historyText.takeLast(3000))
        }
        appendLine("Yêu cầu hiện tại của người dùng: $userMessage")
      }

      val parts = JSONArray().put(JSONObject().put("text", prompt))
      if (!attachedImageBase64.isNullOrBlank()) {
        parts.put(
          JSONObject()
            .put(
              "inline_data",
              JSONObject()
                .put("mime_type", attachedImageMime ?: "image/jpeg")
                .put("data", attachedImageBase64),
            )
        )
      }

      val postData =
        JSONObject().apply {
          put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        }

      try {
        activePerformer.performRequest(
          url,
          apiKey,
          postData,
          object : GeminiRestResponseCallback {
            override fun onResponse(response: GeminiResponse) {
              try {
                val raw = response.text()?.trim().orEmpty()
                if (raw.isEmpty()) {
                  deliver(
                    Result.failure(
                      IllegalStateException(appContext.getString(R.string.ai_assistant_empty_reply))
                    )
                  )
                } else {
                  val parsed = parsePlanResponse(raw)
                  val modelLabel = response.modelName()?.trim().orEmpty()
                  val withModel =
                    if (modelLabel.isNotEmpty()) {
                      parsed.copy(reply = "${parsed.reply.trimEnd()}\n[$modelLabel]")
                    } else {
                      parsed
                    }
                  deliver(Result.success(withModel))
                }
              } catch (error: Exception) {
                deliver(Result.failure(error))
              }
            }

            override fun onFailure(failure: GeminiFailure) {
              try {
                val msg =
                  if (failure.kind == GeminiFailure.Kind.BUSY || failure.statusCode == 429) {
                    appContext.getString(R.string.ai_assistant_quota_exceeded)
                  } else {
                    failure.userMessage(appContext)
                  }
                deliver(Result.failure(IllegalStateException(msg)))
              } catch (error: Exception) {
                deliver(Result.failure(error))
              }
            }

            override fun onCancelled() {
              deliver(Result.failure(CancellationException("Yêu cầu AI đã bị hủy")))
            }
          },
        )
      } catch (error: Exception) {
        deliver(Result.failure(error))
      }
    } catch (error: Exception) {
      deliver(Result.failure(error))
    }
  }

  private fun parsePlanResponse(raw: String): AiPlanResponse {
    val cleaned =
      raw
        .removePrefix("```json")
        .removePrefix("```")
        .removeSuffix("```")
        .trim()
    val start = cleaned.indexOf('{')
    val end = cleaned.lastIndexOf('}')
    if (start < 0 || end <= start) {
      return AiPlanResponse(reply = raw)
    }
    return try {
      val json = JSONObject(cleaned.substring(start, end + 1))
      val stepsArr = json.optJSONArray("steps")
      val steps = ArrayList<AiActionStep>()
      if (stepsArr != null) {
        for (i in 0 until stepsArr.length()) {
          val s = stepsArr.optJSONObject(i) ?: continue
          steps.add(
            AiActionStep(
              action = s.optString("action", "").trim(),
              target = s.optString("target", "").trim(),
              text = s.optString("text", ""),
              sensitive = s.optBoolean("sensitive", false),
            )
          )
        }
      }
      AiPlanResponse(
        reply = json.optString("reply", raw).ifEmpty { raw },
        needsConfirmation = json.optBoolean("needsConfirmation", false),
        confirmationReason = json.optString("confirmationReason", ""),
        isSimple = json.optBoolean("isSimple", false),
        steps = steps,
      )
    } catch (_: Exception) {
      AiPlanResponse(reply = raw)
    }
  }

  companion object {
    private const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val GEMINI_URL_SUFFIX = ":generateContent"
  }
}
