package com.bitchat.android.services

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.model.GROUP_BUNDLE_DM_PREFIX
import com.bitchat.android.model.GROUP_PULL_ACK_DM_PREFIX
import com.bitchat.android.model.GROUP_PULL_DM_PREFIX
import com.bitchat.android.model.GROUP_REMOVAL_DM_PREFIX
import com.bitchat.android.model.GroupPullAck
import com.bitchat.android.model.GroupPullAckCodec
import com.bitchat.android.model.GroupPullCodec
import com.bitchat.android.model.GroupPullRequest
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupKeyBundle
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupOutboxEntry
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRemovalNotice
import com.bitchat.android.model.GroupRole
import com.bitchat.android.model.groupDefaultName
import com.bitchat.android.model.GroupJoinPayload
import com.bitchat.android.ui.DataManager
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for GroupKeyManager: the encrypted key store, the
 * durable outbox, own-sequence persistence, bundle-DM consumption, and
 * instant-add creation. Real Ed25519 signing runs here (EncryptionService
 * under Robolectric), so bundle sign/verify is exercised end to end —
 * the pure-JVM model test can only use a fake signer.
 *
 * Synthetic identities only: fake 64-hex Noise keys / npubs, never real
 * user data.
 */
@RunWith(RobolectricTestRunner::class)
class GroupKeyManagerTest {

    private val gson = Gson()

