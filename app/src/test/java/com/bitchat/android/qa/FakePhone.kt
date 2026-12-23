package com.bitchat.android.qa

import com.bitchat.android.model.GROUP_BUNDLE_DM_PREFIX
import com.bitchat.android.model.GROUP_BROADCAST_KIND
import com.bitchat.android.model.GROUP_CONTROL_MARKER
import com.bitchat.android.model.GROUP_MESSAGE_MARKER
import com.bitchat.android.model.GROUP_PULL_ACK_DM_PREFIX
import com.bitchat.android.model.GROUP_PULL_DM_PREFIX
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupKeyBundle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupPullAck
import com.bitchat.android.model.GroupPullAckCodec
import com.bitchat.android.model.GroupPullCodec
import com.bitchat.android.model.GroupPullDecision
import com.bitchat.android.model.GroupPullRequest
import com.bitchat.android.model.GroupJoinPayload
import com.bitchat.android.model.groupSnapshotPushToAll
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRole
import com.bitchat.android.model.GroupRosterDelta
import com.bitchat.android.model.GroupRemovedEntry
import com.bitchat.android.model.IDENTITY_POP_CHALLENGE_PREFIX
import com.bitchat.android.model.IDENTITY_POP_RESPONSE_PREFIX
import com.bitchat.android.model.IdentityChallengeVerifier
import com.bitchat.android.model.IdentityPopChallengePayload
import com.bitchat.android.model.IdentityPopCodec
import com.bitchat.android.model.IdentityPopResponsePayload
import com.bitchat.android.model.IdentityProof
import com.bitchat.android.model.IdentityTuple
import com.bitchat.android.model.MOMENTS_KIND
import com.bitchat.android.model.Moments
import com.bitchat.android.model.MomentsEventType
import com.bitchat.android.model.MomentsInteractionPayload
import com.bitchat.android.model.MomentsKeyGrant
import com.bitchat.android.model.MomentsKeyRequest
import com.bitchat.android.model.MomentsManifestEntry
import com.bitchat.android.model.MomentsManifestPayload
import com.bitchat.android.model.MomentsPostPayload
import com.bitchat.android.model.MomentsRepublishRequest
import com.bitchat.android.model.MomentsTombstonePayload
import com.bitchat.android.model.applyRosterDelta
import com.bitchat.android.model.authorizeGroupPull
import com.bitchat.android.model.applyRosterSnapshot
import com.bitchat.android.model.groupPullResponderOrder
import com.bitchat.android.nostr.FriendAcceptPayload
import com.bitchat.android.nostr.FriendRequestPayload
import com.bitchat.android.nostr.FriendRequestProtocol
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom
import java.util.Base64

internal fun ByteArray.qaHex(): String = joinToString("") { "%02x".format(it) }
internal fun String.qaBytes(): ByteArray =
    ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/**
 * One fake phone in a QA scenario: a synthetic identity (Nostr pubkey,
 * Noise X25519 keypair, Ed25519 signing keypair — all generated per
 * run, never real keys) plus the group / Moments / friend-exchange
 * state a real phone would hold.
 *
 * Every protocol decision goes through production code: roster delta
 * and snapshot acceptance ([applyRosterDelta] / [applyRosterSnapshot]),
 * pull authorization ([authorizeGroupPull]), bundle/control signature
 * verification, envelope seal/open, Moments seal/open + grant
 * authorization, identity proofs. What is modelled here instead of
 * production is the Android-coupled glue around those calls —
 * `GroupKeyManager`, `MomentsManager`, DM handlers, storage, UI.
 * See docs/qa-harness.md for the seam list.
 */
class FakePhone(val name: String, private val relay: FakeRelay) {

    private val random = SecureRandom()

    // --- synthetic identity ---
    val nostrPubkeyHex: String = ByteArray(32).also { random.nextBytes(it) }.qaHex()
    private val noisePrivate: ByteArray
    val noiseKeyHex: String
    private val signingPrivate: ByteArray
    val signingKeyHex: String

    init {
        val noiseGen = X25519KeyPairGenerator()
        noiseGen.init(X25519KeyGenerationParameters(random))
        val noisePair = noiseGen.generateKeyPair()
        noisePrivate = (noisePair.private as X25519PrivateKeyParameters).encoded
        noiseKeyHex = (noisePair.public as X25519PublicKeyParameters).encoded.qaHex()

        val signGen = Ed25519KeyPairGenerator()
        signGen.init(Ed25519KeyGenerationParameters(random))
        val signPair = signGen.generateKeyPair()
        signingPrivate = (signPair.private as Ed25519PrivateKeyParameters).encoded
        signingKeyHex = (signPair.public as Ed25519PublicKeyParameters).encoded.qaHex()
    }

    var online: Boolean = true
        set(value) {
            field = value
            if (value) relay.replayTo(this)
        }

    val filters: MutableList<RelayFilter> = mutableListOf(
        RelayFilter(setOf(DM_KIND), pTag = nostrPubkeyHex),
        RelayFilter(setOf(MOMENTS_KIND))
    )

    /** Observable log for scenario assertions (what the phone did/saw). */
    val log = mutableListOf<String>()

    // --- group state ---
    var groupRecord: GroupRecord? = null
        private set
    var currentKeyVersion: Int = 0
        private set
    private val groupKeys = mutableMapOf<Int, ByteArray>()
    val groupPlaintexts = mutableListOf<String>()
    var lastRosterOutcomeNeedsPull: Boolean = false
        private set
    /** True after a bundle-only DM whose roster hash does not reconcile locally. */
    var bundleOnlyRosterMismatch: Boolean = false
        private set
    /** Test seam: drop group broadcasts (models a missed delta). */
    var muteGroupBroadcasts: Boolean = false
    /** Last owner-signed join payload held for pull serving (production stored payload). */
    private var storedJoinPayloadJson: String? = null

    // --- friend state ---
    /** nostr pubkey -> (noiseKeyHex, signingKeyHex) for accepted friends. */
    val contacts = mutableMapOf<String, Pair<String, String>>()
    val mutualFriends = mutableSetOf<String>()
    private val challengeVerifier = IdentityChallengeVerifier()
    var identityProofsVerified = 0
        private set

