package com.bitchat.android.model

import java.security.MessageDigest
import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the group-chat model (GroupChat): group IDs, record/bundle/
 * control JSON round-trips, canonical signing bytes, the AES-GCM envelope,
 * key retention, and the replay tracker. No Android APIs are used, so these
 * run on the JVM in CI.
 *
 * Signing here uses a deterministic fake (SHA-256 of data + secret) so the
 * sign/verify plumbing — canonical bytes, tamper rejection — is covered
 * without a Context. Real Ed25519 signing is covered by
 * GroupKeyManagerTest (Robolectric), which signs through EncryptionService.
 */
class GroupChatTest {

    private fun sampleKey(random: SecureRandom = SecureRandom()): ByteArray {
        val key = ByteArray(GROUP_KEY_BYTES)
        random.nextBytes(key)
        return key
    }

    private fun sampleMember(seq: Int, suffix: String = "a"): GroupMember = GroupMember(
        noiseKeyHex = suffix.repeat(64),
        nostrPubkeyHex = "b".repeat(64),
        ed25519SigningKeyHex = "c".repeat(64),
        role = if (seq == 1) GroupRole.OWNER else GroupRole.MEMBER,
        status = GroupMemberStatus.ACTIVE,
        joinedAt = 1_700_000_000_000L,
        seq = seq
    )

    private fun sampleRecord(): GroupRecord = GroupRecord(
        groupId = GroupChat.generateGroupId(),
        groupName = "Weekend Riders",
        lifecycleStatus = GroupLifecycle.ACTIVE,
        ownerNoiseKeyHex = "a".repeat(64),
        members = listOf(sampleMember(1), sampleMember(2, "d")),
        latestAnnouncement = null,
        rosterRevision = 1L,
        controlSequence = 0L,
        createdAt = 1_700_000_000_000L
    )

    /** Fake signer: SHA-256(data + secret). The verifier recomputes it; the public key is ignored. */
    private val fakeSecret = "test-secret".toByteArray(Charsets.UTF_8)
    private val fakeSigner: (ByteArray) -> ByteArray? = { data ->
        MessageDigest.getInstance("SHA-256").digest(data + fakeSecret)
    }
    private val fakeVerifier: (ByteArray, ByteArray, ByteArray) -> Boolean = { signature, data, _ ->
        signature.contentEquals(MessageDigest.getInstance("SHA-256").digest(data + fakeSecret))
    }

    // MARK: - Group IDs

    @Test
    fun `generated group id is valid and 256-bit`() {
        val id = GroupChat.generateGroupId()
        assertTrue(GroupChat.isValidGroupId(id))
        assertTrue(GroupChat.isGroupId(id))
        assertEquals(6 + 64, id.length)
    }

    @Test
    fun `generated group ids differ`() {
        assertNotEquals(GroupChat.generateGroupId(), GroupChat.generateGroupId())
    }

    @Test
    fun `group id validation rejects bad forms`() {
        assertFalse(GroupChat.isValidGroupId("group_" + "a".repeat(63)))
        assertFalse(GroupChat.isValidGroupId("group_" + "a".repeat(65)))
        assertFalse(GroupChat.isValidGroupId("group_" + "g".repeat(64)))
        assertFalse(GroupChat.isValidGroupId("contact_" + "a".repeat(64)))
        assertFalse(GroupChat.isValidGroupId(""))
        assertFalse(GroupChat.isGroupId("contact_" + "a".repeat(64)))
    }

    // MARK: - Records

    @Test
    fun `record json round-trip preserves every field`() {
        val record = sampleRecord().copy(
            latestAnnouncement = GroupAnnouncement("Meet at 9", 2L, 1L, 1_700_000_000_100L)
        )
        val decoded = GroupChat.decodeRecord(GroupChat.encodeRecord(record))
        assertEquals(record, decoded)
    }

