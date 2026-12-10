package com.bitchat.android.services

import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.BitchatMessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Date

class IncomingMessageAdmissionTest {

    @Before
    fun clearHeardPeers() {
        // The heard set lives in the process-wide AppStateStore; reset it so
        // tests cannot leak peers into each other.
        AppStateStore.clearMeshHeardPeers()
    }

    private fun meshMessage(
        peerID: String,
        type: BitchatMessageType = BitchatMessageType.Message,
        channel: String? = null
    ) = BitchatMessage(
        sender = "peer-$peerID",
        content = "hello from $peerID",
        type = type,
        timestamp = Date(),
        senderPeerID = peerID,
        channel = channel
    )

    @Test
    fun `a plain text mesh message records the sender as heard`() {
        val admitted = IncomingMessageAdmission.admitToAppState(meshMessage("peerA"))
        assertTrue(admitted)
        assertEquals(setOf("peerA"), AppStateStore.getMeshHeardPeers())
    }

    @Test
    fun `a voice message on mesh does not record the sender as heard`() {
        val admitted = IncomingMessageAdmission.admitToAppState(
            meshMessage("peerB", type = BitchatMessageType.Audio)
        )
        assertTrue(admitted)
        assertTrue(AppStateStore.getMeshHeardPeers().isEmpty())
    }

    @Test
    fun `a file message on mesh does not record the sender as heard`() {
        val admitted = IncomingMessageAdmission.admitToAppState(
            meshMessage("peerC", type = BitchatMessageType.File)
        )
        assertTrue(admitted)
        assertTrue(AppStateStore.getMeshHeardPeers().isEmpty())
    }

    @Test
    fun `a channel message does not record the sender as heard`() {
        val admitted = IncomingMessageAdmission.admitToAppState(
            meshMessage("peerD", channel = "some-channel")
        )
        assertTrue(admitted)
        assertTrue(AppStateStore.getMeshHeardPeers().isEmpty())
    }
}
