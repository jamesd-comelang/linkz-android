package com.bitchat.android.nostr

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GROUP_MESSAGE_MARKER
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupMessagePayload
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRole
import com.bitchat.android.services.GroupKeyManager
import java.util.Date
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for GroupMessageHandler: the kind-1001 broadcast
 * receive path. Real AES-GCM sealing and real Schnorr signing run here;
 * the handler must deliver exactly the valid messages and drop everything
 * else, fail-closed.
 *
 * Synthetic identities only: generated Nostr keypairs and fake Noise keys,
 * never real user data.
 */
@RunWith(RobolectricTestRunner::class)
class GroupMessageHandlerTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var keyManager: GroupKeyManager
    private lateinit var handler: GroupMessageHandler
    private val delivered = mutableListOf<BitchatMessage>()

    private val senderNoise = "e".repeat(64)
    private lateinit var senderIdentity: NostrIdentity
    private val keyBytes = ByteArray(32) { 3 }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        try {
            GroupKeyManager::class.java.getDeclaredField("INSTANCE")
                .apply { isAccessible = true }.set(null, null)
        } catch (_: Exception) {
        }
        keyManager = GroupKeyManager.getInstance(context)
        senderIdentity = NostrIdentity.generate()
        delivered.clear()
        handler = GroupMessageHandler(
            keyManager = keyManager,
            scope = testScope,
            deliverMessage = { delivered += it }
        )
    }

    private fun buildGroup(): GroupRecord {
        val ownNoise = keyManager.ownNoiseKeyHex()!!
        val ownNostr = keyManager.ownNostrPubkeyHex()!!
        val ownSigning = keyManager.ownSigningKeyHex()!!
        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "Test Group",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = listOf(
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(senderNoise, senderIdentity.publicKeyHex, "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        keyManager.storeKeyVersion(record.groupId, 1, keyBytes, 1L)
        keyManager.saveRecord(record)
        return record
    }

    private fun sealMessage(
        groupId: String,
        senderNoiseKeyHex: String,
        sequence: Long,
        content: String,
        keyVersion: Int = 1,
        marker: Byte = GROUP_MESSAGE_MARKER
    ): ByteArray {
        val message = BitchatMessage(
            sender = "Bob",
            content = content,
            timestamp = Date(1000L),
            isPrivate = true,
            senderPeerID = "sender-peer"
        )
        val payload = GroupMessagePayload.encode(sequence, message.toBinaryPayload()!!)!!
        return GroupChat.sealEnvelope(
            marker, keyBytes, GroupChat.freshNonce(), groupId, senderNoiseKeyHex, keyVersion, payload
        )!!
    }

    private fun buildEvent(
        identity: NostrIdentity,
        groupId: String,
        wireBytes: ByteArray
    ): NostrEvent {
        val content = Base64.encodeToString(wireBytes, Base64.URL_SAFE or Base64.NO_WRAP)
        val unsigned = NostrEvent(
            pubkey = identity.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = GROUP_BROADCAST_KIND,
            tags = listOf(listOf("d", groupId)),
            content = content
        )
        return unsigned.sign(identity.privateKeyHex)
    }

    @Test
    fun `valid group message is delivered with the group as conversation`() {
        val record = buildGroup()
        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi")
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertEquals(1, delivered.size)
        assertEquals("hi", delivered[0].content)
        assertEquals("Bob", delivered[0].sender)
        assertEquals(record.groupId, delivered[0].senderPeerID)
        assertTrue(delivered[0].isPrivate)
    }

    @Test
    fun `same event twice is delivered once`() {
        val record = buildGroup()
        val event = buildEvent(senderIdentity, record.groupId, sealMessage(record.groupId, senderNoise, 1L, "hi"))
        handler.onEvent(event)
        handler.onEvent(event)

        assertEquals(1, delivered.size)
    }

    @Test
    fun `message under a retired or unknown key version is dropped`() {
        val record = buildGroup()
        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi", keyVersion = 9)
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `tampered ciphertext is dropped`() {
        val record = buildGroup()
        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi")
        wire[wire.size - 1] = (wire[wire.size - 1].toInt() xor 0x01).toByte()
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `message from a non-member is dropped`() {
        val record = buildGroup()
        val stranger = NostrIdentity.generate()
        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi")
        handler.onEvent(buildEvent(stranger, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `event with a forged Nostr signature is dropped`() {
        val record = buildGroup()
        val attacker = NostrIdentity.generate()
        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi")
        // Claims the sender's pubkey but signs with the attacker's key.
        val content = Base64.encodeToString(wire, Base64.URL_SAFE or Base64.NO_WRAP)
        val forged = NostrEvent(
            pubkey = senderIdentity.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = GROUP_BROADCAST_KIND,
            tags = listOf(listOf("d", record.groupId)),
            content = content
        ).sign(attacker.privateKeyHex)
        handler.onEvent(forged)

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `control marker is parsed and dropped, never delivered`() {
        val record = buildGroup()
        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi", marker = GROUP_CONTROL_MARKER)
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `own broadcast echoed back by relays is skipped`() {
        val record = buildGroup()
        val ownNoise = keyManager.ownNoiseKeyHex()!!
        // Our real Nostr identity from the bridge: the roster's owner entry
        // already carries this pubkey, so the handler resolves us as the
        // sender and skips the echo.
        val realIdentity = NostrIdentityBridge.getCurrentNostrIdentity(application)!!
        val wire = sealMessage(record.groupId, ownNoise, 1L, "echo")
        handler.onEvent(buildEvent(realIdentity, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }
}