    // --- Moments state ---
    var momentsKey: ByteArray = Moments.freshKey()
        private set
    private val grantedKeys = mutableMapOf<String, ByteArray>() // keyId -> key
    val blockedPubkeys = mutableSetOf<String>()
    val blockedFingerprints = mutableSetOf<String>()
    val hideFromPubkeys = mutableSetOf<String>() // 不让他看
    val chatOnlyPubkeys = mutableSetOf<String>() // 仅聊天
    /** postId -> decrypted text, or null while locked. */
    val momentsFeed = mutableMapOf<String, String?>()
    private val lockedMoments = mutableMapOf<String, RelayEvent>()
    val momentsInteractions = mutableListOf<String>()
    val ownManifestEntries = mutableListOf<MomentsManifestEntry>()
    private val ownPostEvents = mutableMapOf<String, RelayEvent>()
    var momentsGrantsSent = 0
        private set
    var momentsGrantsDenied = 0
        private set

    init {
        relay.subscribe(this)
    }

    fun memberEntry(seq: Int, role: GroupRole = GroupRole.MEMBER) = GroupMember(
        noiseKeyHex = noiseKeyHex,
        nostrPubkeyHex = nostrPubkeyHex,
        ed25519SigningKeyHex = signingKeyHex,
        role = role,
        status = GroupMemberStatus.ACTIVE,
        joinedAt = 1_700_000_000_000L,
        seq = seq,
        nickname = name
    )

    // --- crypto helpers (production injects EncryptionService here) ---
    fun sign(data: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, Ed25519PrivateKeyParameters(signingPrivate, 0))
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    val verifyEd25519: (ByteArray, ByteArray, ByteArray) -> Boolean =
        { signature, data, publicKey ->
            try {
                val verifier = Ed25519Signer()
                verifier.init(false, Ed25519PublicKeyParameters(publicKey, 0))
                verifier.update(data, 0, data.size)
                verifier.verifySignature(signature)
            } catch (_: Exception) {
                false
            }
        }

