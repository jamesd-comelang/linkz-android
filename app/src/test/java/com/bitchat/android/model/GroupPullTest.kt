package com.bitchat.android.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S3 pull recovery pure logic: responder order (owner first, then
 * roster seq), authorization (active only, fail closed), heal gating,
 * response rate limiting, request codec. Synthetic identities only.
 */
class GroupPullTest {

    private fun noise(seed: Int): String = "%064x".format(seed.toLong())
    private fun nostr(seed: Int): String = "%064x".format((seed + 1000).toLong())

    private fun member(
        seed: Int,
        seq: Int,
        role: GroupRole = GroupRole.MEMBER,
        status: GroupMemberStatus = GroupMemberStatus.ACTIVE,
        nostrPubkey: String = nostr(seed)
    ) = GroupMember(
        noiseKeyHex = noise(seed),
        nostrPubkeyHex = nostrPubkey,
        ed25519SigningKeyHex = if (role == GroupRole.OWNER) noise(99) else "",
        role = role,
        status = status,
        joinedAt = 1_700_000_000_000L,
        seq = seq
    )

    private fun record(members: List<GroupMember>, revision: Long = 5L) = GroupRecord(
        groupId = GroupChat.generateGroupId(),
        groupName = "Group Chat(${members.size})",
        lifecycleStatus = GroupLifecycle.ACTIVE,
        ownerNoiseKeyHex = noise(1),
        members = members,
        rosterRevision = revision,
        controlSequence = revision,
        createdAt = 1_700_000_000_000L
    )

    // MARK: - Responder order

    @Test
    fun `owner first then seq order, self and tombstones and keyless skipped`() {
        val owner = member(1, seq = 1, role = GroupRole.OWNER)
        val self = member(2, seq = 2)
        val third = member(3, seq = 3)
        val removed = member(4, seq = 4, status = GroupMemberStatus.REMOVED)
        val keyless = member(5, seq = 5, nostrPubkey = "")
        val sixth = member(6, seq = 6)
        // Roster deliberately not in seq order.
        val record = record(listOf(sixth, removed, third, self, keyless, owner))

        val order = groupPullResponderOrder(record, ownNoiseKeyHex = noise(2))

        assertEquals(listOf(noise(1), noise(3), noise(6)), order.map { it.noiseKeyHex })
    }

    @Test
    fun `owner is self - members only, still seq order`() {
        val owner = member(1, seq = 1, role = GroupRole.OWNER)
        val second = member(2, seq = 2)
        val third = member(3, seq = 3)
        val order = groupPullResponderOrder(record(listOf(third, owner, second)), noise(1))
        assertEquals(listOf(noise(2), noise(3)), order.map { it.noiseKeyHex })
    }

    // MARK: - Authorization

    private fun request(record: GroupRecord, knownVersion: Int, knownRevision: Long) =
        GroupPullRequest(record.groupId, knownVersion, knownRevision, requestedAtMs = 1L)

