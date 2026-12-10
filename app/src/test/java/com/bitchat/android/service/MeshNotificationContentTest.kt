package com.bitchat.android.service

import org.junit.Assert.assertEquals
import org.junit.Test

class MeshNotificationContentTest {

    private val plain = "Mesh running"
    private fun withPeers(count: Int) = "Mesh running — $count peers"

    @Test
    fun `Nostr connected omits the peer count even with heard peers`() {
        assertEquals(
            plain,
            meshNotificationContent(
                heardPeers = 3,
                isNostrConnected = true,
                plainText = plain,
                withPeersText = withPeers(3)
            )
        )
    }

    @Test
    fun `Nostr connected omits the peer count when nobody has pinged`() {
        assertEquals(
            plain,
            meshNotificationContent(
                heardPeers = 0,
                isNostrConnected = true,
                plainText = plain,
                withPeersText = withPeers(0)
            )
        )
    }

    @Test
    fun `Nostr disconnected shows the heard count`() {
        assertEquals(
            withPeers(2),
            meshNotificationContent(
                heardPeers = 2,
                isNostrConnected = false,
                plainText = plain,
                withPeersText = withPeers(2)
            )
        )
    }

    @Test
    fun `Nostr disconnected shows zero when nobody has pinged`() {
        assertEquals(
            withPeers(0),
            meshNotificationContent(
                heardPeers = 0,
                isNostrConnected = false,
                plainText = plain,
                withPeersText = withPeers(0)
            )
        )
    }
}
