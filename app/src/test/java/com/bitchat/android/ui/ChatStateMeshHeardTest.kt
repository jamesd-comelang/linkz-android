package com.bitchat.android.ui

import com.bitchat.android.services.AppStateStore
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChatStateMeshHeardTest {

    private fun newState() = ChatState(scope = TestScope())

    @Before
    fun clearHeardPeers() {
        // The heard set lives in the process-wide AppStateStore, shared by
        // every ChatState; reset it so tests cannot leak peers into each other.
        AppStateStore.clearMeshHeardPeers()
    }

    @Test
    fun `recording a mesh ping adds the peer to the heard set`() {
        val state = newState()
        assertTrue(state.getMeshHeardPeersValue().isEmpty())
        AppStateStore.recordMeshHeard("peerA")
        assertEquals(setOf("peerA"), state.getMeshHeardPeersValue())
    }

    @Test
    fun `a BLE connect alone does not change the heard set`() {
        val state = newState()
        // No #mesh message has arrived: connecting a peer must not add it.
        state.setConnectedPeers(listOf("peerA", "peerB"))
        state.pruneMeshHeardPeers()
        assertTrue(state.getMeshHeardPeersValue().isEmpty())
        // And a peer update must never add to a non-empty heard set either.
        AppStateStore.recordMeshHeard("peerA")
        state.setConnectedPeers(listOf("peerA", "peerB", "peerC"))
        state.pruneMeshHeardPeers()
        assertEquals(setOf("peerA"), state.getMeshHeardPeersValue())
    }

    @Test
    fun `pruning a fresh heard set keeps every peer`() {
        val state = newState()
        AppStateStore.recordMeshHeard("peerA")
        AppStateStore.recordMeshHeard("peerB")
        state.pruneMeshHeardPeers()
        assertEquals(setOf("peerA", "peerB"), state.getMeshHeardPeersValue())
    }

    @Test
    fun `nostr connection state defaults to disconnected`() {
        val state = newState()
        assertEquals(false, state.getIsNostrConnectedValue())
        state.setIsNostrConnected(true)
        assertEquals(true, state.getIsNostrConnectedValue())
    }
}
