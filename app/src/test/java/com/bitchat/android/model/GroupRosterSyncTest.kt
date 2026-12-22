package com.bitchat.android.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S4 roster-sync acceptance: delta happy path, wrong previous hash,
 * tampered delta, revision gap → pull, snapshot fallback healing.
 * Synthetic members only. Signature verification lives in the
 * handler, so events here are unsigned.
 */
class GroupRosterSyncTest {

    private fun member(seq: Int, suffix: String, role: GroupRole = GroupRole.MEMBER) = GroupMember(
        noiseKeyHex = suffix.repeat(64),
        nostrPubkeyHex = "b".repeat(64),
        ed25519SigningKeyHex = "c".repeat(64),
        role = role,
        status = GroupMemberStatus.ACTIVE,
        joinedAt = 1_700_000_000_000L,
        seq = seq
    )

    private val owner = member(1, "a", GroupRole.OWNER)
    private val bob = member(2, "d")
    private val carol = member(3, "e")

    private fun record(
        members: List<GroupMember> = listOf(owner, bob),
        revision: Long = 1L,
        sequence: Long = 0L,
        name: String = "Group Chat(2)",
        cutoffs: Map<String, Long> = emptyMap()
    ) = GroupRecord(
        groupId = "group_" + "f".repeat(64),
        groupName = name,
        ownerNoiseKeyHex = owner.noiseKeyHex,
        members = members,
        rosterRevision = revision,
        controlSequence = sequence,
        createdAt = 1_700_000_000_000L,
        removalCutoffs = cutoffs
    )

    private fun hash(record: GroupRecord, version: Int): String =
        GroupChat.computeRosterHash(record, 1, version)!!

    /** Add-carol delta event from [local] (v1) to the 3-member roster (v2). */
    private fun addDelta(local: GroupRecord, delta: GroupRosterDelta): GroupControlEvent {
        val resulting = record(
            members = listOf(owner, bob, carol),
            revision = local.rosterRevision + 1,
            sequence = local.controlSequence + 1,
            name = "Group Chat(3)"
        )
        return GroupControlEvent(
            action = GroupControlEvent.ACTION_ROSTER_DELTA,
            groupId = local.groupId,
            ownerEpoch = 1,
            ownerIdentity = owner.noiseKeyHex,
            rosterRevision = resulting.rosterRevision,
            controlSequence = resulting.controlSequence,
            previousRosterHash = hash(local, 1),
            resultingRosterHash = hash(resulting, 2),
            currentKeyVersion = 2,
            deltaJson = GroupChat.encodeRosterDelta(delta)
        )
    }

    @Test
    fun deltaAddAppliesAndSyncsDefaultName() {
        val local = record()
        val outcome = applyRosterDelta(local, addDelta(local, GroupRosterDelta(added = listOf(carol))))
        assertTrue(outcome.advanced)
        assertFalse(outcome.needsPull)
        assertNotNull(outcome.record)
        assertEquals(3, outcome.record!!.activeMembers().size)
        assertEquals("Group Chat(3)", outcome.record.groupName)
        assertEquals(2L, outcome.record.rosterRevision)
    }

