package org.fcitx.fcitx5.android.plugin.clipboard_sync

/**
 * Serialises the decisions that keep local copies and remote pulls from overwriting
 * each other. All methods are synchronized because the Fcitx binder thread, the
 * worker coroutine and the preference listener all access the same service instance.
 */
class SyncState {
    private var pendingUpload: String? = null
    private var lastRemoteText: String? = null
    private var lastRemoteHash: String = ""
    private var lastETag: String? = null
    private var consecutiveFailures: Int = 0

    @Synchronized
    fun onLocalText(text: String): Boolean {
        if (text == lastRemoteText) {
            return false
        }
        pendingUpload = text
        return true
    }

    @Synchronized
    fun pendingForUpload(): String? = pendingUpload

    @Synchronized
    fun uploadSucceeded(sent: String, hash: String) {
        if (pendingUpload == sent) {
            pendingUpload = null
        }
        lastRemoteText = sent
        lastRemoteHash = hash
        lastETag = null
        consecutiveFailures = 0
    }

    @Synchronized
    fun remoteApplied(text: String, hash: String, etag: String?) {
        lastRemoteText = text
        if (hash.isNotEmpty()) {
            lastRemoteHash = hash
        }
        lastETag = etag
    }

    @Synchronized
    fun remoteSkipped(hash: String, etag: String?) {
        if (hash.isNotEmpty()) {
            lastRemoteHash = hash
        }
        lastETag = etag
    }

    @Synchronized
    fun remoteUnchanged(etag: String?) {
        lastETag = etag
    }

    @Synchronized
    fun shouldSkipDownload(hash: String): Boolean =
        hash.isNotEmpty() && hash == lastRemoteHash

    @Synchronized
    fun remoteText(): String? = lastRemoteText

    @Synchronized
    fun lastEtag(): String? = lastETag

    @Synchronized
    fun canPull(): Boolean = pendingUpload == null

    @Synchronized
    fun invalidateRemote(clearLastText: Boolean = false) {
        lastRemoteHash = ""
        lastETag = null
        if (clearLastText) {
            lastRemoteText = null
        }
    }

    @Synchronized
    fun noteSuccess() {
        consecutiveFailures = 0
    }

    @Synchronized
    fun noteFailure() {
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(MAX_BACKOFF_SHIFT)
    }

    @Synchronized
    fun retryDelayMs(baseIntervalMs: Long): Long {
        val base = baseIntervalMs.coerceAtLeast(1L)
        if (consecutiveFailures == 0) {
            return base.coerceAtMost(MAX_BACKOFF_MS)
        }
        val multiplier = 1L shl consecutiveFailures
        return (base * multiplier).coerceAtMost(MAX_BACKOFF_MS)
    }

    private companion object {
        const val MAX_BACKOFF_MS = 60_000L
        const val MAX_BACKOFF_SHIFT = 5
    }
}