    @Test
    fun `active member behind us is served`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER), member(2, 2)))
        val decision = authorizeGroupPull(record, nostr(2), request(record, 1, 3L), ourCurrentKeyVersion = 2)
        assertTrue(decision is GroupPullDecision.Serve)
    }

    @Test
    fun `removed member gets nothing`() {
        val record = record(
            listOf(
                member(1, 1, GroupRole.OWNER),
                member(2, 2, status = GroupMemberStatus.REMOVED)
            )
        )
        val decision = authorizeGroupPull(record, nostr(2), request(record, 1, 3L), ourCurrentKeyVersion = 2)
        assertTrue(decision is GroupPullDecision.DenyNotActiveMember)
    }

    @Test
    fun `left member and non-member and unknown pubkey get nothing`() {
        val record = record(
            listOf(
                member(1, 1, GroupRole.OWNER),
                member(2, 2, status = GroupMemberStatus.LEFT)
            )
        )
        assertTrue(
            authorizeGroupPull(record, nostr(2), request(record, 1, 3L), 2)
                is GroupPullDecision.DenyNotActiveMember
        )
        assertTrue(
            authorizeGroupPull(record, nostr(42), request(record, 1, 3L), 2)
                is GroupPullDecision.DenyNotActiveMember
        )
        assertTrue(
            authorizeGroupPull(record, null, request(record, 1, 3L), 2)
                is GroupPullDecision.DenyNotActiveMember
        )
        assertTrue(
            authorizeGroupPull(record, "", request(record, 1, 3L), 2)
                is GroupPullDecision.DenyNotActiveMember
        )
    }

    @Test
    fun `already current requester is not re-served`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER), member(2, 2)), revision = 5L)
        val decision = authorizeGroupPull(record, nostr(2), request(record, 2, 5L), ourCurrentKeyVersion = 2)
        assertTrue(decision is GroupPullDecision.DenyAlreadyCurrent)
    }

    @Test
    fun `same version but older revision is served - snapshot heals roster`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER), member(2, 2)), revision = 5L)
        val decision = authorizeGroupPull(record, nostr(2), request(record, 2, 4L), ourCurrentKeyVersion = 2)
        assertTrue(decision is GroupPullDecision.Serve)
    }

    @Test
    fun `requester ahead means responder is behind`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER), member(2, 2)))
        val decision = authorizeGroupPull(record, nostr(2), request(record, 3, 6L), ourCurrentKeyVersion = 2)
        assertTrue(decision is GroupPullDecision.ResponderBehind)
    }

    @Test
    fun `responder holding no key serves nothing`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER), member(2, 2)))
        val decision = authorizeGroupPull(record, nostr(2), request(record, 0, 0L), ourCurrentKeyVersion = 0)
        assertTrue(decision is GroupPullDecision.DenyNotActiveMember)
    }

    @Test
    fun `wrong group denied`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER), member(2, 2)))
        val other = GroupPullRequest(GroupChat.generateGroupId(), 1, 1L, 1L)
        assertTrue(
            authorizeGroupPull(record, nostr(2), other, 2)
                is GroupPullDecision.DenyNotActiveMember
        )
    }

    // MARK: - Codec

    @Test
    fun `request codec round-trips and rejects malformed`() {
        val record = record(listOf(member(1, 1, GroupRole.OWNER)))
        val req = request(record, 2, 5L)
        assertEquals(req, GroupPullCodec.decode(GroupPullCodec.encode(req)))
        assertNull(GroupPullCodec.decode(null))
        assertNull(GroupPullCodec.decode(""))
        assertNull(GroupPullCodec.decode("not json"))
        assertNull(GroupPullCodec.decode("{}"))
        assertNull(GroupPullCodec.decode("""{"groupId":"nope","knownKeyVersion":1,"knownRosterRevision":1}"""))
        assertNull(
            GroupPullCodec.decode(
                """{"groupId":"${record.groupId}","knownKeyVersion":-1,"knownRosterRevision":1}"""
            )
        )
    }

    // MARK: - Heal gating

    @Test
    fun `open pulls only when stale or newer seen, cooldown always gates`() {
        val now = 10 * GROUP_PULL_STALE_SYNC_MS
        // Fresh sync, nothing newer: no pull on open.
        assertFalse(shouldPullOnOpenOrStart(now - 60_000, 0, 0, now))
        // Stale sync: pull.
        assertTrue(shouldPullOnOpenOrStart(now - GROUP_PULL_STALE_SYNC_MS, 0, 0, now))
        // Newer version seen after last sync: pull even if sync is fresh.
        assertTrue(shouldPullOnOpenOrStart(now - 60_000, now - 30_000, 0, now))
        // Newer seen BEFORE last sync (already healed): no pull.
        assertFalse(shouldPullOnOpenOrStart(now - 60_000, now - 120_000, 0, now))
        // Cooldown blocks even a stale sync.
        assertFalse(
            shouldPullOnOpenOrStart(
                now - GROUP_PULL_STALE_SYNC_MS, 0,
                now - GROUP_PULL_CHAIN_COOLDOWN_MS + 1, now
            )
        )
        // Cooldown elapsed: pull again.
        assertTrue(
            shouldPullOnOpenOrStart(
                now - GROUP_PULL_STALE_SYNC_MS, 0,
                now - GROUP_PULL_CHAIN_COOLDOWN_MS, now
            )
        )
    }

    @Test
    fun `stale threshold is one hour, not a day`() {
        // 2026-12-16 live test: 24h gate + nickname re-push refreshing
        // the sync clock meant a missed rotation never healed.
        assertEquals(60 * 60_000L, GROUP_PULL_STALE_SYNC_MS)
        val now = 10 * GROUP_PULL_STALE_SYNC_MS
        // 59 min since advancing sync: no pull. 61 min: pull.
        assertFalse(shouldPullOnOpenOrStart(now - 59 * 60_000, 0, 0, now))
        assertTrue(shouldPullOnOpenOrStart(now - 61 * 60_000, 0, 0, now))
    }

    @Test
    fun `ack codec round-trips and rejects malformed`() {
        val record = record(listOf(member(1, seq = 1, role = GroupRole.OWNER)))
        val ack = GroupPullAck(record.groupId, keyVersion = 3, rosterRevision = 7L)
        assertEquals(ack, GroupPullAckCodec.decode(GroupPullAckCodec.encode(ack)))
        assertNull(GroupPullAckCodec.decode("not json"))
        assertNull(GroupPullAckCodec.decode("{}"))
        assertNull(
            GroupPullAckCodec.decode(
                """{"groupId":"${record.groupId}","keyVersion":-1,"rosterRevision":1}"""
            )
        )
    }

    @Test
    fun `newer version signal gated only by cooldown`() {
        val now = 1_000_000_000L
        assertTrue(shouldPullOnNewerVersion(0, now))
        assertFalse(shouldPullOnNewerVersion(now - 1_000, now))
        assertTrue(shouldPullOnNewerVersion(now - GROUP_PULL_CHAIN_COOLDOWN_MS, now))
    }

    // MARK: - Rate limiter

    @Test
    fun `response limiter enforces min interval per key`() {
        val limiter = GroupPullRateLimiter(minIntervalMs = 120_000)
        assertTrue(limiter.allow("g|a", 0))
        assertFalse(limiter.allow("g|a", 60_000))
        assertTrue(limiter.allow("g|b", 60_000)) // different requester
        assertTrue(limiter.allow("g|a", 120_000))
        assertFalse(limiter.allow("g|a", 121_000))
    }
}
