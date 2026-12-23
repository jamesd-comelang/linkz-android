package com.bitchat.android.qa

import com.bitchat.android.model.GROUP_BUNDLE_DM_PREFIX
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_MAX_MEMBERS
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRosterDelta
import com.bitchat.android.model.applyRosterDelta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 500-phone scale tests over [FakeRelay] (docs/qa-harness.md).
 *
 * Same seam as [QaScenarioTest]: production model/codec/crypto code,
 * Android-coupled glue modelled. Cap enforcement lives in that glue
 * (`GroupKeyManager.addMember`), so the cap test documents exactly
 * which layers enforce 500 and which do not, instead of pretending
 * the harness ran the manager.
 *
 * Each test prints `[scale] <name> <ms>ms` plus wire sizes so CI logs
 * carry the numbers. If total runtime ever makes these too slow for
 * every CI run, move this class behind a nightly job — do not delete
 * the coverage silently.
 */
class QaScaleTest {

    private class World(val size: Int = GROUP_MAX_MEMBERS) {
        val relay = FakeRelay()
        val phones: List<FakePhone>
        val owner: FakePhone get() = phones[0]

        init {
            val keygenStart = System.nanoTime()
            phones = (0 until size).map { FakePhone("P$it", relay) }
            println("[scale] keygen $size phones ${elapsedMs(keygenStart)}ms")
            val createStart = System.nanoTime()
            owner.createGroup(phones.drop(1))
            println("[scale] createGroup($size) incl. bootstrap snapshot fan-out " +
                "${elapsedMs(createStart)}ms")
        }

        fun sample(): List<FakePhone> =
            listOf(phones[1], phones[size / 2], phones[size - 1])
    }

    companion object {
        fun elapsedMs(startNanos: Long): Long =
            (System.nanoTime() - startNanos) / 1_000_000
    }

    private fun timed(name: String, block: () -> Unit) {
        val start = System.nanoTime()
        block()
        println("[scale] $name ${elapsedMs(start)}ms")
    }

    // ---------- 1: cap ----------

