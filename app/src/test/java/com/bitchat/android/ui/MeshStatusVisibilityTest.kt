package com.bitchat.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshStatusVisibilityTest {

    @Test
    fun `mesh count is hidden while Nostr relays are connected`() {
        assertFalse(showMeshPeopleCount(isMeshChannel = true, isNostrConnected = true))
    }

    @Test
    fun `mesh count is shown when Nostr is not connected`() {
        assertTrue(showMeshPeopleCount(isMeshChannel = true, isNostrConnected = false))
    }

    @Test
    fun `location channel count is unaffected by Nostr connection`() {
        assertTrue(showMeshPeopleCount(isMeshChannel = false, isNostrConnected = true))
        assertTrue(showMeshPeopleCount(isMeshChannel = false, isNostrConnected = false))
    }
}