    @Test
    fun deltaRemoveAppliesWithCutoff() {
        val local = record(members = listOf(owner, bob, carol), revision = 2L, sequence = 1L, name = "Group Chat(3)")
        val resulting = record(
            members = listOf(owner, bob, carol.copy(status = GroupMemberStatus.REMOVED)),
            revision = 3L,
            sequence = 2L,
            name = "Group Chat(2)",
            cutoffs = mapOf(carol.noiseKeyHex to 7L)
        )
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_REMOVE,
            groupId = local.groupId,
            ownerEpoch = 1,
            ownerIdentity = owner.noiseKeyHex,
            rosterRevision = 3L,
            controlSequence = 2L,
            previousRosterHash = hash(local, 2),
            resultingRosterHash = hash(resulting, 3),
            currentKeyVersion = 3,
            deltaJson = GroupChat.encodeRosterDelta(
                GroupRosterDelta(removed = listOf(GroupRemovedEntry(carol.noiseKeyHex, 7L)))
            )
        )
        val outcome = applyRosterDelta(local, event)
        assertTrue(outcome.advanced)
        assertEquals(GroupMemberStatus.REMOVED, outcome.record!!.memberForNoiseKey(carol.noiseKeyHex)!!.status)
        assertEquals(7L, outcome.record.removalCutoffFor(carol.noiseKeyHex))
        assertEquals("Group Chat(2)", outcome.record.groupName)
    }

    @Test
    fun wrongPreviousHashRejectedWithPull() {
        val local = record()
        val event = addDelta(local, GroupRosterDelta(added = listOf(carol)))
            .copy(previousRosterHash = "0".repeat(64))
        val outcome = applyRosterDelta(local, event)
        assertNull(outcome.record)
        assertTrue(outcome.needsPull)
    }

    @Test
    fun tamperedDeltaRejectedWithPull() {
        val local = record()
        // Carol's seq altered after the owner hashed the resulting roster.
        val event = addDelta(local, GroupRosterDelta(added = listOf(carol.copy(seq = 9))))
        val outcome = applyRosterDelta(local, event)
        assertNull(outcome.record)
        assertTrue(outcome.needsPull)
    }

    @Test
    fun revisionGapRejectedWithPull() {
        val local = record()
        val event = addDelta(local, GroupRosterDelta(added = listOf(carol)))
            .copy(rosterRevision = local.rosterRevision + 2)
        val outcome = applyRosterDelta(local, event)
        assertNull(outcome.record)
        assertTrue(outcome.needsPull)
    }

    @Test
    fun duplicateDeltaAlreadyAppliedIsNoOp() {
        val local = record(
            members = listOf(owner, bob, carol), revision = 2L, sequence = 1L, name = "Group Chat(3)"
        )
        val before = record()
        val outcome = applyRosterDelta(local, addDelta(before, GroupRosterDelta(added = listOf(carol))))
        assertNull(outcome.record)
        assertFalse(outcome.needsPull)
    }

    @Test
    fun snapshotHealsMissedRevisions() {
        val local = record()
        val snapshotRecord = record(
            members = listOf(owner, bob, carol), revision = 4L, sequence = 5L, name = "Renamed"
        )
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = local.groupId,
            ownerEpoch = 1,
            ownerIdentity = owner.noiseKeyHex,
            rosterRevision = 4L,
            controlSequence = 5L,
            previousRosterHash = "",
            resultingRosterHash = hash(snapshotRecord, 4),
            currentKeyVersion = 4,
            deltaJson = GroupChat.encodeRecord(snapshotRecord)
        )
        val outcome = applyRosterSnapshot(local, event)
        assertTrue(outcome.advanced)
        assertEquals(snapshotRecord, outcome.record)
    }

    @Test
    fun staleSnapshotNeverOverwritesNewer() {
        val local = record(revision = 4L, sequence = 5L)
        val stale = record(revision = 2L, sequence = 1L)
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = local.groupId,
            ownerEpoch = 1,
            ownerIdentity = owner.noiseKeyHex,
            rosterRevision = 2L,
            controlSequence = 1L,
            previousRosterHash = "",
            resultingRosterHash = hash(stale, 2),
            currentKeyVersion = 2,
            deltaJson = GroupChat.encodeRecord(stale)
        )
        val outcome = applyRosterSnapshot(local, event)
        assertNull(outcome.record)
        assertFalse(outcome.needsPull)
    }

    @Test
    fun tamperedSnapshotRejectedWithPull() {
        val local = record()
        val snapshotRecord = record(revision = 2L, sequence = 1L, name = "Renamed")
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = local.groupId,
            ownerEpoch = 1,
            ownerIdentity = owner.noiseKeyHex,
            rosterRevision = 2L,
            controlSequence = 1L,
            previousRosterHash = "",
            resultingRosterHash = "0".repeat(64),
            currentKeyVersion = 2,
            deltaJson = GroupChat.encodeRecord(snapshotRecord)
        )
        val outcome = applyRosterSnapshot(local, event)
        assertNull(outcome.record)
        assertTrue(outcome.needsPull)
    }
}
