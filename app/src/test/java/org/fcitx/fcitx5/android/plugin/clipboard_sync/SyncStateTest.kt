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
}