    @Test
    fun `record decode rejects a bad group id`() {
        val record = sampleRecord().copy(groupId = "not-a-group")
        assertNull(GroupChat.decodeRecord(GroupChat.encodeRecord(record)))
    }

    @Test
    fun `record decode rejects malformed json`() {
        assertNull(GroupChat.decodeRecord("{not json"))
        assertNull(GroupChat.decodeRecord(""))
    }

    @Test
    fun `records map round-trip drops malformed keys`() {
        val record = sampleRecord()
        val encoded = GroupChat.encodeRecords(mapOf(record.groupId to record, "bogus" to record))
        val decoded = GroupChat.decodeRecords(encoded)
        assertEquals(mapOf(record.groupId to record), decoded)
    }

    @Test
    fun `owner entry and active members resolve from the roster`() {
        val record = sampleRecord()
        assertEquals(1, record.ownerEntry()?.seq)
        assertEquals(2, record.activeMembers().size)
        assertEquals(2, record.memberForNoiseKey("d".repeat(64))?.seq)
        assertNull(record.memberForNoiseKey("e".repeat(64)))
        assertEquals(1, record.memberForNostrPubkey("b".repeat(64))?.seq)
    }

    @Test
    fun `roster hash is deterministic and changes with the roster`() {
        val record = sampleRecord()
        val hash = GroupChat.computeRosterHash(record, ownerEpoch = 1, currentKeyVersion = 1)
        assertNotNull(hash)
        assertEquals(hash, GroupChat.computeRosterHash(record, ownerEpoch = 1, currentKeyVersion = 1))
        val renamed = record.copy(groupName = "Other Name")
        assertNotEquals(hash, GroupChat.computeRosterHash(renamed, ownerEpoch = 1, currentKeyVersion = 1))
        val removed = record.copy(members = record.members.dropLast(1))
        assertNotEquals(hash, GroupChat.computeRosterHash(removed, ownerEpoch = 1, currentKeyVersion = 1))
        assertNotEquals(hash, GroupChat.computeRosterHash(record, ownerEpoch = 2, currentKeyVersion = 1))
    }

    // MARK: - Canonical bytes

    @Test
    fun `canonical bytes are deterministic and field-sensitive`() {
        val a = GroupChat.canonicalBytes("Domain", "x", "yy")
        val b = GroupChat.canonicalBytes("Domain", "x", "yy")
        assertArrayEquals(a, b)
        assertFalse(a.contentEquals(GroupChat.canonicalBytes("Domain", "x", "yz")))
        assertFalse(a.contentEquals(GroupChat.canonicalBytes("Other", "x", "yy")))
        // Length-prefixing keeps ("ab", "c") distinct from ("a", "bc").
        assertFalse(
            GroupChat.canonicalBytes("D", "ab", "c")
                .contentEquals(GroupChat.canonicalBytes("D", "a", "bc"))
        )
    }

    // MARK: - Key bundles