    private fun agree(privateKey: ByteArray, publicKeyHex: String): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privateKey, 0))
        val secret = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(
            X25519PublicKeyParameters(publicKeyHex.qaBytes(), 0), secret, 0
        )
        return secret
    }

    private fun dm(toNostrPubkeyHex: String, content: String) {
        relay.publish(DM_KIND, nostrPubkeyHex, mapOf("p" to listOf(toNostrPubkeyHex)), content)
    }

    // ================= group: owner side =================

    /** Create a group with [others]; bundle + snapshot DM to each member. */
    fun createGroup(others: List<FakePhone>): String {
        val groupId = GroupChat.generateGroupId(random)
        val members = listOf(memberEntry(1, GroupRole.OWNER)) +
            others.mapIndexed { i, phone -> phone.memberEntry(i + 2) }
        val record = GroupRecord(
            groupId = groupId,
            groupName = "Group Chat(${members.size})",
            ownerNoiseKeyHex = noiseKeyHex,
            members = members,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = 1_700_000_000_000L
        )
        groupRecord = record
        currentKeyVersion = 1
        groupKeys[1] = ByteArray(32).also { random.nextBytes(it) }
        watchGroup(groupId)
        // Bootstrap: every invitee has no prior roster, so all get
        // bundle + snapshot (gzip above the threshold).
        val contents = joinPayloadContents()
        for (member in record.activeMembers()) {
            if (member.noiseKeyHex != noiseKeyHex) dm(member.nostrPubkeyHex, contents.first)
        }
        log.add("created group v1")
        return groupId
    }

    /**
     * Owner membership change, mirroring production
     * `publishMembershipChange` at the model level: rotate the key,
     * broadcast the signed roster delta/remove control event on kind
     * 1001, DM the signed bundle + snapshot to every active member.
     */
    fun membershipChange(
        newMembers: List<GroupMember>,
        delta: GroupRosterDelta,
        action: String = GroupControlEvent.ACTION_ROSTER_DELTA,
        removalCutoffs: Map<String, Long> = groupRecord!!.removalCutoffs
    ) {
        val old = groupRecord!!
        val newKeyVersion = currentKeyVersion + 1
        val activeCount = newMembers.count { it.status == GroupMemberStatus.ACTIVE }
        val resulting = old.copy(
            members = newMembers,
            groupName = "Group Chat($activeCount)",
            rosterRevision = old.rosterRevision + 1,
            controlSequence = old.controlSequence + 1,
            removalCutoffs = removalCutoffs
        )
        val event = GroupControlEvent(
            action = action,
            groupId = old.groupId,
            ownerEpoch = 1,
            ownerIdentity = noiseKeyHex,
            rosterRevision = resulting.rosterRevision,
            controlSequence = resulting.controlSequence,
            previousRosterHash = GroupChat.computeRosterHash(old, 1, currentKeyVersion)!!,
            resultingRosterHash = GroupChat.computeRosterHash(resulting, 1, newKeyVersion)!!,
            currentKeyVersion = newKeyVersion,
            deltaJson = GroupChat.encodeRosterDelta(delta)
        ).withSignature { sign(it) }!!

        groupRecord = resulting
        currentKeyVersion = newKeyVersion
        groupKeys[newKeyVersion] = ByteArray(32).also { random.nextBytes(it) }
        pruneKeys()

        // Production order: bundle DM push first, then the delta
        // broadcast sealed under the new key. Above the threshold
        // only added/re-added members get the snapshot (gzip);
        // existing members get bundle-only.
        val large = !groupSnapshotPushToAll(resulting.members.size)
        val addedKeys = delta.added.map { it.noiseKeyHex.lowercase() }.toSet()
        val contents = joinPayloadContents()
        for (member in resulting.activeMembers()) {
            if (member.noiseKeyHex == noiseKeyHex) continue
            val getsSnapshot = !large || member.noiseKeyHex.lowercase() in addedKeys
            dm(member.nostrPubkeyHex, if (getsSnapshot) contents.first else contents.second)
        }
        relay.publish(
            GROUP_BROADCAST_KIND, nostrPubkeyHex,
            mapOf("d" to listOf(old.groupId)),
            GroupChat.encodeControlEvent(event)
        )
        // Every-50 snapshot broadcast, at/below the threshold only.
        if (!large && resulting.controlSequence % 50L == 0L &&
            resulting.controlSequence > 0L
        ) {
            relay.publish(
                GROUP_BROADCAST_KIND, nostrPubkeyHex,
                mapOf("d" to listOf(old.groupId)),
                GroupChat.encodeControlEvent(snapshotEvent())
            )
        }
        log.add("membership change -> rev ${resulting.rosterRevision} key v$newKeyVersion")
    }

    fun removeMember(phone: FakePhone, cutoffSequence: Long = 7L) {
        val old = groupRecord!!
        membershipChange(
            newMembers = old.members.map {
                if (it.noiseKeyHex == phone.noiseKeyHex) {
                    it.copy(status = GroupMemberStatus.REMOVED)
                } else it
            },
            delta = GroupRosterDelta(
                removed = listOf(GroupRemovedEntry(phone.noiseKeyHex, cutoffSequence))
            ),
            action = GroupControlEvent.ACTION_REMOVE,
            removalCutoffs = old.removalCutoffs + (phone.noiseKeyHex to cutoffSequence)
        )
    }

    fun readdMember(phone: FakePhone) {
        val old = groupRecord!!
        val entry = old.memberForNoiseKey(phone.noiseKeyHex)!!
            .copy(status = GroupMemberStatus.ACTIVE)
        membershipChange(
            newMembers = old.members.map {
                if (it.noiseKeyHex == phone.noiseKeyHex) entry else it
            },
            delta = GroupRosterDelta(added = listOf(entry)),
            removalCutoffs = old.removalCutoffs - phone.noiseKeyHex
        )
    }

    /** Owner adds a brand-new member (bootstrap snapshot to them only, above threshold). */
    fun addMember(phone: FakePhone) {
        val old = groupRecord!!
        val entry = phone.memberEntry((old.members.maxOfOrNull { it.seq } ?: 0) + 1)
        membershipChange(
            newMembers = old.members + entry,
            delta = GroupRosterDelta(added = listOf(entry))
        )
    }

    private fun signedBundle(): GroupKeyBundle {
        val record = groupRecord!!
        return GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = currentKeyVersion,
            keyHex = groupKeys[currentKeyVersion]!!.qaHex(),
            rosterRevision = record.rosterRevision,
            rosterHash = GroupChat.computeRosterHash(record, 1, currentKeyVersion)!!,
            ownerEpoch = 1,
            ownerIdentity = noiseKeyHex,
            previousKeyVersion = if (currentKeyVersion > 1) currentKeyVersion - 1 else 0
        ).withSignature { sign(it) }!!
    }

    private fun snapshotEvent(): GroupControlEvent {
        val record = groupRecord!!
        return GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = noiseKeyHex,
            rosterRevision = record.rosterRevision,
            controlSequence = record.controlSequence,
            previousRosterHash = "",
            resultingRosterHash = GroupChat.computeRosterHash(record, 1, currentKeyVersion)!!,
            currentKeyVersion = currentKeyVersion,
            deltaJson = GroupChat.encodeRecord(record)
        ).withSignature { sign(it) }!!
    }

    /**
     * DM contents for (full bundle+snapshot, bundle-only), built once
     * per push. Full payload is gzip-encoded above the threshold,
     * plain at/below it — production wire format: prefix +
     * Base64url(payload JSON).
     */
    private fun joinPayloadContents(): Pair<String, String> {
        val record = groupRecord!!
        val bundle = signedBundle()
        val fullJson = GroupChat.encodeJoinPayload(
            GroupJoinPayload(bundle, snapshotEvent()),
            gzip = !groupSnapshotPushToAll(record.members.size)
        )
        storedJoinPayloadJson = fullJson
        fun content(json: String): String = GROUP_BUNDLE_DM_PREFIX +
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.toByteArray(Charsets.UTF_8))
        return content(fullJson) to
            content(GroupChat.encodeJoinPayload(GroupJoinPayload(bundle)))
    }

    /** Test seam: send raw DM content to another phone. */
    fun dmRaw(to: FakePhone, content: String) = dm(to.nostrPubkeyHex, content)

    /** Current full join-payload DM content, gzip-encoded (for corruption tests). */
    fun currentJoinDmContent(): String {
        val json = GroupChat.encodeJoinPayload(
            GroupJoinPayload(signedBundle(), snapshotEvent()), gzip = true
        )
        return GROUP_BUNDLE_DM_PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    /** Send one group message on kind 1001 under the current key. */
    fun sendGroupMessage(text: String): RelayEvent {
        val record = groupRecord!!
        val payload = com.bitchat.android.model.GroupMessagePayload
            .encode(1L, text.toByteArray(Charsets.UTF_8))!!
        val sealed = GroupChat.sealEnvelope(
            GROUP_MESSAGE_MARKER, groupKeys[currentKeyVersion]!!,
            GroupChat.freshNonce(random), record.groupId, noiseKeyHex,
            currentKeyVersion, payload
        )!!
        groupPlaintexts.add(text)
        return relay.publish(
            GROUP_BROADCAST_KIND, nostrPubkeyHex,
            mapOf(
                "d" to listOf(record.groupId),
                // Seam: production resolves the sender from the event
                // author via the roster; the harness tags the Noise
                // identity the AAD binds.
                "sender" to listOf(noiseKeyHex)
            ),
            Base64.getEncoder().encodeToString(sealed)
        )
    }

    /** S3 pull chain: ask responders in production order until healed. */
    fun pullGroup() {
        val record = groupRecord ?: return
        val request = GroupPullRequest(
            groupId = record.groupId,
            knownKeyVersion = currentKeyVersion,
            knownRosterRevision = record.rosterRevision,
            requestedAtMs = System.currentTimeMillis()
        )
        for (responder in groupPullResponderOrder(record, noiseKeyHex)) {
            val before = currentKeyVersion
            dm(
                responder.nostrPubkeyHex,
                GROUP_PULL_DM_PREFIX + GroupPullCodec.encode(request)
            )
            log.add("pull asked seq=${responder.seq} key v$before -> v$currentKeyVersion")
            if (currentKeyVersion > before) return
        }
    }

    private fun watchGroup(groupId: String) {
        filters.add(RelayFilter(setOf(GROUP_BROADCAST_KIND), dTag = groupId))
    }

    private fun pruneKeys() {
        val retained = GroupChat.retainedVersions(currentKeyVersion)
        groupKeys.keys.retainAll(retained)
    }

    fun hasGroupKey(version: Int): Boolean = version in groupKeys

    /**
     * Share identity strings across phones. A decoded 500-member
     * snapshot gives every phone its own copy of all 1500 member hex
     * strings (~100 MB retained across 500 phones, part of the CI
     * OOM in run 51175015990); interning collapses them to one copy
     * per identity. Values are unchanged — equality, hashing, and
     * roster-hash inputs are identical.
     */
    private fun canonicalize(record: GroupRecord): GroupRecord = record.copy(
        groupId = record.groupId.intern(),
        ownerNoiseKeyHex = record.ownerNoiseKeyHex.intern(),
        members = record.members.map { member ->
            member.copy(
                noiseKeyHex = member.noiseKeyHex.intern(),
                nostrPubkeyHex = member.nostrPubkeyHex.intern(),
                ed25519SigningKeyHex = member.ed25519SigningKeyHex.intern(),
                nickname = member.nickname.intern()
            )
        },
        removalCutoffs = record.removalCutoffs.mapKeys { it.key.intern() }
    )

    // ================= relay receive =================

    fun onRelayEvent(event: RelayEvent) {
        when (event.kind) {
            GROUP_BROADCAST_KIND -> onGroupBroadcast(event)
            MOMENTS_KIND -> onMomentsEvent(event)
            DM_KIND -> onDm(event)
        }
    }

    private fun onGroupBroadcast(event: RelayEvent) {
        if (event.authorPubkeyHex == nostrPubkeyHex) return
        if (muteGroupBroadcasts) {
            log.add("group broadcast dropped (muted test seam)")
            return
        }
        if (event.content.startsWith("{")) {
            onControlEvent(GroupChat.decodeControlEvent(event.content) ?: return)
            return
        }
        val record = groupRecord ?: return
        val sealed = try {
            Base64.getDecoder().decode(event.content)
        } catch (_: Exception) {
            return
        }
        val envelope = GroupChat.parseWireEnvelope(sealed) ?: return
        if (envelope.marker != GROUP_MESSAGE_MARKER) return
        val senderNoise = event.tag("sender") ?: return
        val key = groupKeys[envelope.keyVersion] ?: run {
            log.add("group msg key v${envelope.keyVersion} not held (have v$currentKeyVersion)")
            return
        }
        val opened = GroupChat.openEnvelope(envelope, key, record.groupId, senderNoise)
            ?: run {
                log.add("group msg failed to open")
                return
            }
        val decoded = com.bitchat.android.model.GroupMessagePayload.decode(opened) ?: return
        groupPlaintexts.add(String(decoded.messageBytes, Charsets.UTF_8))
    }

    private fun onControlEvent(event: GroupControlEvent) {
        val local = groupRecord
        if (local == null) {
            // Bootstrap: first snapshot establishes the record. Verify
            // the owner signature against the snapshot's own owner
            // entry and the roster hash before trusting it (production
            // GroupKeyManager does the equivalent from bundle+snapshot).
            if (event.action != GroupControlEvent.ACTION_SNAPSHOT) return
            val record = event.deltaJson?.let { GroupChat.decodeRecord(it) } ?: return
            val ownerSigningKey = record.ownerEntry()?.ed25519SigningKeyHex ?: return
            if (!event.verifySignature(ownerSigningKey, verifyEd25519)) {
                log.add("bootstrap snapshot bad owner signature, dropped")
                return
            }
            val hash = GroupChat.computeRosterHash(record, 1, event.currentKeyVersion)
            if (hash != event.resultingRosterHash) {
                log.add("bootstrap snapshot roster hash mismatch, dropped")
                return
            }
            groupRecord = canonicalize(record)
            watchGroup(record.groupId)
            log.add("bootstrap snapshot rev=${record.rosterRevision} accepted")
            return
        }
        // Owner signature first, as the production handler does.
        val ownerSigningKey = local.ownerEntry()?.ed25519SigningKeyHex ?: return
        if (!event.verifySignature(ownerSigningKey, verifyEd25519)) {
            log.add("control ${event.action} bad owner signature, dropped")
            return
        }
        val outcome = when (event.action) {
            GroupControlEvent.ACTION_SNAPSHOT -> applyRosterSnapshot(local, event)
            else -> applyRosterDelta(local, event)
        }
        lastRosterOutcomeNeedsPull = outcome.needsPull
        if (outcome.record != null && !outcome.needsPull) {
            bundleOnlyRosterMismatch = false
        }
        if (outcome.record != null) {
            // Snapshot outcomes carry a freshly decoded full roster;
            // delta outcomes share the existing (already canonical)
            // member objects, so only snapshots need canonicalizing.
            groupRecord = if (event.action == GroupControlEvent.ACTION_SNAPSHOT) {
                canonicalize(outcome.record)
            } else {
                outcome.record
            }
        }
        log.add("control ${event.action} rev=${event.rosterRevision}: ${outcome.reason}")
    }

    private fun onDm(event: RelayEvent) {
        val content = event.content
        when {
            content.startsWith(GROUP_BUNDLE_DM_PREFIX) -> onJoinDm(
                event.authorPubkeyHex, content
            )
            content.startsWith(GROUP_PULL_DM_PREFIX) -> onPullRequest(
                event.authorPubkeyHex,
                GroupPullCodec.decode(content.removePrefix(GROUP_PULL_DM_PREFIX)) ?: return
            )
            content.startsWith(GROUP_PULL_ACK_DM_PREFIX) -> {
                val ack = GroupPullAckCodec.decode(
                    content.removePrefix(GROUP_PULL_ACK_DM_PREFIX)
                )
                log.add("pull ack v${ack?.keyVersion} rev=${ack?.rosterRevision}")
            }
            content.startsWith(FriendRequestProtocol.REQUEST_PREFIX) ->
                onFriendRequest(
                    FriendRequestProtocol.decodeRequest(content) ?: return
                )
            content.startsWith(FriendRequestProtocol.ACCEPT_PREFIX) ->
                onFriendAccept(FriendRequestProtocol.decodeAccept(content) ?: return)
            content.startsWith(IDENTITY_POP_CHALLENGE_PREFIX) ->
                onPopChallenge(IdentityPopCodec.decodeChallenge(content) ?: return, event)
            content.startsWith(IDENTITY_POP_RESPONSE_PREFIX) -> {
                val response = IdentityPopCodec.decodeResponse(content) ?: return
                val ok = challengeVerifier.verifyAndConsume(
                    response.requestId, response.responseHex
                )
                if (ok) identityProofsVerified++
                log.add("pop response ${response.requestId}: verified=$ok")
            }
            content.startsWith(com.bitchat.android.model.MOMENTS_KEY_REQUEST_PREFIX) ->
                onMomentsKeyRequest(
                    event.authorPubkeyHex,
                    Moments.decodeKeyRequest(content) ?: return
                )
            content.startsWith(com.bitchat.android.model.MOMENTS_KEY_GRANT_PREFIX) ->
                onMomentsKeyGrant(Moments.decodeKeyGrant(content) ?: return)
            content.startsWith(com.bitchat.android.model.MOMENTS_REPUBLISH_PREFIX) ->
                onMomentsRepublish(
                    event.authorPubkeyHex,
                    Moments.decodeRepublishRequest(content) ?: return
                )
            content.startsWith("{") ->
                GroupChat.decodeControlEvent(content)?.let { onControlEvent(it) }
            else -> log.add("unhandled DM")
        }
    }

    /**
     * Bundle DM receive, mirroring production `tryConsumeBundle`:
     * Base64url payload JSON (gzip marker handled by the production
     * codec), bundle+snapshot signature and hash verification, or
     * bundle-only acceptance for a known group.
     */
    private fun onJoinDm(senderPubkeyHex: String, content: String) {
        val payload = try {
            val bytes = Base64.getUrlDecoder()
                .decode(content.removePrefix(GROUP_BUNDLE_DM_PREFIX))
            GroupChat.decodeJoinPayload(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        } ?: run {
            log.add("bundle DM malformed/corrupt, dropped")
            return
        }
        if (payload.snapshot == null) {
            onBundleOnly(senderPubkeyHex, payload)
        } else {
            onBundleSnapshot(senderPubkeyHex, payload)
        }
    }

    private fun storePayloadIfNewer(payload: GroupJoinPayload, snapshotBearing: Boolean) {
        val stored = storedJoinPayloadJson?.let { GroupChat.decodeJoinPayload(it) }
        val replace = stored == null ||
            payload.bundle.keyVersion > stored.bundle.keyVersion ||
            (payload.bundle.keyVersion == stored.bundle.keyVersion &&
                payload.bundle.rosterRevision > stored.bundle.rosterRevision) ||
            (snapshotBearing &&
                payload.bundle.keyVersion == stored.bundle.keyVersion &&
                payload.bundle.rosterRevision == stored.bundle.rosterRevision)
        if (replace) {
            val record = groupRecord
            storedJoinPayloadJson = GroupChat.encodeJoinPayload(
                payload,
                gzip = record != null && !groupSnapshotPushToAll(record.members.size)
            )
        }
    }

    private fun onBundleSnapshot(senderPubkeyHex: String, payload: GroupJoinPayload) {
        val bundle = payload.bundle
        val snapshot = payload.snapshot!!
        if (bundle.groupId != snapshot.groupId ||
            snapshot.action != GroupControlEvent.ACTION_SNAPSHOT
        ) {
            log.add("bundle/snapshot mismatch, dropped")
            return
        }
        val record = snapshot.deltaJson?.let { GroupChat.decodeRecord(it) } ?: run {
            log.add("snapshot carries no valid record, dropped")
            return
        }
        val ownerEntry = record.ownerEntry() ?: return
        val local = groupRecord
        // Sender authorization: owner push, or active-member relay
        // for a known group with matching local owner (production).
        val senderIsOwner = ownerEntry.nostrPubkeyHex == senderPubkeyHex
        if (!senderIsOwner) {
            if (local == null ||
                !local.ownerNoiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true) ||
                local.memberForNostrPubkey(senderPubkeyHex)?.status !=
                GroupMemberStatus.ACTIVE ||
                record.memberForNostrPubkey(senderPubkeyHex)?.status !=
                GroupMemberStatus.ACTIVE
            ) {
                log.add("peer-served bundle not authorized, dropped")
                return
            }
        }
        if (local != null &&
            !local.ownerNoiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true)
        ) {
            log.add("snapshot owner differs from local, dropped")
            return
        }
        val verifyKey = ownerEntry.ed25519SigningKeyHex
        if (!bundle.verifySignature(verifyKey, verifyEd25519) ||
            !snapshot.verifySignature(verifyKey, verifyEd25519)
        ) {
            log.add("bundle/snapshot bad owner signature, dropped")
            return
        }
        val hash = GroupChat.computeRosterHash(record, bundle.ownerEpoch, bundle.keyVersion)
        if (hash == null || hash != bundle.rosterHash ||
            bundle.rosterRevision != record.rosterRevision ||
            bundle.rosterRevision != snapshot.rosterRevision
        ) {
            log.add("bundle does not match snapshot state, dropped")
            return
        }
        if (record.memberForNoiseKey(noiseKeyHex)?.status != GroupMemberStatus.ACTIVE) {
            log.add("not an active member of snapshot roster, dropped")
            return
        }
        if (local != null && record.rosterRevision < local.rosterRevision) {
            log.add("stale snapshot rev ${record.rosterRevision}, dropped")
            return
        }
        groupKeys[bundle.keyVersion] = bundle.keyBytesOrNull() ?: return
        currentKeyVersion = maxOf(currentKeyVersion, bundle.keyVersion)
        pruneKeys()
        groupRecord = canonicalize(record)
        watchGroup(record.groupId)
        bundleOnlyRosterMismatch = false
        lastRosterOutcomeNeedsPull = false
        storePayloadIfNewer(payload, snapshotBearing = true)
        log.add("bundle+snapshot v${bundle.keyVersion} rev ${record.rosterRevision} accepted")
    }

    private fun onBundleOnly(senderPubkeyHex: String, payload: GroupJoinPayload) {
        val bundle = payload.bundle
        val local = groupRecord ?: run {
            log.add("bundle-only for unknown group, dropped")
            return
        }
        val ownerEntry = local.ownerEntry() ?: return
        if (!bundle.ownerIdentity.equals(local.ownerNoiseKeyHex, ignoreCase = true) ||
            local.memberForNostrPubkey(senderPubkeyHex)?.status !=
            GroupMemberStatus.ACTIVE
        ) {
            log.add("bundle-only sender/owner not authorized, dropped")
            return
        }
        if (!bundle.verifySignature(ownerEntry.ed25519SigningKeyHex, verifyEd25519)) {
            log.add("bundle-only bad owner signature, dropped")
            return
        }
        if (local.memberForNoiseKey(noiseKeyHex)?.status != GroupMemberStatus.ACTIVE) {
            log.add("bundle-only but not active member, dropped")
            return
        }
        if (bundle.keyVersion < currentKeyVersion ||
            bundle.rosterRevision < local.rosterRevision
        ) {
            log.add("stale bundle-only v${bundle.keyVersion}, dropped")
            return
        }
        groupKeys[bundle.keyVersion] = bundle.keyBytesOrNull() ?: return
        currentKeyVersion = maxOf(currentKeyVersion, bundle.keyVersion)
        pruneKeys()
        storePayloadIfNewer(payload, snapshotBearing = false)
        val matches = bundle.rosterRevision == local.rosterRevision &&
            GroupChat.computeRosterHash(local, bundle.ownerEpoch, bundle.keyVersion) ==
            bundle.rosterHash
        bundleOnlyRosterMismatch = !matches
        lastRosterOutcomeNeedsPull = !matches
        log.add(
            "bundle-only v${bundle.keyVersion} rev ${bundle.rosterRevision} " +
                "accepted rosterMatches=$matches"
        )
    }

    private fun onPullRequest(requesterPubkeyHex: String, request: GroupPullRequest) {
        val record = groupRecord ?: return
        when (val decision = authorizeGroupPull(
            record, requesterPubkeyHex, request, currentKeyVersion
        )) {
            is GroupPullDecision.Serve -> {
                if (record.ownerNoiseKeyHex == noiseKeyHex) {
                    log.add("pull serve ${decision.requester.nickname} (owner snapshot)")
                    dm(decision.requester.nostrPubkeyHex, joinPayloadContents().first)
                } else {
                    val stored = storedJoinPayloadJson
                    if (stored == null) {
                        log.add("pull serve ${decision.requester.nickname}: no stored payload")
                    } else {
                        val kind = if (GroupChat.decodeJoinPayload(stored)?.snapshot == null) {
                            "bundle-only"
                        } else {
                            "snapshot"
                        }
                        log.add("pull serve ${decision.requester.nickname} (stored $kind)")
                        dm(
                            decision.requester.nostrPubkeyHex,
                            GROUP_BUNDLE_DM_PREFIX + Base64.getUrlEncoder().withoutPadding()
                                .encodeToString(stored.toByteArray(Charsets.UTF_8))
                        )
                    }
                }
            }
            is GroupPullDecision.DenyAlreadyCurrent -> {
                log.add("pull ack already-current ${decision.requester.nickname}")
                dm(
                    requesterPubkeyHex,
                    GROUP_PULL_ACK_DM_PREFIX + GroupPullAckCodec.encode(
                        GroupPullAck(record.groupId, currentKeyVersion, record.rosterRevision)
                    )
                )
            }
            is GroupPullDecision.DenyNotActiveMember ->
                log.add("pull denied: ${decision.reason}")
            is GroupPullDecision.ResponderBehind ->
                log.add("pull responder behind")
        }
    }

    // ================= friend exchange (S5) =================

    /** Send a friend request carrying fromSigningKey + Ed25519 PoP. */
    fun sendFriendRequest(to: FakePhone, requestId: String) {
        val createdAtMs = System.currentTimeMillis()
        val tuple = IdentityTuple(requestId, nostrPubkeyHex, noiseKeyHex, signingKeyHex)
        val pop = IdentityProof.signEd25519Proof(tuple, createdAtMs) { sign(it) }!!
        val payload = FriendRequestPayload(
            requestId = requestId,
            fromPubkeyHex = nostrPubkeyHex,
            fromNickname = name,
            fromNoiseKeyHex = noiseKeyHex,
            greeting = "hi",
            createdAtMs = createdAtMs,
            fromSigningKeyHex = signingKeyHex,
            popSignatureHex = pop
        )
        dm(to.nostrPubkeyHex, FriendRequestProtocol.encodeRequest(payload))
    }

    private fun onFriendRequest(payload: FriendRequestPayload) {
        if (!verifyPopIfPresent(
                payload.requestId, payload.fromPubkeyHex, payload.fromNoiseKeyHex,
                payload.fromSigningKeyHex, payload.popSignatureHex, payload.createdAtMs
            )
        ) {
            log.add("friend request ${payload.requestId} PoP invalid, dropped")
            return
        }
        contacts[payload.fromPubkeyHex] =
            payload.fromNoiseKeyHex to payload.fromSigningKeyHex
        mutualFriends.add(payload.fromPubkeyHex)
        log.add("friend request ${payload.requestId} accepted")

        val createdAtMs = System.currentTimeMillis()
        val tuple = IdentityTuple(payload.requestId, nostrPubkeyHex, noiseKeyHex, signingKeyHex)
        val pop = IdentityProof.signEd25519Proof(tuple, createdAtMs) { sign(it) }!!
        dm(
            payload.fromPubkeyHex,
            FriendRequestProtocol.encodeAccept(
                FriendAcceptPayload(
                    requestId = payload.requestId,
                    fromPubkeyHex = nostrPubkeyHex,
                    fromNickname = name,
                    fromNoiseKeyHex = noiseKeyHex,
                    createdAtMs = createdAtMs,
                    fromSigningKeyHex = signingKeyHex,
                    popSignatureHex = pop
                )
            )
        )
        // X25519 challenge the requester's Noise key (our half).
        challengeClaimant(
            IdentityTuple(
                payload.requestId, payload.fromPubkeyHex,
                payload.fromNoiseKeyHex, payload.fromSigningKeyHex
            ),
            payload.fromPubkeyHex
        )
    }

    private fun onFriendAccept(payload: FriendAcceptPayload) {
        if (!verifyPopIfPresent(
                payload.requestId, payload.fromPubkeyHex, payload.fromNoiseKeyHex,
                payload.fromSigningKeyHex, payload.popSignatureHex, payload.createdAtMs
            )
        ) {
            log.add("friend accept ${payload.requestId} PoP invalid, dropped")
            return
        }
        contacts[payload.fromPubkeyHex] =
            payload.fromNoiseKeyHex to payload.fromSigningKeyHex
        mutualFriends.add(payload.fromPubkeyHex)
        log.add("friend accept ${payload.requestId} accepted")
        challengeClaimant(
            IdentityTuple(
                payload.requestId, payload.fromPubkeyHex,
                payload.fromNoiseKeyHex, payload.fromSigningKeyHex
            ),
            payload.fromPubkeyHex
        )
    }

    /**
     * Production rule: signing key present but proof invalid = drop;
     * both absent (legacy build) = accept with no known signing key.
     */
    private fun verifyPopIfPresent(
        requestId: String, nostrHex: String, noiseHex: String,
        signingHex: String, popHex: String, createdAtMs: Long
    ): Boolean {
        if (signingHex.isBlank()) return true
        val tuple = IdentityTuple(requestId, nostrHex, noiseHex, signingHex)
        return IdentityProof.verifyEd25519Proof(tuple, createdAtMs, popHex, verifyEd25519)
    }

    private fun challengeClaimant(tuple: IdentityTuple, claimantPubkeyHex: String) {
        if (tuple.signingKeyHex.isBlank()) return // legacy: nothing to bind
        val ephemeralGen = X25519KeyPairGenerator()
        ephemeralGen.init(X25519KeyGenerationParameters(random))
        val ephemeral = ephemeralGen.generateKeyPair()
        val ephemeralPrivate =
            (ephemeral.private as X25519PrivateKeyParameters).encoded
        val ephemeralPublicHex =
            (ephemeral.public as X25519PublicKeyParameters).encoded.qaHex()
        val nonceHex = IdentityProof.newChallengeNonceHex(random)
        val secret = agree(ephemeralPrivate, tuple.noiseKeyHex)
        challengeVerifier.register(tuple, nonceHex, ephemeralPublicHex, secret)
        dm(
            claimantPubkeyHex,
            IdentityPopCodec.encodeChallenge(
                IdentityPopChallengePayload(
                    requestId = tuple.requestId,
                    nostrPubkeyHex = tuple.nostrPubkeyHex,
                    noiseKeyHex = tuple.noiseKeyHex,
                    signingKeyHex = tuple.signingKeyHex,
                    nonceHex = nonceHex,
                    ephemeralPublicKeyHex = ephemeralPublicHex
                )
            )
        )
    }

    private fun onPopChallenge(payload: IdentityPopChallengePayload, event: RelayEvent) {
        val tuple = payload.tuple()
        // Only answer a challenge for exactly our own identity.
        if (tuple.nostrPubkeyHex != nostrPubkeyHex ||
            tuple.noiseKeyHex != noiseKeyHex ||
            tuple.signingKeyHex != signingKeyHex
        ) {
            log.add("pop challenge for foreign tuple, ignored")
            return
        }
        val secret = agree(noisePrivate, payload.ephemeralPublicKeyHex)
        val response = IdentityProof.x25519Response(
            tuple, payload.nonceHex, payload.ephemeralPublicKeyHex, secret
        ) ?: return
        dm(
            event.authorPubkeyHex,
            IdentityPopCodec.encodeResponse(
                IdentityPopResponsePayload(payload.requestId, response)
            )
        )
    }

    // ================= Moments =================

    fun rotateMomentsKey() {
        momentsKey = Moments.freshKey()
        log.add("moments key rotated -> ${Moments.keyId(momentsKey)}")
    }

    fun postMoment(text: String): RelayEvent {
        val payload = MomentsPostPayload(text, System.currentTimeMillis())
        val sealed = Moments.seal(
            momentsKey, nostrPubkeyHex, MomentsEventType.POST,
            Moments.encodePost(payload)
        )
        val event = relay.publish(
            MOMENTS_KIND, nostrPubkeyHex,
            mapOf(
                "d" to listOf(Moments.keyId(momentsKey)),
                "t" to listOf(MomentsEventType.POST.wire)
            ),
            sealed
        )
        ownManifestEntries.add(
            0, MomentsManifestEntry(event.id, payload.createdAtMs, tombstoned = false)
        )
        ownPostEvents[event.id] = event
        momentsFeed[event.id] = text
        return event
    }

    fun publishManifest(): RelayEvent {
        val manifest = MomentsManifestPayload(
            sequence = ownManifestEntries.size.toLong(),
            entries = ownManifestEntries.toList()
        )
        return relay.publish(
            MOMENTS_KIND, nostrPubkeyHex,
            mapOf(
                "d" to listOf(Moments.keyId(momentsKey)),
                "t" to listOf(MomentsEventType.MANIFEST.wire)
            ),
            Moments.seal(
                momentsKey, nostrPubkeyHex, MomentsEventType.MANIFEST,
                Moments.encodeManifest(manifest)
            )
        )
    }

    fun interactMoment(postId: String, action: String, text: String = "") {
        val type = if (action == "like") MomentsEventType.LIKE else MomentsEventType.COMMENT
        val payload = MomentsInteractionPayload(
            action, text, "", System.currentTimeMillis()
        )
        relay.publish(
            MOMENTS_KIND, nostrPubkeyHex,
            mapOf(
                "d" to listOf(Moments.keyId(momentsKey)),
                "t" to listOf(type.wire),
                "e" to listOf(postId)
            ),
            Moments.seal(
                momentsKey, nostrPubkeyHex, type, Moments.encodeInteraction(payload)
            )
        )
    }

    fun deleteMoment(postId: String) {
        val payload = MomentsTombstonePayload(postId, System.currentTimeMillis())
        relay.publish(
            MOMENTS_KIND, nostrPubkeyHex,
            mapOf(
                "d" to listOf(Moments.keyId(momentsKey)),
                "t" to listOf(MomentsEventType.TOMBSTONE.wire),
                "e" to listOf(postId)
            ),
            Moments.seal(
                momentsKey, nostrPubkeyHex, MomentsEventType.TOMBSTONE,
                Moments.encodeTombstone(payload)
            )
        )
        ownManifestEntries.replaceAll {
            if (it.postId == postId) it.copy(tombstoned = true) else it
        }
        momentsFeed.remove(postId)
    }

    /** Ask an author for the key behind a locked post (also auto-sent on lock). */
    fun requestMomentsKey(authorPubkeyHex: String, keyId: String) {
        dm(
            authorPubkeyHex,
            Moments.encodeKeyRequest(MomentsKeyRequest(listOf(keyId)))
        )
    }

    fun requestRepublish(authorPubkeyHex: String, postIds: List<String>) {
        dm(
            authorPubkeyHex,
            Moments.encodeRepublishRequest(MomentsRepublishRequest(postIds))
        )
    }

    private fun momentsAuthorized(requesterPubkeyHex: String): Boolean {
        val requesterNoiseKeys = listOfNotNull(
            contacts[requesterPubkeyHex]?.first,
            groupRecord?.memberForNostrPubkey(requesterPubkeyHex)?.noiseKeyHex
        )
        val blocked = Moments.isBlockedRequester(
            requesterPubkeyHex, blockedPubkeys, blockedFingerprints, requesterNoiseKeys
        )
        return Moments.canGrantKey(
            isMutualFriend = requesterPubkeyHex in mutualFriends,
            isBlocked = blocked,
            hideFromThem = requesterPubkeyHex in hideFromPubkeys,
            chatOnly = requesterPubkeyHex in chatOnlyPubkeys
        )
    }

    private fun onMomentsKeyRequest(requesterPubkeyHex: String, request: MomentsKeyRequest) {
        if (!momentsAuthorized(requesterPubkeyHex)) {
            momentsGrantsDenied++
            log.add("moments key request denied (silent)")
            return
        }
        val keys = request.keyIds
            .filter { it == Moments.keyId(momentsKey) }
            .associateWith { Moments.b64(momentsKey) }
        if (keys.isEmpty()) {
            momentsGrantsDenied++
            log.add("moments key request for unknown/retired keyId, denied")
            return
        }
        momentsGrantsSent++
        dm(requesterPubkeyHex, Moments.encodeKeyGrant(MomentsKeyGrant(keys)))
    }

    private fun onMomentsKeyGrant(grant: MomentsKeyGrant) {
        for ((keyId, encoded) in grant.keys) {
            Moments.unb64(encoded)?.let { grantedKeys[keyId] = it }
        }
        retryLockedMoments()
    }

    private fun onMomentsRepublish(requesterPubkeyHex: String, request: MomentsRepublishRequest) {
        if (!momentsAuthorized(requesterPubkeyHex)) {
            momentsGrantsDenied++
            log.add("moments republish denied (silent)")
            return
        }
        for (postId in request.postIds) {
            val original = ownPostEvents[postId] ?: continue
            relay.publish(MOMENTS_KIND, nostrPubkeyHex, original.tags, original.content)
            log.add("moments republished $postId")
        }
    }

    private fun onMomentsEvent(event: RelayEvent) {
        if (event.authorPubkeyHex == nostrPubkeyHex) return
        val type = MomentsEventType.fromWire(event.tag("t")) ?: return
        val keyId = event.tag("d") ?: return
        val key = grantedKeys[keyId]
        if (key == null) {
            lockedMoments[event.id] = event
            if (type == MomentsEventType.POST) momentsFeed.putIfAbsent(event.id, null)
            log.add("moments ${type.wire} locked, requesting key $keyId")
            requestMomentsKey(event.authorPubkeyHex, keyId)
            return
        }
        openMomentsEvent(event, type, key)
    }

    private fun retryLockedMoments() {
        val ready = lockedMoments.values.filter { it.tag("d") in grantedKeys }
        for (event in ready) {
            lockedMoments.remove(event.id)
            val type = MomentsEventType.fromWire(event.tag("t")) ?: continue
            openMomentsEvent(event, type, grantedKeys[event.tag("d")]!!)
        }
    }

    private fun openMomentsEvent(event: RelayEvent, type: MomentsEventType, key: ByteArray) {
        val json = Moments.open(key, event.authorPubkeyHex, type, event.content) ?: run {
            log.add("moments ${type.wire} failed to open")
            return
        }
        when (type) {
            MomentsEventType.POST ->
                momentsFeed[event.id] = Moments.decodePost(json)?.text
            MomentsEventType.LIKE, MomentsEventType.COMMENT -> {
                val interaction = Moments.decodeInteraction(json) ?: return
                momentsInteractions.add(
                    "${interaction.action}:${interaction.text}@${event.tag("e")}"
                )
            }
            MomentsEventType.TOMBSTONE -> {
                val tombstone = Moments.decodeTombstone(json) ?: return
                momentsFeed.remove(tombstone.targetId)
                log.add("moments tombstone hid ${tombstone.targetId}")
            }
            MomentsEventType.MANIFEST -> {
                val manifest = Moments.decodeManifest(json) ?: return
                val localIds = momentsFeed.keys
                    .filter { momentsFeed[it] != null }.toSet()
                val diff = Moments.diffManifest(localIds, manifest)
                log.add(
                    "moments manifest diff missing=${diff.missingPostIds.size} " +
                        "tombstoned=${diff.tombstonedPostIds.size} complete=${diff.complete}"
                )
                if (diff.missingPostIds.isNotEmpty()) {
                    requestRepublish(event.authorPubkeyHex, diff.missingPostIds)
                }
                for (id in diff.tombstonedPostIds) momentsFeed.remove(id)
            }
        }
    }
}
