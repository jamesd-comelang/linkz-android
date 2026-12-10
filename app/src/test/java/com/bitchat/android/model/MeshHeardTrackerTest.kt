package com.bitchat.android.model

import com.bitchat.android.util.AppConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshHeardTrackerTest {

    private val timeoutMs = AppConstants.Mesh.STALE_PEER_TIMEOUT_MS

    @Test
    fun `record adds a peer on first mesh message`() {
        val tracker = MeshHeardTracker()
        assertEquals(setOf("peerA"), tracker.record("peerA", nowMs = 1_000L))
    }

    @Test
    fun `a second message from the same peer does not double-count`() {
        val tracker = MeshHeardTracker()
        tracker.record("peerA", nowMs = 1_000L)
        assertEquals(setOf("peerA"), tracker.record("peerA", nowMs = 2_000L))
    }

    @Test
    fun `distinct peers are counted separately`() {
        val tracker = MeshHeardTracker()
        tracker.record("peerA", nowMs = 1_000L)
        assertEquals(setOf("peerA", "peerB"), tracker.record("peerB", nowMs = 2_000L))
    }

    @Test
    fun `entries older than the stale-peer timeout expire on prune`() {
        val tracker = MeshHeardTracker()
        tracker.record("peerA", nowMs = 1_000L)
        tracker.record("peerB", nowMs = 1_000L + timeoutMs)
        // peerA is exactly at the timeout boundary at this instant, so it stays;
        // one millisecond later it is stale.
        assertEquals(setOf("peerA", "peerB"), tracker.prune(nowMs = 1_000L + timeoutMs))
        assertEquals(setOf("peerB"), tracker.prune(nowMs = 1_000L + timeoutMs + 1L))
    }

    @Test
    fun `a fresh message refreshes the peer so it does not expire`() {
        val tracker = MeshHeardTracker()
        tracker.record("peerA", nowMs = 1_000L)
        tracker.record("peerA", nowMs = 1_000L + timeoutMs)
        assertEquals(setOf("peerA"), tracker.prune(nowMs = 1_000L + timeoutMs + timeoutMs - 1L))
    }

    @Test
    fun `recording a peer also prunes stale entries`() {
        val tracker = MeshHeardTracker()
        tracker.record("peerA", nowMs = 1_000L)
        assertEquals(
            setOf("peerB"),
            tracker.record("peerB", nowMs = 1_000L + timeoutMs + 1L)
        )
    }

    @Test
    fun `blank peer IDs are ignored`() {
        val tracker = MeshHeardTracker()
        assertTrue(tracker.record("", nowMs = 1_000L).isEmpty())
        assertTrue(tracker.record("   ", nowMs = 1_000L).isEmpty())
    }

    @Test
    fun `prune without any records is empty`() {
        val tracker = MeshHeardTracker()
        assertTrue(tracker.prune(nowMs = 1_000L).isEmpty())
    }

    @Test
    fun `clear drops every heard entry`() {
        val tracker = MeshHeardTracker()
        tracker.record("peerA", nowMs = 1_000L)
        tracker.record("peerB", nowMs = 1_000L)
        tracker.clear()
        assertTrue(tracker.prune(nowMs = 1_000L).isEmpty())
    }
}
