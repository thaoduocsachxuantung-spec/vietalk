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

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import com.google.android.accessibility.talkback.R
import com.google.android.accessibility.utils.SharedPreferencesUtils
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * Owns the on-device model: its files, the download and import, and the running model. One
 * instance lives for the whole process, so a download carries on while the settings screen is
 * closed.
 */
class LocalModelManager private constructor(context: Context) {
  /** What the manager is doing now. */
  sealed interface State {
    data object Idle : State

    data class Downloading(val model: LocalModel, val bytes: Long, val bytesPerSecond: Long = 0) :
      State

    data object Importing : State

    data class Failed(val failure: ModelFiles.Failure) : State
  }

  private val appContext = context.applicationContext
  private val prefs = SharedPreferencesUtils.getSharedPreferences(appContext)
  private val main = Handler(Looper.getMainLooper())
  private val worker =
    Executors.newSingleThreadExecutor { Thread(it, "on-device-ai-model").apply { isDaemon = true } }
  private val listeners = CopyOnWriteArraySet<() -> Unit>()
  // How the download ends once the worker sees it: Idle when the user stopped it, Failed when
  // Android did. Null while it carries on.
  private val stopDownload = AtomicReference<State?>(null)
  // Closing a model waits for any answer in progress, so it happens on its own thread. Nothing that
  // runs on the main thread may take llmLock or wait for a model.
  private val closer =
    Executors.newSingleThreadExecutor { Thread(it, "on-device-ai-close").apply { isDaemon = true } }
  // Makes download/import/delete admission atomic. Without it, a delete can be queued after a
  // download's initial state check but before it publishes Downloading, and both can touch one file.
  private val operationLock = Any()
  private val llmLock = Any()
  // All task-specific performers share one model service and one loaded engine. This lock
  // serializes inference across image descriptions and icon recognition without blocking UI work.
  val inferenceLock = ReentrantLock(true)
  @Volatile private var llm: RemoteLocalLlm? = null
  private var llmKey: Triple<LocalModel, Boolean, Long>? = null
  // Blocks new requests for a model while its engine is being released for file deletion.
  @Volatile private var deletingModel: LocalModel? = null

  val store = LocalModelStore(File(appContext.filesDir, "models"))

  @Volatile
  var state: State = State.Idle
    private set

  fun addListener(listener: () -> Unit) {
    listeners.add(listener)
  }

  fun removeListener(listener: () -> Unit) {
    listeners.remove(listener)
  }

  /**
   * The enabled installed model that will answer. A disabled preferred model is skipped in favor
   * of another enabled installed model; disabling never deletes a model file.
   */
  fun activeModel(): LocalModel? {
    val installed =
      store.installedModels()
        .filter { OnDeviceAiSettings.isModelEnabled(prefs, it) }
        .filter { runtimeSupport(it) == OnDeviceAiSettings.Support.OK }
    return installed.firstOrNull { it.id == preferredModel().id } ?: installed.firstOrNull()
  }

  /** The model the user chose, or the best one for this phone when they have not chosen. */
  fun preferredModel(): LocalModel = OnDeviceAiSettings.preferredModel(prefs, totalRamBytes())

  /**
   * Installed, enabled models that support [task], ordered lightest-first.
   * Catalog metadata is shared by downloaded and imported models, so a successful install
   * immediately makes the model eligible for every task it actually supports.
   */
  fun modelsForTask(task: LocalModelTask): List<LocalModel> =
    store.installedModels()
      .asSequence()
      .filter { OnDeviceAiSettings.isModelEnabled(prefs, it) }
      .filter { it.supports(task) }
      .filter { runtimeSupport(it) == OnDeviceAiSettings.Support.OK }
      .sortedWith(compareBy<LocalModel> { it.sizeBytes }.thenBy { it.id })
      .toList()

  /** The smallest ready local model for this task, or null for the caller to use its API fallback. */
  fun modelForTask(task: LocalModelTask): LocalModel? {
    val models = modelsForTask(task)
    val wanted =
      when (task) {
        LocalModelTask.ICON_DESCRIPTION -> preferredIconModelId
        LocalModelTask.IMAGE_DESCRIPTION -> preferredImageModelId
        else -> null
      }
    if (wanted != null) {
      models.firstOrNull { it.id == wanted }?.let { return it }
    }
    return models.firstOrNull()
  }

  /**
   * The model chosen in the icon priority list for the icon request that is running now. Icon
   * requests run one at a time, so a single value is enough. Null means "the lightest model".
   */
  @Volatile var preferredIconModelId: String? = null

  /**
   * The model chosen in the image description priority list for the current image request. Null
   * means "the lightest model".
   */
  @Volatile var preferredImageModelId: String? = null

