package org.fcitx.fcitx5.android.plugin.clipboard_sync

/**
 * Serialises the decisions that keep local copies and remote pulls from overwriting
 * each other. All methods are synchronized because the Fcitx binder thread, the
 * worker coroutine and the preference listener all access the same service instance.
 */
class SyncState(
    private val nanoTime: () -> Long = { System.nanoTime() }
) {
    private var pendingUpload: String? = null
    private var lastRemoteText: String? = null
    private var lastAppliedRemoteText: String? = null
    private var echoDeadlineNanos: Long = 0
    private var lastRemoteHash: String = ""
    private var lastETag: String? = null
    private var consecutiveFailures: Int = 0
    private var generation: Long = 0

    @Synchronized
    fun onLocalText(text: String): Boolean {
        val now = nanoTime()
        val expectedEcho = lastAppliedRemoteText
        if (expectedEcho != null && text == expectedEcho && now <= echoDeadlineNanos) {
            // Fcitx transforms clipboard callbacks off the main thread, so the
            // echo of our own setPrimaryClip may arrive after a newer local copy.
            // Keep the expectation for the whole TTL so that delayed echo cannot
            // replace a newer pending upload.
            return false
        }
        if (expectedEcho != null && now > echoDeadlineNanos) {
            lastAppliedRemoteText = null
        }
        pendingUpload = text
        return true
    }

    @Synchronized
    fun pendingForUpload(): String? = pendingUpload

    @Synchronized
    fun uploadSucceeded(sent: String, hash: String) {
        uploadSucceededLocked(sent, hash)
    }

    @Synchronized
    fun uploadSucceededIfCurrent(expectedGeneration: Long, sent: String, hash: String): Boolean {
        if (expectedGeneration != generation) {
            return false
        }
        uploadSucceededLocked(sent, hash)
        return true
    }

    private fun uploadSucceededLocked(sent: String, hash: String) {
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
        remoteAppliedLocked(text, hash, etag)
    }

    @Synchronized
    fun remoteAppliedIfCurrent(
        expectedGeneration: Long,
        text: String,
        hash: String,
        etag: String?
    ): Boolean {
        if (expectedGeneration != generation) {
            return false
        }
        remoteAppliedLocked(text, hash, etag)
        return true
    }

    private fun remoteAppliedLocked(text: String, hash: String, etag: String?) {
        lastRemoteText = text
        lastAppliedRemoteText = text
        echoDeadlineNanos = nanoTime() + ECHO_TTL_NANOS
        if (hash.isNotEmpty()) {
            lastRemoteHash = hash
        }
        lastETag = etag
    }

    /**
     * Checks generation/pending state, runs the clipboard write, and only commits
     * the remote baseline if the write succeeded. The callback runs under this
     * state's monitor, so a local Fcitx callback cannot interleave between the
     * pending check and the commit.
     */
    @Synchronized
    fun applyRemoteIfCurrent(
        expectedGeneration: Long,
        text: String,
        hash: String,
        etag: String?,
        apply: () -> Boolean
    ): Boolean {
        if (expectedGeneration != generation || pendingUpload != null) {
            return false
        }
        if (!apply()) {
            return false
        }
        remoteAppliedLocked(text, hash, etag)
        return true
    }

    @Synchronized
    fun remoteSkipped(hash: String, etag: String?) {
        remoteSkippedLocked(hash, etag)
    }

    @Synchronized
    fun remoteSkippedIfCurrent(expectedGeneration: Long, hash: String, etag: String?): Boolean {
        if (expectedGeneration != generation) {
            return false
        }
        remoteSkippedLocked(hash, etag)
        return true
    }

    private fun remoteSkippedLocked(hash: String, etag: String?) {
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
    fun remoteUnchangedIfCurrent(expectedGeneration: Long, etag: String?): Boolean {
        if (expectedGeneration != generation) {
            return false
        }
        lastETag = etag
        return true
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
    fun generation(): Long = generation

    @Synchronized
    fun bumpGeneration() {
        generation++
    }

    @Synchronized
    fun isCurrent(expectedGeneration: Long): Boolean = expectedGeneration == generation

    @Synchronized
    fun invalidateRemote(clearLastText: Boolean = false) {
        invalidateRemoteLocked(clearLastText)
    }

    @Synchronized
    fun invalidateConfig(clearLastText: Boolean = false) {
        generation++
        invalidateRemoteLocked(clearLastText)
        consecutiveFailures = 0
    }

    private fun invalidateRemoteLocked(clearLastText: Boolean) {
        lastRemoteHash = ""
        lastETag = null
        if (clearLastText) {
            lastRemoteText = null
            lastAppliedRemoteText = null
            echoDeadlineNanos = 0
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
        const val MAX_BACKOFF_SHIFT = 6
        const val ECHO_TTL_NANOS = 2_000_000_000L
    }
}