    private fun sampleBundle(): GroupKeyBundle {
        val record = sampleRecord()
        val rosterHash = GroupChat.computeRosterHash(record, ownerEpoch = 1, currentKeyVersion = 1)!!
        return GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = 1,
            keyHex = sampleKey().let { it.toHexString() },
            rosterRevision = 1L,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            previousKeyVersion = 0
        )
    }

    @Test
    fun `bundle json round-trip preserves every field`() {
        val bundle = sampleBundle().withSignature(fakeSigner)!!
        val decoded = GroupChat.decodeBundle(GroupChat.encodeBundle(bundle))
        assertEquals(bundle, decoded)
    }

    @Test
    fun `bundle signature verifies and tampering is rejected`() {
        val bundle = sampleBundle().withSignature(fakeSigner)!!
        assertTrue(bundle.verifySignature("c".repeat(64), fakeVerifier))
        // Tamper with the key after signing: the signature no longer matches.
        val tamperedKey = bundle.copy(keyHex = sampleKey().let { it.toHexString() })
        assertFalse(tamperedKey.verifySignature("c".repeat(64), fakeVerifier))
        // Tamper with the version after signing.
        assertFalse(bundle.copy(keyVersion = 2).verifySignature("c".repeat(64), fakeVerifier))
        // An unsigned bundle never verifies.
        assertFalse(sampleBundle().verifySignature("c".repeat(64), fakeVerifier))
        // A bad signature never verifies.
        assertFalse(bundle.copy(signatureHex = "00".repeat(32)).verifySignature("c".repeat(64), fakeVerifier))
    }

    @Test
    fun `bundle decode rejects a bad key`() {
        val bundle = sampleBundle().copy(keyHex = "zz")
        assertNull(GroupChat.decodeBundle(GroupChat.encodeBundle(bundle)))
    }

    // MARK: - Control events

    @Test
    fun `snapshot control event signs and verifies`() {
        val record = sampleRecord()
        val rosterHash = GroupChat.computeRosterHash(record, ownerEpoch = 1, currentKeyVersion = 1)!!
        val event = GroupControlEvent(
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
        ).withSignature(fakeSigner)!!
        assertTrue(event.verifySignature("c".repeat(64), fakeVerifier))
        // Tamper with the snapshot payload after signing.
        assertFalse(event.copy(deltaJson = "{}").verifySignature("c".repeat(64), fakeVerifier))
        val decoded = GroupChat.decodeControlEvent(GroupChat.encodeControlEvent(event))
        assertEquals(event, decoded)
        assertEquals(record, GroupChat.decodeRecord(decoded!!.deltaJson!!))
    }

    // MARK: - Message payload

    @Test
    fun `message payload round-trips`() {
        val messageBytes = "hello".toByteArray(Charsets.UTF_8)
        val encoded = GroupMessagePayload.encode(42L, messageBytes)!!
        val decoded = GroupMessagePayload.decode(encoded)!!
        assertEquals(42L, decoded.sequenceNumber)
        assertArrayEquals(messageBytes, decoded.messageBytes)
    }

    @Test
    fun `message payload over the ceiling is rejected, never truncated`() {
        val tooBig = ByteArray(GROUP_MAX_PLAINTEXT_BYTES) { 1 }
        assertNull(GroupMessagePayload.encode(1L, tooBig))
        val justFits = ByteArray(GROUP_MAX_PLAINTEXT_BYTES - 9) { 1 }
        assertNotNull(GroupMessagePayload.encode(1L, justFits))
    }

    @Test
    fun `message payload decode rejects bad versions and short input`() {
        val encoded = GroupMessagePayload.encode(7L, "x".toByteArray(Charsets.UTF_8))!!
        val wrongVersion = encoded.copyOf().also { it[0] = 2 }
        assertNull(GroupMessagePayload.decode(wrongVersion))
        assertNull(GroupMessagePayload.decode(ByteArray(8)))
        assertNull(GroupMessagePayload.decode(ByteArray(0)))
    }

    // MARK: - Envelope

    @Test
    fun `envelope round-trips with the right key and sender`() {
        val key = sampleKey()
        val nonce = GroupChat.freshNonce()
        val plaintext = GroupMessagePayload.encode(3L, "hi".toByteArray(Charsets.UTF_8))!!
        val groupId = GroupChat.generateGroupId()
        val sender = "a".repeat(64)
        val wire = GroupChat.sealEnvelope(
            marker = GROUP_MESSAGE_MARKER,
            keyBytes = key,
            nonce = nonce,
            groupId = groupId,
            senderNoiseKeyHex = sender,
            keyVersion = 1,
            plaintext = plaintext
        )!!
        val parsed = GroupChat.parseWireEnvelope(wire)!!
        assertEquals(GROUP_MESSAGE_MARKER, parsed.marker)
        assertEquals(1, parsed.keyVersion)
        assertArrayEquals(nonce, parsed.nonce)
        val opened = GroupChat.openEnvelope(parsed, key, groupId, sender)
        assertArrayEquals(plaintext, opened)
    }

    @Test
    fun `envelope open fails with the wrong key`() {
        val key = sampleKey()
        val groupId = GroupChat.generateGroupId()
        val wire = GroupChat.sealEnvelope(
            marker = GROUP_MESSAGE_MARKER,
            keyBytes = key,
            nonce = GroupChat.freshNonce(),
            groupId = groupId,
            senderNoiseKeyHex = "a".repeat(64),
            keyVersion = 1,
            plaintext = "hi".toByteArray(Charsets.UTF_8)
        )!!
        val parsed = GroupChat.parseWireEnvelope(wire)!!
        assertNull(GroupChat.openEnvelope(parsed, sampleKey(), groupId, "a".repeat(64)))
    }

    @Test
    fun `envelope open fails on tampered ciphertext`() {
        val key = sampleKey()
        val groupId = GroupChat.generateGroupId()
        val sender = "a".repeat(64)
        val wire = GroupChat.sealEnvelope(
            marker = GROUP_MESSAGE_MARKER,
            keyBytes = key,
            nonce = GroupChat.freshNonce(),
            groupId = groupId,
            senderNoiseKeyHex = sender,
            keyVersion = 1,
            plaintext = "hi".toByteArray(Charsets.UTF_8)
        )!!
        val tampered = wire.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        val parsed = GroupChat.parseWireEnvelope(tampered)!!
        assertNull(GroupChat.openEnvelope(parsed, key, groupId, sender))
    }

    @Test
    fun `envelope open fails when the AAD sender is wrong`() {
        val key = sampleKey()
        val groupId = GroupChat.generateGroupId()
        val wire = GroupChat.sealEnvelope(
            marker = GROUP_MESSAGE_MARKER,
            keyBytes = key,
            nonce = GroupChat.freshNonce(),
            groupId = groupId,
            senderNoiseKeyHex = "a".repeat(64),
            keyVersion = 1,
            plaintext = "hi".toByteArray(Charsets.UTF_8)
        )!!
        val parsed = GroupChat.parseWireEnvelope(wire)!!
        // A member encrypting as another member is rejected: the AAD is
        // rebuilt from the outer (roster-resolved) identity, not the claim.
        assertNull(GroupChat.openEnvelope(parsed, key, groupId, "d".repeat(64)))
        assertNull(GroupChat.openEnvelope(parsed, key, GroupChat.generateGroupId(), "a".repeat(64)))
    }

    @Test
    fun `envelope parse rejects malformed wire bytes`() {
        assertNull(GroupChat.parseWireEnvelope(ByteArray(0)))
        assertNull(GroupChat.parseWireEnvelope(ByteArray(10)))
        val key = sampleKey()
        val wire = GroupChat.sealEnvelope(
            marker = GROUP_MESSAGE_MARKER,
            keyBytes = key,
            nonce = GroupChat.freshNonce(),
            groupId = GroupChat.generateGroupId(),
            senderNoiseKeyHex = "a".repeat(64),
            keyVersion = 1,
            plaintext = "hi".toByteArray(Charsets.UTF_8)
        )!!
        // Unknown marker.
        assertNull(GroupChat.parseWireEnvelope(wire.copyOf().also { it[0] = 0x37 }))
        // Unknown protocol version.
        assertNull(GroupChat.parseWireEnvelope(wire.copyOf().also { it[1] = 2 }))
        // Control marker parses (the control path dispatches on it).
        val controlWire = GroupChat.sealEnvelope(
            marker = GROUP_CONTROL_MARKER,
            keyBytes = key,
            nonce = GroupChat.freshNonce(),
            groupId = GroupChat.generateGroupId(),
            senderNoiseKeyHex = "a".repeat(64),
            keyVersion = 1,
            plaintext = "x".toByteArray(Charsets.UTF_8)
        )!!
        assertEquals(GROUP_CONTROL_MARKER, GroupChat.parseWireEnvelope(controlWire)!!.marker)
    }

    @Test
    fun `fresh nonces differ`() {
        assertFalse(GroupChat.freshNonce().contentEquals(GroupChat.freshNonce()))
    }

    // MARK: - Key retention

    @Test
    fun `retention keeps current plus previous only`() {
        assertTrue(GroupChat.isKeyVersionRetained(5, 5))
        assertTrue(GroupChat.isKeyVersionRetained(4, 5))
        assertFalse(GroupChat.isKeyVersionRetained(3, 5))
        assertFalse(GroupChat.isKeyVersionRetained(6, 5))
        assertEquals(setOf(1), GroupChat.retainedVersions(1))
        assertEquals(setOf(2, 1), GroupChat.retainedVersions(2))
        assertEquals(setOf(5, 4), GroupChat.retainedVersions(5))
    }

    // MARK: - Replay tracker

    @Test
    fun `replay tracker accepts first, drops duplicate message id`() {
        val tracker = GroupReplayTracker()
        val sender = "a".repeat(64)
        assertTrue(tracker.shouldAccept(sender, 1, 1L, "msg-1"))
        assertFalse(tracker.shouldAccept(sender, 1, 1L, "msg-1"))
        // Same sequence under a different message id is also a replay.
        assertFalse(tracker.shouldAccept(sender, 1, 1L, "msg-2"))
    }

    @Test
    fun `replay tracker accepts higher sequences and in-window out-of-order`() {
        val tracker = GroupReplayTracker()
        val sender = "a".repeat(64)
        assertTrue(tracker.shouldAccept(sender, 1, 1L, "m1"))
        assertTrue(tracker.shouldAccept(sender, 1, 3L, "m3"))
        assertTrue(tracker.shouldAccept(sender, 1, 2L, "m2"))
        assertFalse(tracker.shouldAccept(sender, 1, 2L, "m2-again"))
        assertTrue(tracker.shouldAccept(sender, 1, 4L, "m4"))
    }

    @Test
    fun `replay tracker drops sequences below the window`() {
        val tracker = GroupReplayTracker()
        val sender = "a".repeat(64)
        assertTrue(tracker.shouldAccept(sender, 1, 1L, "m1"))
        assertTrue(tracker.shouldAccept(sender, 1, 2000L, "m2000"))
        // 1 is now below the 1024-sequence window ending at 2000.
        assertFalse(tracker.shouldAccept(sender, 1, 1L, "m1-late"))
        // A gap never drops a valid message: 1999 is in-window and unseen.
        assertTrue(tracker.shouldAccept(sender, 1, 1999L, "m1999"))
    }

    @Test
    fun `replay tracker scopes state per sender and key version`() {
        val tracker = GroupReplayTracker()
        assertTrue(tracker.shouldAccept("a".repeat(64), 1, 1L, "m1"))
        assertTrue(tracker.shouldAccept("d".repeat(64), 1, 1L, "m1"))
        assertTrue(tracker.shouldAccept("a".repeat(64), 2, 1L, "m1"))
        assertFalse(tracker.shouldAccept("a".repeat(64), 1, 1L, "m1-dup"))
    }

    @Test
    fun `replay tracker rejects blank message ids`() {
        val tracker = GroupReplayTracker()
        assertFalse(tracker.shouldAccept("a".repeat(64), 1, 1L, ""))
    }

    @Test
    fun `replay tracker highest sequences round-trip through restore`() {
        val tracker = GroupReplayTracker()
        val sender = "a".repeat(64)
        tracker.shouldAccept(sender, 1, 5L, "m5")
        tracker.shouldAccept(sender, 1, 6L, "m6")
        val restored = GroupReplayTracker()
        restored.restoreHighestSequences(tracker.highestSequences())
        // 5 is now at the highest for this sender, so it replays as seen.
        assertFalse(restored.shouldAccept(sender, 1, 5L, "m5-new"))
        assertTrue(restored.shouldAccept(sender, 1, 7L, "m7"))
    }

    // MARK: - Join payload

    @Test
    fun `join payload json round-trips`() {
        val bundle = sampleBundle().withSignature(fakeSigner)!!
        val record = sampleRecord()
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = bundle.groupId,
            ownerEpoch = 1,
            ownerIdentity = bundle.ownerIdentity,
            rosterRevision = 1L,
            controlSequence = 0L,
            previousRosterHash = "",
            resultingRosterHash = bundle.rosterHash,
            currentKeyVersion = 1,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature(fakeSigner)!!
        val payload = GroupJoinPayload(bundle, event)
        val decoded = GroupChat.decodeJoinPayload(GroupChat.encodeJoinPayload(payload))
        assertEquals(payload, decoded)
    }

    @Test
    fun `plain join payload carries no encoding marker and bundle-only omits snapshot`() {
        val bundle = sampleBundle().withSignature(fakeSigner)!!
        // At/below the threshold the wire bytes are unchanged: no
        // encoding marker field appears in a plain payload.
        val plain = GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, null))
        assertFalse(plain.contains("\"encoding\""))
        assertFalse(plain.contains("\"snapshot\""))
        val decoded = GroupChat.decodeJoinPayload(plain)
        assertEquals(bundle, decoded!!.bundle)
        assertNull(decoded.snapshot)
    }

    @Test
    fun `gzip join payload round-trips with explicit marker`() {
        val bundle = sampleBundle().withSignature(fakeSigner)!!
        val record = sampleRecord()
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = bundle.groupId,
            ownerEpoch = 1,
            ownerIdentity = bundle.ownerIdentity,
            rosterRevision = 1L,
            controlSequence = 0L,
            previousRosterHash = "",
            resultingRosterHash = bundle.rosterHash,
            currentKeyVersion = 1,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature(fakeSigner)!!
        val payload = GroupJoinPayload(bundle, event)
        val encoded = GroupChat.encodeJoinPayload(payload, gzip = true)
        assertTrue(encoded.contains("\"encoding\":\"$GROUP_JOIN_ENCODING_GZIP\""))
        assertEquals(payload, GroupChat.decodeJoinPayload(encoded))
    }

    @Test
    fun `corrupt gzip unknown encoding and nested gzip join payloads are rejected`() {
        val bundle = sampleBundle().withSignature(fakeSigner)!!
        val encoded = GroupChat.encodeJoinPayload(
            GroupJoinPayload(bundle, null), gzip = true
        )
        // Flip a Base64 char inside the data field.
        val dataStart = encoded.indexOf("\"data\":\"") + 8
        val flipped = encoded.substring(0, dataStart) +
            (if (encoded[dataStart] == 'A') 'B' else 'A') +
            encoded.substring(dataStart + 1)
        assertNull(GroupChat.decodeJoinPayload(flipped))
        // Unknown marker: fail closed, never sniff.
        assertNull(
            GroupChat.decodeJoinPayload(
                encoded.replace(GROUP_JOIN_ENCODING_GZIP, "zstd")
            )
        )
        // Nested gzip wrapper is not a payload.
        val inner = GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, null), gzip = true)
        // Re-wrap the inner wrapper JSON as if it were a payload.
        val nested = run {
            val bytes = java.io.ByteArrayOutputStream().also { out ->
                java.util.zip.GZIPOutputStream(out).use {
                    it.write(inner.toByteArray(Charsets.UTF_8))
                }
            }.toByteArray()
            "{\"encoding\":\"$GROUP_JOIN_ENCODING_GZIP\",\"data\":\"" +
                java.util.Base64.getEncoder().encodeToString(bytes) + "\"}"
        }
        assertNull(GroupChat.decodeJoinPayload(nested))
        // Garbage and a wrapper with no bundle.
        assertNull(GroupChat.decodeJoinPayload("not json"))
        assertNull(GroupChat.decodeJoinPayload("{\"encoding\":\"gzip\"}"))
    }

    @Test
    fun `oversize decompressed join payload is rejected`() {
        // A zip bomb: > cap of highly compressible bytes.
        val bomb = ByteArray(GROUP_JOIN_MAX_DECOMPRESSED_BYTES + 1) { 'a'.code.toByte() }
        val compressed = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(bomb) }
        }.toByteArray()
        val encoded = "{\"encoding\":\"$GROUP_JOIN_ENCODING_GZIP\",\"data\":\"" +
            java.util.Base64.getEncoder().encodeToString(compressed) + "\"}"
        assertNull(GroupChat.decodeJoinPayload(encoded))
    }

    @Test
    fun `snapshot push threshold boundary`() {
        assertEquals(100, GROUP_SNAPSHOT_PUSH_MAX_MEMBERS)
        assertTrue(groupSnapshotPushToAll(3))
        assertTrue(groupSnapshotPushToAll(GROUP_SNAPSHOT_PUSH_MAX_MEMBERS))
        assertFalse(groupSnapshotPushToAll(GROUP_SNAPSHOT_PUSH_MAX_MEMBERS + 1))
        assertFalse(groupSnapshotPushToAll(GROUP_MAX_MEMBERS))
    }

    // MARK: - S2: removal cutoffs, roster deltas, removal notices

    @Test
    fun `removal cutoff resolves per member and is case-insensitive`() {
        val record = sampleRecord().copy(
            removalCutoffs = mapOf("d".repeat(64) to 7L)
        )
        assertEquals(7L, record.removalCutoffFor("d".repeat(64)))
        assertEquals(7L, record.removalCutoffFor("D".repeat(64)))
        assertNull(record.removalCutoffFor("a".repeat(64)))
    }

    @Test
    fun `roster hash changes when a removal cutoff is added`() {
        val record = sampleRecord()
        val before = GroupChat.computeRosterHash(record, 1, 1)
        val after = GroupChat.computeRosterHash(
            record.copy(removalCutoffs = mapOf("d".repeat(64) to 7L)), 1, 2
        )
        assertNotNull(before)
        assertNotNull(after)
        assertNotEquals(before, after)
        // Same cutoffs in a different map order hash the same (sorted).
        val reordered = GroupChat.computeRosterHash(
            record.copy(removalCutoffs = mapOf("d".repeat(64) to 7L, "e".repeat(64) to 3L)), 1, 2
        )
        val reorderedAgain = GroupChat.computeRosterHash(
            record.copy(removalCutoffs = mapOf("e".repeat(64) to 3L, "d".repeat(64) to 7L)), 1, 2
        )
        assertEquals(reordered, reorderedAgain)
    }

    @Test
    fun `record decode normalizes a missing removal cutoffs map (S1 json)`() {
        val record = sampleRecord()
        // S1 wrote records before removalCutoffs existed: strip the field.
        val s1Json = GroupChat.encodeRecord(record).replace(",\"removalCutoffs\":{}", "")
        val decoded = GroupChat.decodeRecord(s1Json)
        assertNotNull(decoded)
        assertEquals(emptyMap<String, Long>(), decoded!!.removalCutoffs)
        assertNull(decoded.removalCutoffFor("d".repeat(64)))
    }

    @Test
    fun `roster hash ignores member nicknames and decode normalizes a missing nickname`() {
        val record = sampleRecord()
        val named = record.copy(
            members = record.members.map { it.copy(nickname = "Synced Name") }
        )
        // Nicknames are display-only: filling them in must not change
        // the hash, so a pre-nickname snapshot still verifies and the
        // owner can re-push names at the same revision.
        assertEquals(
            GroupChat.computeRosterHash(record, 1, 1),
            GroupChat.computeRosterHash(named, 1, 1)
        )
        // Records written before the nickname field decode with "".
        val oldJson = GroupChat.encodeRecord(record).replace(",\"nickname\":\"\"", "")
        val decoded = GroupChat.decodeRecord(oldJson)
        assertNotNull(decoded)
        assertTrue(decoded!!.members.all { it.nickname == "" })
        // And a named record round-trips its nicknames.
        val roundTripped = GroupChat.decodeRecord(GroupChat.encodeRecord(named))
        assertEquals("Synced Name", roundTripped!!.members.first().nickname)
    }

    @Test
    fun `roster delta json round-trips`() {
        val delta = GroupRosterDelta(
            added = listOf(sampleMember(3, "e")),
            removed = listOf(GroupRemovedEntry("d".repeat(64), 7L))
        )
        val decoded = GroupChat.decodeRosterDelta(GroupChat.encodeRosterDelta(delta))
        assertEquals(delta, decoded)
        assertNull(GroupChat.decodeRosterDelta("not json"))
        assertNull(GroupChat.decodeRosterDelta(null))
    }

    @Test
    fun `removal notice signs, verifies, and rejects tampering`() {
        val notice = GroupRemovalNotice(
            groupId = GroupChat.generateGroupId(),
            rosterRevision = 4L,
            ownerIdentity = "a".repeat(64)
        ).withSignature(fakeSigner)!!
        assertTrue(notice.verifySignature("c".repeat(64), fakeVerifier))
        // Tamper with the revision: the signature no longer matches.
        assertFalse(notice.copy(rosterRevision = 5L).verifySignature("c".repeat(64), fakeVerifier))
        // Tamper with the group: the signature no longer matches.
        assertFalse(notice.copy(groupId = GroupChat.generateGroupId()).verifySignature("c".repeat(64), fakeVerifier))
        // Unsigned: never verifies.
        assertFalse(
            GroupRemovalNotice(
                groupId = notice.groupId,
                rosterRevision = 4L,
                ownerIdentity = "a".repeat(64)
            ).verifySignature("c".repeat(64), fakeVerifier)
        )
        // Round-trip through JSON.
        val decoded = GroupChat.decodeRemovalNotice(GroupChat.encodeRemovalNotice(notice))
        assertEquals(notice, decoded)
        assertNull(GroupChat.decodeRemovalNotice("not json"))
    }

    @Test
    fun `creator join message names one invitee`() {
        assertEquals(
            "You invited Alice to the group chat",
            creatorJoinMessageText(listOf("Alice"))
        )
    }

    @Test
    fun `creator join message joins multiple invitees with commas`() {
        assertEquals(
            "You invited Alice, Bob, Carol to the group chat",
            creatorJoinMessageText(listOf("Alice", "Bob", "Carol"))
        )
    }

    @Test
    fun `invitee join message names the owner`() {
        assertEquals(
            "Alice invited you to the group chat",
            inviteeJoinMessageText("Alice")
        )
    }

    @Test
    fun `group join system message is a deterministic system message for the group`() {
        val groupId = GroupChat.generateGroupId()
        val message = groupJoinSystemMessage(groupId, "Alice invited you to the group chat")
        assertEquals("group-join-$groupId", message.id)
        assertEquals("system", message.sender)
        assertEquals("Alice invited you to the group chat", message.content)
        assertEquals(groupId, message.senderPeerID)
        assertTrue(message.isPrivate)
        assertFalse(message.isRelay)
        // Same group, same ID every time: the dedup key.
        assertEquals(message.id, groupJoinSystemMessage(groupId, "different text").id)
        // Different group, different ID.
        assertNotEquals(message.id, groupJoinSystemMessage(GroupChat.generateGroupId(), "Alice invited you to the group chat").id)
    }
}