  /** The models to offer on this phone, or all of them when memory limits are ignored. */
  fun availableModels(): List<LocalModel> = LocalModel.entries

  fun isReady(): Boolean = activeModel() != null

  /** Re-evaluated on every screen refresh and immediately before download. */
  fun support(model: LocalModel): OnDeviceAiSettings.Support {
    val directory = store.file(model).parentFile
    if (directory == null || (!directory.exists() && !directory.mkdirs())) {
      return OnDeviceAiSettings.Support.NOT_ENOUGH_STORAGE
    }
    return OnDeviceAiSettings.support(
      model,
      totalRamBytes(),
      Build.SUPPORTED_ABIS.toList(),
      StatFs(directory.path).availableBytes,
      requiredDownloadBytes = (model.sizeBytes - store.partialBytes(model)).coerceAtLeast(0L),
      ignoreRamLimit = OnDeviceAiSettings.ignoreMemoryLimits(prefs),
    )
  }

  /** Runtime eligibility excludes free-storage checks: installed model files already exist. */
  fun runtimeSupport(model: LocalModel): OnDeviceAiSettings.Support =
    OnDeviceAiSettings.support(
      model,
      totalRamBytes(),
      Build.SUPPORTED_ABIS.toList(),
      Long.MAX_VALUE,
      ignoreRamLimit = OnDeviceAiSettings.ignoreMemoryLimits(prefs),
    )