    @Test
    fun capIs500AndReceiverLayerDoesNotEnforceIt() = timed("cap") {
        assertEquals(500, GROUP_MAX_MEMBERS)
        val w = World()
        assertEquals(500, w.owner.groupRecord!!.activeMembers().size)
        for (phone in w.sample()) {
            assertEquals(500, phone.groupRecord!!.activeMembers().size)
            assertEquals(1, phone.currentKeyVersion)
        }

        // Production enforcement, by source inspection (Android-coupled
        // glue this harness cannot execute): GroupKeyManager.addMember
        // rejects a NEW member when record.members.size >=
        // GROUP_MAX_MEMBERS (re-add of a tombstone consumes no slot).
        // GroupKeyManager.createGroup checks only the minimum invitee
        // count — no cap check at creation.
        //
        // What this harness CAN execute is the receiver layer, and it
        // does not enforce the cap: an owner-signed delta adding a
        // 501st member applies cleanly on a member phone. A buggy or
        // malicious owner client can therefore push a roster past 500
        // and every receiver accepts it. Documented, not fixed here —
        // production code is out of scope for the QA harness.
        val extra = FakePhone("P500", w.relay)
        val local = w.sample()[0].groupRecord!!
        val entry = extra.memberEntry(501)
        val resulting = local.copy(
            members = local.members + entry,
            // Owner's default-name sync, mirrored by rosterAfterDelta.
            groupName = "Group Chat(501)",
            rosterRevision = local.rosterRevision + 1,
            controlSequence = local.controlSequence + 1
        )
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_ROSTER_DELTA,
            groupId = local.groupId,
            ownerEpoch = 1,
            ownerIdentity = w.owner.noiseKeyHex,
            rosterRevision = resulting.rosterRevision,
            controlSequence = resulting.controlSequence,
            previousRosterHash = GroupChat.computeRosterHash(local, 1, 1)!!,
            resultingRosterHash = GroupChat.computeRosterHash(resulting, 1, 2)!!,
            currentKeyVersion = 2,
            deltaJson = GroupChat.encodeRosterDelta(
                GroupRosterDelta(added = listOf(entry))
            )
        ).withSignature { w.owner.sign(it) }!!
        val outcome = applyRosterDelta(local, event)
        assertNotNull("501st-member delta outcome: ${outcome.reason}", outcome.record)
        assertEquals(501, outcome.record!!.activeMembers().size)
        println("[scale] FINDING receiver accepts 501-member roster; " +
            "cap enforced only in GroupKeyManager.addMember, " +
            "not in createGroup, not on receipt")
    }

    // ---------- 2: roster delta at 500 ----------

    @Test
    fun rosterDeltaAt500AppliesAndHashVerifies() {
        val w = World()
        val victim = w.phones[250]
        timed("removeMember(500) bundle-only fan-out + delta") {
            w.owner.removeMember(victim)
        }

        val ownerHash = GroupChat.computeRosterHash(w.owner.groupRecord!!, 1, 2)
        for (phone in w.sample()) {
            val record = phone.groupRecord!!
            assertEquals(2L, record.rosterRevision)
            assertEquals(499, record.activeMembers().size)
            assertEquals(
                GroupMemberStatus.REMOVED,
                record.memberForNoiseKey(victim.noiseKeyHex)!!.status
            )
            assertEquals(ownerHash, GroupChat.computeRosterHash(record, 1, 2))
            assertFalse(phone.lastRosterOutcomeNeedsPull)
        }

        val delta = w.relay.events(GROUP_BROADCAST_KIND).last()
        // Snapshot DMs are deliver-and-drop in FakeRelay; wire sizes
        // come from the recorded DM metadata, byte-exact. Creation
        // bootstrap DMs carry the gzip snapshot; the removal push
        // above the threshold is bundle-only.
        val dms = w.relay.dmStats
            .filter { it.head.startsWith(GROUP_BUNDLE_DM_PREFIX) }
        val bootstrapBytes = dms.maxOf { it.bytes }
        val bundleOnlyBytes = dms.minOf { it.bytes }
        println("[scale] wire sizes at 500: delta=" +
            "${delta.content.toByteArray(Charsets.UTF_8).size}B " +
            "bootstrapGzipSnapshotDm=${bootstrapBytes}B " +
            "bundleOnlyDm=${bundleOnlyBytes}B")
        // Gzip bootstrap DM (prefix + Base64url of the gzip wrapper)
        // vs the ~187 KB plain snapshot DM before Option A.
        assertTrue("bootstrap ${bootstrapBytes}B", bootstrapBytes in 50_000..160_000)
        assertTrue("bundle-only ${bundleOnlyBytes}B", bundleOnlyBytes < 2_000)
    }

    // ---------- 3: key rotation at 500 ----------

    @Test
    fun keyRotationAt500LocksOutRemovedMember() {
        val w = World()
        val victim = w.phones[400]
        val dmsBefore = w.relay.dmStats.size
        var fanOutBytes = 0L
        timed("rotation fan-out to 498 members") {
            w.owner.removeMember(victim)
            fanOutBytes = w.relay.dmStats.drop(dmsBefore)
                .sumOf { it.bytes.toLong() }
        }
        println("[scale] rotation DM fan-out: ${w.relay.dmStats.size - dmsBefore} " +
            "DMs, $fanOutBytes bytes total (was 996 DMs / ~93MB before Option A)")
        // Bundle-only push to 498 remaining members: order-of-
        // magnitude drop from the ~93 MB snapshot fan-out.
        assertEquals(498, w.relay.dmStats.size - dmsBefore)
        assertTrue("fan-out $fanOutBytes bytes", fanOutBytes < 1_000_000)

        assertEquals(1, victim.currentKeyVersion)
        assertFalse(victim.hasGroupKey(2))
        for (phone in w.sample()) assertEquals(2, phone.currentKeyVersion)

        w.owner.sendGroupMessage("epoch2 secret")
        assertFalse("epoch2 secret" in victim.groupPlaintexts)
        for (phone in w.sample()) {
            assertTrue("epoch2 secret" in phone.groupPlaintexts)
        }
    }

    // ---------- 4: offline heal at scale ----------

    @Test
    fun fiftyOfflineMembersHealByPullAfterRotation() {
        val w = World()
        val offline = w.phones.subList(1, 51)
        offline.forEach { it.online = false }
        // Rotation while 50 are offline: their bundle/snapshot DMs are
        // lost (fake-relay DM modelling), delta replays on reconnect.
        w.owner.removeMember(w.phones[499])
        for (phone in offline) assertEquals(1, phone.currentKeyVersion)

        timed("50 reconnect + pull heal") {
            offline.forEach { it.online = true }
            // Delta replay heals the roster, not the key.
            for (phone in offline) {
                assertEquals(2L, phone.groupRecord!!.rosterRevision)
                assertEquals(1, phone.currentKeyVersion)
            }
            offline.forEach { it.pullGroup() }
        }
        for (phone in offline) {
            assertEquals(2, phone.currentKeyVersion)
            assertTrue(phone.hasGroupKey(2))
        }
        w.owner.sendGroupMessage("after heal")
        for (phone in offline) {
            assertTrue("after heal" in phone.groupPlaintexts)
        }
    }

    // ---------- 5: broadcast decrypt, all 500 ----------

    @Test
    fun broadcastMessageDecryptsOnAll500Phones() {
        val w = World()
        timed("broadcast 1 message to 500") {
            w.owner.sendGroupMessage("hello 500")
        }
        val received = w.phones.count { "hello 500" in it.groupPlaintexts }
        assertEquals(500, received)
    }

    // ---------- 6: missed delta at 500 heals by pull (Option A) ----------

    @Test
    fun missedDeltaAt500BundleOnlyThenPullHeals() {
        val w = World()
        val victim = w.phones[10]
        // Victim receives bundle-only DMs but misses both deltas.
        victim.muteGroupBroadcasts = true
        w.owner.removeMember(w.phones[499])
        assertEquals(2, victim.currentKeyVersion)
        assertEquals(1L, victim.groupRecord!!.rosterRevision)
        assertTrue(victim.bundleOnlyRosterMismatch)
        w.owner.removeMember(w.phones[498])
        assertEquals(3, victim.currentKeyVersion)
        assertEquals(1L, victim.groupRecord!!.rosterRevision)
        victim.muteGroupBroadcasts = false

        // Pull: owner serves the gzip snapshot, roster reconciles.
        val dmsBefore = w.relay.dmStats.size
        victim.pullGroup()
        assertEquals(3L, victim.groupRecord!!.rosterRevision)
        assertEquals(498, victim.groupRecord!!.activeMembers().size)
        assertFalse(victim.bundleOnlyRosterMismatch)
        val ownerHash = GroupChat.computeRosterHash(w.owner.groupRecord!!, 1, 3)
        assertEquals(ownerHash, GroupChat.computeRosterHash(victim.groupRecord!!, 1, 3))
        val pullBytes = w.relay.dmStats.drop(dmsBefore).maxOf { it.bytes }
        println("[scale] missed-delta pull snapshot DM ${pullBytes}B (gzip)")
        assertTrue("pull snapshot ${pullBytes}B", pullBytes in 50_000..160_000)
    }

    // ---------- 7: non-owner pull responder serves bundle-only ----------

    @Test
    fun nonOwnerPullResponderServesBundleOnlyThenOwnerHealsRoster() {
        val w = World()
        val victim = w.phones[10]
        victim.online = false
        w.owner.removeMember(w.phones[499])
        victim.muteGroupBroadcasts = true
        victim.online = true // delta replay dropped (muted); key still v1
        victim.muteGroupBroadcasts = false
        assertEquals(1, victim.currentKeyVersion)
        assertEquals(1L, victim.groupRecord!!.rosterRevision)

        // Owner offline: first non-owner responder relays its stored
        // bundle-only payload — key advances, roster still behind.
        w.owner.online = false
        victim.pullGroup()
        assertEquals(2, victim.currentKeyVersion)
        assertEquals(1L, victim.groupRecord!!.rosterRevision)
        assertTrue(victim.bundleOnlyRosterMismatch)

        // Owner back: pull serves the snapshot and the roster heals.
        w.owner.online = true
        victim.pullGroup()
        assertEquals(2L, victim.groupRecord!!.rosterRevision)
        assertFalse(victim.bundleOnlyRosterMismatch)
    }

    // ---------- 8: bootstrap added member at 500 ----------

    @Test
    fun addedMemberBootstrapGzipSnapshotExistingGetBundleOnly() {
        val w = World(499)
        val newcomer = FakePhone("P499", w.relay)
        val dmsBefore = w.relay.dmStats.size
        timed("addMember 499->500") { w.owner.addMember(newcomer) }

        assertEquals(500, newcomer.groupRecord!!.activeMembers().size)
        assertEquals(2, newcomer.currentKeyVersion)
        val ownerHash = GroupChat.computeRosterHash(w.owner.groupRecord!!, 1, 2)
        assertEquals(
            ownerHash, GroupChat.computeRosterHash(newcomer.groupRecord!!, 1, 2)
        )
        // Exactly one snapshot DM (to the newcomer); the other 498
        // pushes are bundle-only.
        val pushDms = w.relay.dmStats.drop(dmsBefore)
        assertEquals(499, pushDms.size)
        assertEquals(1, pushDms.count { it.bytes > 50_000 })
        assertEquals(498, pushDms.count { it.bytes < 2_000 })
        println("[scale] bootstrap snapshot DM ${pushDms.maxOf { it.bytes }}B, " +
            "bundle-only ${pushDms.minOf { it.bytes }}B")

        w.owner.sendGroupMessage("welcome newcomer")
        assertTrue("welcome newcomer" in newcomer.groupPlaintexts)
        for (phone in w.sample()) {
            assertTrue("welcome newcomer" in phone.groupPlaintexts)
        }
    }

    // ---------- 9: threshold boundary push shape ----------

    @Test
    fun thresholdBoundarySnapshotPushVsBundleOnly() {
        // At threshold (100): legacy bundle+snapshot push to all.
        val at = World(100)
        var dmsBefore = at.relay.dmStats.size
        at.owner.removeMember(at.phones[99])
        var pushDms = at.relay.dmStats.drop(dmsBefore)
        assertEquals(98, pushDms.size)
        assertTrue(
            "at-threshold DMs carry snapshot: ${pushDms.map { it.bytes }}",
            pushDms.all { it.bytes > 10_000 }
        )
        assertEquals(2L, at.sample()[0].groupRecord!!.rosterRevision)

        // Above threshold (101): bundle-only to existing members,
        // roster arrives via the delta.
        val above = World(101)
        dmsBefore = above.relay.dmStats.size
        above.owner.removeMember(above.phones[100])
        pushDms = above.relay.dmStats.drop(dmsBefore)
        assertEquals(99, pushDms.size)
        assertTrue(
            "above-threshold DMs bundle-only: ${pushDms.map { it.bytes }}",
            pushDms.all { it.bytes < 2_000 }
        )
        assertEquals(2L, above.sample()[0].groupRecord!!.rosterRevision)
        assertEquals(100, above.sample()[0].groupRecord!!.activeMembers().size)
        println("[scale] threshold: 100 -> snapshot push, 101 -> bundle-only")
    }
}
