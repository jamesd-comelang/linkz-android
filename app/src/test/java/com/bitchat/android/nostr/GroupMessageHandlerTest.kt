package com.bitchat.android.nostr

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GROUP_MESSAGE_MARKER
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.model.GROUP_PROTOCOL_VERSION
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupAliasPayload
import com.bitchat.android.model.GroupControlPayloadCodec
import com.bitchat.android.model.GroupIconCodec
import com.bitchat.android.model.GroupNoticePayload
import com.bitchat.android.model.GroupRenamePayload
import com.bitchat.android.model.GroupIconPayload
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupMessagePayload
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRole
import com.bitchat.android.services.ConversationListPreferences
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
        marker: Byte = GROUP_MESSAGE_MARKER,
        key: ByteArray = keyBytes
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
            marker, key, GroupChat.freshNonce(), groupId, senderNoiseKeyHex, keyVersion, payload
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
        // Verified sender identity stamped for per-member photo lookup;
        // routing stays on the groupId above.
        assertEquals(
            senderIdentity.publicKeyHex.lowercase(),
            delivered[0].senderNostrPubkey
        )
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
    fun `message under a newer key version drops and records pull state`() {
        // We are a member here, not the owner: a v2 message while we
        // hold v1 proves a missed rotation (S3). The message drops,
        // and pull state records the sighting so recovery can heal.
        val ownNoise = keyManager.ownNoiseKeyHex()!!
        val ownNostr = keyManager.ownNostrPubkeyHex()!!
        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "Member Group",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = "a".repeat(64),
            members = listOf(
                GroupMember("a".repeat(64), "b".repeat(64), "c".repeat(64), GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(ownNoise, ownNostr, "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2),
                GroupMember(senderNoise, senderIdentity.publicKeyHex, "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 3)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        keyManager.storeKeyVersion(record.groupId, 1, keyBytes, 1L)
        keyManager.saveRecord(record)

        val wire = sealMessage(record.groupId, senderNoise, 1L, "hi", keyVersion = 2)
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertEquals(0, delivered.size)
        val pullState = com.bitchat.android.ui.DataManager(
            ApplicationProvider.getApplicationContext<Context>()
        ).loadGroupPullState()
        assertTrue(pullState != null && pullState.contains(record.groupId))
        assertTrue(pullState!!.contains("\"pendingKeyVersion\":2"))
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

    // MARK: - S2: sequence cutoff and key-version gating

    /**
     * A group after the owner removed the sender: the key rotated to v2
     * (v1 still retained), the sender is a REMOVED tombstone, and the
     * cutoff is the highest sequence the owner had observed from them.
     */
    private fun buildRemovedGroup(cutoff: Long): GroupRecord {
        val record = buildGroup()
        val removed = record.copy(
            members = record.members.map { member ->
                if (member.noiseKeyHex == senderNoise) member.copy(status = GroupMemberStatus.REMOVED)
                else member
            },
            removalCutoffs = mapOf(senderNoise to cutoff),
            rosterRevision = 2L
        )
        keyManager.storeKeyVersion(record.groupId, 2, ByteArray(32) { 4 }, 2L)
        keyManager.saveRecord(removed)
        return removed
    }

    @Test
    fun `removed member message at the cutoff is delivered`() {
        val record = buildRemovedGroup(cutoff = 5L)
        val wire = sealMessage(record.groupId, senderNoise, 5L, "late but seen")
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertEquals(1, delivered.size)
        assertEquals("late but seen", delivered[0].content)
    }

    @Test
    fun `removed member message above the cutoff is dropped`() {
        val record = buildRemovedGroup(cutoff = 5L)
        val wire = sealMessage(record.groupId, senderNoise, 6L, "forged after removal")
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `removed member with no recorded cutoff is dropped`() {
        val record = buildGroup()
        val removed = record.copy(
            members = record.members.map { member ->
                if (member.noiseKeyHex == senderNoise) member.copy(status = GroupMemberStatus.REMOVED)
                else member
            },
            rosterRevision = 2L
        )
        keyManager.storeKeyVersion(record.groupId, 2, ByteArray(32) { 4 }, 2L)
        keyManager.saveRecord(removed)
        val wire = sealMessage(record.groupId, senderNoise, 1L, "no cutoff on file")
        handler.onEvent(buildEvent(senderIdentity, record.groupId, wire))

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `sequence cutoff is scoped per sender`() {
        val secondNoise = "d".repeat(64)
        val secondIdentity = NostrIdentity.generate()
        val record = buildGroup()
        val removed = record.copy(
            members = record.members + GroupMember(
                secondNoise, secondIdentity.publicKeyHex, "", GroupRole.MEMBER,
                GroupMemberStatus.REMOVED, 1000L, 3
            ),
            removalCutoffs = mapOf(senderNoise to 5L, secondNoise to 2L),
            rosterRevision = 2L
        )
        // The first sender is removed too.
        val removedBoth = removed.copy(
            members = removed.members.map { member ->
                if (member.noiseKeyHex == senderNoise) member.copy(status = GroupMemberStatus.REMOVED)
                else member
            }
        )
        keyManager.storeKeyVersion(record.groupId, 2, ByteArray(32) { 4 }, 2L)
        keyManager.saveRecord(removedBoth)

        // First sender at their cutoff: delivered.
        handler.onEvent(buildEvent(senderIdentity, record.groupId, sealMessage(record.groupId, senderNoise, 5L, "first at cutoff")))
        // Second sender above their cutoff: dropped.
        handler.onEvent(buildEvent(secondIdentity, record.groupId, sealMessage(record.groupId, secondNoise, 3L, "second above cutoff")))
        // Second sender at their cutoff: delivered.
        handler.onEvent(buildEvent(secondIdentity, record.groupId, sealMessage(record.groupId, secondNoise, 2L, "second at cutoff")))

        assertEquals(2, delivered.size)
        assertEquals("first at cutoff", delivered[0].content)
        assertEquals("second at cutoff", delivered[1].content)
    }

    @Test
    fun `new member reads new messages but not old ones`() {
        // This device joined at v2: it holds only the v2 key, never v1.
        val ownNoise = keyManager.ownNoiseKeyHex()!!
        val ownNostr = keyManager.ownNostrPubkeyHex()!!
        val ownSigning = keyManager.ownSigningKeyHex()!!
        val ownerNoise = "f".repeat(64)
        val ownerIdentity = NostrIdentity.generate()
        val keyV2 = ByteArray(32) { 8 }
        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "Joined Late",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownerNoise,
            members = listOf(
                GroupMember(ownerNoise, ownerIdentity.publicKeyHex, "", GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(senderNoise, senderIdentity.publicKeyHex, "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2),
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 2000L, 3)
            ),
            latestAnnouncement = null,
            rosterRevision = 2L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        keyManager.storeKeyVersion(record.groupId, 2, keyV2, 2L)
        keyManager.saveRecord(record)

        // A v1 message predates the join: no v1 key, dropped.
        val oldWire = sealMessage(record.groupId, senderNoise, 1L, "before you joined", keyVersion = 1)
        handler.onEvent(buildEvent(senderIdentity, record.groupId, oldWire))
        assertTrue(delivered.isEmpty())

        // A v2 message: decrypts under the joined key, delivered.
        val newWire = sealMessage(record.groupId, senderNoise, 1L, "after you joined", keyVersion = 2, key = keyV2)
        handler.onEvent(buildEvent(senderIdentity, record.groupId, newWire))
        assertEquals(1, delivered.size)
        assertEquals("after you joined", delivered[0].content)
    }

    // MARK: - Owner-rendered group icon (2026-12-15)

    private val ownerNoise = "a".repeat(64)
    private val receivedIcons = mutableListOf<Pair<String, GroupIconPayload>>()

    /**
     * A group owned by a remote owner (senderIdentity's Nostr key), with
     * this device as a plain member. The owner entry's Ed25519 key is
     * this device's signing key so the test can produce real owner
     * signatures with EncryptionService.signData; identities are still
     * synthetic.
     */
    private fun buildRemoteOwnerGroup(ownerStatus: GroupMemberStatus = GroupMemberStatus.ACTIVE): GroupRecord {
        val ownNoise = keyManager.ownNoiseKeyHex()!!
        val ownNostr = keyManager.ownNostrPubkeyHex()!!
        val ownSigning = keyManager.ownSigningKeyHex()!!
        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "Icon Group",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownerNoise,
            members = listOf(
                GroupMember(ownerNoise, senderIdentity.publicKeyHex, ownSigning, GroupRole.OWNER, ownerStatus, 1000L, 1),
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        keyManager.storeKeyVersion(record.groupId, 1, keyBytes, 1L)
        keyManager.saveRecord(record)
        receivedIcons.clear()
        val encryption = EncryptionService(application)
        handler = GroupMessageHandler(
            keyManager = keyManager,
            scope = testScope,
            deliverMessage = { delivered += it },
            verifySignature = { signature, data, key ->
                encryption.verifyEd25519Signature(signature, data, key)
            },
            onGroupIcon = { groupId, payload -> receivedIcons += groupId to payload }
        )
        return record
    }

    private fun sealIconEvent(
        record: GroupRecord,
        signerNoise: String = ownerNoise,
        version: Long = 100L,
        sign: Boolean = true
    ): ByteArray {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val payload = GroupIconPayload(
            iconVersion = version,
            inputHash = "b".repeat(64),
            jpegBase64 = java.util.Base64.getEncoder().encodeToString(jpeg)
        )
        val unsigned = GroupControlEvent(
            action = GroupControlEvent.ACTION_ICON,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            rosterRevision = record.rosterRevision,
            controlSequence = record.controlSequence,
            previousRosterHash = "c".repeat(64),
            resultingRosterHash = "c".repeat(64),
            currentKeyVersion = 1,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupIconCodec.encode(payload)
        )
        val event = if (sign) {
            unsigned.withSignature { data -> EncryptionService(application).signData(data) }!!
        } else {
            unsigned
        }
        return GroupChat.sealEnvelope(
            GROUP_CONTROL_MARKER, keyBytes, GroupChat.freshNonce(),
            record.groupId, signerNoise, 1,
            GroupChat.encodeControlEvent(event).toByteArray(Charsets.UTF_8)
        )!!
    }

    @Test
    fun `owner icon event is accepted and handed to the icon store`() {
        val record = buildRemoteOwnerGroup()
        handler.onEvent(buildEvent(senderIdentity, record.groupId, sealIconEvent(record)))

        assertEquals(1, receivedIcons.size)
        assertEquals(record.groupId, receivedIcons[0].first)
        assertEquals(100L, receivedIcons[0].second.iconVersion)
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `icon event from a non-owner member is dropped`() {
        val record = buildRemoteOwnerGroup()
        // A different member identity posts a well-formed signed icon:
        // the sender is not the roster owner, so it never applies.
        val memberIdentity = NostrIdentity.generate()
        handler.onEvent(buildEvent(memberIdentity, record.groupId, sealIconEvent(record)))

        assertTrue(receivedIcons.isEmpty())
    }

    @Test
    fun `unsigned icon event is dropped`() {
        val record = buildRemoteOwnerGroup()
        handler.onEvent(
            buildEvent(senderIdentity, record.groupId, sealIconEvent(record, sign = false))
        )

        assertTrue(receivedIcons.isEmpty())
    }

    @Test
    fun `icon event from a removed owner entry is dropped`() {
        val record = buildRemoteOwnerGroup(ownerStatus = GroupMemberStatus.REMOVED)
        handler.onEvent(buildEvent(senderIdentity, record.groupId, sealIconEvent(record)))

        assertTrue(receivedIcons.isEmpty())
    }

    // MARK: - Chat Info control events (rename / notice / alias, 2026-12-15)

    private fun sealControlEvent(
        record: GroupRecord,
        action: String,
        deltaJson: String,
        signerNoise: String = ownerNoise,
        controlSequence: Long = 1L,
        sign: Boolean = true
    ): ByteArray {
        val unsigned = GroupControlEvent(
            action = action,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            rosterRevision = record.rosterRevision,
            controlSequence = controlSequence,
            previousRosterHash = "c".repeat(64),
            resultingRosterHash = "d".repeat(64),
            currentKeyVersion = 1,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = deltaJson
        )
        val event = if (sign) {
            unsigned.withSignature { data -> EncryptionService(application).signData(data) }!!
        } else {
            unsigned
        }
        return GroupChat.sealEnvelope(
            GROUP_CONTROL_MARKER, keyBytes, GroupChat.freshNonce(),
            record.groupId, signerNoise, 1,
            GroupChat.encodeControlEvent(event).toByteArray(Charsets.UTF_8)
        )!!
    }

    @Test
    fun `owner rename event updates the record in sequence order`() {
        val record = buildRemoteOwnerGroup()
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_RENAME,
                    GroupControlPayloadCodec.encodeRename(GroupRenamePayload("Hike Crew")),
                    controlSequence = 1L
                )
            )
        )
        assertEquals("Hike Crew", keyManager.getRecord(record.groupId)?.groupName)
        assertEquals(1L, keyManager.getRecord(record.groupId)?.controlSequence)

        // Replay of the same sequence is stale and dropped.
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_RENAME,
                    GroupControlPayloadCodec.encodeRename(GroupRenamePayload("Other")),
                    controlSequence = 1L
                )
            )
        )
        assertEquals("Hike Crew", keyManager.getRecord(record.groupId)?.groupName)
    }

    @Test
    fun `rename from a non-owner member is dropped`() {
        val record = buildRemoteOwnerGroup()
        val memberIdentity = NostrIdentity.generate()
        handler.onEvent(
            buildEvent(
                memberIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_RENAME,
                    GroupControlPayloadCodec.encodeRename(GroupRenamePayload("Hijack")),
                    controlSequence = 1L
                )
            )
        )
        assertEquals("Icon Group", keyManager.getRecord(record.groupId)?.groupName)
    }

    @Test
    fun `unsigned notice event is dropped`() {
        val record = buildRemoteOwnerGroup()
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_ANNOUNCE,
                    GroupControlPayloadCodec.encodeNotice(GroupNoticePayload("Meet at 9")),
                    controlSequence = 1L,
                    sign = false
                )
            )
        )
        assertEquals(null, keyManager.getRecord(record.groupId)?.latestAnnouncement)
    }

    @Test
    fun `owner notice event sets and clears the announcement`() {
        val record = buildRemoteOwnerGroup()
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_ANNOUNCE,
                    GroupControlPayloadCodec.encodeNotice(GroupNoticePayload("Meet at 9")),
                    controlSequence = 1L
                )
            )
        )
        assertEquals(
            "Meet at 9",
            keyManager.getRecord(record.groupId)?.latestAnnouncement?.text
        )
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_ANNOUNCE,
                    GroupControlPayloadCodec.encodeNotice(GroupNoticePayload("")),
                    controlSequence = 2L
                )
            )
        )
        assertEquals(null, keyManager.getRecord(record.groupId)?.latestAnnouncement)
    }

    @Test
    fun `member alias event is stored with version ordering`() {
        // We are the owner here; the alias sender is the other member.
        val record = buildGroup()
        val prefs = ConversationListPreferences.getInstance(application)
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_ALIAS,
                    GroupControlPayloadCodec.encodeAlias(
                        GroupAliasPayload("Ace", 100L)
                    ),
                    signerNoise = senderNoise,
                    controlSequence = 0L,
                    sign = false
                )
            )
        )
        assertEquals("Ace", prefs.groupAlias(record.groupId, senderNoise)?.alias)

        // Older version replay does not roll the alias back.
        handler.onEvent(
            buildEvent(
                senderIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_ALIAS,
                    GroupControlPayloadCodec.encodeAlias(
                        GroupAliasPayload("Old", 99L)
                    ),
                    signerNoise = senderNoise,
                    controlSequence = 0L,
                    sign = false
                )
            )
        )
        assertEquals("Ace", prefs.groupAlias(record.groupId, senderNoise)?.alias)
    }

    @Test
    fun `alias from a non-member is dropped`() {
        val record = buildGroup()
        val prefs = ConversationListPreferences.getInstance(application)
        val strangerIdentity = NostrIdentity.generate()
        handler.onEvent(
            buildEvent(
                strangerIdentity, record.groupId,
                sealControlEvent(
                    record,
                    GroupControlEvent.ACTION_ALIAS,
                    GroupControlPayloadCodec.encodeAlias(
                        GroupAliasPayload("Ghost", 100L)
                    ),
                    signerNoise = senderNoise,
                    controlSequence = 0L,
                    sign = false
                )
            )
        )
        assertEquals(null, prefs.groupAlias(record.groupId, senderNoise))
    }
}