    private lateinit var context: Context
    private lateinit var manager: GroupKeyManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        resetSingleton(GroupKeyManager::class.java, "INSTANCE")
        resetSingleton(FavoritesPersistenceService::class.java, "INSTANCE")
        FavoritesPersistenceService.initialize(context)
        manager = GroupKeyManager.getInstance(context)
    }

    private fun resetSingleton(clazz: Class<*>, field: String) {
        try {
            clazz.getDeclaredField(field).apply { isAccessible = true }.set(null, null)
        } catch (_: Exception) {
            // Already null or already reset; the fresh prefs above keep state clean.
        }
    }

    private fun fakeNoiseKey(seed: Int): String = "%064x".format(seed.toLong())

    private fun addMutualFavorite(noiseKeyHex: String, npubHex: String, nickname: String) {
        val keyBytes = ContactIdentityResolver.bytesFromHex(noiseKeyHex)!!
        val fps = FavoritesPersistenceService.shared
        fps.updateFavoriteStatus(keyBytes, nickname, true)
        fps.updatePeerFavoritedUs(keyBytes, true)
        fps.updateNostrPublicKey(keyBytes, npubHex)
    }

    @Test
    fun `key store round-trips and prunes to current plus previous version`() {
        val groupId = GroupChat.generateGroupId()
        val key1 = ByteArray(32) { 1 }
        val key2 = ByteArray(32) { 2 }
        val key3 = ByteArray(32) { 3 }

        manager.storeKeyVersion(groupId, 1, key1, 1L)
        manager.storeKeyVersion(groupId, 2, key2, 2L)
        assertTrue(manager.keyBytes(groupId, 1)!!.contentEquals(key1))
        assertTrue(manager.keyBytes(groupId, 2)!!.contentEquals(key2))

        // Storing v3 supersedes v1 by 2 versions: v1 is deleted immediately.
        manager.storeKeyVersion(groupId, 3, key3, 3L)
        assertNull(manager.keyBytes(groupId, 1))
        assertTrue(manager.keyBytes(groupId, 2)!!.contentEquals(key2))
        assertTrue(manager.keyBytes(groupId, 3)!!.contentEquals(key3))
        assertEquals(setOf(2, 3), manager.retainedKeyVersions(groupId))
    }

    @Test
    fun `key usage counters accumulate without changing the key`() {
        val groupId = GroupChat.generateGroupId()
        val key = ByteArray(32) { 7 }
        manager.storeKeyVersion(groupId, 1, key, 1L)
        manager.recordKeyUsage(groupId, 1, 100)
        manager.recordKeyUsage(groupId, 1, 50)
        assertTrue(manager.keyBytes(groupId, 1)!!.contentEquals(key))
    }

    @Test
    fun `outbox entry survives a round-trip and is removed when marked sent`() {
        val entry = GroupOutboxEntry(
            groupId = GroupChat.generateGroupId(),
            messageId = "msg-1",
            envelopeBase64 = Base64.encodeToString(byteArrayOf(0x35, 1, 2, 3), Base64.NO_WRAP),
            sequenceNumber = 1L,
            createdAtMs = 1234L
        )
        manager.enqueueOutbox(entry)

        val loaded = manager.loadOutbox()
        assertEquals(1, loaded.size)
        assertEquals("msg-1", loaded[0].messageId)
        assertEquals(1L, loaded[0].sequenceNumber)

        manager.markOutboxSent("msg-1")
        assertTrue(manager.loadOutbox().isEmpty())
    }

    @Test
    fun `own sequences increment and persist across manager instances`() {
        val groupId = GroupChat.generateGroupId()
        assertEquals(1L, manager.nextOwnSequence(groupId))
        assertEquals(2L, manager.nextOwnSequence(groupId))

        resetSingleton(GroupKeyManager::class.java, "INSTANCE")
        val fresh = GroupKeyManager.getInstance(context)
        assertEquals(3L, fresh.nextOwnSequence(groupId))
    }

    @Test
    fun `createGroup rejects blank name and fewer than 2 invitees`() {
        assertNull(manager.createGroup("  ", listOf(fakeNoiseKey(1), fakeNoiseKey(2))))
        assertNull(manager.createGroup("Group", emptyList()))
        assertNull(manager.createGroup("Group", listOf(fakeNoiseKey(1))))
    }

    @Test
    fun `createGroup rejects a non-contact invitee`() {
        val result = manager.createGroup(
            "Group",
            listOf(fakeNoiseKey(1), fakeNoiseKey(2))
        )
        assertNull(result)
    }

    @Test
    fun `createGroup with 2 contacts creates a 3-member group and pushes bundles by DM`() {
        val keyA = fakeNoiseKey(0xA)
        val keyB = fakeNoiseKey(0xB)
        addMutualFavorite(keyA, "%064x".format(0xA1), "Alice")
        addMutualFavorite(keyB, "%064x".format(0xB1), "Bob")

        val sent = mutableListOf<Triple<String, String, String>>()
        manager.dmSender = GroupKeyManager.DmSender { content, toPeerID, nickname, messageId ->
            sent += Triple(content, toPeerID, nickname)
            true
        }

        val record = manager.createGroup("Test Group", listOf(keyA, keyB))
        assertNotNull(record)
        record!!
        assertEquals(3, record.members.size)
        assertEquals(GroupLifecycle.ACTIVE, record.lifecycleStatus)
        assertEquals(1L, record.rosterRevision)
        assertEquals(GroupRole.OWNER, record.members[0].role)
        assertEquals(1, record.members[0].seq)
        assertEquals(2, record.members[1].seq)
        assertEquals(3, record.members[2].seq)
        assertTrue(record.members.all { it.status == GroupMemberStatus.ACTIVE })

        // The key is stored and the record is persisted in DataManager prefs.
        assertNotNull(manager.keyBytes(record.groupId, 1))
        assertNotNull(DataManager(context).loadGroupRecords()[record.groupId])

        // One bundle DM per invitee, addressed by mesh peer ID.
        assertEquals(2, sent.size)
        assertTrue(sent.all { it.first.startsWith(GROUP_BUNDLE_DM_PREFIX) })
        val peerA = ContactIdentityResolver.peerIdForNoiseKeyHex(keyA)
        val peerB = ContactIdentityResolver.peerIdForNoiseKeyHex(keyB)
        assertEquals(setOf(peerA, peerB), sent.map { it.second }.toSet())

        // Every pushed bundle verifies against the owner's signing key.
        val encryption = EncryptionService(context)
        val ownSigning = manager.ownSigningKeyHex()!!
        for ((content, _, _) in sent) {
            val payload = GroupChat.decodeJoinPayload(
                String(Base64.decode(content.removePrefix(GROUP_BUNDLE_DM_PREFIX), Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            )
            assertNotNull(payload)
            assertTrue(payload!!.bundle.verifySignature(ownSigning) { sig, data, key ->
                encryption.verifyEd25519Signature(sig, data, key)
            })
            assertTrue(payload.snapshot!!.verifySignature(ownSigning) { sig, data, key ->
                encryption.verifyEd25519Signature(sig, data, key)
            })
        }
    }

    @Test
    fun `plain DM content is not a bundle`() {
        assertFalse(manager.tryConsumeBundle("a".repeat(16), null, "hello"))
    }

    @Test
    fun `consumeGroupBundle stores a valid owner-signed bundle and record`() {
        val ownNoise = manager.ownNoiseKeyHex()!!
        val ownNostr = manager.ownNostrPubkeyHex()!!
        val ownSigning = manager.ownSigningKeyHex()!!
        val encryption = EncryptionService(context)

        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "From Owner",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = listOf(
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(fakeNoiseKey(0xC), "%064x".format(0xC1), "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        val keyBytes = ByteArray(32) { 9 }
        val rosterHash = GroupChat.computeRosterHash(record, 1, 1)!!
        val bundle = GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = 1,
            keyHex = keyBytes.joinToString("") { "%02x".format(it) },
            rosterRevision = 1L,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            previousKeyVersion = 0
        ).withSignature { data -> encryption.signData(data) }!!
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = 1L,
            controlSequence = 0L,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = 1,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature { data -> encryption.signData(data) }!!
        val content = GROUP_BUNDLE_DM_PREFIX + Base64.encodeToString(
            GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot)).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )

        val senderPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(ownNoise)
        assertTrue(manager.tryConsumeBundle(senderPeerId, null, content))

        assertEquals("From Owner", manager.getRecord(record.groupId)?.groupName)
        assertTrue(manager.keyBytes(record.groupId, 1)!!.contentEquals(keyBytes))
    }

    @Test
    fun `consumeGroupBundle rejects a bundle whose key was tampered after signing`() {
        val ownNoise = manager.ownNoiseKeyHex()!!
        val ownNostr = manager.ownNostrPubkeyHex()!!
        val ownSigning = manager.ownSigningKeyHex()!!
        val encryption = EncryptionService(context)

        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "Tamper Test",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = listOf(
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        val keyBytes = ByteArray(32) { 5 }
        val rosterHash = GroupChat.computeRosterHash(record, 1, 1)!!
        val bundle = GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = 1,
            keyHex = keyBytes.joinToString("") { "%02x".format(it) },
            rosterRevision = 1L,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            previousKeyVersion = 0
        ).withSignature { data -> encryption.signData(data) }!!
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = 1L,
            controlSequence = 0L,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = 1,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature { data -> encryption.signData(data) }!!

        // Flip the key hex after signing: the signature must no longer verify.
        val tamperedJson = GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot))
            .replace(bundle.keyHex, "ff" + bundle.keyHex.drop(2))
        val content = GROUP_BUNDLE_DM_PREFIX + Base64.encodeToString(
            tamperedJson.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP
        )

        val senderPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(ownNoise)
        assertTrue(manager.tryConsumeBundle(senderPeerId, null, content))
        assertNull(manager.getRecord(record.groupId))
        assertNull(manager.keyBytes(record.groupId, 1))
    }

    @Test
    fun `consumeGroupBundle rejects a valid bundle from a non-owner sender`() {
        val ownNoise = manager.ownNoiseKeyHex()!!
        val ownNostr = manager.ownNostrPubkeyHex()!!
        val ownSigning = manager.ownSigningKeyHex()!!
        val encryption = EncryptionService(context)

        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "Wrong Sender",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = listOf(
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(fakeNoiseKey(0xD), "%064x".format(0xD1), "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
        val keyBytes = ByteArray(32) { 4 }
        val rosterHash = GroupChat.computeRosterHash(record, 1, 1)!!
        val bundle = GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = 1,
            keyHex = keyBytes.joinToString("") { "%02x".format(it) },
            rosterRevision = 1L,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            previousKeyVersion = 0
        ).withSignature { data -> encryption.signData(data) }!!
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = 1L,
            controlSequence = 0L,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = 1,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature { data -> encryption.signData(data) }!!
        val content = GROUP_BUNDLE_DM_PREFIX + Base64.encodeToString(
            GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot)).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )

        // The DM arrived from the other member, not the owner.
        val otherPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xD))
        assertTrue(manager.tryConsumeBundle(otherPeerId, null, content))
        assertNull(manager.getRecord(record.groupId))
        assertNull(manager.keyBytes(record.groupId, 1))
    }

    // MARK: - Join system message: first-consume callback

    // Fixture for the callback tests: a record owned by this device, so
    // the bundle can be signed with the local key. (In production the
    // callback fires on an invitee's device, where the owner is someone
    // else; the consumer logic is identical — the callback fires on first
    // store regardless of role.)
    private fun ownerRecord(): GroupRecord {
        val ownNoise = manager.ownNoiseKeyHex()!!
        val ownNostr = manager.ownNostrPubkeyHex()!!
        val ownSigning = manager.ownSigningKeyHex()!!
        return GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = "From Owner",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = listOf(
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(fakeNoiseKey(0xC), "%064x".format(0xC1), "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2)
            ),
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1000L
        )
    }

    private fun craftBundleJson(record: GroupRecord, keyBytes: ByteArray): String {
        val encryption = EncryptionService(context)
        val rosterHash = GroupChat.computeRosterHash(record, 1, 1)!!
        val bundle = GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = 1,
            keyHex = keyBytes.joinToString("") { "%02x".format(it) },
            rosterRevision = 1L,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            previousKeyVersion = 0
        ).withSignature { data -> encryption.signData(data) }!!
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            rosterRevision = 1L,
            controlSequence = 0L,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = 1,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature { data -> encryption.signData(data) }!!
        return GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot))
    }

    private fun bundleContent(json: String): String =
        GROUP_BUNDLE_DM_PREFIX + Base64.encodeToString(
            json.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )

    @Test
    fun `first bundle consume fires onFirstBundleConsumed exactly once`() {
        val record = ownerRecord()
        val content = bundleContent(craftBundleJson(record, ByteArray(32) { 9 }))
        val fired = mutableListOf<GroupRecord>()
        manager.onFirstBundleConsumed = { fired += it }

        val senderPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(record.ownerNoiseKeyHex)
        assertTrue(manager.tryConsumeBundle(senderPeerId, null, content))

        assertEquals(1, fired.size)
        assertEquals(record.groupId, fired[0].groupId)
    }

    @Test
    fun `re-consumed bundle does not fire onFirstBundleConsumed again`() {
        val record = ownerRecord()
        val content = bundleContent(craftBundleJson(record, ByteArray(32) { 9 }))
        val fired = mutableListOf<GroupRecord>()
        manager.onFirstBundleConsumed = { fired += it }

        val senderPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(record.ownerNoiseKeyHex)
        assertTrue(manager.tryConsumeBundle(senderPeerId, null, content))
        assertTrue(manager.tryConsumeBundle(senderPeerId, null, content))

        assertEquals(1, fired.size)
    }

    @Test
    fun `dropped bundle does not fire onFirstBundleConsumed`() {
        val record = ownerRecord()
        val keyBytes = ByteArray(32) { 5 }
        val keyHex = keyBytes.joinToString("") { "%02x".format(it) }
        // Flip the key hex after signing: the signature must no longer
        // verify, so the bundle is consumed (never rendered) but dropped.
        val tamperedJson = craftBundleJson(record, keyBytes)
            .replace(keyHex, "ff" + keyHex.drop(2))
        val content = bundleContent(tamperedJson)
        val fired = mutableListOf<GroupRecord>()
        manager.onFirstBundleConsumed = { fired += it }

        val senderPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(record.ownerNoiseKeyHex)
        assertTrue(manager.tryConsumeBundle(senderPeerId, null, content))
        assertNull(manager.getRecord(record.groupId))
        assertTrue(fired.isEmpty())
    }

    // MARK: - S2: add / remove members

    private fun createGroupWithAB(
        sent: MutableList<Triple<String, String, String>>,
        posted: MutableList<GroupControlEvent>
    ): GroupRecord {
        val keyA = fakeNoiseKey(0xA)
        val keyB = fakeNoiseKey(0xB)
        addMutualFavorite(keyA, "%064x".format(0xA1), "Alice")
        addMutualFavorite(keyB, "%064x".format(0xB1), "Bob")
        manager.dmSender = GroupKeyManager.DmSender { content, toPeerID, nickname, messageId ->
            sent += Triple(content, toPeerID, nickname)
            true
        }
        manager.controlEventPoster = { event ->
            posted += event
            true
        }
        return manager.createGroup("Test Group", listOf(keyA, keyB))!!
    }

    @Test
    fun `addMember adds a contact, rotates the key, and posts a roster delta`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)
        val keyC = fakeNoiseKey(0xC)
        addMutualFavorite(keyC, "%064x".format(0xC1), "Carol")
        sent.clear()
        posted.clear()

        val updated = manager.addMember(record.groupId, keyC)
        assertNotNull(updated)
        updated!!
        assertEquals(4, updated.members.size)
        assertEquals(2L, updated.rosterRevision)
        assertEquals(1L, updated.controlSequence)
        val carol = updated.memberForNoiseKey(keyC)!!
        assertEquals(GroupMemberStatus.ACTIVE, carol.status)
        assertEquals(4, carol.seq)
        assertTrue(updated.removalCutoffs.isEmpty())

        // The key rotated: v2 stored, v1 still retained.
        assertNotNull(manager.keyBytes(record.groupId, 2))
        assertNotNull(manager.keyBytes(record.groupId, 1))
        assertEquals(setOf(1, 2), manager.retainedKeyVersions(record.groupId))

        // One bundle DM per active member except the owner: A, B, and C.
        assertEquals(3, sent.size)
        assertTrue(sent.all { it.first.startsWith(GROUP_BUNDLE_DM_PREFIX) })
        val peerA = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xA))
        val peerB = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xB))
        val peerC = ContactIdentityResolver.peerIdForNoiseKeyHex(keyC)
        assertEquals(setOf(peerA, peerB, peerC), sent.map { it.second }.toSet())
        // The pushed bundle is v2 and matches the new roster hash.
        for ((content, _, _) in sent) {
            val payload = GroupChat.decodeJoinPayload(
                String(Base64.decode(content.removePrefix(GROUP_BUNDLE_DM_PREFIX), Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            )!!
            assertEquals(2, payload.bundle.keyVersion)
            assertEquals(GroupChat.computeRosterHash(updated, 1, 2), payload.bundle.rosterHash)
        }

        // One roster-delta control event, v2, naming only the new member.
        assertEquals(1, posted.size)
        val event = posted[0]
        assertEquals(GroupControlEvent.ACTION_ROSTER_DELTA, event.action)
        assertEquals(2L, event.rosterRevision)
        assertEquals(2, event.currentKeyVersion)
        val delta = GroupChat.decodeRosterDelta(event.deltaJson)!!
        assertEquals(listOf(keyC), delta.added.map { it.noiseKeyHex })
        assertTrue(delta.removed.isEmpty())
        // The delta signature verifies against the owner's signing key.
        val encryption = EncryptionService(context)
        assertTrue(event.verifySignature(manager.ownSigningKeyHex()!!) { sig, data, key ->
            encryption.verifyEd25519Signature(sig, data, key)
        })
    }

    @Test
    fun `addMember rejects a non-contact, an existing member, and a non-owner caller`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)

        // Not a contact.
        assertNull(manager.addMember(record.groupId, fakeNoiseKey(0xE)))
        // Already on the roster.
        assertNull(manager.addMember(record.groupId, fakeNoiseKey(0xA)))
        // The owner cannot add themself.
        assertNull(manager.addMember(record.groupId, manager.ownNoiseKeyHex()!!))
        // Nothing rotated and nothing was sent.
        assertEquals(1L, manager.getRecord(record.groupId)!!.rosterRevision)
        assertEquals(setOf(1), manager.retainedKeyVersions(record.groupId))
    }

    @Test
    fun `removeMember rotates the key, tombstones the member, and sends a signed removal notice`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)
        val keyB = fakeNoiseKey(0xB)
        // The owner had observed 5 sequences from B under v1: the cutoff.
        DataManager(context).saveGroupHighestSequences(
            mapOf(GroupKeyManager.replayPersistenceKey(record.groupId, keyB, 1) to 5L)
        )
        sent.clear()
        posted.clear()

        val updated = manager.removeMember(record.groupId, keyB)
        assertNotNull(updated)
        updated!!
        assertEquals(2L, updated.rosterRevision)
        assertEquals(1L, updated.controlSequence)
        val bob = updated.memberForNoiseKey(keyB)!!
        assertEquals(GroupMemberStatus.REMOVED, bob.status)
        assertEquals(5L, updated.removalCutoffFor(keyB))
        assertEquals(mapOf(keyB to 5L), updated.removalCutoffs)

        // The key rotated: v2 stored, v1 still retained.
        assertNotNull(manager.keyBytes(record.groupId, 2))
        assertNotNull(manager.keyBytes(record.groupId, 1))

        // Bundle DM to the remaining member A only; the removal notice to B.
        val bundles = sent.filter { it.first.startsWith(GROUP_BUNDLE_DM_PREFIX) }
        val notices = sent.filter { it.first.startsWith(GROUP_REMOVAL_DM_PREFIX) }
        assertEquals(1, bundles.size)
        assertEquals(
            ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xA)),
            bundles[0].second
        )
        assertEquals(1, notices.size)
        assertEquals(
            ContactIdentityResolver.peerIdForNoiseKeyHex(keyB),
            notices[0].second
        )
        // The notice decodes and its signature verifies against the owner.
        val notice = GroupChat.decodeRemovalNotice(
            String(
                Base64.decode(
                    notices[0].first.removePrefix(GROUP_REMOVAL_DM_PREFIX),
                    Base64.URL_SAFE or Base64.NO_WRAP
                ),
                Charsets.UTF_8
            )
        )!!
        assertEquals(record.groupId, notice.groupId)
        assertEquals(2L, notice.rosterRevision)
        assertEquals(manager.ownNoiseKeyHex(), notice.ownerIdentity)
        val encryption = EncryptionService(context)
        assertTrue(notice.verifySignature(manager.ownSigningKeyHex()!!) { sig, data, key ->
            encryption.verifyEd25519Signature(sig, data, key)
        })

        // One `remove` control event, v2, carrying the cutoff.
        assertEquals(1, posted.size)
        val event = posted[0]
        assertEquals(GroupControlEvent.ACTION_REMOVE, event.action)
        assertEquals(2L, event.rosterRevision)
        assertEquals(2, event.currentKeyVersion)
        val delta = GroupChat.decodeRosterDelta(event.deltaJson)!!
        assertTrue(delta.added.isEmpty())
        assertEquals(1, delta.removed.size)
        assertEquals(keyB, delta.removed[0].noiseKeyHex)
        assertEquals(5L, delta.removed[0].cutoffSequence)
    }

    @Test
    fun `removeMember rejects the owner, a non-member, and an already-removed member`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)

        assertNull(manager.removeMember(record.groupId, manager.ownNoiseKeyHex()!!))
        assertNull(manager.removeMember(record.groupId, fakeNoiseKey(0x9)))
        assertNotNull(manager.removeMember(record.groupId, fakeNoiseKey(0xB)))
        assertNull(manager.removeMember(record.groupId, fakeNoiseKey(0xB)))
        assertEquals(2L, manager.getRecord(record.groupId)!!.rosterRevision)
    }

    @Test
    fun `addCandidates lists only contacts not already on the roster`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)
        val keyC = fakeNoiseKey(0xC)
        val keyD = fakeNoiseKey(0xD)
        addMutualFavorite(keyC, "%064x".format(0xC1), "Carol")
        addMutualFavorite(keyD, "%064x".format(0xD1), "Dave")

        val before = manager.addCandidates(record.groupId).map { it.noiseKeyHex }.toSet()
        assertEquals(setOf(keyC, keyD), before)

        manager.addMember(record.groupId, keyC)
        val after = manager.addCandidates(record.groupId).map { it.noiseKeyHex }.toSet()
        assertEquals(setOf(keyD), after)
    }

    @Test
    fun `addCandidates lists a removed member again but never an active member`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)
        val keyA = fakeNoiseKey(0xA)
        val keyB = fakeNoiseKey(0xB)

        manager.removeMember(record.groupId, keyB)
        val candidates = manager.addCandidates(record.groupId).map { it.noiseKeyHex }.toSet()
        assertTrue(keyB in candidates)
        assertFalse(keyA in candidates)
        assertFalse(manager.ownNoiseKeyHex()!! in candidates)
    }

    @Test
    fun `addMember re-adds a removed member with a fresh key and the full default name`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val keyA = fakeNoiseKey(0xA)
        val keyB = fakeNoiseKey(0xB)
        addMutualFavorite(keyA, "%064x".format(0xA1), "Alice")
        addMutualFavorite(keyB, "%064x".format(0xB1), "Bob")
        manager.dmSender = GroupKeyManager.DmSender { content, toPeerID, nickname, messageId ->
            sent += Triple(content, toPeerID, nickname)
            true
        }
        manager.controlEventPoster = { event ->
            posted += event
            true
        }
        val record = manager.createGroup(groupDefaultName(3), listOf(keyA, keyB))!!
        assertEquals("Group Chat(3)", record.groupName)
        // The owner had observed 5 sequences from B under v1: the cutoff.
        DataManager(context).saveGroupHighestSequences(
            mapOf(GroupKeyManager.replayPersistenceKey(record.groupId, keyB, 1) to 5L)
        )
        val removed = manager.removeMember(record.groupId, keyB)!!
        assertEquals("Group Chat(2)", removed.groupName)
        assertEquals(GroupMemberStatus.REMOVED, removed.memberForNoiseKey(keyB)!!.status)
        assertEquals(5L, removed.removalCutoffFor(keyB))
        sent.clear()
        posted.clear()

        val readded = manager.addMember(record.groupId, keyB)
        assertNotNull(readded)
        readded!!
        assertEquals(3, readded.members.size) // no duplicate entry
        assertEquals(3L, readded.rosterRevision)
        assertEquals(2L, readded.controlSequence)
        assertEquals("Group Chat(3)", readded.groupName)
        val bob = readded.memberForNoiseKey(keyB)!!
        assertEquals(GroupMemberStatus.ACTIVE, bob.status)
        assertEquals(3, bob.seq) // same roster slot as before
        assertNull(readded.removalCutoffFor(keyB))
        assertTrue(readded.removalCutoffs.isEmpty())

        // The key rotated to v3; v2 retained, v1 pruned.
        assertNotNull(manager.keyBytes(record.groupId, 3))
        assertNotNull(manager.keyBytes(record.groupId, 2))
        assertNull(manager.keyBytes(record.groupId, 1))
        assertEquals(setOf(2, 3), manager.retainedKeyVersions(record.groupId))

        // Bundle DM to the active members except the owner: A and B. No removal notice.
        val bundles = sent.filter { it.first.startsWith(GROUP_BUNDLE_DM_PREFIX) }
        val notices = sent.filter { it.first.startsWith(GROUP_REMOVAL_DM_PREFIX) }
        assertEquals(2, bundles.size)
        assertTrue(notices.isEmpty())
        val peerA = ContactIdentityResolver.peerIdForNoiseKeyHex(keyA)
        val peerB = ContactIdentityResolver.peerIdForNoiseKeyHex(keyB)
        assertEquals(setOf(peerA, peerB), bundles.map { it.second }.toSet())
        // The pushed bundle is v3, matches the new roster hash, and its
        // snapshot carries the re-added member ACTIVE with no cutoff.
        for ((content, _, _) in bundles) {
            val payload = GroupChat.decodeJoinPayload(
                String(Base64.decode(content.removePrefix(GROUP_BUNDLE_DM_PREFIX), Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            )!!
            assertEquals(3, payload.bundle.keyVersion)
            assertEquals(GroupChat.computeRosterHash(readded, 1, 3), payload.bundle.rosterHash)
            val snapshotRecord = GroupChat.decodeRecord(payload.snapshot!!.deltaJson!!)!!
            assertEquals(GroupMemberStatus.ACTIVE, snapshotRecord.memberForNoiseKey(keyB)!!.status)
            assertTrue(snapshotRecord.removalCutoffs.isEmpty())
        }

        // One roster-delta control event, v3, naming only the re-added member.
        assertEquals(1, posted.size)
        val event = posted[0]
        assertEquals(GroupControlEvent.ACTION_ROSTER_DELTA, event.action)
        assertEquals(3L, event.rosterRevision)
        assertEquals(3, event.currentKeyVersion)
        val delta = GroupChat.decodeRosterDelta(event.deltaJson)!!
        assertEquals(listOf(keyB), delta.added.map { it.noiseKeyHex })
        assertTrue(delta.removed.isEmpty())
    }

    @Test
    fun `re-added member consuming the re-add bundle holds only the new key`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)
        val keyB = fakeNoiseKey(0xB)
        manager.removeMember(record.groupId, keyB)
        sent.clear()
        posted.clear()
        manager.addMember(record.groupId, keyB)
        val readdBundle = sent.first { it.first.startsWith(GROUP_BUNDLE_DM_PREFIX) }.first

        // The removed member's client deleted the group on the removal
        // notice: record, keys, transcript, and outbox gone. Simulate
        // that local wipe, then consume the re-add bundle as a fresh join.
        manager.deleteGroupLocally(record.groupId)
        assertNull(manager.getRecord(record.groupId))
        assertNull(manager.keyBytes(record.groupId, 3))

        val ownerPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(manager.ownNoiseKeyHex()!!)
        assertTrue(manager.tryConsumeBundle(ownerPeerId, null, readdBundle))
        val stored = manager.getRecord(record.groupId)!!
        assertEquals(GroupMemberStatus.ACTIVE, stored.memberForNoiseKey(keyB)!!.status)
        assertTrue(stored.removalCutoffs.isEmpty())
        // Only the re-join key: the pre-removal keys are gone.
        assertEquals(setOf(3), manager.retainedKeyVersions(record.groupId))
        assertNotNull(manager.keyBytes(record.groupId, 3))
        assertNull(manager.keyBytes(record.groupId, 2))
        assertNull(manager.keyBytes(record.groupId, 1))
    }

    @Test
    fun `consumeRemovalNotice deletes the group only for a valid owner-signed notice`() {
        val sent = mutableListOf<Triple<String, String, String>>()
        val posted = mutableListOf<GroupControlEvent>()
        val record = createGroupWithAB(sent, posted)
        val keyB = fakeNoiseKey(0xB)
        manager.removeMember(record.groupId, keyB)
        val noticeContent = sent.first { it.first.startsWith(GROUP_REMOVAL_DM_PREFIX) }.first
        val ownerPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(manager.ownNoiseKeyHex()!!)
        val otherPeerId = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xA))
        val encryption = EncryptionService(context)

        // Tampered notice: consumed (never rendered) but the group stays.
        val tampered = noticeContent.dropLast(4) + "AAAA"
        assertTrue(manager.tryConsumeRemovalNotice(ownerPeerId, null, tampered))
        assertNotNull(manager.getRecord(record.groupId))

        // Valid notice from a non-owner sender: consumed, group stays.
        assertTrue(manager.tryConsumeRemovalNotice(otherPeerId, null, noticeContent))
        assertNotNull(manager.getRecord(record.groupId))

        // Validly signed notice for an unknown group: consumed, nothing deleted.
        val unknown = GroupRemovalNotice(
            groupId = GroupChat.generateGroupId(),
            rosterRevision = 9L,
            ownerIdentity = manager.ownNoiseKeyHex()!!
        ).withSignature { data -> encryption.signData(data) }!!
        val unknownContent = GROUP_REMOVAL_DM_PREFIX + Base64.encodeToString(
            GroupChat.encodeRemovalNotice(unknown).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        assertTrue(manager.tryConsumeRemovalNotice(ownerPeerId, null, unknownContent))
        assertNotNull(manager.getRecord(record.groupId))

        // Plain DM content is not a notice.
        assertFalse(manager.tryConsumeRemovalNotice(ownerPeerId, null, "hello"))

        // The valid notice, from the owner: the group is deleted locally.
        // (In production the notice is consumed by the removed member, not
        // the owner; the consumer logic is identical — this test drives it
        // through the owner's own manager.)
        assertTrue(manager.tryConsumeRemovalNotice(ownerPeerId, null, noticeContent))
        assertNull(manager.getRecord(record.groupId))
        assertNull(manager.keyBytes(record.groupId, 1))
        assertNull(manager.keyBytes(record.groupId, 2))
    }

    // MARK: - Pull recovery (S3)

    // Fixture: this device is the owner (so bundles sign with the local
    // key, same trick as the bundle tests above); member B is active,
    // member C is removed. Local state holds v1; the v2 bundle is what
    // a peer relays / the owner serves.
    private fun pullFixture(): Triple<GroupRecord, GroupRecord, ByteArray> {
        val ownNoise = manager.ownNoiseKeyHex()!!
        val ownNostr = manager.ownNostrPubkeyHex()!!
        val ownSigning = manager.ownSigningKeyHex()!!
        fun record(revision: Long) = GroupRecord(
            groupId = PULL_GROUP_ID,
            groupName = "Pull Test",
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = listOf(
                GroupMember(ownNoise, ownNostr, ownSigning, GroupRole.OWNER, GroupMemberStatus.ACTIVE, 1000L, 1),
                GroupMember(fakeNoiseKey(0xB), "%064x".format(0xB1), "", GroupRole.MEMBER, GroupMemberStatus.ACTIVE, 1000L, 2),
                GroupMember(fakeNoiseKey(0xC), "%064x".format(0xC1), "", GroupRole.MEMBER, GroupMemberStatus.REMOVED, 1000L, 3)
            ),
            latestAnnouncement = null,
            rosterRevision = revision,
            controlSequence = revision,
            createdAt = 1000L
        )
        return Triple(record(1L), record(2L), ByteArray(32) { 7 })
    }

    private fun bundleContent(record: GroupRecord, keyVersion: Int, keyBytes: ByteArray): String {
        val encryption = EncryptionService(context)
        val rosterHash = GroupChat.computeRosterHash(record, 1, keyVersion)!!
        val bundle = GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = keyVersion,
            keyHex = keyBytes.joinToString("") { "%02x".format(it) },
            rosterRevision = record.rosterRevision,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            previousKeyVersion = keyVersion - 1
        ).withSignature { data -> encryption.signData(data) }!!
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            rosterRevision = record.rosterRevision,
            controlSequence = record.controlSequence,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = keyVersion,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature { data -> encryption.signData(data) }!!
        return GROUP_BUNDLE_DM_PREFIX + Base64.encodeToString(
            GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot)).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
    }

    @Test
    fun `peer-served bundle from active member advances a known group`() {
        val (rev1, rev2, key2) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)
        var advancedGroup: String? = null
        manager.onBundleAdvanced = { advancedGroup = it }

        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xB))
        assertTrue(manager.tryConsumeBundle(peerId, null, bundleContent(rev2, 2, key2)))

        assertEquals(2L, manager.getRecord(rev1.groupId)?.rosterRevision)
        assertTrue(manager.keyBytes(rev1.groupId, 2)!!.contentEquals(key2))
        assertEquals(rev1.groupId, advancedGroup)
    }

    @Test
    fun `peer-served bundle from removed member is rejected`() {
        val (rev1, rev2, key2) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)

        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xC))
        assertTrue(manager.tryConsumeBundle(peerId, null, bundleContent(rev2, 2, key2)))

        assertEquals(1L, manager.getRecord(rev1.groupId)?.rosterRevision)
        assertNull(manager.keyBytes(rev1.groupId, 2))
    }

    @Test
    fun `peer-served bundle with substituted owner signing key is rejected`() {
        val (rev1, rev2, key2) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)
        // Snapshot claims a different owner signing key than our local
        // record: a forged roster must not substitute its own anchor.
        val forged = rev2.copy(
            members = rev2.members.map { member ->
                if (member.role == GroupRole.OWNER) {
                    member.copy(ed25519SigningKeyHex = fakeNoiseKey(0xF))
                } else {
                    member
                }
            }
        )
        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xB))
        assertTrue(manager.tryConsumeBundle(peerId, null, bundleContent(forged, 2, key2)))
        assertEquals(1L, manager.getRecord(rev1.groupId)?.rosterRevision)
        assertNull(manager.keyBytes(rev1.groupId, 2))
    }

    @Test
    fun `pull request from active member behind is served a bundle, removed and stranger are not`() {
        val (rev1, _, _) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)
        val sent = mutableListOf<Pair<String, String>>()
        manager.groupDmSender = GroupKeyManager.GroupDmSender { content, nostrPubkey, _ ->
            sent += content to nostrPubkey
            true
        }
        fun pullContent(knownVersion: Int) = GROUP_PULL_DM_PREFIX + Base64.encodeToString(
            GroupPullCodec.encode(
                GroupPullRequest(rev1.groupId, knownVersion, 0L, System.currentTimeMillis())
            ).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )

        // Active member B, behind (knows v0): served.
        assertTrue(manager.tryConsumePullRequest(null, "%064x".format(0xB1), pullContent(0)))
        assertEquals(1, sent.size)
        assertTrue(sent[0].first.startsWith(GROUP_BUNDLE_DM_PREFIX))
        assertEquals("%064x".format(0xB1), sent[0].second)

        // Same member again immediately: rate-limited.
        assertTrue(manager.tryConsumePullRequest(null, "%064x".format(0xB1), pullContent(0)))
        assertEquals(1, sent.size)

        // Removed member C: nothing.
        assertTrue(manager.tryConsumePullRequest(null, "%064x".format(0xC1), pullContent(0)))
        assertEquals(1, sent.size)

        // Stranger pubkey: nothing.
        assertTrue(manager.tryConsumePullRequest(null, "%064x".format(0x99), pullContent(0)))
        assertEquals(1, sent.size)

        // Plain DM is not a pull request.
        assertFalse(manager.tryConsumePullRequest(null, "%064x".format(0xB1), "hello"))
    }

    // MARK: - Roster-scoped identity resolution (profile sync)

    private fun rosterMember(
        noiseSeed: Int,
        nostrSeed: Int,
        status: GroupMemberStatus = GroupMemberStatus.ACTIVE
    ) = GroupMember(
        noiseKeyHex = fakeNoiseKey(noiseSeed),
        nostrPubkeyHex = fakeNoiseKey(nostrSeed),
        ed25519SigningKeyHex = fakeNoiseKey(noiseSeed + 1000),
        status = status
    )

    private fun rosterRecord(members: List<GroupMember>) = GroupRecord(
        groupId = "group_" + "a".repeat(64),
        groupName = "Group Chat(3)",
        ownerNoiseKeyHex = members.first().noiseKeyHex,
        members = members
    )

    @Test
    fun `group member resolves by nostr pubkey and peer id without contact`() {
        val own = rosterMember(1, 101)
        val other = rosterMember(2, 102)
        val records = listOf(rosterRecord(listOf(own, other)))

        assertEquals(
            ContactIdentityResolver.peerIdForNoiseKeyHex(other.noiseKeyHex),
            groupMemberPeerIdForNostrPubkey(records, own.noiseKeyHex, other.nostrPubkeyHex)
        )
        assertEquals(
            other.nostrPubkeyHex,
            groupMemberNostrPubkeyHexForPeerId(
                records, own.noiseKeyHex,
                ContactIdentityResolver.peerIdForNoiseKeyHex(other.noiseKeyHex)!!
            )
        )
    }

    @Test
    fun `roster resolution fails closed for strangers removed and left groups`() {
        val own = rosterMember(1, 101)
        val removed = rosterMember(2, 102, GroupMemberStatus.REMOVED)
        val strangerHex = fakeNoiseKey(999)

        // Removed member does not resolve.
        val withRemoved = listOf(rosterRecord(listOf(own, removed)))
        assertNull(groupMemberPeerIdForNostrPubkey(withRemoved, own.noiseKeyHex, removed.nostrPubkeyHex))
        // Stranger does not resolve.
        assertNull(groupMemberPeerIdForNostrPubkey(withRemoved, own.noiseKeyHex, strangerHex))
        // We are removed from the group: nobody in it resolves for us.
        val ownRemoved = rosterMember(1, 101, GroupMemberStatus.REMOVED)
        val active = rosterMember(2, 102)
        val leftGroup = listOf(rosterRecord(listOf(ownRemoved, active)))
        assertNull(groupMemberPeerIdForNostrPubkey(leftGroup, own.noiseKeyHex, active.nostrPubkeyHex))
        assertNull(
            groupMemberNostrPubkeyHexForPeerId(
                leftGroup, own.noiseKeyHex,
                ContactIdentityResolver.peerIdForNoiseKeyHex(active.noiseKeyHex)!!
            )
        )
        // Unknown own identity resolves nothing; self never resolves.
        val records = listOf(rosterRecord(listOf(own, active)))
        assertNull(groupMemberPeerIdForNostrPubkey(records, null, active.nostrPubkeyHex))
        assertNull(groupMemberPeerIdForNostrPubkey(records, own.noiseKeyHex, own.nostrPubkeyHex))
    }

    @Test
    fun `already-current pull requester gets an ack, not a bundle`() {
        val (rev1, _, _) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)
        val sent = mutableListOf<Pair<String, String>>()
        manager.groupDmSender = GroupKeyManager.GroupDmSender { content, nostrPubkey, _ ->
            sent += content to nostrPubkey
            true
        }
        // Member B already holds v1 rev 1: ack, no bundle.
        val content = GROUP_PULL_DM_PREFIX + Base64.encodeToString(
            GroupPullCodec.encode(
                GroupPullRequest(rev1.groupId, 1, 1L, System.currentTimeMillis())
            ).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        assertTrue(manager.tryConsumePullRequest(null, "%064x".format(0xB1), content))
        assertEquals(1, sent.size)
        assertTrue(sent[0].first.startsWith(GROUP_PULL_ACK_DM_PREFIX))
        val ackJson = String(
            Base64.decode(
                sent[0].first.removePrefix(GROUP_PULL_ACK_DM_PREFIX),
                Base64.URL_SAFE or Base64.NO_WRAP
            ),
            Charsets.UTF_8
        )
        val ack = GroupPullAckCodec.decode(ackJson)!!
        assertEquals(1, ack.keyVersion)
        assertEquals(1L, ack.rosterRevision)
    }

    @Test
    fun `pull ack DM is consumed, malformed ack never reaches transcript`() {
        val (rev1, _, _) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)
        fun ackContent(ack: GroupPullAck) = GROUP_PULL_ACK_DM_PREFIX + Base64.encodeToString(
            GroupPullAckCodec.encode(ack).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        // Active member B ack: consumed.
        assertTrue(
            manager.tryConsumePullRequest(
                null, "%064x".format(0xB1),
                ackContent(GroupPullAck(rev1.groupId, 1, 1L))
            )
        )
        // Stranger ack: consumed (ignored), never rendered.
        assertTrue(
            manager.tryConsumePullRequest(
                null, "%064x".format(0x99),
                ackContent(GroupPullAck(rev1.groupId, 9, 9L))
            )
        )
        // Malformed ack: consumed.
        assertTrue(
            manager.tryConsumePullRequest(
                null, "%064x".format(0xB1), GROUP_PULL_ACK_DM_PREFIX + "!!!"
            )
        )
    }

    @Test
    fun `equal-revision bundle does not refresh heal sync clock, advancing does`() {
        val (rev1, rev2, key2) = pullFixture()
        manager.saveRecord(rev1)
        manager.storeKeyVersion(rev1.groupId, 1, ByteArray(32) { 1 }, 1L)
        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(fakeNoiseKey(0xB))
        val dataManager = DataManager(context)
        fun lastSyncMs(): Long {
            val json = dataManager.loadGroupPullState() ?: return 0L
            val type = object :
                com.google.gson.reflect.TypeToken<Map<String, Map<String, Long>>>() {}.type
            val states: Map<String, Map<String, Long>> = gson.fromJson(json, type)
            return states[rev1.groupId]?.get("lastSyncMs") ?: 0L
        }

        // Advancing bundle (rev1 -> rev2, v1 -> v2): sync clock set.
        val before = System.currentTimeMillis()
        assertTrue(manager.tryConsumeBundle(peerId, null, bundleContent(rev2, 2, key2)))
        assertTrue(lastSyncMs() >= before)

        // Backdate the clock, then re-consume the SAME bundle (equal
        // revision, like an owner nickname re-push): clock must not move.
        val backdated = before - 2 * 60 * 60_000L
        dataManager.saveGroupPullState(
            gson.toJson(
                mapOf(
                    rev1.groupId to mapOf(
                        "lastSyncMs" to backdated,
                        "lastChainStartMs" to 0L,
                        "newerVersionSeenMs" to 0L,
                        "pendingKeyVersion" to 0L
                    )
                )
            )
        )
        assertTrue(manager.tryConsumeBundle(peerId, null, bundleContent(rev2, 2, key2)))
        assertEquals(backdated, lastSyncMs())
    }

    companion object {
        private val PULL_GROUP_ID = GroupChat.generateGroupId()
    }
}
