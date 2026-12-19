package org.fcitx.fcitx5.android.plugin.clipboard_sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncStateTest {
    @Test
    fun ignoresEchoOfAppliedRemoteText() {
        val state = SyncState()
        state.remoteApplied("remote", "H1", "etag")
        assertFalse(state.onLocalText("remote"))
        assertNull(state.pendingForUpload())
    }

    @Test
    fun latestLocalTextReplacesOlderPendingText() {
        val state = SyncState()
        assertTrue(state.onLocalText("A"))
        assertTrue(state.onLocalText("B"))
        assertEquals("B", state.pendingForUpload())
        assertFalse(state.canPull())
    }

    @Test
    fun uploadSuccessClearsOnlyMatchingPendingText() {
        val state = SyncState()
        state.onLocalText("A")
        state.onLocalText("B")
        state.uploadSucceeded("A", "HASH_A")
        assertEquals("B", state.pendingForUpload())
        state.uploadSucceeded("B", "HASH_B")
        assertNull(state.pendingForUpload())
        assertTrue(state.canPull())
        assertEquals("B", state.remoteText())
    }

    @Test
    fun retryDelayGrowsAndCapsAtSixtySeconds() {
        val state = SyncState()
        assertEquals(3000L, state.retryDelayMs(3000L))
        state.noteFailure()
        assertEquals(6000L, state.retryDelayMs(3000L))
        state.noteFailure()
        assertEquals(12000L, state.retryDelayMs(3000L))
        repeat(10) { state.noteFailure() }
        assertEquals(60000L, state.retryDelayMs(3000L))
        state.noteSuccess()
        assertEquals(3000L, state.retryDelayMs(3000L))
    }

    @Test
    fun invalidateRemoteForcesNextDownloadButKeepsPendingUpload() {
        val state = SyncState()
        state.remoteApplied("remote", "H1", "etag")
        state.onLocalText("local")
        state.invalidateRemote()
        assertFalse(state.shouldSkipDownload("H1"))
        assertNull(state.lastEtag())
        assertEquals("local", state.pendingForUpload())
        assertEquals("remote", state.remoteText())
    }

    @Test
    fun failureThenSuccessResetsBackoff() {
        val state = SyncState()
        state.noteFailure()
        state.noteFailure()
        assertEquals(12000L, state.retryDelayMs(3000L))
        state.noteSuccess()
        assertEquals(3000L, state.retryDelayMs(3000L))
        assertTrue(state.canPull())
    }

    @Test
    fun retryDelayCapsAtSixtySecondsEvenForOneSecondBase() {
        val state = SyncState()
        repeat(10) { state.noteFailure() }
        assertEquals(60000L, state.retryDelayMs(1000L))
    }

    @Test
    fun echoIsIgnoredWithinTtlThenLaterSameTextUploads() {
        var now = 0L
        val state = SyncState { now }
        state.remoteApplied("R", "H", "etag")
        now += 100_000_000L
        assertFalse(state.onLocalText("R"))
        now += 2_000_000_001L
        assertTrue(state.onLocalText("R"))
        assertEquals("R", state.pendingForUpload())
    }

    @Test
    fun copySameAsUploadedTextIsNotIgnored() {
        val state = SyncState()
        state.uploadSucceeded("B", "H")
        assertTrue(state.onLocalText("B"))
        assertEquals("B", state.pendingForUpload())
    }

    @Test
    fun delayedEchoDoesNotOverwriteNewerPendingUpload() {
        var now = 0L
        val state = SyncState { now }
        state.remoteApplied("R", "H", "etag")
        now += 100_000_000L
        assertTrue(state.onLocalText("B"))
        now += 100_000_000L
        assertFalse(state.onLocalText("R"))
        assertEquals("B", state.pendingForUpload())
    }

    @Test
    fun copySameAsRemoteAfterEchoWindowIsNotIgnored() {
        var now = 0L
        val state = SyncState { now }
        state.remoteApplied("R", "H", "etag")
        assertTrue(state.onLocalText("B"))
        now += 2_000_000_001L
        assertTrue(state.onLocalText("R"))
        assertEquals("R", state.pendingForUpload())
    }

    @Test
    fun applyRemoteIsRejectedWhenPendingUploadExists() {
        val state = SyncState()
        state.onLocalText("B")
        var wroteClipboard = false
        val applied = state.applyRemoteIfCurrent(state.generation(), "R", "H", "etag") {
            wroteClipboard = true
            true
        }
        assertFalse(applied)
        assertFalse(wroteClipboard)
        assertEquals("B", state.pendingForUpload())
        assertNull(state.remoteText())
    }

    @Test
    fun applyRemoteDoesNotCommitWhenClipboardWriteFails() {
        val state = SyncState()
        val applied = state.applyRemoteIfCurrent(state.generation(), "R", "H", "etag") { false }
        assertFalse(applied)
        assertNull(state.remoteText())
        assertNull(state.lastEtag())
    }

    @Test
    fun staleGenerationCannotApplyRemoteOrUpload() {
        val state = SyncState()
        val generation = state.generation()
        state.onLocalText("B")
        state.bumpGeneration()
        assertFalse(state.applyRemoteIfCurrent(generation, "R", "H", "etag") { true })
        assertFalse(state.uploadSucceededIfCurrent(generation, "B", "H"))
        assertEquals("B", state.pendingForUpload())
    }

    @Test
    fun invalidateConfigClearsBaselineAndAppliedText() {
        val state = SyncState()
        state.remoteApplied("R", "H", "etag")
        state.invalidateConfig(clearLastText = true)
        assertNull(state.remoteText())
        assertFalse(state.shouldSkipDownload("H"))
        assertNull(state.lastEtag())
    }
}