  private fun totalRamBytes(): Long {
    val memory = ActivityManager.MemoryInfo()
    (appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
    return memory.totalMem
  }

  /**
   * The model that answers requests, created on first use. Call this from the worker thread, not
   * the main thread. A model that no longer matches the settings is closed before a replacement is used.
   */
  fun llm(): LocalLlm? {
    val model =
      activeModel()
        ?: run {
          // If the user disabled every installed model, release the previously selected engine
          // rather than leaving it resident in the isolated process.
          synchronized(llmLock) {
            val old = llm
            // Keep the old handle if release is not confirmed, so a later request can retry
            // closing it instead of creating a second engine beside a possibly resident one.
            if (old != null && !retireAndWait(old)) return null
            llm = null
            llmKey = null
          }
          return null
        }
    if (deletingModel == model) return null
    val memory = ActivityManager.MemoryInfo()
    (appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
    if (
      !OnDeviceAiSettings.ignoreMemoryLimits(prefs) &&
        (memory.lowMemory || memory.availMem < model.sizeBytes)
    ) {
      throw LocalLlmMemoryException(
        appContext.getString(R.string.on_device_ai_not_enough_memory, model.name)
      )
    }
    val gpu = OnDeviceAiSettings.useGpu(prefs)
    val file = store.file(model)
    val key = Triple(model, gpu, file.lastModified())
    synchronized(llmLock) {
      if (deletingModel == model) return null
      val current = llm
      if (current == null || llmKey != key) {
        if (current != null) {
          // Keep the current handle until close is confirmed. If close times out, a later request
          // must retry it rather than creating a second engine in the shared service.
          if (!retireAndWait(current)) return null
          llm = null
          llmKey = null
        }
        llm = RemoteLocalLlm(appContext, model, file, gpu)
        llmKey = key
      }
      return llm
    }
  }

  /**
   * Loads the lightest installed, enabled model that supports [task].
   * Returns null when no suitable local model is ready, allowing the caller to try its next provider.
   */
  fun llm(task: LocalModelTask): LocalLlm? =
    synchronized(llmLock) {
      // Read the global switch and task eligibility under the same lock as model replacement.
      // A settings change between an earlier eligibility check and this point must not start a
      // request with a model the user has just disabled.
      val model =
        if (OnDeviceAiSettings.isOnDevice(prefs)) modelForTask(task) else null
      if (model == null) {
        // A task with no compatible model must not leave an unrelated engine resident.
        val old = llm
        if (old != null && !retireAndWait(old)) return@synchronized null
        llm = null
        llmKey = null
        return@synchronized null
      }
      if (deletingModel != null) return@synchronized null

      // A model may have become unsafe to load since it was selected. Do not start inference
      // when Android reports low memory or insufficient immediately available RAM.
      val memory = ActivityManager.MemoryInfo()
      (appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
      if (
        !OnDeviceAiSettings.ignoreMemoryLimits(prefs) &&
          (memory.lowMemory || memory.availMem < model.sizeBytes)
      ) {
        throw LocalLlmMemoryException(
          appContext.getString(R.string.on_device_ai_not_enough_memory, model.name)
        )
      }

      val gpu = OnDeviceAiSettings.useGpu(prefs)
      val file = store.file(model)
      val key = Triple(model, gpu, file.lastModified())
      val current = llm
      if (current == null || llmKey != key) {
        if (current != null) {
          // Keep the current handle until close is confirmed. If close times out, a later request
          // must retry it rather than creating a second engine in the shared service.
          if (!retireAndWait(current)) return@synchronized null
          llm = null
          llmKey = null
        }
        llm = RemoteLocalLlm(appContext, model, file, gpu)
        llmKey = key
      }
      llm
    }

  /** The model that is loaded now, if any, without creating one. Never blocks. */
  fun currentLlm(): LocalLlm? = llm

  private fun releaseLlm(model: LocalModel): Future<Boolean> =
    synchronized(llmLock) {
      // Block new requests for this model until its file is safe to remove. Keep the current
      // handle published until the service confirms release, so a failed delete can retry safely.
      deletingModel = model
      val old = if (llmKey?.first == model) llm else null
      closer.submit<Boolean> {
        val oldReleased = old?.close() ?: true
        val targetReleased =
          RemoteLocalLlm(
              appContext,
              model,
              store.file(model),
              OnDeviceAiSettings.useGpu(prefs),
            )
            .close()
        val released = oldReleased && targetReleased
        if (released && old != null) {
          synchronized(llmLock) {
            if (llm === old) {
              llm = null
              llmKey = null
            }
          }
        }
        released
      }
    }

  private fun retire(old: RemoteLocalLlm): Future<Boolean> =
    closer.submit<Boolean> {
      old.close()
    }

  /** Waits for the service to release the previous engine before another one can be loaded. */
  private fun retireAndWait(old: RemoteLocalLlm): Boolean =
    try {
      retire(old).get(RELEASE_WAIT_SECONDS, TimeUnit.SECONDS)
    } catch (_: Exception) {
      false
    }

  fun startDownload(model: LocalModel) {
    val resumedFrom =
      synchronized(operationLock) {
        if (state is State.Downloading || state == State.Importing || deletingModel != null) {
          return
        }
        // Recheck all device requirements after the confirmation dialog; conditions may have
        // changed while the dialog was open or another app may have consumed storage.
        val compatibility = support(model)
        if (compatibility != OnDeviceAiSettings.Support.OK) {
          if (compatibility == OnDeviceAiSettings.Support.NOT_ENOUGH_STORAGE) {
            setState(State.Failed(ModelFiles.Failure.LOW_SPACE))
          }
          return
        }
        val needed = model.sizeBytes - store.partialBytes(model)
        store.file(model).parentFile?.mkdirs()
        val free = StatFs(store.file(model).parentFile!!.path).availableBytes
        if (free < needed + needed / 10) {
          setState(State.Failed(ModelFiles.Failure.LOW_SPACE))
          return
        }
        stopDownload.set(null)
        store.partialBytes(model).also { setState(State.Downloading(model, it)) }
      }
    try {
      ModelDownloadService.start(appContext)
    } catch (_: Exception) {
      // If Android refuses the foreground service, do not leave the manager stuck in Downloading.
      setState(State.Failed(ModelFiles.Failure.STORAGE))
      return
    }
    worker.execute {
      var lastReportTime = SystemClock.elapsedRealtime()
      var lastReportBytes = resumedFrom
      var speed = 0L
      val result =
        try {
          ModelDownloader()
            .download(
              model.url,
              store.file(model),
              model.sizeBytes,
              model.sha256,
              onProgress = { bytes ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastReportTime >= PROGRESS_INTERVAL_MS) {
                  speed =
                    DownloadProgress.smoothedSpeed(
                      speed,
                      bytes - lastReportBytes,
                      now - lastReportTime,
                    )
                  lastReportTime = now
                  lastReportBytes = bytes
                  setState(State.Downloading(model, bytes, speed))
                }
              },
              isCancelled = { stopDownload.get() != null },
            )
        } catch (_: Exception) {
          // File access, hashing, or platform errors must become a visible failure, not strand
          // the foreground download service in its ongoing state.
          ModelDownloader.Result.Failed(ModelFiles.Failure.STORAGE)
        }
      val finalResult =
        if (result == ModelDownloader.Result.Done && !retireLoadedModelAfterDownload(model)) {
          ModelDownloader.Result.Failed(ModelFiles.Failure.STORAGE)
        } else {
          result
        }
      setState(
        when (finalResult) {
          ModelDownloader.Result.Done -> State.Idle
          ModelDownloader.Result.Cancelled -> stopDownload.get() ?: State.Idle
          is ModelDownloader.Result.Failed -> State.Failed(finalResult.failure)
        }
      )
    }
  }

  /**
   * An update replaces the model file atomically. Once it is installed, wait for any inference
   * already in progress and release the old engine before the next request can reuse it.
   */
  private fun retireLoadedModelAfterDownload(model: LocalModel): Boolean {
    inferenceLock.lock()
    try {
      val old =
        synchronized(llmLock) {
          if (llmKey?.first == model) llm as? RemoteLocalLlm else null
        }
      if (old != null && !retireAndWait(old)) {
        // Force the next request to retry closing this exact engine before loading the new file.
        synchronized(llmLock) {
          if (llm === old) llmKey = null
        }
        return false
      }
      synchronized(llmLock) {
        if (old != null && llm === old) {
          llm = null
          llmKey = null
        }
      }
      return true
    } finally {
      inferenceLock.unlock()
    }
  }

  fun cancelDownload() {
    stopDownload.set(State.Idle)
  }

  /** Removes a partial download without touching a complete installed model. */
  fun discardPartial(model: LocalModel, onDone: (Boolean) -> Unit = {}) {
    val deleted =
      synchronized(operationLock) {
        if (state is State.Downloading || state == State.Importing || deletingModel != null) {
          false
        } else {
          store.deletePartial(model)
        }
      }
    if (deleted && state is State.Failed) setState(State.Idle) else setState(state)
    main.post { onDone(deleted) }
  }

  /**
   * Stops the download because Android ended its time, unless the user already stopped it. The
   * part on the phone stays, so the next start carries on from there.
   */
  fun pauseDownload() {
    stopDownload.compareAndSet(null, State.Failed(ModelFiles.Failure.TIME_LIMIT))
  }

  /**
   * Deletes an installed or partial model. The callback reports the actual result, not merely that
   * the asynchronous operation was queued.
   */
  fun delete(model: LocalModel, onDone: (Boolean) -> Unit = {}) {
    // Admission is atomic with download/import publication. The operation lock is never held
    // while waiting for inference or service shutdown.
    val modelInUse =
      synchronized(operationLock) {
        if (state is State.Downloading || state == State.Importing || deletingModel != null) {
          main.post { onDone(false) }
          return
        }
        synchronized(llmLock) {
          deletingModel = model
          // Only cancel an inference when it is using the model being deleted. A different model
          // may be serving another task through the same manager and must not be interrupted.
          if (llmKey?.first == model) llm else null
        }
      }
    worker.execute {
      var deleted = false
      var ownsInferenceLock = false
      try {
        // Stop an active request for this exact model, then wait for the shared inference slot.
        // Keeping the slot through release and file deletion prevents another task from loading
        // or running a replacement model while the old engine is being closed.
        modelInUse?.cancel()
        inferenceLock.lock()
        ownsInferenceLock = true
        // Never remove a model file until its service has acknowledged that the matching
        // LiteRT-LM engine is closed. The barrier also follows any earlier asynchronous close.
        val released = releaseLlm(model).get(RELEASE_WAIT_SECONDS, TimeUnit.SECONDS)
        if (!released) {
          setState(State.Failed(ModelFiles.Failure.STORAGE))
          return@execute
        }
        if (!store.delete(model)) {
          setState(State.Failed(ModelFiles.Failure.STORAGE))
          return@execute
        }
        // With no model left there is nothing to answer, so go back to the cloud.
        if (!isReady()) OnDeviceAiSettings.setOnDevice(prefs, false)
        deleted = true
        setState(State.Idle)
      } catch (_: Exception) {
        setState(State.Failed(ModelFiles.Failure.STORAGE))
      } finally {
        if (ownsInferenceLock) inferenceLock.unlock()
        synchronized(operationLock) {
          synchronized(llmLock) { deletingModel = null }
        }
        main.post { onDone(deleted) }
      }
    }
  }

  /** Installs a model file the user picked, and tells [onDone] which model it was, or null. */
  fun importFrom(uri: Uri, onDone: (LocalModel?) -> Unit) {
    synchronized(operationLock) {
      if (state is State.Downloading || state == State.Importing || deletingModel != null) {
        main.post { onDone(null) }
        return
      }
      setState(State.Importing)
    }
    worker.execute {
      val model =
        try {
          store.importUnknown {
            appContext.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open")
          }
        } catch (_: Exception) {
          // A document provider can revoke access or throw SecurityException after the picker
          // returns. Keep the manager out of Importing and always deliver the failure callback.
          null
        }
      setState(if (model == null) State.Failed(ModelFiles.Failure.HASH_MISMATCH) else State.Idle)
      main.post { onDone(model) }
    }
  }

  private fun setState(newState: State) {
    state = newState
    main.post { listeners.forEach { it() } }
  }

  companion object {
    private const val PROGRESS_INTERVAL_MS = 500L
    private const val RELEASE_WAIT_SECONDS = 65L

    @Volatile private var instance: LocalModelManager? = null

    fun get(context: Context): LocalModelManager =
      instance
        ?: synchronized(this) {
          instance ?: LocalModelManager(context).also { instance = it }
        }
  }
}
