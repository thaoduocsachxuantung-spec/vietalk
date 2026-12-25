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
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.accessibility.talkback.Feedback
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.talkback.diagnostics.DiagnosticLogger
import com.google.android.accessibility.talkback.utils.BackgroundActivityLauncher
import com.google.android.accessibility.utils.Performance.EVENT_ID_UNTRACKED

/**
 * Unified chat interface for both "Trợ lý AI điều khiển" and "Mô tả màn hình", supporting:
 * - Separate Send Message (chat/plan) and Execute (run steps) buttons
 * - Saved prompts dropdown with Add / Edit / Delete
 * - Document / image attachment via system file picker
 */
class AiAssistantActivity : AppCompatActivity() {

  private lateinit var client: AiAssistantClient
  private lateinit var historyContainer: LinearLayout
  private lateinit var historyScroll: ScrollView
  private lateinit var attachBtn: Button
  private lateinit var inputBox: EditText
  private lateinit var sendBtn: Button
  private lateinit var executeBtn: Button
  private var autoSimpleEnabled: Boolean = true

  private val chatLines = ArrayList<String>()
  private var savedPrompts: List<AiSavedPrompt> = emptyList()
  private var attachedText: String? = null
  private var attachedImageBase64: String? = null
  private var attachedImageMime: String? = null
  private var attachedDisplayName: String? = null

  private val pickFile =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        loadAttachment(uri)
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    DiagnosticLogger.logEvent(
      this, "ai_assistant", "activity_created_describe_screen_${intent.getBooleanExtra(EXTRA_DESCRIBE_SCREEN, false)}")
    title = getString(R.string.title_ai_assistant)
    client = AiAssistantClient(this)
    buildUi()
    refreshPromptSpinner()

    if (intent.getBooleanExtra(EXTRA_DESCRIBE_SCREEN, false)) {
      sendScreenDescriptionPrompt()
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    // A menu action may bring an existing assistant task to the foreground. Keep the new
    // request flag so screen overview is not silently lost when the Activity is reused.
    setIntent(intent)
    val describeScreen = intent.getBooleanExtra(EXTRA_DESCRIBE_SCREEN, false)
    DiagnosticLogger.logEvent(
      this, "ai_assistant", "activity_reused_describe_screen_$describeScreen")
    if (describeScreen) {
      sendScreenDescriptionPrompt()
    }
  }

  private fun sendScreenDescriptionPrompt() {
    if (!::sendBtn.isInitialized || isFinishing || isDestroyed) return
    sendPromptText(getString(R.string.ai_assistant_describe_screen_prompt))
  }

  private fun buildUi() {
    val pad = (14 * resources.displayMetrics.density).toInt()
    val root =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
      }

