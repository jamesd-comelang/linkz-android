package com.bitchat.android.services

import android.content.Context
import android.util.Base64
import android.util.Log
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupKeyBundle
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupOutboxEntry
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRole
import com.bitchat.android.model.GROUP_BUNDLE_DM_PREFIX
import com.bitchat.android.model.GROUP_KEY_BYTES
import com.bitchat.android.model.GROUP_MIN_INVITEES
import com.bitchat.android.model.GROUP_NAME_MAX_CHARS
import com.bitchat.android.model.GROUP_PROTOCOL_VERSION
import com.bitchat.android.model.GroupBundleConsumer
import com.bitchat.android.model.GroupJoinPayload
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.ui.DataManager
import com.bitchat.android.util.hexEncodedString
import com.google.gson.Gson
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Group key management (plan v15, Phases 1–2): group records, the encrypted
 * key store, instant-add creation, owner-signed bundle push by DM, and the
 * durable group outbox. Group messaging is Nostr-only; the bundle push is
 * the one place group setup reuses the existing DM path (mesh-first with
 * Nostr fallback) — bundles never travel on the group tag.
 *
 * Key material lives in the encrypted identity store
 * ([SecureIdentityStateManager], same place as the invite private key),
 * never in plain prefs. Group records (metadata, no keys) live in
 * [DataManager] prefs `group_records`.
 *
 * S1 limits, stated plainly:
 * - Push only: a member who misses the push has no pull recovery yet (S4).
 * - Bundle verification authenticates the sender through the DM channel
 *   (gift-wrap seal / Noise session) plus the owner signature on the
 *   bundle and snapshot. A bundle served by a third party (pull recovery)
 *   needs the `fromSigningKey` binding to verify the roster's signing keys
 *   — still [his call], S5 — so S1 verifies only against the snapshot's
 *   owner entry, whose signing key the owner fills in with their own.
 * - Invitee roster entries carry an empty Ed25519 signing key until that
 *   binding exists. S1 never verifies a signature against a member key.
 * - Sent means the DM send call succeeded, not a relay OK: main has no
 *   relay-ACK (unmerged `linkz/relay-ack` branch). The bundle push does
 *   not retry; a failed push is logged and the owner can re-add later.
 */
