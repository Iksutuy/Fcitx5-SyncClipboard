package org.fcitx.fcitx5.android.plugin.clipboard_sync

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.common.FcitxPluginService
import org.fcitx.fcitx5.android.common.ipc.FcitxRemoteConnection
import org.fcitx.fcitx5.android.common.ipc.IClipboardEntryTransformer
import org.fcitx.fcitx5.android.common.ipc.bindFcitxRemoteService
import org.fcitx.fcitx5.android.plugin.clipboard_sync.network.HashUtils
import org.fcitx.fcitx5.android.plugin.clipboard_sync.network.SyncClient
import org.fcitx.fcitx5.android.plugin.clipboard_sync.network.SyncProtocol

class MainService : FcitxPluginService() {

    companion object {
        private const val TAG = "FcitxClipboardSync"
        private const val REBIND_DELAY_MS = 5_000L
        private const val IDLE_DELAY_MS = 60_000L
        private const val MIN_INTERVAL_SECONDS = 1L
        private const val MAX_INTERVAL_SECONDS = 60L
    }

    private lateinit var prefs: SharedPreferences
    private var scope: CoroutineScope? = null
    private var syncJob: Job? = null
    private var connection: FcitxRemoteConnection? = null
    private var receiverRegistered = false
    private var prefsRegistered = false
    private var rebindScheduled = false
    private var connectionGeneration = 0L
    private val state = SyncState()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val cycleMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager by lazy { getSystemService(Context.POWER_SERVICE) as PowerManager }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (!prefs.getBoolean("background_sync", true)) {
                        Log.d(TAG, "Screen off with background sync disabled, stopping worker")
                        stopWorker()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    Log.d(TAG, "Screen on, ensuring sync worker")
                    wakeOrStartWorker()
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    Log.d(TAG, "Power save mode changed, waking worker")
                    wakeSignal.trySend(Unit)
                }
            }
        }
    }

    private val transformer = object : IClipboardEntryTransformer.Stub() {
        override fun getPriority(): Int = 100

        override fun transform(clipboardText: String): String {
            if (!prefs.getBoolean("quick_sync", true)) {
                return clipboardText
            }
            if (state.onLocalText(clipboardText)) {
                Log.d(TAG, "[Push] Detected local change (${clipboardText.length} chars)")
                wakeSignal.trySend(Unit)
            }
            return clipboardText
        }

        override fun getDescription(): String = "SyncClipboard"
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "MainService onCreate")
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
    }

    override fun start() {
        Log.d(TAG, "MainService start")
        val currentScope = scope
        if (currentScope == null || !currentScope.isActive) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            registerReceiver(screenReceiver, filter)
            receiverRegistered = true
        }
        if (!prefsRegistered) {
            prefs.registerOnSharedPreferenceChangeListener(prefListener)
            prefsRegistered = true
        }
        bindToFcitx()
        startWorker()
    }

    override fun stop() {
        Log.d(TAG, "MainService stop")
        stopWorker()
        scope?.cancel()
        scope = null
        connectionGeneration++

        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        if (prefsRegistered) {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            prefsRegistered = false
        }

        connection?.let { current ->
            runCatching {
                current.remoteService?.unregisterClipboardEntryTransformer(transformer)
            }
            runCatching { unbindService(current) }
        }
        connection = null
    }

    private fun bindToFcitx() {
        if (connection != null) {
            return
        }
        val generation = ++connectionGeneration
        val newConnection = bindFcitxRemoteService(
            BuildConfig.MAIN_APPLICATION_ID,
            onDisconnect = {
                if (generation == connectionGeneration) {
                    Log.w(TAG, "Disconnected from Fcitx; scheduling rebind")
                    val dead = connection
                    connection = null
                    if (dead != null) {
                        runCatching { unbindService(dead) }
                    }
                    scheduleRebind()
                }
            },
            onConnected = { service ->
                if (generation == connectionGeneration) {
                    Log.d(TAG, "Connected to Fcitx")
                    try {
                        service.registerClipboardEntryTransformer(transformer)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to register transformer", e)
                    }
                    startWorker()
                }
            }
        )
        connection = newConnection
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    private fun scheduleRebind() {
        if (rebindScheduled) {
            return
        }
        rebindScheduled = true
        mainHandler.postDelayed({
            rebindScheduled = false
            if (scope?.isActive == true && connection == null) {
                Log.d(TAG, "Rebinding Fcitx")
                bindToFcitx()
            }
        }, REBIND_DELAY_MS)
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        Log.d(TAG, "Preference changed: $key")
        when (key) {
            "server_address", "username", "password" -> {
                state.invalidateConfig(clearLastText = true)
                restartWorker()
            }
            "download_path" -> {
                state.invalidateConfig(clearLastText = false)
                restartWorker()
            }
            "quick_sync", "sync_interval", "background_sync" -> {
                restartWorker()
            }
        }
    }

    private fun canSyncNow(): Boolean {
        if (!prefs.getBoolean("quick_sync", true)) {
            return false
        }
        return prefs.getBoolean("background_sync", true) || powerManager.isInteractive
    }

    private fun currentIntervalMs(): Long {
        val configured = prefs.getString("sync_interval", "3")?.toLongOrNull() ?: 3L
        var seconds = configured.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)
        if (powerManager.isPowerSaveMode) {
            seconds = MAX_INTERVAL_SECONDS
        }
        return seconds * 1000L
    }

    private fun wakeOrStartWorker() {
        if (!canSyncNow()) {
            stopWorker()
            return
        }
        if (syncJob?.isActive == true) {
            wakeSignal.trySend(Unit)
        } else {
            startWorker()
        }
    }

    private fun restartWorker() {
        stopWorker()
        startWorker()
    }

    private fun startWorker() {
        if (!canSyncNow()) {
            return
        }
        if (syncJob?.isActive == true) {
            return
        }
        val currentScope = scope
        if (currentScope == null || !currentScope.isActive) {
            return
        }

        syncJob = currentScope.launch {
            Log.d(TAG, "[Sync] Worker started")
            while (isActive) {
                val delayMs: Long
                if (canSyncNow()) {
                    val success = try {
                        cycleMutex.withLock { runSyncCycle() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "[Sync] Cycle failed", e)
                        false
                    }
                    if (!isActive) {
                        break
                    }
                    if (success) {
                        state.noteSuccess()
                        delayMs = currentIntervalMs()
                    } else {
                        state.noteFailure()
                        delayMs = state.retryDelayMs(currentIntervalMs())
                    }
                } else {
                    delayMs = IDLE_DELAY_MS
                }

                Log.d(TAG, "[Sync] Next attempt in ${delayMs}ms")
                try {
                    withTimeoutOrNull(delayMs) { wakeSignal.receive() }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    private fun stopWorker() {
        syncJob?.cancel()
        syncJob = null
        state.bumpGeneration()
    }

    private suspend fun runSyncCycle(): Boolean {
        val generation = state.generation()
        val url = prefs.getString("server_address", "") ?: ""
        val user = prefs.getString("username", "") ?: ""
        val pass = prefs.getString("password", "") ?: ""
        if (url.isBlank()) {
            return true
        }

        val pending = state.pendingForUpload()
        if (pending != null) {
            try {
                Log.d(TAG, "[Push] Uploading pending local text (${pending.length} chars)")
                SyncClient.putClipboard(url, user, pass, pending)
                if (!state.uploadSucceededIfCurrent(generation, pending, HashUtils.sha256(pending))) {
                    Log.d(TAG, "[Push] Config changed during upload; discarding result")
                    return false
                }
                Log.d(TAG, "[Push] Success")
            } catch (e: Exception) {
                Log.e(TAG, "[Push] Failed, will retry", e)
                return false
            }
        }

        if (!state.canPull()) {
            return true
        }

        val downloadPath = prefs.getString("download_path", null)
        val downloadUri = downloadPath?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }

        try {
            val (partialData, newETag) = SyncClient.fetchClipboardJson(
                url, user, pass, state.lastEtag()
            )
            if (partialData == null) {
                if (!state.remoteUnchangedIfCurrent(generation, newETag)) {
                    Log.d(TAG, "[Pull] Config changed during pull; discarding result")
                    return false
                }
                Log.d(TAG, "[Pull] Not modified")
                return true
            }

            if (state.shouldSkipDownload(partialData.hash)) {
                if (!state.remoteSkippedIfCurrent(generation, partialData.hash, newETag)) {
                    return false
                }
                Log.d(TAG, "[Pull] Remote hash unchanged")
                return true
            }

            if (!SyncProtocol.isInlineText(partialData) && downloadUri == null) {
                Log.w(TAG, "[Pull] Remote ${partialData.type} requires a download directory; will retry after it is configured")
                if (!state.remoteSkippedIfCurrent(generation, partialData.hash, newETag)) {
                    return false
                }
                return true
            }

            val data = SyncClient.downloadDetails(this, url, user, pass, partialData, downloadUri)
            val remoteText = data.text
            val isInline = SyncProtocol.isInlineText(data)
            Log.d(TAG, "[Pull] type=${data.type}, hasData=${data.hasData}, dataName=${data.dataName}, textChars=${remoteText.length}")

            if (!isInline && !isUsableUri(remoteText)) {
                Log.w(TAG, "[Pull] Remote ${data.type} has no usable URI; not updating clipboard")
                if (!state.remoteSkippedIfCurrent(generation, data.hash, newETag)) {
                    return false
                }
                return true
            }

            if (data.type == "Text" && data.hasData && data.dataName.isNullOrEmpty()) {
                Log.w(
                    TAG,
                    "[Pull] Server returned a legacy broken Text profile (hasData=true, dataName=null); " +
                        "applying inline text. Remove the affected server history record and re-upload to repair PC clients."
                )
            }

            if (remoteText == state.remoteText()) {
                if (!state.remoteSkippedIfCurrent(generation, data.hash, newETag)) {
                    return false
                }
                Log.d(TAG, "[Pull] Remote content unchanged")
                return true
            }

            val applied = withContext(Dispatchers.Main) {
                state.applyRemoteIfCurrent(generation, remoteText, data.hash, newETag) {
                    when {
                        remoteText.isEmpty() -> true
                        isInline -> updateSystemClipboard(remoteText)
                        else -> updateSystemClipboardWithUri(Uri.parse(remoteText))
                    }
                }
            }
            if (!applied) {
                if (!state.isCurrent(generation)) {
                    Log.d(TAG, "[Pull] Config changed during pull; discarding remote apply")
                    return false
                }
                if (state.pendingForUpload() != null) {
                    Log.d(TAG, "[Pull] Local change arrived during pull; discarding remote apply")
                    return true
                }
                Log.e(TAG, "[Pull] Failed to write remote content to clipboard; will retry")
                return false
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "[Pull] Failed, will retry", e)
            return false
        }
    }

    private fun isUsableUri(value: String): Boolean {
        val scheme = Uri.parse(value).scheme
        return scheme == "content" || scheme == "file"
    }

    private fun updateSystemClipboard(text: String): Boolean {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("SyncClipboard", text)
            clipboard.setPrimaryClip(clip)
            Log.d(TAG, "[Pull] System clipboard updated (Text)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "[Pull] Failed to update system clipboard", e)
            return false
        }
    }

    private fun updateSystemClipboardWithUri(uri: Uri): Boolean {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newUri(contentResolver, "SyncClipboard", uri)
            clipboard.setPrimaryClip(clip)
            Log.d(TAG, "[Pull] System clipboard updated with URI: $uri")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "[Pull] Failed to update system clipboard with URI", e)
            return false
        }
    }
}