    // Compact top bar: Saved prompts + Attachment
    val topBar =
      LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(
          Button(this@AiAssistantActivity).apply {
            text = getString(R.string.ai_assistant_saved_prompts_label)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showSavedPromptsDialog() }
          }
        )
        attachBtn =
          Button(this@AiAssistantActivity).apply {
            text = getString(R.string.ai_assistant_attach_file)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onAttachClicked() }
          }
        addView(attachBtn)
      }

    // Chat history: each message is its own TextView so TalkBack swipes between
    // question and answer independently like a normal chat interface.
    historyContainer =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 8, 0, 8)
        addView(createChatBubble(getString(R.string.ai_assistant_welcome)))
      }
    historyScroll =
      ScrollView(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        addView(historyContainer)
      }

    inputBox =
      EditText(this).apply {
        hint = getString(R.string.ai_assistant_input_hint)
        maxLines = 4
      }

    val buttonRow =
      LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        sendBtn =
          Button(this@AiAssistantActivity).apply {
            text = getString(R.string.ai_assistant_send)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
              val text = inputBox.text.toString().trim()
              if (text.isNotEmpty()) {
                inputBox.setText("")
                sendPromptText(text)
              }
            }
          }
        val hasPendingSteps = AiAssistantSession.pendingSteps.isNotEmpty()
        executeBtn =
          Button(this@AiAssistantActivity).apply {
            text = getString(R.string.ai_assistant_execute)
            isEnabled = hasPendingSteps
            visibility = if (hasPendingSteps) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { executePendingSteps() }
          }
        addView(sendBtn)
        addView(executeBtn)
      }

    root.addView(topBar)
    root.addView(historyScroll)
    root.addView(inputBox)
    root.addView(buttonRow)
    setContentView(root)
  }

  override fun onCreateOptionsMenu(menu: Menu): Boolean {
    menu
      .add(Menu.NONE, MENU_AUTO_SIMPLE, Menu.NONE, R.string.ai_assistant_auto_simple)
      .setCheckable(true)
      .isChecked = autoSimpleEnabled
    return true
  }

  override fun onOptionsItemSelected(item: MenuItem): Boolean {
    if (item.itemId == MENU_AUTO_SIMPLE) {
      autoSimpleEnabled = !autoSimpleEnabled
      item.isChecked = autoSimpleEnabled
      return true
    }
    return super.onOptionsItemSelected(item)
  }

  private fun refreshPromptSpinner() {
    savedPrompts = AiPromptStore.getAll(this)
  }

  private fun showSavedPromptsDialog() {
    refreshPromptSpinner()
    val titles = savedPrompts.map { it.title }.toTypedArray()
    val builder =
      AlertDialog.Builder(this)
        .setTitle(R.string.ai_assistant_saved_prompts_label)
        .setPositiveButton(R.string.ai_prompt_add) { _, _ -> showPromptEditorDialog(null) }
        .setNegativeButton(android.R.string.cancel, null)
    if (titles.isNotEmpty()) {
      builder.setItems(titles) { _, which ->
        val selected = savedPrompts[which]
        inputBox.setText(selected.prompt)
        inputBox.setSelection(inputBox.text.length)
      }
      builder.setNeutralButton(R.string.ai_prompt_edit) { _, _ -> showManagePromptsDialog() }
    }
    builder.show()
  }

  private fun showManagePromptsDialog() {
    refreshPromptSpinner()
    if (savedPrompts.isEmpty()) return
    val titles = savedPrompts.map { it.title }.toTypedArray()
    AlertDialog.Builder(this)
      .setTitle(R.string.ai_prompt_edit)
      .setItems(titles) { _, which ->
        val selected = savedPrompts[which]
        AlertDialog.Builder(this)
          .setTitle(selected.title)
          .setItems(
            arrayOf(
              getString(R.string.ai_prompt_use),
              getString(R.string.ai_prompt_edit),
              getString(R.string.ai_prompt_delete),
            )
          ) { _, action ->
            when (action) {
              0 -> {
                inputBox.setText(selected.prompt)
                inputBox.setSelection(inputBox.text.length)
              }
              1 -> showPromptEditorDialog(selected)
              2 -> {
                AiPromptStore.delete(this, selected.id)
                refreshPromptSpinner()
              }
            }
          }
          .setNegativeButton(android.R.string.cancel, null)
          .show()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun onAttachClicked() {
    if (attachedDisplayName == null) {
      pickFile.launch(arrayOf("image/*", "text/*", "application/json"))
      return
    }
    AlertDialog.Builder(this)
      .setTitle(getString(R.string.ai_assistant_attached_name, attachedDisplayName))
      .setItems(
        arrayOf(
          getString(R.string.ai_assistant_attach_file),
          getString(R.string.ai_assistant_clear_attachment),
        )
      ) { _, which ->
        if (which == 0) {
          pickFile.launch(arrayOf("image/*", "text/*", "application/json"))
        } else {
          clearAttachment()
        }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun showPromptEditorDialog(existing: AiSavedPrompt?) {
    val pad = (16 * resources.displayMetrics.density).toInt()
    val layout =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, 0)
      }
    val titleInput =
      EditText(this).apply {
        hint = getString(R.string.ai_prompt_title_hint)
        setText(existing?.title.orEmpty())
      }
    val bodyInput =
      EditText(this).apply {
        hint = getString(R.string.ai_prompt_body_hint)
        setText(existing?.prompt.orEmpty())
      }
    layout.addView(titleInput)
    layout.addView(bodyInput)

    AlertDialog.Builder(this)
      .setTitle(if (existing == null) R.string.ai_prompt_add else R.string.ai_prompt_edit)
      .setView(layout)
      .setPositiveButton(android.R.string.ok) { _, _ ->
        val t = titleInput.text.toString().trim()
        val b = bodyInput.text.toString().trim()
        if (t.isNotEmpty() && b.isNotEmpty()) {
          val item = existing?.copy(title = t, prompt = b) ?: AiSavedPrompt(title = t, prompt = b)
          AiPromptStore.save(this, item)
          refreshPromptSpinner()
        }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  private fun loadAttachment(uri: Uri) {
    val mime = contentResolver.getType(uri) ?: "text/plain"
    val name = queryDisplayName(uri) ?: "file"
    val bytes =
      try {
        contentResolver.openInputStream(uri)?.use { it.readBytes() }
      } catch (_: Exception) {
        null
      } ?: return

    clearAttachment()
    attachedDisplayName = name
    if (mime.startsWith("image/")) {
      attachedImageBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
      attachedImageMime = mime
    } else {
      attachedText = bytes.decodeToString()
    }
    attachBtn.text = getString(R.string.ai_assistant_attached_name, name)
  }

  private fun clearAttachment() {
    attachedText = null
    attachedImageBase64 = null
    attachedImageMime = null
    attachedDisplayName = null
    attachBtn.text = getString(R.string.ai_assistant_attach_file)
  }

  private fun queryDisplayName(uri: Uri): String? {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
      if (c.moveToFirst()) {
        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0) return c.getString(idx)
      }
    }
    return uri.lastPathSegment
  }

  private fun sendPromptText(userText: String) {
    appendChat(getString(R.string.ai_assistant_user_prefix, userText))
    sendBtn.isEnabled = false
    com.google.android.accessibility.talkback.TalkBackService.getInstance()
      ?.getFeedbackController()
      ?.playAuditory(R.raw.loading, EVENT_ID_UNTRACKED)
    try {
      client.ask(
        userMessage = userText,
        screenContext = AiAssistantSession.capturedScreenSummary,
        packageName = AiAssistantSession.capturedPackageName,
        attachedText = attachedText,
        attachedImageBase64 = attachedImageBase64,
        attachedImageMime = attachedImageMime,
        historyText = chatLines.joinToString("\n"),
      ) { result ->
        runOnUiThread {
          if (isFinishing || isDestroyed) return@runOnUiThread
          sendBtn.isEnabled = true
          result
            .onSuccess { plan ->
              val msg = buildString {
                append(plan.reply)
                if (plan.steps.isNotEmpty()) {
                  append("\n\n")
                  append(getString(R.string.ai_assistant_plan_header))
                  plan.steps.forEachIndexed { i, step ->
                    append("\n${i + 1}. ${step.action}")
                    if (step.target.isNotEmpty()) append(" → ${step.target}")
                    if (step.text.isNotEmpty()) append(" (\"${step.text}\")")
                  }
                }
              }
              appendChat(getString(R.string.ai_assistant_bot_prefix, msg))
              speakIfPossible(plan.reply)

              AiAssistantSession.pendingSteps = plan.steps
              val hasSteps = plan.steps.isNotEmpty()
              executeBtn.isEnabled = hasSteps
              executeBtn.visibility = if (hasSteps) View.VISIBLE else View.GONE

              if (
                autoSimpleEnabled &&
                  plan.isSimple &&
                  !plan.needsConfirmation &&
                  plan.steps.isNotEmpty() &&
                  plan.steps.none { AiAssistantExecutor.isSensitiveStep(it) }
              ) {
                executePendingSteps()
              }
            }
            .onFailure { err ->
              val errText = err.message ?: getString(R.string.translate_error)
              appendChat(getString(R.string.ai_assistant_bot_prefix, errText))
              speakIfPossible(errText)
            }
        }
      }
    } catch (error: Exception) {
      sendBtn.isEnabled = true
      val errorText = error.message ?: getString(R.string.translate_error)
      appendChat(getString(R.string.ai_assistant_bot_prefix, errorText))
      speakIfPossible(errorText)
    }
  }

  private fun executePendingSteps() {
    val steps = AiAssistantSession.pendingSteps
    if (steps.isEmpty()) return
    val service = AiAssistantSession.service() ?: return
    val pipeline = AiAssistantSession.pipeline() ?: return
    val focusMonitor = AiAssistantSession.focusMonitor()
    AiAssistantSession.pendingSteps = emptyList()
    executeBtn.isEnabled = false
    executeBtn.visibility = View.GONE
    finish()
    Handler(Looper.getMainLooper()).postDelayed(
      { AiAssistantExecutor.execute(service, pipeline, focusMonitor, steps) },
      450L,
    )
  }

  private fun createChatBubble(line: String): TextView {
    val vertPad = (10 * resources.displayMetrics.density).toInt()
    return TextView(this).apply {
      textSize = 15f
      setPadding(0, vertPad, 0, vertPad)
      text = line
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
      setTextIsSelectable(true)
    }
  }

  private fun appendChat(line: String) {
    if (chatLines.isEmpty()) {
      historyContainer.removeAllViews()
    }
    chatLines.add(line)
    historyContainer.addView(createChatBubble(line))
    historyScroll.post { historyScroll.fullScroll(View.FOCUS_DOWN) }
  }

  private fun speakIfPossible(text: String) {
    val pipeline = AiAssistantSession.pipeline() ?: return
    pipeline.returnFeedback(EVENT_ID_UNTRACKED, Feedback.requestedSpeech(text))
  }

  companion object {
    const val EXTRA_DESCRIBE_SCREEN = "extra_describe_screen"

    @JvmStatic
    fun launch(context: Context, describeScreen: Boolean) {
      val intent =
        Intent(context, AiAssistantActivity::class.java).apply {
          // Reuse an existing assistant task instead of stacking Activities on repeated menu use.
          // onNewIntent() handles a new screen-description request on the reused instance.
          addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
              Intent.FLAG_ACTIVITY_CLEAR_TOP or
              Intent.FLAG_ACTIVITY_SINGLE_TOP,
          )
          putExtra(EXTRA_DESCRIBE_SCREEN, describeScreen)
        }
      try {
        BackgroundActivityLauncher.startActivity(context, intent)
        DiagnosticLogger.logEvent(
          context, "ai_assistant", "launch_requested_describe_screen_$describeScreen")
      } catch (error: RuntimeException) {
        DiagnosticLogger.logWarning(
          context, "ai_assistant", "launch_failed_${error.javaClass.simpleName}")
        Log.e(TAG, "Unable to launch AI assistant Activity", error)
        AiAssistantSession.pipeline()?.returnFeedback(
          EVENT_ID_UNTRACKED,
          Feedback.requestedSpeech(context.getString(R.string.translate_error)),
        )
      }
    }

    private const val TAG = "AiAssistantActivity"
    private const val MENU_AUTO_SIMPLE = 1001
  }
}