class GroupKeyManager private constructor(
    private val appContext: Context
) : GroupBundleConsumer {

    companion object {
        private const val TAG = "GroupKey"

        /** Encrypted-prefs key holding one group's stored key versions. */
        private fun keyStoreKey(groupId: String): String = "group_keys_$groupId"

        @Volatile
        private var INSTANCE: GroupKeyManager? = null

        fun getInstance(context: Context): GroupKeyManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: GroupKeyManager(context.applicationContext).also { INSTANCE = it }
            }
        }

        /**
         * Persistence key for one accepted per-sender sequence:
         * `"$groupId|$senderNoiseKeyHex|$keyVersion"`.
         */
        fun replayPersistenceKey(groupId: String, senderNoiseKeyHex: String, keyVersion: Int): String =
            "$groupId|${senderNoiseKeyHex.lowercase()}|$keyVersion"
    }

    /**
     * Sends one bundle DM. Set by the UI layer (ChatViewModel) from
     * `MessageRouter.sendPrivate`; returns false when the DM could not be
     * routed (DROPPED). Null until wired: bundle pushes are skipped and
     * logged, never a crash.
     */
    fun interface DmSender {
        fun send(content: String, toPeerID: String, recipientNickname: String, messageId: String): Boolean
    }

    var dmSender: DmSender? = null

    private val dataManager = DataManager(appContext)
    private val identityStore = SecureIdentityStateManager(appContext)
    private val encryptionService = EncryptionService(appContext)
    private val gson = Gson()

    @Suppress("unused")
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _groupRecords = MutableStateFlow<Map<String, GroupRecord>>(emptyMap())
    val groupRecordsFlow: StateFlow<Map<String, GroupRecord>> = _groupRecords.asStateFlow()

    private val recordsLock = Any()
    private val keysLock = Any()
    private val sequencesLock = Any()

    init {
        _groupRecords.value = dataManager.loadGroupRecords()
    }

    // MARK: - Own identity

    fun ownNoiseKeyHex(): String? =
        encryptionService.getStaticPublicKey()?.let { ContactIdentityResolver.noiseKeyHex(it) }

    fun ownNostrPubkeyHex(): String? =
        try {
            NostrIdentityBridge.getCurrentNostrIdentity(appContext)?.publicKeyHex?.lowercase()
        } catch (_: Exception) {
            null
        }

    fun ownSigningKeyHex(): String? =
        encryptionService.getSigningPublicKey()?.hexEncodedString()?.lowercase()

    // MARK: - Key store (encrypted prefs, one JSON blob per group)

    private data class StoredKeyVersion(
        val keyHex: String,
        val rosterRevision: Long,
        val sentMessages: Long = 0L,
        val sentBytes: Long = 0L
    )

    private data class StoredGroupKeys(val versions: Map<String, StoredKeyVersion> = emptyMap())

    private fun loadStoredKeys(groupId: String): StoredGroupKeys? {
        val json = identityStore.getSecureValue(keyStoreKey(groupId)) ?: return null
        return try {
            gson.fromJson(json, StoredGroupKeys::class.java)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveStoredKeys(groupId: String, keys: StoredGroupKeys) {
        identityStore.storeSecureValue(keyStoreKey(groupId), gson.toJson(keys))
    }

    /** Key bytes for (group, version), or null when absent or malformed. Never throws. */
    fun keyBytes(groupId: String, version: Int): ByteArray? {
        val entry = synchronized(keysLock) { loadStoredKeys(groupId)?.versions?.get(version.toString()) }
            ?: return null
        val bytes = ContactIdentityResolver.bytesFromHex(entry.keyHex) ?: return null
        return bytes.takeIf { it.size == GROUP_KEY_BYTES }
    }

    /** Versions currently retained for the group (current + previous, at most 2). */
    fun retainedKeyVersions(groupId: String): Set<Int> {
        val versions = synchronized(keysLock) {
            loadStoredKeys(groupId)?.versions?.keys?.mapNotNull { it.toIntOrNull() } ?: emptyList()
        }
        return versions.toSet()
    }

    /**
     * Store one key version, then prune to the retention rule: keep the
     * highest version and the one before it, whatever the arrival order.
     * A version superseded by 2 newer versions is deleted immediately.
     */
    fun storeKeyVersion(groupId: String, version: Int, keyBytes: ByteArray, rosterRevision: Long) {
        if (keyBytes.size != GROUP_KEY_BYTES || version < 1) return
        synchronized(keysLock) {
            val current = loadStoredKeys(groupId) ?: StoredGroupKeys()
            val updated = current.versions.toMutableMap()
            val previous = updated[version.toString()]
            updated[version.toString()] = StoredKeyVersion(
                keyHex = keyBytes.hexEncodedString().lowercase(),
                rosterRevision = rosterRevision,
                sentMessages = previous?.sentMessages ?: 0L,
                sentBytes = previous?.sentBytes ?: 0L
            )
            val highest = updated.keys.mapNotNull { it.toIntOrNull() }.maxOrNull() ?: version
            val retained = GroupChat.retainedVersions(highest)
            val pruned = StoredGroupKeys(updated.filterKeys { it.toIntOrNull() in retained })
            saveStoredKeys(groupId, pruned)
        }
    }

    /**
     * Local usage counters for one key version (messages sent + bytes
     * encrypted). A sanity check only — rotation is driven by membership
     * change and the 30-day rule, never by these counters.
     */
    fun recordKeyUsage(groupId: String, version: Int, bytes: Int) {
        synchronized(keysLock) {
            val current = loadStoredKeys(groupId) ?: return
            val entry = current.versions[version.toString()] ?: return
            val updated = current.versions.toMutableMap()
            updated[version.toString()] = entry.copy(
                sentMessages = entry.sentMessages + 1,
                sentBytes = entry.sentBytes + bytes
            )
            saveStoredKeys(groupId, StoredGroupKeys(updated))
        }
    }

    // MARK: - Records

    fun getRecord(groupId: String): GroupRecord? = _groupRecords.value[groupId]

    fun saveRecord(record: GroupRecord) {
        synchronized(recordsLock) {
            val updated = _groupRecords.value.toMutableMap()
            updated[record.groupId] = record
            _groupRecords.value = updated
            dataManager.saveGroupRecords(updated)
        }
    }

    /**
     * A contact is a mutual favorite (the friend flow). Only contacts may
     * be added: the invite travels by DM, and DMs already require the
     * mutual-favorite path. Fail-closed when the favorites service is not
     * initialized yet.
     */
    fun isContact(noiseKeyHex: String): Boolean {
        return try {
            FavoritesPersistenceService.shared.getFavoriteStatus(noiseKeyHex)?.isMutual == true
        } catch (_: Exception) {
            false
        }
    }

    private fun contactNostrPubkeyHex(noiseKeyHex: String): String? {
        return try {
            val relationship = FavoritesPersistenceService.shared.getFavoriteStatus(noiseKeyHex)
                ?: return null
            val npub = relationship.peerNostrPublicKey ?: return null
            ContactIdentityResolver.nostrPubkeyHex(npub)
        } catch (_: Exception) {
            null
        }
    }

    private fun contactNickname(noiseKeyHex: String): String? {
        return try {
            FavoritesPersistenceService.shared.getFavoriteStatus(noiseKeyHex)?.peerNickname
        } catch (_: Exception) {
            null
        }
    }

    // MARK: - Create group (instant-add, plan v14)

    /**
     * Creates a group with this device as owner and [inviteeNoiseKeyHexes]
     * as members — in immediately, no accept step. Requires at least 2
     * invitees, all contacts with a resolvable Nostr pubkey (group
     * messaging is Nostr-only, so a member without one cannot participate).
     * Returns the stored record, or null when validation or signing fails.
     * The owner-signed key bundle is pushed by DM to every invitee; a
     * failed push is logged, not fatal — the record is still created.
     */
    fun createGroup(name: String, inviteeNoiseKeyHexes: List<String>): GroupRecord? {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            Log.w(TAG, "createGroup: blank name")
            return null
        }
        val groupName = trimmedName.take(GROUP_NAME_MAX_CHARS)
        val invitees = inviteeNoiseKeyHexes.map { it.trim().lowercase() }.distinct()
        if (invitees.size < GROUP_MIN_INVITEES) {
            Log.w(TAG, "createGroup: need at least ${GROUP_MIN_INVITEES} invitees, got ${invitees.size}")
            return null
        }

        val ownNoise = ownNoiseKeyHex()
        val ownNostr = ownNostrPubkeyHex()
        val ownSigning = ownSigningKeyHex()
        if (ownNoise == null || ownNostr == null || ownSigning == null) {
            Log.w(TAG, "createGroup: own identity incomplete (need Noise + Nostr + signing keys)")
            return null
        }

        val now = System.currentTimeMillis()
        val members = mutableListOf(
            GroupMember(
                noiseKeyHex = ownNoise,
                nostrPubkeyHex = ownNostr,
                ed25519SigningKeyHex = ownSigning,
                role = GroupRole.OWNER,
                status = GroupMemberStatus.ACTIVE,
                joinedAt = now,
                seq = 1
            )
        )
        for ((index, invitee) in invitees.withIndex()) {
            if (!isContact(invitee)) {
                Log.w(TAG, "createGroup: invitee ${invitee.take(8)}… is not a contact")
                return null
            }
            val inviteeNostr = contactNostrPubkeyHex(invitee)
            if (inviteeNostr == null) {
                Log.w(TAG, "createGroup: invitee ${invitee.take(8)}… has no Nostr pubkey")
                return null
            }
            // Ed25519 signing key unknown until the fromSigningKey binding
            // exists (still [his call], S5). Empty means unknown; S1 never
            // verifies a signature against a member key.
            members += GroupMember(
                noiseKeyHex = invitee,
                nostrPubkeyHex = inviteeNostr,
                ed25519SigningKeyHex = "",
                role = GroupRole.MEMBER,
                status = GroupMemberStatus.ACTIVE,
                joinedAt = now,
                seq = index + 2
            )
        }

        val record = GroupRecord(
            groupId = GroupChat.generateGroupId(),
            groupName = groupName,
            lifecycleStatus = GroupLifecycle.ACTIVE,
            ownerNoiseKeyHex = ownNoise,
            members = members,
            latestAnnouncement = null,
            rosterRevision = 1L,
            controlSequence = 0L,
            createdAt = now
        )

        val keyBytes = ByteArray(GROUP_KEY_BYTES)
        SecureRandom().nextBytes(keyBytes)
        val rosterHash = GroupChat.computeRosterHash(record, 1, 1)
            ?: run {
                Log.w(TAG, "createGroup: roster hash failed")
                return null
            }
        val unsignedBundle = GroupKeyBundle(
            groupId = record.groupId,
            keyVersion = 1,
            keyHex = keyBytes.hexEncodedString().lowercase(),
            rosterRevision = record.rosterRevision,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            previousKeyVersion = 0,
            protocolVersion = GROUP_PROTOCOL_VERSION
        )
        val bundle = unsignedBundle.withSignature { data -> encryptionService.signData(data) }
            ?: run {
                Log.w(TAG, "createGroup: bundle signing failed")
                return null
            }
        val unsignedSnapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = record.rosterRevision,
            controlSequence = record.controlSequence,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = 1,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupChat.encodeRecord(record)
        )
        val snapshot = unsignedSnapshot.withSignature { data -> encryptionService.signData(data) }
            ?: run {
                Log.w(TAG, "createGroup: snapshot signing failed")
                return null
            }

        storeKeyVersion(record.groupId, 1, keyBytes, record.rosterRevision)
        saveRecord(record)
        pushBundleToMembers(record, bundle, snapshot)
        Log.d(TAG, "createGroup: ${record.groupId.take(16)}… \"${record.groupName}\" with ${members.size} members")
        return record
    }

    /** Push the signed bundle + snapshot to every non-owner member by DM. */
    private fun pushBundleToMembers(record: GroupRecord, bundle: GroupKeyBundle, snapshot: GroupControlEvent) {
        val sender = dmSender
        if (sender == null) {
            Log.w(TAG, "pushBundle: no DmSender attached; bundle not pushed to ${record.members.size - 1} members")
            return
        }
        val payloadJson = GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot))
        val content = GROUP_BUNDLE_DM_PREFIX +
            Base64.encodeToString(payloadJson.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
        for (member in record.activeMembers()) {
            if (member.noiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true)) continue
            val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex) ?: continue
            val nickname = contactNickname(member.noiseKeyHex) ?: ""
            val sent = try {
                sender.send(content, peerId, nickname, UUID.randomUUID().toString())
            } catch (e: Exception) {
                Log.w(TAG, "pushBundle: send to ${peerId.take(8)}… threw: ${e.message}")
                false
            }
            if (!sent) Log.w(TAG, "pushBundle: DM to ${peerId.take(8)}… was dropped (no route)")
        }
    }

    // MARK: - Consume a bundle DM (GroupBundleConsumer)

    /**
     * A bundle DM is consumed (returns true) whenever its content carries
     * the bundle prefix — valid or not — so it never reaches the DM
     * transcript. Verification is fail-closed: any check failing drops the
     * bundle with a log line and stores nothing.
     *
     * Sender authentication in S1 rides the DM channel itself (gift-wrap
     * seal / Noise session) plus the owner signatures: the snapshot's owner
     * entry must match the authenticated sender, and both bundle and
     * snapshot signatures must verify against that entry's Ed25519 key.
     */
    override fun tryConsumeBundle(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean {
        if (!content.startsWith(GROUP_BUNDLE_DM_PREFIX)) return false
        val payload = try {
            val encoded = content.removePrefix(GROUP_BUNDLE_DM_PREFIX)
            val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
            GroupChat.decodeJoinPayload(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
        if (payload == null) {
            Log.w(TAG, "consumeBundle: malformed bundle DM")
            return true
        }
        val bundle = payload.bundle
        val snapshotEvent = payload.snapshot
        if (bundle.groupId != snapshotEvent.groupId || !GroupChat.isValidGroupId(bundle.groupId)) {
            Log.w(TAG, "consumeBundle: bundle/snapshot group mismatch")
            return true
        }
        if (snapshotEvent.action != GroupControlEvent.ACTION_SNAPSHOT) {
            Log.w(TAG, "consumeBundle: expected snapshot, got ${snapshotEvent.action}")
            return true
        }
        val record = snapshotEvent.deltaJson?.let { GroupChat.decodeRecord(it) }
        if (record == null || record.groupId != bundle.groupId) {
            Log.w(TAG, "consumeBundle: snapshot carries no valid record")
            return true
        }
        val ownerEntry = record.ownerEntry()
        if (ownerEntry == null || ownerEntry.ed25519SigningKeyHex.isBlank()) {
            Log.w(TAG, "consumeBundle: snapshot has no owner entry with a signing key")
            return true
        }
        // The authenticated DM sender must be the snapshot's owner.
        val senderMatchesOwner = when {
            senderNostrPubkeyHex != null ->
                ownerEntry.nostrPubkeyHex.equals(senderNostrPubkeyHex, ignoreCase = true)
            senderPeerID != null ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(ownerEntry.noiseKeyHex)
                    ?.equals(senderPeerID.lowercase()) == true
            else -> false
        }
        if (!senderMatchesOwner) {
            Log.w(TAG, "consumeBundle: DM sender is not the snapshot owner")
            return true
        }
        val verifier: (ByteArray, ByteArray, ByteArray) -> Boolean =
            { signature, data, key -> encryptionService.verifyEd25519Signature(signature, data, key) }
        if (!bundle.verifySignature(ownerEntry.ed25519SigningKeyHex, verifier)) {
            Log.w(TAG, "consumeBundle: bundle signature invalid")
            return true
        }
        if (!snapshotEvent.verifySignature(ownerEntry.ed25519SigningKeyHex, verifier)) {
            Log.w(TAG, "consumeBundle: snapshot signature invalid")
            return true
        }
        val expectedHash = GroupChat.computeRosterHash(record, bundle.ownerEpoch, bundle.keyVersion)
        if (expectedHash == null || bundle.rosterHash != expectedHash ||
            bundle.rosterRevision != snapshotEvent.rosterRevision ||
            bundle.rosterRevision != record.rosterRevision ||
            bundle.ownerEpoch != snapshotEvent.ownerEpoch
        ) {
            Log.w(TAG, "consumeBundle: bundle does not match snapshot state")
            return true
        }
        val ownNoise = ownNoiseKeyHex()
        if (ownNoise == null || record.memberForNoiseKey(ownNoise)?.status != GroupMemberStatus.ACTIVE) {
            Log.w(TAG, "consumeBundle: we are not an active member of this group")
            return true
        }
        val keyBytes = bundle.keyBytesOrNull()
        if (keyBytes == null) {
            Log.w(TAG, "consumeBundle: bundle key malformed")
            return true
        }
        // Only accept a snapshot at least as new as the one we hold.
        val existing = getRecord(record.groupId)
        if (existing != null && record.rosterRevision < existing.rosterRevision) {
            Log.w(TAG, "consumeBundle: stale snapshot revision ${record.rosterRevision}")
            return true
        }
        storeKeyVersion(record.groupId, bundle.keyVersion, keyBytes, bundle.rosterRevision)
        saveRecord(record)
        Log.d(TAG, "consumeBundle: stored ${record.groupId.take(16)}… v${bundle.keyVersion} rev ${record.rosterRevision}")
        return true
    }

    // MARK: - Durable group outbox

    fun loadOutbox(): List<GroupOutboxEntry> = dataManager.loadGroupOutbox()

    /** Append (or replace by messageId) and persist before the send attempt. */
    fun enqueueOutbox(entry: GroupOutboxEntry) {
        val updated = loadOutbox().filter { it.messageId != entry.messageId } + entry
        dataManager.saveGroupOutbox(updated)
    }

    fun removeOutboxEntry(messageId: String) {
        val updated = loadOutbox().filter { it.messageId != messageId }
        dataManager.saveGroupOutbox(updated)
    }

    /** Mark Sent: the entry is deleted. Sent never becomes Delivered. */
    fun markOutboxSent(messageId: String) = removeOutboxEntry(messageId)

    // MARK: - Sequences

    /** Next per-sender sequence for this device in this group (1-based, persisted). */
    fun nextOwnSequence(groupId: String): Long {
        synchronized(sequencesLock) {
            val sequences = dataManager.loadGroupOwnSequences().toMutableMap()
            val next = (sequences[groupId] ?: 0L) + 1L
            sequences[groupId] = next
            dataManager.saveGroupOwnSequences(sequences)
            return next
        }
    }

    fun loadHighestSequences(): Map<String, Long> = dataManager.loadGroupHighestSequences()

    fun saveHighestSequences(sequences: Map<String, Long>) =
        dataManager.saveGroupHighestSequences(sequences)
}
