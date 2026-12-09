package com.bitchat.android.services

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRosterDelta
import com.bitchat.android.model.GroupRole
import com.bitchat.android.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for GroupMessageSender: envelope sealing, the durable
 * outbox (persist-before-send, Sent only on send success), outbox retry
 * with identical bytes, and the local echo. The relay post is faked —
 * no network is touched; the real `NostrRelayManager.sendEvent` path is
 * covered by the 2-phone test.
 *
 * Synthetic identities only: fake Noise keys, never real user data.
 */
@RunWith(RobolectricTestRunner::class)
class GroupMessageSenderTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private lateinit var keyManager: GroupKeyManager
    private lateinit var sender: GroupMessageSender
    private val posted = mutableListOf<NostrEvent>()
    private val echoes = mutableListOf<BitchatMessage>()
    private var failPost = false

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        resetSingleton(GroupKeyManager::class.java)
        resetSingleton(GroupMessageSender::class.java)
        keyManager = GroupKeyManager.getInstance(context)
        posted.clear()
        echoes.clear()
        failPost = false
        sender = GroupMessageSender(
            application = application,
            keyManager = keyManager,
            postEvent = { event ->
                if (failPost) throw RuntimeException("relay down")
                posted += event
            },
            deliverEcho = { _, echo -> echoes += echo }
        )
    }

    private fun resetSingleton(clazz: Class<*>) {
        try {
            clazz.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        } catch (_: Exception) {
        }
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
                GroupMember("e".repeat(64), "f".repeat(64), "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        keyManager.storeKeyVersion(record.groupId, 1, ByteArray(32) { 3 }, 1L)
        keyManager.saveRecord(record)
        return record
    }

    @Test
    fun `send posts one kind-1001 event tagged with the group and echoes Sent`() {
        val record = buildGroup()
        val sent = sender.sendGroupMessage(record.groupId, "hello")

        assertNotNull(sent)
        assertEquals(1, posted.size)
        assertEquals(GROUP_BROADCAST_KIND, posted[0].kind)
        assertEquals(listOf(listOf("d", record.groupId)), posted[0].tags)
        assertTrue(posted[0].isValidSignature())

        // The outbox entry is gone (marked Sent) and the echo carries Sent.
        assertTrue(keyManager.loadOutbox().isEmpty())
        assertEquals(1, echoes.size)
        assertEquals(sent!!.id, echoes[0].id)
        assertEquals(DeliveryStatus.Sent, echoes[0].deliveryStatus)
        assertTrue(echoes[0].isPrivate)
    }

    @Test
    fun `send to an unknown group returns null and posts nothing`() {
        val sent = sender.sendGroupMessage("group_" + "f".repeat(64), "hello")
        assertNull(sent)
        assertTrue(posted.isEmpty())
        assertTrue(keyManager.loadOutbox().isEmpty())
    }

    @Test
    fun `message over the 4096-byte ceiling is rejected before any send`() {
        val record = buildGroup()
        val sent = sender.sendGroupMessage(record.groupId, "x".repeat(5000))
        assertNull(sent)
        assertTrue(posted.isEmpty())
        assertTrue(keyManager.loadOutbox().isEmpty())
    }

    @Test
    fun `failed post leaves the envelope queued, retry resends identical bytes`() {
        val record = buildGroup()
        failPost = true
        val sent = sender.sendGroupMessage(record.groupId, "hello")
        assertNull(sent)
        assertTrue(posted.isEmpty())
        assertEquals(1, keyManager.loadOutbox().size)
        val queuedBytes = Base64.decode(keyManager.loadOutbox()[0].envelopeBase64, Base64.NO_WRAP)

        failPost = false
        val (retried, failed) = sender.retryOutbox(record.groupId)
        assertEquals(1, retried)
        assertEquals(0, failed)
        assertTrue(keyManager.loadOutbox().isEmpty())
        assertEquals(1, posted.size)

        // The retry posts a new event around the SAME envelope bytes —
        // never re-encrypted.
        val retriedBytes = Base64.decode(posted[0].content, Base64.URL_SAFE or Base64.NO_WRAP)
        assertTrue(queuedBytes.contentEquals(retriedBytes))
    }

    // MARK: - S2: control-event post

    private fun signedControlEvent(record: GroupRecord, keyVersion: Int = 1): GroupControlEvent {
        val encryption = EncryptionService(application)
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_ROSTER_DELTA,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            rosterRevision = 2L,
            controlSequence = 1L,
            previousRosterHash = "prev",
            resultingRosterHash = "next",
            currentKeyVersion = keyVersion,
            deltaJson = GroupChat.encodeRosterDelta(GroupRosterDelta(added = listOf(record.members[1])))
        )
        return event.withSignature { data -> encryption.signData(data) }!!
    }

    @Test
    fun `postControlEvent posts a sealed control event to the group broadcast`() {
        val record = buildGroup()
        val event = signedControlEvent(record)

        assertTrue(sender.postControlEvent(event))
        assertEquals(1, posted.size)
        assertEquals(GROUP_BROADCAST_KIND, posted[0].kind)
        assertEquals(listOf(listOf("d", record.groupId)), posted[0].tags)
        assertTrue(posted[0].isValidSignature())

        // The sealed payload opens under the group key with the control
        // marker, and the plaintext is the signed event JSON.
        val wire = Base64.decode(posted[0].content, Base64.URL_SAFE or Base64.NO_WRAP)
        val envelope = GroupChat.parseWireEnvelope(wire)!!
        assertEquals(GROUP_CONTROL_MARKER, envelope.marker)
        assertEquals(1, envelope.keyVersion)
        val plaintext = GroupChat.openEnvelope(
            envelope,
            ByteArray(32) { 3 },
            record.groupId,
            record.ownerNoiseKeyHex
        )!!
        assertEquals(GroupChat.encodeControlEvent(event), String(plaintext, Charsets.UTF_8))
        assertEquals(event, GroupChat.decodeControlEvent(String(plaintext, Charsets.UTF_8)))
    }

    @Test
    fun `postControlEvent fails closed without the key version or on a failed post`() {
        val record = buildGroup()
        // No v9 key is stored: nothing is sealed or posted.
        assertTrue(!sender.postControlEvent(signedControlEvent(record, keyVersion = 9)))
        assertTrue(posted.isEmpty())

        // A failed post returns false and posts nothing.
        failPost = true
        assertTrue(!sender.postControlEvent(signedControlEvent(record)))
        assertTrue(posted.isEmpty())
    }
}
