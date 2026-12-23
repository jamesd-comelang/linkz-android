package com.bitchat.android.services

import android.app.Application
import android.content.Context
import android.util.Base64
import android.util.Log
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.model.GroupAliasPayload
import com.bitchat.android.model.GroupAnnouncement
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupControlPayloadCodec
import com.bitchat.android.model.GroupNoticePayload
import com.bitchat.android.model.GroupRenamePayload
import com.bitchat.android.model.nextGroupAliasVersion
import com.bitchat.android.model.shouldAcceptGroupAlias
import com.bitchat.android.model.shouldApplyOwnerControl
import com.bitchat.android.model.GroupKeyBundle
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupOutboxEntry
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.GroupRemovalNotice
import com.bitchat.android.model.GroupRemovalNoticeConsumer
import com.bitchat.android.model.GroupRole
import com.bitchat.android.model.GroupRosterDelta
import com.bitchat.android.model.GroupRemovedEntry
import com.bitchat.android.model.GROUP_BUNDLE_DM_PREFIX
import com.bitchat.android.model.GROUP_KEY_BYTES
import com.bitchat.android.model.GROUP_MAX_MEMBERS
import com.bitchat.android.model.GROUP_MIN_INVITEES
import com.bitchat.android.model.GROUP_NAME_MAX_CHARS
import com.bitchat.android.model.GROUP_PROTOCOL_VERSION
import com.bitchat.android.model.GROUP_REMOVAL_DM_PREFIX
import com.bitchat.android.model.GroupBundleConsumer
import com.bitchat.android.model.GroupJoinPayload
import com.bitchat.android.model.GROUP_PULL_ATTEMPT_TIMEOUT_MS
import com.bitchat.android.model.GROUP_PULL_CHAIN_COOLDOWN_MS
import com.bitchat.android.model.GROUP_PULL_ACK_DM_PREFIX
import com.bitchat.android.model.GROUP_PULL_DM_PREFIX
import com.bitchat.android.model.GroupPullAck
import com.bitchat.android.model.GroupPullAckCodec
import com.bitchat.android.model.GroupPullCodec
import com.bitchat.android.model.GroupPullDecision
import com.bitchat.android.model.GroupPullRateLimiter
import com.bitchat.android.model.GroupPullRequest
import com.bitchat.android.model.GroupPullRequestConsumer
import com.bitchat.android.model.authorizeGroupPull
import com.bitchat.android.model.groupPullResponderOrder
import com.bitchat.android.model.shouldPullOnNewerVersion
import com.bitchat.android.model.shouldPullOnOpenOrStart
import com.bitchat.android.model.groupDefaultName
import com.bitchat.android.model.GROUP_SNAPSHOT_PUSH_MAX_MEMBERS
import com.bitchat.android.model.groupSnapshotPushToAll
import com.bitchat.android.model.isDefaultGroupName
import com.bitchat.android.model.GROUP_SNAPSHOT_INTERVAL
import com.bitchat.android.model.applyRosterDelta
import com.bitchat.android.model.applyRosterSnapshot
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.ui.DataManager
import com.bitchat.android.util.hexEncodedString
import com.google.gson.Gson
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * - Bundle verification authenticates the sender through the DM channel
 *   (gift-wrap seal / Noise session) plus the owner signature on the
 *   bundle and snapshot. A peer-served bundle (S3 pull recovery) is
 *   accepted only for a group this device already knows, verified
 *   against the LOCAL record's owner signing key — never the snapshot's
 *   claim — so a forged roster cannot substitute its own owner key.
 *   First contact with a group still requires the owner as sender;
 *   the `fromSigningKey` binding (S5) is what would lift that.
 * - Invitee roster entries carry an empty Ed25519 signing key until that
 *   binding exists. S1 never verifies a signature against a member key.
 * - Sent means the DM send call succeeded, not a relay OK: main has no
 *   relay-ACK (unmerged `linkz/relay-ack` branch). The bundle push does
 *   not retry; a failed push is logged and the owner can re-add later.
 *
 * S2 adds: owner add/remove of members (instant-add, contacts only),
 * key rotation on every membership change, the owner-signed removal
 * notice by DM, and the sequence cutoff for removed members (plan §1.4,
 * decided 2026-12-09). Control events are broadcast by the poster the UI
 * layer wires in ([controlEventPoster]); receivers still learn the roster
 * from the bundle+snapshot DM — applying broadcast control events is S4.
 */
class GroupKeyManager private constructor(
    private val appContext: Context
) : GroupBundleConsumer, GroupRemovalNoticeConsumer, GroupPullRequestConsumer {

    companion object {
        private const val TAG = "GroupKey"

        /**
         * How long a bundle-only receiver waits for the roster delta
         * broadcast before pulling a snapshot. The owner posts the
         * delta right after the bundle DM push; 90s covers relay /
         * Tor delivery lag without making a genuinely missed delta
         * wait for the next heal trigger.
         */
        private const val GROUP_BUNDLE_ONLY_DELTA_GRACE_MS: Long = 90_000L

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

    /**
     * Posts one signed control event (roster delta / remove) to the group
     * broadcast. Set by the UI layer (ChatViewModel) from
     * `GroupMessageSender.postControlEvent`; returns false when the post
     * failed. Null until wired: the delta is not broadcast, only logged —
     * members still learn the roster from the bundle+snapshot DM, and
     * applying broadcast control events is S4.
     */
    var controlEventPoster: ((GroupControlEvent) -> Boolean)? = null

    /**
     * Fired once when a bundle DM stores a group this device has never
     * seen (first consume). Set by the process-owned Nostr layer
     * (NostrBackgroundEventProcessor), which posts the WeChat-style join
     * system message into the group conversation. Null until wired: no
     * message is posted, the group still works. Re-consumed bundles (S2
     * membership-change re-pushes) never fire this again, and a dropped
     * bundle never fires it — the call site is the success path after
     * saveRecord, guarded on the pre-save record being absent. Invoked
     * synchronously on the consume thread; keep it non-blocking.
     */
    var onFirstBundleConsumed: ((GroupRecord) -> Unit)? = null

    /**
     * Sends one group DM (pull request or bundle response) directly to a
     * roster member's Nostr pubkey, bypassing the mutual-favorite gate
     * of the ordinary DM path — group members are not necessarily each
     * other's contacts, and pull recovery must reach them anyway.
     * Roster authorization happens in this manager before anything is
     * sent or accepted; the transport only gift-wraps. Set by the
     * process-owned Nostr layer so pull works headless (app start,
     * newer-version signal) without a ViewModel. Null until wired:
     * pull sends fall back to [dmSender] (mesh/router), which reaches
     * contacts and nearby peers only.
     */
    fun interface GroupDmSender {
        fun send(content: String, recipientNostrPubkeyHex: String, recipientNoiseKeyHex: String): Boolean
    }

    var groupDmSender: GroupDmSender? = null

    /**
     * Fired when a consumed bundle advances the group's key version or
     * roster revision. The Nostr layer re-opens the group's broadcast
     * subscription so the 48h relay lookback re-delivers messages that
     * were dropped under the newer key version (S3 decision: drop +
     * re-fetch, no undecrypted queue). Null until wired.
     */
    var onBundleAdvanced: ((String) -> Unit)? = null

    private val dataManager = DataManager(appContext)
    private val identityStore = SecureIdentityStateManager(appContext)
    private val encryptionService = EncryptionService(appContext)
    private val gson = Gson()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // MARK: - Pull recovery state (S3)
    //
    // Persisted per group so an app restart cannot spam pull chains:
    // when the last bundle sync landed, when the last chain started,
    // and when a newer key version was last seen. Metadata only.

    private data class GroupPullState(
        val lastSyncMs: Long = 0L,
        val lastChainStartMs: Long = 0L,
        val newerVersionSeenMs: Long = 0L,
        val pendingKeyVersion: Int = 0
    )

    private val pullStateLock = Any()
    private val pullChainsInFlight = mutableSetOf<String>()
    private val pullResponseLimiter = GroupPullRateLimiter()
    private val pullAckLimiter = GroupPullRateLimiter()

    /** Latest already-current ack per group, with receipt time. Ends a pull chain early. */
    private data class ReceivedPullAck(val ack: GroupPullAck, val receivedAtMs: Long)
    private val receivedPullAcks = java.util.concurrent.ConcurrentHashMap<String, ReceivedPullAck>()

    private fun loadPullStates(): MutableMap<String, GroupPullState> {
        val json = dataManager.loadGroupPullState() ?: return mutableMapOf()
        return try {
            val type = object : com.google.gson.reflect.TypeToken<Map<String, GroupPullState>>() {}.type
            (gson.fromJson<Map<String, GroupPullState>>(json, type) ?: emptyMap()).toMutableMap()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun pullState(groupId: String): GroupPullState =
        synchronized(pullStateLock) { loadPullStates()[groupId] ?: GroupPullState() }

    private fun updatePullState(groupId: String, update: (GroupPullState) -> GroupPullState) {
        synchronized(pullStateLock) {
            val states = loadPullStates()
            states[groupId] = update(states[groupId] ?: GroupPullState())
            dataManager.saveGroupPullState(gson.toJson(states))
        }
    }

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

    /**
     * Peer ID for a Nostr pubkey that belongs to an active member of a
     * group we are also an active member of, or null. Group adds are
     * owner-contacts-only, so two members may not be contacts with each
     * other; the roster is then the only identity source for profile
     * sync between them. Fail closed: non-members, removed members, and
     * groups we have left/been removed from resolve to null.
     */
    fun peerIdForGroupMemberNostrPubkey(nostrPubkey: String): String? {
        val targetHex = ContactIdentityResolver.nostrPubkeyHex(nostrPubkey) ?: return null
        return groupMemberPeerIdForNostrPubkey(
            _groupRecords.value.values, ownNoiseKeyHex(), targetHex
        )
    }

    /**
     * Nostr pubkey hex for a peer ID that belongs to an active member of
     * a group we are also an active member of, or null. Same scope and
     * fail-closed rules as [peerIdForGroupMemberNostrPubkey].
     */
    fun nostrPubkeyHexForGroupMemberPeerId(peerId: String): String? =
        groupMemberNostrPubkeyHexForPeerId(
            _groupRecords.value.values, ownNoiseKeyHex(), peerId
        )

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

    /**
     * A contact's PoP-verified Ed25519 signing key hex (S5), or ""
     * when unknown (contact made before S5 / old build). Roster
     * entries carry it so member control actions can be verified.
     */
    private fun contactSigningKeyHex(noiseKeyHex: String): String {
        return try {
            FavoritesPersistenceService.shared.getFavoriteStatus(noiseKeyHex)
                ?.peerSigningKeyHex?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun contactNickname(noiseKeyHex: String): String? {
        return try {
            FavoritesPersistenceService.shared.getFavoriteStatus(noiseKeyHex)?.peerNickname
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The nickname the roster should carry for [member]: the owner's own
     * nickname for the owner entry, the contact nickname for everyone
     * else. A blank or "Unknown" resolution never blanks out a name the
     * roster already knows. Capped so a peer's oversized nickname cannot
     * bloat every bundle.
     */
    private fun resolvedRosterNickname(member: GroupMember, record: GroupRecord): String {
        val resolved = if (member.noiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true)) {
            runCatching { dataManager.loadNickname() }.getOrNull()
        } else {
            contactNickname(member.noiseKeyHex)
        }
        return resolved?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
            ?.take(64)
            ?: member.nickname
    }

    /**
     * Re-resolve every member's roster nickname from current owner
     * knowledge. Applied at creation and on every membership change, so
     * the bundle + snapshot pushed to members always carry current names —
     * a member who is not your contact still shows a name, not a hex ID,
     * and a rename propagates at the next add/remove.
     */
    private fun refreshNicknames(record: GroupRecord): GroupRecord =
        record.copy(
            members = record.members.map { member ->
                member.copy(nickname = resolvedRosterNickname(member, record))
            }
        )

    /**
     * Owner-only nickname sync for an existing group: if re-resolving
     * names changes the roster, re-push the bundle + snapshot at the
     * SAME key version and roster revision (nicknames are excluded
     * from the roster hash, so receivers accept it as the same state
     * with names filled in). This is how a group created before roster
     * nicknames existed — or a member renamed since — gets names to
     * everyone without a membership change. No-op when nothing
     * changed, so callers may invoke it freely. Returns true when a
     * push went out.
     */
    fun syncRosterNicknames(groupId: String): Boolean {
        val record = getRecord(groupId) ?: return false
        if (!isOwner(record) || record.lifecycleStatus != GroupLifecycle.ACTIVE) return false
        val refreshed = refreshNicknames(record)
        if (refreshed == record) return false
        val ownNoise = ownNoiseKeyHex() ?: return false
        val currentVersion = retainedKeyVersions(groupId).maxOrNull() ?: return false
        val keyBytes = keyBytes(groupId, currentVersion) ?: return false
        val rosterHash = GroupChat.computeRosterHash(refreshed, 1, currentVersion) ?: return false
        val bundle = GroupKeyBundle(
            groupId = refreshed.groupId,
            keyVersion = currentVersion,
            keyHex = keyBytes.hexEncodedString().lowercase(),
            rosterRevision = refreshed.rosterRevision,
            rosterHash = rosterHash,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            previousKeyVersion = (currentVersion - 1).coerceAtLeast(0),
            protocolVersion = GROUP_PROTOCOL_VERSION
        ).withSignature { data -> encryptionService.signData(data) } ?: return false
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = refreshed.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = refreshed.rosterRevision,
            controlSequence = refreshed.controlSequence,
            previousRosterHash = "",
            resultingRosterHash = rosterHash,
            currentKeyVersion = currentVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupChat.encodeRecord(refreshed)
        ).withSignature { data -> encryptionService.signData(data) } ?: return false
        saveRecord(refreshed)
        if (!groupSnapshotPushToAll(refreshed.members.size)) {
            // Large group (Option A): a nickname refresh must not fan
            // out a full snapshot to every member. Names lag until the
            // next pull/bootstrap; the stored payload is refreshed so
            // a pull response serves current names. Returns false: no
            // push went out.
            storeJoinPayloadJson(
                refreshed.groupId,
                GroupChat.encodeJoinPayload(GroupJoinPayload(bundle, snapshot), gzip = true)
            )
            Log.d(
                TAG,
                "syncRosterNicknames: ${groupId.take(16)}… large group " +
                    "(${refreshed.members.size} members); names saved, no snapshot fan-out, " +
                    "members refresh on pull"
            )
            return false
        }
        pushBundleToMembers(refreshed, bundle, snapshot)
        Log.d(TAG, "syncRosterNicknames: ${groupId.take(16)}… names re-pushed at rev ${refreshed.rosterRevision}")
        return true
    }

    /** Nickname sync for every group this device owns (e.g. after the owner renames themself). */
    fun syncAllRosterNicknames() {
        for (groupId in _groupRecords.value.keys) {
            runCatching { syncRosterNicknames(groupId) }
        }
    }

    // MARK: - Chat Info control events (rename / notice / alias, 2026-12-15)

    /**
     * Owner renames the group (Chat Info → Group Name). WeChat lets any
     * member rename a group of at most 100; Linkz roles are owner-only
     * today, so rename is owner-only — a recorded divergence. The new
     * name is saved locally and broadcast as a signed
     * [GroupControlEvent.ACTION_RENAME] at the next control sequence;
     * members apply it in sequence order (see [applyOwnerRename]).
     * A renamed group no longer matches the default-name pattern, so
     * the member-count auto-name stops. Returns the new record, or
     * null when not owner / invalid / signing or post failed. On post
     * failure the local rename is kept — the next membership snapshot
     * carries it to everyone — but null tells the UI it did not sync.
     */
    fun renameGroup(groupId: String, newName: String): GroupRecord? {
        val record = getRecord(groupId) ?: return null
        if (!isOwner(record) || record.lifecycleStatus != GroupLifecycle.ACTIVE) return null
        val name = GroupRenamePayload(newName).validNameOrNull() ?: return null
        if (name == record.groupName) return record
        val updated = record.copy(
            groupName = name,
            controlSequence = record.controlSequence + 1
        )
        return publishOwnerControl(
            oldRecord = record,
            newRecord = updated,
            action = GroupControlEvent.ACTION_RENAME,
            deltaJson = GroupControlPayloadCodec.encodeRename(GroupRenamePayload(name))
        )
    }

    /**
     * Owner sets or clears the group notice (Chat Info → Group
     * Notice). Owner-only, matching WeChat (owner/admins; Linkz has
     * no admins yet). Blank text clears. Broadcast as a signed
     * [GroupControlEvent.ACTION_ANNOUNCE]; members store it as the
     * record's latest announcement and post a system message.
     */
    fun setGroupNotice(groupId: String, text: String): GroupRecord? {
        val record = getRecord(groupId) ?: return null
        if (!isOwner(record) || record.lifecycleStatus != GroupLifecycle.ACTIVE) return null
        val notice = GroupNoticePayload(text).validTextOrNull() ?: return null
        val nextSequence = record.controlSequence + 1
        val updated = record.copy(
            latestAnnouncement = notice.takeIf { it.isNotEmpty() }?.let {
                GroupAnnouncement(
                    text = it,
                    rosterRevision = record.rosterRevision,
                    controlSequence = nextSequence,
                    timestamp = System.currentTimeMillis()
                )
            },
            controlSequence = nextSequence
        )
        return publishOwnerControl(
            oldRecord = record,
            newRecord = updated,
            action = GroupControlEvent.ACTION_ANNOUNCE,
            deltaJson = GroupControlPayloadCodec.encodeNotice(GroupNoticePayload(notice))
        )
    }

    /**
     * Save [newRecord] and broadcast one owner-signed control event
     * for it at the current key version. The roster hash commits to
     * the name and announcement, so previous/resulting hashes differ
     * exactly when the rename/notice changed them.
     */
    private fun publishOwnerControl(
        oldRecord: GroupRecord,
        newRecord: GroupRecord,
        action: String,
        deltaJson: String
    ): GroupRecord? {
        val ownNoise = ownNoiseKeyHex() ?: return null
        val currentVersion = retainedKeyVersions(oldRecord.groupId).maxOrNull() ?: run {
            Log.w(TAG, "publishOwnerControl: no key for ${oldRecord.groupId.take(16)}…")
            return null
        }
        val previousHash = GroupChat.computeRosterHash(oldRecord, 1, currentVersion)
            ?: return null
        val resultingHash = GroupChat.computeRosterHash(newRecord, 1, currentVersion)
            ?: return null
        val event = GroupControlEvent(
            action = action,
            groupId = newRecord.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = newRecord.rosterRevision,
            controlSequence = newRecord.controlSequence,
            previousRosterHash = previousHash,
            resultingRosterHash = resultingHash,
            currentKeyVersion = currentVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = deltaJson
        ).withSignature { data -> encryptionService.signData(data) } ?: run {
            Log.w(TAG, "publishOwnerControl: signing failed")
            return null
        }
        saveRecord(newRecord)
        val sender = GroupMessageSender.getInstance(appContext as Application)
        if (!sender.postControlEvent(event)) {
            Log.w(TAG, "publishOwnerControl: $action post failed for ${newRecord.groupId.take(16)}…")
            return null
        }
        Log.d(TAG, "publishOwnerControl: $action ${newRecord.groupId.take(16)}… seq ${newRecord.controlSequence}")
        return newRecord
    }

    /**
     * Member side: apply an authenticated owner rename. The handler
     * has already verified owner sender + Ed25519 signature; ordering
     * is enforced here. Returns true when applied (caller posts the
     * system message).
     */
    fun applyOwnerRename(groupId: String, control: GroupControlEvent): Boolean {
        val record = getRecord(groupId) ?: return false
        if (!shouldApplyOwnerControl(
                record.rosterRevision, record.controlSequence,
                control.rosterRevision, control.controlSequence
            )
        ) {
            Log.d(TAG, "rename ignored: ${groupId.take(16)}… seq ${control.controlSequence} not newer than ${record.controlSequence}")
            return false
        }
        val name = GroupControlPayloadCodec.decodeRename(control.deltaJson)
            ?.validNameOrNull() ?: return false
        saveRecord(
            record.copy(
                groupName = name,
                controlSequence = control.controlSequence
            )
        )
        Log.d(TAG, "rename applied: ${groupId.take(16)}… seq ${control.controlSequence}")
        return true
    }

    /** Member side: apply an authenticated owner notice. Blank clears. */
    fun applyOwnerNotice(groupId: String, control: GroupControlEvent): Boolean {
        val record = getRecord(groupId) ?: return false
        if (!shouldApplyOwnerControl(
                record.rosterRevision, record.controlSequence,
                control.rosterRevision, control.controlSequence
            )
        ) {
            Log.d(TAG, "notice ignored: ${groupId.take(16)}… seq ${control.controlSequence} not newer than ${record.controlSequence}")
            return false
        }
        val text = GroupControlPayloadCodec.decodeNotice(control.deltaJson)
            ?.validTextOrNull() ?: return false
        saveRecord(
            record.copy(
                latestAnnouncement = text.takeIf { it.isNotEmpty() }?.let {
                    GroupAnnouncement(
                        text = it,
                        rosterRevision = control.rosterRevision,
                        controlSequence = control.controlSequence,
                        timestamp = System.currentTimeMillis()
                    )
                },
                controlSequence = control.controlSequence
            )
        )
        Log.d(TAG, "notice applied: ${groupId.take(16)}… seq ${control.controlSequence}")
        return true
    }

    /**
     * Member side: apply an authenticated owner roster event (S4) —
     * `roster_delta` / `remove` / broadcast `snapshot`. The handler
     * has verified owner sender + Ed25519 signature; revision/hash
     * acceptance is the pure logic in `model/GroupRosterSync`. A gap
     * or hash mismatch rejects the event and starts an S3 snapshot
     * pull: the delta is an optimization, the snapshot is the truth.
     * At/below the snapshot-push threshold the bundle + snapshot DM
     * push is unchanged, so old builds ignoring deltas still get
     * full state; above it this delta path is load-bearing and a
     * gap/hash mismatch pulls a snapshot.
     */
    fun applyRosterControl(groupId: String, control: GroupControlEvent) {
        val record = getRecord(groupId) ?: return
        val outcome = if (control.action == GroupControlEvent.ACTION_SNAPSHOT) {
            applyRosterSnapshot(record, control)
        } else {
            applyRosterDelta(record, control)
        }
        val updated = outcome.record
        if (updated != null) {
            val ownNoise = ownNoiseKeyHex()
            if (ownNoise == null ||
                updated.memberForNoiseKey(ownNoise)?.status != GroupMemberStatus.ACTIVE
            ) {
                // We are not active in the resulting roster. Removal
                // is delivered by the signed DM notice, which deletes
                // the group locally; never apply a roster that drops
                // us through the broadcast path.
                Log.w(TAG, "roster control rejected: ${groupId.take(16)}… we are not active in result")
                return
            }
            saveRecord(updated)
            Log.d(TAG, "roster control: ${groupId.take(16)}… ${outcome.reason}")
            if (outcome.advanced) {
                updatePullState(groupId) { state ->
                    state.copy(
                        lastSyncMs = System.currentTimeMillis(),
                        pendingKeyVersion = if (control.currentKeyVersion >= state.pendingKeyVersion) 0
                        else state.pendingKeyVersion
                    )
                }
                try {
                    onBundleAdvanced?.invoke(groupId)
                } catch (e: Exception) {
                    Log.w(TAG, "roster control: resubscribe callback failed: ${e.message}")
                }
            }
            return
        }
        Log.d(TAG, "roster control: ${groupId.take(16)}… ${outcome.reason}")
        if (outcome.needsPull) {
            noteRosterSyncGap(groupId, control.currentKeyVersion)
        }
    }

    /**
     * A roster delta/snapshot could not be reconciled with local
     * state (gap or hash mismatch): proof local state is stale or
     * diverged. Record the sighting and start an S3 snapshot pull,
     * subject to the chain cooldown — same gate as a newer key
     * version sighting.
     */
    private fun noteRosterSyncGap(groupId: String, seenKeyVersion: Int) {
        val record = getRecord(groupId) ?: return
        if (isOwner(record)) return
        val now = System.currentTimeMillis()
        updatePullState(groupId) { state ->
            state.copy(
                newerVersionSeenMs = now,
                pendingKeyVersion = maxOf(state.pendingKeyVersion, seenKeyVersion)
            )
        }
        if (shouldPullOnNewerVersion(pullState(groupId).lastChainStartMs, now)) {
            startPullChain(groupId, "roster delta gap/hash mismatch")
        } else {
            Log.d(TAG, "pull: roster gap for ${groupId.take(16)}…; chain cooldown, not pulling yet")
        }
    }

    /**
     * Set this member's own per-group alias （群昵称） and broadcast it
     * as [GroupControlEvent.ACTION_ALIAS]. Any ACTIVE member may set
     * their own; blank clears. The alias is stored locally first
     * (ConversationListPreferences), then broadcast sealed as this
     * member — receivers authenticate it like a group message.
     * Returns true when stored and posted.
     */
    fun setOwnGroupAlias(groupId: String, alias: String): Boolean {
        val record = getRecord(groupId) ?: return false
        val ownNoise = ownNoiseKeyHex() ?: return false
        val self = record.memberForNoiseKey(ownNoise) ?: return false
        if (self.status != GroupMemberStatus.ACTIVE ||
            record.lifecycleStatus != GroupLifecycle.ACTIVE
        ) {
            return false
        }
        val prefs = ConversationListPreferences.getInstance(appContext)
        val stored = prefs.groupAlias(groupId, ownNoise)
        val version = nextGroupAliasVersion(
            lastSentVersion = stored?.version ?: 0L,
            nowEpochSeconds = System.currentTimeMillis() / 1000
        )
        val payload = GroupAliasPayload(alias = alias, version = version)
        val validAlias = payload.validAliasOrNull() ?: return false
        prefs.setGroupAlias(groupId, ownNoise, validAlias, version)
        return postOwnGroupAlias(record, ownNoise, GroupAliasPayload(validAlias, version))
    }

    /**
     * Re-broadcast this member's stored alias so members who joined
     * (or were offline past the relay lookback) since it was set can
     * learn it. Gated by the caller to at most once a day per group;
     * the version is unchanged, so members who already have it drop
     * the duplicate. No-op when no alias is set.
     */
    fun rebroadcastOwnGroupAlias(groupId: String): Boolean {
        val record = getRecord(groupId) ?: return false
        val ownNoise = ownNoiseKeyHex() ?: return false
        val stored = ConversationListPreferences.getInstance(appContext)
            .groupAlias(groupId, ownNoise) ?: return false
        if (stored.alias.isBlank()) return false
        return postOwnGroupAlias(
            record, ownNoise, GroupAliasPayload(stored.alias, stored.version)
        )
    }

    private fun postOwnGroupAlias(
        record: GroupRecord,
        ownNoise: String,
        payload: GroupAliasPayload
    ): Boolean {
        val currentVersion = retainedKeyVersions(record.groupId).maxOrNull() ?: run {
            Log.w(TAG, "alias send: no key for ${record.groupId.take(16)}…")
            return false
        }
        val rosterHash = GroupChat.computeRosterHash(record, 1, currentVersion)
            ?: return false
        // ownerIdentity stays the group owner (the field names the
        // group, as on the icon event); the envelope AAD sender is
        // this member. S5: the event is also Ed25519-signed with this
        // member's signing key; receivers whose roster entry for us
        // carries the key require the signature, legacy entries keep
        // message-style authentication.
        val unsignedEvent = GroupControlEvent(
            action = GroupControlEvent.ACTION_ALIAS,
            groupId = record.groupId,
            ownerEpoch = 1,
            ownerIdentity = record.ownerNoiseKeyHex,
            rosterRevision = record.rosterRevision,
            controlSequence = record.controlSequence,
            previousRosterHash = rosterHash,
            resultingRosterHash = rosterHash,
            currentKeyVersion = currentVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupControlPayloadCodec.encodeAlias(payload)
        )
        val event = unsignedEvent.withSignature { data -> encryptionService.signData(data) }
            ?: unsignedEvent
        val sender = GroupMessageSender.getInstance(appContext as Application)
        val posted = sender.postControlEvent(event, senderNoiseKeyHex = ownNoise)
        Log.d(TAG, "alias send: ${record.groupId.take(16)}… v${payload.version} posted=$posted")
        return posted
    }

    /**
     * Member side: store an authenticated alias from [memberNoiseKeyHex].
     * Newer version wins; blank clears. Returns true when stored.
     */
    fun acceptGroupAlias(
        groupId: String,
        memberNoiseKeyHex: String,
        payload: GroupAliasPayload
    ): Boolean {
        val alias = payload.validAliasOrNull() ?: return false
        val prefs = ConversationListPreferences.getInstance(appContext)
        val stored = prefs.groupAlias(groupId, memberNoiseKeyHex)
        if (!shouldAcceptGroupAlias(stored?.version ?: 0L, payload.version)) {
            Log.d(TAG, "alias ignored: ${groupId.take(16)}… v${payload.version} not newer")
            return false
        }
        prefs.setGroupAlias(groupId, memberNoiseKeyHex, alias, payload.version)
        Log.d(TAG, "alias stored: ${groupId.take(16)}… member ${memberNoiseKeyHex.take(8)}… v${payload.version}")
        return true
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
            // S5: signing key from the PoP-verified friend exchange;
            // empty when the contact predates it (legacy member —
            // their alias events keep message-style authentication).
            members += GroupMember(
                noiseKeyHex = invitee,
                nostrPubkeyHex = inviteeNostr,
                ed25519SigningKeyHex = contactSigningKeyHex(invitee),
                role = GroupRole.MEMBER,
                status = GroupMemberStatus.ACTIVE,
                joinedAt = now,
                seq = index + 2
            )
        }

        val record = refreshNicknames(
            GroupRecord(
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

    /**
     * The last owner-signed join payload (bundle + snapshot JSON) held
     * for a group, in the encrypted identity store — it contains key
     * material. A non-owner responder relays these bytes verbatim: the
     * bundle is owner-signed, so a member can serve it but never mint
     * or alter a version (plan §1.5). Null when this device has not
     * stored one (e.g. joined before S3) — then it cannot serve pulls
     * until the next bundle push lands.
     */
    private fun storedJoinPayloadJson(groupId: String): String? =
        identityStore.getSecureValue("group_bundle_payload_$groupId")

    private fun storeJoinPayloadJson(groupId: String, payloadJson: String) {
        identityStore.storeSecureValue("group_bundle_payload_$groupId", payloadJson)
    }

    /**
     * Push the signed bundle to every non-owner active member by DM.
     *
     * At/below [GROUP_SNAPSHOT_PUSH_MAX_MEMBERS] every member gets
     * bundle + snapshot, byte-identical to before Option A. Above
     * the threshold only [snapshotRecipients] (the newly added /
     * re-added members, who have no prior roster to delta from; all
     * invitees at creation) get bundle + snapshot, gzip-encoded;
     * every other member gets a bundle-only DM and takes the roster
     * from the signed delta broadcast. The full payload is always
     * stored locally so this device can serve pulls.
     */
    private fun pushBundleToMembers(
        record: GroupRecord,
        bundle: GroupKeyBundle,
        snapshot: GroupControlEvent,
        snapshotRecipients: Set<String>? = null
    ) {
        val large = !groupSnapshotPushToAll(record.members.size)
        val fullPayloadJson = GroupChat.encodeJoinPayload(
            GroupJoinPayload(bundle, snapshot), gzip = large
        )
        // Keep our own copy: the owner serves pull requests from the
        // same stored payload members relay.
        storeJoinPayloadJson(record.groupId, fullPayloadJson)
        val sender = dmSender
        if (sender == null) {
            Log.w(TAG, "pushBundle: no DmSender attached; bundle not pushed to ${record.members.size - 1} members")
            return
        }
        fun dmContent(payloadJson: String): String = GROUP_BUNDLE_DM_PREFIX +
            Base64.encodeToString(payloadJson.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
        val fullContent = dmContent(fullPayloadJson)
        val bundleOnlyContent by lazy {
            dmContent(GroupChat.encodeJoinPayload(GroupJoinPayload(bundle)))
        }
        fun getsSnapshot(member: GroupMember): Boolean =
            !large || snapshotRecipients == null ||
                member.noiseKeyHex.lowercase() in snapshotRecipients
        // Success lines too, not only failures: a blank pushBundle search
        // after a re-add must mean the push never ran. "Accepted" is the
        // router's verdict (mesh / Nostr / queued); the router logs the
        // route itself under its own tag.
        Log.d(
            TAG,
            "pushBundle: ${record.groupId.take(16)}… rev ${record.rosterRevision} " +
                "v${bundle.keyVersion}, ${fullContent.length} chars full" +
                (if (large) ", bundle-only to existing members" else "") +
                ", to ${record.activeMembers().size - 1} members"
        )
        for (member in record.activeMembers()) {
            if (member.noiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true)) continue
            val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
            if (peerId == null) {
                Log.w(TAG, "pushBundle: no peer ID for member ${member.noiseKeyHex.take(8)}…; skipped")
                continue
            }
            val content = if (getsSnapshot(member)) fullContent else bundleOnlyContent
            val nickname = contactNickname(member.noiseKeyHex) ?: ""
            val sent = try {
                sender.send(content, peerId, nickname, UUID.randomUUID().toString())
            } catch (e: Exception) {
                Log.w(TAG, "pushBundle: send to ${peerId.take(8)}… threw: ${e.message}")
                false
            }
            if (sent) {
                Log.d(TAG, "pushBundle: DM to ${peerId.take(8)}… accepted by router")
            } else {
                Log.w(TAG, "pushBundle: DM to ${peerId.take(8)}… was dropped (no route)")
            }
        }
    }

    // MARK: - Add / remove members (S2; instant-add, contacts only, plan v13/v14)

    /** One contact the owner may add: a mutual favorite with a Nostr pubkey, not already an active member. */
    data class AddCandidate(val noiseKeyHex: String, val displayName: String)

    /**
     * Contacts the owner may add to [groupId]: mutual favorites with a
     * known Nostr pubkey, excluding active members (the owner is active,
     * so they are excluded too). A removed member appears again — the
     * owner may add them back. Sorted by display name. Never throws.
     */
    fun addCandidates(groupId: String): List<AddCandidate> {
        val record = getRecord(groupId) ?: return emptyList()
        return try {
            FavoritesPersistenceService.shared.getMutualFavorites()
                .filter { it.peerNostrPublicKey != null }
                .map { rel -> ContactIdentityResolver.noiseKeyHex(rel.peerNoisePublicKey) to rel }
                .filter { (noiseHex, _) -> record.memberForNoiseKey(noiseHex)?.status != GroupMemberStatus.ACTIVE }
                .map { (noiseHex, rel) ->
                    AddCandidate(
                        noiseHex,
                        rel.peerNickname.takeIf { it.isNotBlank() } ?: noiseHex.take(8)
                    )
                }
                .sortedBy { it.displayName.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Owner adds a contact as a member — in immediately, no accept step
     * (instant-add, plan v14). Requires: this device is the owner, the
     * group is active, the contact is a mutual favorite with a Nostr
     * pubkey, the contact is not already an ACTIVE member, and a new
     * member fits below the 500-member cap. Returns the new record, or
     * null when validation, signing, or hashing fails.
     *
     * A REMOVED member may be added back (WeChat allows re-adding
     * anyone): their tombstone flips back to ACTIVE in place — same
     * roster slot (seq), fresh joinedAt — their removal cutoff is
     * cleared, and the key rotates like any other add, so the re-added
     * member only ever holds keys from their re-join onward. A re-add
     * consumes no new roster slot, so the cap does not block it.
     *
     * The add is atomic with the key rotation + roster publish in one
     * rosterRevision bump: the key rotates (a new member only ever holds
     * keys from their join onward), the bundle + signed snapshot go by DM
     * to every active member including the new one, and the roster-delta
     * control event is broadcast under the new key.
     */
    fun addMember(groupId: String, contactNoiseKeyHex: String): GroupRecord? {
        val record = getRecord(groupId) ?: run {
            Log.w(TAG, "addMember: unknown group ${groupId.take(16)}…")
            return null
        }
        if (!isOwner(record)) {
            Log.w(TAG, "addMember: only the owner can add members")
            return null
        }
        if (record.lifecycleStatus != GroupLifecycle.ACTIVE) {
            Log.w(TAG, "addMember: group is not active")
            return null
        }
        val contact = contactNoiseKeyHex.trim().lowercase()
        val existing = record.memberForNoiseKey(contact)
        if (existing?.status == GroupMemberStatus.ACTIVE) {
            Log.w(TAG, "addMember: ${contact.take(8)}… is already an active member")
            return null
        }
        if (existing == null && record.members.size >= GROUP_MAX_MEMBERS) {
            Log.w(TAG, "addMember: group is at the 500-member cap")
            return null
        }
        if (!isContact(contact)) {
            Log.w(TAG, "addMember: ${contact.take(8)}… is not a contact")
            return null
        }
        // A re-add keeps the tombstone's Nostr pubkey when the contact
        // record has none on file; a fresh add has no fallback, so it
        // still fails without one.
        val contactNostr = contactNostrPubkeyHex(contact) ?: existing?.nostrPubkeyHex ?: run {
            Log.w(TAG, "addMember: ${contact.take(8)}… has no Nostr pubkey")
            return null
        }
        val newMember = if (existing != null) {
            // Re-add: flip the tombstone back to ACTIVE in place. The
            // member keeps their roster slot (seq) and signing key; the
            // Nostr pubkey refreshes from the contact record when known.
            existing.copy(
                status = GroupMemberStatus.ACTIVE,
                joinedAt = System.currentTimeMillis(),
                nostrPubkeyHex = contactNostr,
                // Refresh the signing key from the contact record when
                // known (S5); keep the tombstone's when it is not.
                ed25519SigningKeyHex = contactSigningKeyHex(contact)
                    .ifBlank { existing.ed25519SigningKeyHex }
            )
        } else {
            GroupMember(
                noiseKeyHex = contact,
                nostrPubkeyHex = contactNostr,
                // S5: PoP-verified contact signing key; empty = legacy.
                ed25519SigningKeyHex = contactSigningKeyHex(contact),
                role = GroupRole.MEMBER,
                status = GroupMemberStatus.ACTIVE,
                joinedAt = System.currentTimeMillis(),
                seq = (record.members.maxOfOrNull { it.seq } ?: 0) + 1
            )
        }
        val newMembers = if (existing != null) {
            record.members.map { member ->
                if (member.noiseKeyHex.equals(contact, ignoreCase = true)) newMember else member
            }
        } else {
            record.members + newMember
        }
        val newRecord = syncDefaultGroupName(
            record.copy(
                members = newMembers,
                // A re-added member is a member again: the sequence cutoff
                // must not apply to them. For a fresh add this is a no-op.
                removalCutoffs = record.removalCutoffs - contact,
                rosterRevision = record.rosterRevision + 1,
                controlSequence = record.controlSequence + 1
            )
        )
        return publishMembershipChange(
            oldRecord = record,
            newRecord = newRecord,
            delta = GroupRosterDelta(added = listOf(newMember)),
            removalNoticeTarget = null
        )
    }

    /**
     * Owner removes an active member. Requires: this device is the owner,
     * the target is an active member, and the target is not the owner.
     * Returns the new record, or null when validation, signing, or hashing
     * fails.
     *
     * The removal is atomic with the key rotation + roster publish in one
     * rosterRevision bump: the key rotates (the removed member never
     * receives the new key), the bundle + signed snapshot go by DM to the
     * remaining active members, the owner-signed removal notice goes by DM
     * to the removed member, and the `remove` control event — carrying the
     * sequence cutoff, the highest per-sender sequence the owner had
     * observed from the removed member under the version being retired —
     * is broadcast under the new key.
     */
    fun removeMember(groupId: String, targetNoiseKeyHex: String): GroupRecord? {
        val record = getRecord(groupId) ?: run {
            Log.w(TAG, "removeMember: unknown group ${groupId.take(16)}…")
            return null
        }
        if (!isOwner(record)) {
            Log.w(TAG, "removeMember: only the owner can remove members")
            return null
        }
        val target = targetNoiseKeyHex.trim().lowercase()
        val targetEntry = record.memberForNoiseKey(target) ?: run {
            Log.w(TAG, "removeMember: ${target.take(8)}… is not on the roster")
            return null
        }
        if (targetEntry.status != GroupMemberStatus.ACTIVE) {
            Log.w(TAG, "removeMember: ${target.take(8)}… is not an active member")
            return null
        }
        if (target.equals(record.ownerNoiseKeyHex, ignoreCase = true)) {
            Log.w(TAG, "removeMember: the owner cannot remove themself")
            return null
        }
        val currentVersion = retainedKeyVersions(groupId).maxOrNull() ?: run {
            Log.w(TAG, "removeMember: no key for ${groupId.take(16)}…")
            return null
        }
        // The cutoff is the highest sequence this device had observed from
        // the removed member under the version being retired (0 when the
        // member never sent anything). The owner's replay state is the
        // source of truth — a sequence the owner never saw is, by
        // definition, below any cutoff the owner records (see the residual
        // hole in the handler's cutoff comment).
        val cutoff = loadHighestSequences()[replayPersistenceKey(groupId, target, currentVersion)] ?: 0L
        val newMembers = record.members.map { member ->
            if (member.noiseKeyHex.equals(target, ignoreCase = true)) {
                member.copy(status = GroupMemberStatus.REMOVED)
            } else {
                member
            }
        }
        val newRecord = syncDefaultGroupName(
            record.copy(
                members = newMembers,
                removalCutoffs = record.removalCutoffs + (target to cutoff),
                rosterRevision = record.rosterRevision + 1,
                controlSequence = record.controlSequence + 1
            )
        )
        return publishMembershipChange(
            oldRecord = record,
            newRecord = newRecord,
            delta = GroupRosterDelta(removed = listOf(GroupRemovedEntry(target, cutoff))),
            removalNoticeTarget = targetEntry
        )
    }

    /**
     * WeChat-style default name tracks the active member count:
     * "Group Chat(N)". A renamed group never matches the default
     * pattern, so it is left alone. Applied when building the new
     * record in add/remove, before the roster hash is computed — the
     * hash commits to the name, so the rename must land first.
     */
    private fun syncDefaultGroupName(record: GroupRecord): GroupRecord {
        if (!isDefaultGroupName(record.groupName)) return record
        val activeCount = record.members.count { it.status == GroupMemberStatus.ACTIVE }
        return record.copy(groupName = groupDefaultName(activeCount))
    }

    /** True when this device is the record's owner. */
    private fun isOwner(record: GroupRecord): Boolean {
        val ownNoise = ownNoiseKeyHex() ?: return false
        return record.ownerNoiseKeyHex.equals(ownNoise, ignoreCase = true)
    }

    /**
     * The rotation activation sequence shared by add and remove (plan
     * §1.1): create the new key → sign the bundle, snapshot, and delta →
     * push the bundle by DM (snapshot only at/below the threshold or
     * to added members) → send the removal notice (remove
     * only) → publish the signed transition under the new key. The owner
     * publishes after the push attempts complete and never blocks on
     * confirmed receipt from every member.
     *
     * `ownerEpoch` is 1: epochs change only on transfer/succession (S6).
     * The delta action is `remove` for a removal, `roster_delta` for an add.
     */
    private fun publishMembershipChange(
        oldRecord: GroupRecord,
        newRecord: GroupRecord,
        delta: GroupRosterDelta,
        removalNoticeTarget: GroupMember?
    ): GroupRecord? {
        // Roster nicknames refresh on every membership change, so the
        // snapshot pushed below always carries current names and a
        // rename propagates at the next add/remove. The delta's added
        // entries get the same refreshed names for when S4 applies it.
        val refreshedRecord = refreshNicknames(newRecord)
        val refreshedDelta = delta.copy(
            added = delta.added.map { added ->
                refreshedRecord.memberForNoiseKey(added.noiseKeyHex) ?: added
            }
        )
        val ownNoise = ownNoiseKeyHex() ?: return null
        val currentVersion = retainedKeyVersions(oldRecord.groupId).maxOrNull() ?: run {
            Log.w(TAG, "publishMembershipChange: no key for ${oldRecord.groupId.take(16)}…")
            return null
        }
        val newVersion = currentVersion + 1
        val newKeyBytes = ByteArray(GROUP_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val previousHash = GroupChat.computeRosterHash(oldRecord, 1, currentVersion) ?: run {
            Log.w(TAG, "publishMembershipChange: previous roster hash failed")
            return null
        }
        val resultingHash = GroupChat.computeRosterHash(refreshedRecord, 1, newVersion) ?: run {
            Log.w(TAG, "publishMembershipChange: resulting roster hash failed")
            return null
        }
        val bundle = GroupKeyBundle(
            groupId = refreshedRecord.groupId,
            keyVersion = newVersion,
            keyHex = newKeyBytes.hexEncodedString().lowercase(),
            rosterRevision = refreshedRecord.rosterRevision,
            rosterHash = resultingHash,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            previousKeyVersion = currentVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION
        ).withSignature { data -> encryptionService.signData(data) } ?: run {
            Log.w(TAG, "publishMembershipChange: bundle signing failed")
            return null
        }
        val snapshot = GroupControlEvent(
            action = GroupControlEvent.ACTION_SNAPSHOT,
            groupId = refreshedRecord.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = refreshedRecord.rosterRevision,
            controlSequence = refreshedRecord.controlSequence,
            previousRosterHash = previousHash,
            resultingRosterHash = resultingHash,
            currentKeyVersion = newVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupChat.encodeRecord(refreshedRecord)
        ).withSignature { data -> encryptionService.signData(data) } ?: run {
            Log.w(TAG, "publishMembershipChange: snapshot signing failed")
            return null
        }
        val deltaEvent = GroupControlEvent(
            action = if (removalNoticeTarget != null) GroupControlEvent.ACTION_REMOVE else GroupControlEvent.ACTION_ROSTER_DELTA,
            groupId = refreshedRecord.groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = refreshedRecord.rosterRevision,
            controlSequence = refreshedRecord.controlSequence,
            previousRosterHash = previousHash,
            resultingRosterHash = resultingHash,
            currentKeyVersion = newVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupChat.encodeRosterDelta(refreshedDelta)
        ).withSignature { data -> encryptionService.signData(data) } ?: run {
            Log.w(TAG, "publishMembershipChange: delta signing failed")
            return null
        }

        storeKeyVersion(refreshedRecord.groupId, newVersion, newKeyBytes, refreshedRecord.rosterRevision)
        saveRecord(refreshedRecord)
        // Option A: above the threshold only the added/re-added
        // members (no prior roster) get the snapshot; existing
        // members get bundle-only + the delta broadcast below.
        pushBundleToMembers(
            refreshedRecord, bundle, snapshot,
            snapshotRecipients = refreshedDelta.added
                .map { it.noiseKeyHex.lowercase() }.toSet()
        )
        if (removalNoticeTarget != null) sendRemovalNotice(refreshedRecord, removalNoticeTarget)
        val poster = controlEventPoster
        if (poster == null) {
            Log.w(TAG, "publishMembershipChange: no control-event poster; delta not broadcast")
        } else if (!poster(deltaEvent)) {
            Log.w(TAG, "publishMembershipChange: control-event post failed")
        }
        // S4: broadcast a full snapshot every GROUP_SNAPSHOT_INTERVAL
        // control revisions so a member that missed intermediate
        // deltas can heal from the relay lookback without a pull.
        // Above the snapshot-push threshold this broadcast is skipped:
        // one ~187 KB event is exactly what a 64 KB relay rejects
        // (silently), and the pull path covers the heal.
        if (poster != null &&
            groupSnapshotPushToAll(refreshedRecord.members.size) &&
            refreshedRecord.controlSequence % GROUP_SNAPSHOT_INTERVAL == 0L
        ) {
            if (poster(snapshot)) {
                Log.d(
                    TAG,
                    "publishMembershipChange: snapshot broadcast at seq " +
                        "${refreshedRecord.controlSequence} (every $GROUP_SNAPSHOT_INTERVAL)"
                )
            } else {
                Log.w(TAG, "publishMembershipChange: snapshot broadcast failed")
            }
        }
        Log.d(TAG, "publishMembershipChange: ${refreshedRecord.groupId.take(16)}… rev ${refreshedRecord.rosterRevision} v$newVersion")
        return refreshedRecord
    }

    /**
     * The owner-signed removal notice to the removed member, by DM (plan
     * §1.5). The transition is encrypted under the new key the removed
     * member never receives, so this notice is the only way they learn of
     * the removal. A failed send is logged, not retried — the cryptographic
     * removal (no new key) holds regardless; the notice is the UX, not the
     * enforcement.
     */
    private fun sendRemovalNotice(record: GroupRecord, target: GroupMember) {
        val sender = dmSender ?: run {
            Log.w(TAG, "sendRemovalNotice: no DmSender; notice not sent")
            return
        }
        val notice = GroupRemovalNotice(
            groupId = record.groupId,
            rosterRevision = record.rosterRevision,
            ownerIdentity = record.ownerNoiseKeyHex
        ).withSignature { data -> encryptionService.signData(data) } ?: run {
            Log.w(TAG, "sendRemovalNotice: signing failed")
            return
        }
        val content = GROUP_REMOVAL_DM_PREFIX + Base64.encodeToString(
            GroupChat.encodeRemovalNotice(notice).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(target.noiseKeyHex) ?: run {
            Log.w(TAG, "sendRemovalNotice: no peer ID for target")
            return
        }
        val nickname = contactNickname(target.noiseKeyHex) ?: ""
        val sent = try {
            sender.send(content, peerId, nickname, UUID.randomUUID().toString())
        } catch (e: Exception) {
            Log.w(TAG, "sendRemovalNotice: send to ${peerId.take(8)}… threw: ${e.message}")
            false
        }
        if (sent) {
            Log.d(TAG, "sendRemovalNotice: DM to ${peerId.take(8)}… accepted by router (${content.length} chars)")
        } else {
            Log.w(TAG, "sendRemovalNotice: DM to ${peerId.take(8)}… was dropped (no route)")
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
        // Entry line before any check: a blank consumeBundle search must
        // mean no bundle DM was ever detected on this phone.
        Log.d(
            TAG,
            "consumeBundle: received bundle DM (${content.length} chars) via " +
                if (senderNostrPubkeyHex != null) "nostr" else "mesh"
        )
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
        if (snapshotEvent == null) {
            // Bundle-only push (large group, Option A): key + roster
            // hash only; the roster arrives via the delta broadcast.
            consumeBundleOnly(senderPeerID, senderNostrPubkeyHex, payload)
            return true
        }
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
        // Sender authorization. Two paths, both fail closed:
        // 1. Owner push: the authenticated DM sender IS the snapshot's
        //    owner. This is the only path for a group we have never
        //    seen — first contact needs the owner as trust anchor.
        // 2. Peer-served (S3 pull recovery): the sender is an ACTIVE
        //    member relaying owner-signed bytes. Accepted only for a
        //    group we already hold, and only when the snapshot's owner
        //    identity AND signing key match our LOCAL record — the
        //    signatures below then verify against the local key, so a
        //    forged roster cannot substitute its own owner.
        val existingRecord = getRecord(record.groupId)
        fun senderIs(member: GroupMember): Boolean = when {
            senderNostrPubkeyHex != null ->
                member.nostrPubkeyHex.equals(senderNostrPubkeyHex, ignoreCase = true)
            senderPeerID != null ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
                    ?.equals(senderPeerID.lowercase()) == true
            else -> false
        }
        val senderIsOwner = senderIs(ownerEntry)
        val verifyKeyHex: String = if (senderIsOwner) {
            if (existingRecord != null &&
                !existingRecord.ownerNoiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true)
            ) {
                Log.w(TAG, "consumeBundle: snapshot owner differs from local record owner")
                return true
            }
            ownerEntry.ed25519SigningKeyHex
        } else {
            val local = existingRecord ?: run {
                Log.w(TAG, "consumeBundle: peer-served bundle for unknown group; owner push required")
                return true
            }
            val localOwner = local.ownerEntry()
            if (localOwner == null || localOwner.ed25519SigningKeyHex.isBlank() ||
                !local.ownerNoiseKeyHex.equals(record.ownerNoiseKeyHex, ignoreCase = true) ||
                !localOwner.ed25519SigningKeyHex.equals(ownerEntry.ed25519SigningKeyHex, ignoreCase = true)
            ) {
                Log.w(TAG, "consumeBundle: peer-served snapshot owner does not match local record")
                return true
            }
            val senderLocal = local.members.firstOrNull { senderIs(it) }
            val senderSnapshot = record.members.firstOrNull { senderIs(it) }
            if (senderLocal?.status != GroupMemberStatus.ACTIVE ||
                senderSnapshot?.status != GroupMemberStatus.ACTIVE
            ) {
                Log.w(TAG, "consumeBundle: peer sender is not an active member")
                return true
            }
            Log.d(TAG, "consumeBundle: peer-served bundle from active member ${senderLocal.noiseKeyHex.take(8)}…")
            localOwner.ed25519SigningKeyHex
        }
        val verifier: (ByteArray, ByteArray, ByteArray) -> Boolean =
            { signature, data, key -> encryptionService.verifyEd25519Signature(signature, data, key) }
        if (!bundle.verifySignature(verifyKeyHex, verifier)) {
            Log.w(TAG, "consumeBundle: bundle signature invalid")
            return true
        }
        if (!snapshotEvent.verifySignature(verifyKeyHex, verifier)) {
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
        val existing = existingRecord
        if (existing != null && record.rosterRevision < existing.rosterRevision) {
            Log.w(TAG, "consumeBundle: stale snapshot revision ${record.rosterRevision}")
            return true
        }
        val previousVersion = retainedKeyVersions(record.groupId).maxOrNull() ?: 0
        val previousRevision = existing?.rosterRevision ?: 0L
        storeKeyVersion(record.groupId, bundle.keyVersion, keyBytes, bundle.rosterRevision)
        saveRecord(record)
        // Keep the owner-signed bytes so this device can relay them to
        // a stale member's pull request (S3). Only ever store a payload
        // at least as new as the one held.
        val storedPayload = storedJoinPayloadJson(record.groupId)
            ?.let { GroupChat.decodeJoinPayload(it) }
        if (storedPayload == null ||
            bundle.keyVersion > storedPayload.bundle.keyVersion ||
            (bundle.keyVersion == storedPayload.bundle.keyVersion &&
                bundle.rosterRevision >= storedPayload.bundle.rosterRevision)
        ) {
            storeJoinPayloadJson(
                record.groupId,
                GroupChat.encodeJoinPayload(
                    payload, gzip = !groupSnapshotPushToAll(record.members.size)
                )
            )
        }
        Log.d(TAG, "consumeBundle: stored ${record.groupId.take(16)}… v${bundle.keyVersion} rev ${record.rosterRevision}")
        // Pull bookkeeping: only an ADVANCING bundle counts as a sync
        // for the heal gate. An equal-revision re-push (owner nickname
        // refresh on Chat Info open) must not reset the stale clock —
        // that closed the gate in the 2026-12-16 live test and the
        // missed-rotation message never backfilled. First bundle for
        // a group counts (previous version/revision are 0). When the
        // bundle advances, the Nostr layer re-opens the broadcast
        // subscription so the relay lookback re-delivers messages
        // dropped under the newer key (drop + re-fetch) — including
        // the first bundle, so pre-join history backfills too.
        val advanced = bundle.keyVersion > previousVersion ||
            record.rosterRevision > previousRevision
        updatePullState(record.groupId) { state ->
            state.copy(
                lastSyncMs = if (advanced) System.currentTimeMillis() else state.lastSyncMs,
                pendingKeyVersion = if (bundle.keyVersion >= state.pendingKeyVersion) 0
                else state.pendingKeyVersion
            )
        }
        if (advanced) {
            try {
                onBundleAdvanced?.invoke(record.groupId)
            } catch (e: Exception) {
                Log.w(TAG, "consumeBundle: bundle-advanced callback failed: ${e.message}")
            }
        }
        if (existing == null) {
            // First time this device has seen this group: the UI layer
            // posts the WeChat-style join system message. A failure to
            // post it must never break bundle consumption — the group
            // still works, the row just appears on the first real message.
            try {
                onFirstBundleConsumed?.invoke(record)
            } catch (e: Exception) {
                Log.w(TAG, "consumeBundle: join-message callback failed: ${e.message}")
            }
        }
        return true
    }

    /**
     * Consume a bundle-only DM (large group above
     * [GROUP_SNAPSHOT_PUSH_MAX_MEMBERS], Option A): the owner-signed
     * bundle delivers the new key and the resulting roster hash; the
     * roster itself arrives via the signed delta broadcast, which the
     * owner posts right after the DM push. Fail closed, same trust
     * anchor as the snapshot path but stricter: bundle-only is only
     * accepted for a group we already hold (bootstrap needs the
     * snapshot), the bundle owner must be our local record's owner,
     * the sender must be the owner or an ACTIVE local member, and
     * the bundle signature must verify against the local owner key.
     *
     * Roster reconciliation: if our roster already hashes to the
     * bundle's roster hash, we are current. If not, the delta is
     * expected within seconds — pulling immediately would make every
     * member pull a snapshot and defeat Option A — so the gap is
     * recorded (pending version, sync clock NOT advanced) and a
     * delayed re-check starts a pull only if the roster still does
     * not reconcile. A later delta that cannot apply also triggers
     * the pull through the usual gap path.
     */
    private fun consumeBundleOnly(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        payload: GroupJoinPayload
    ) {
        val bundle = payload.bundle
        val local = getRecord(bundle.groupId) ?: run {
            Log.w(TAG, "consumeBundle: bundle-only for unknown group; snapshot bootstrap required")
            return
        }
        val ownerEntry = local.ownerEntry()
        if (ownerEntry == null || ownerEntry.ed25519SigningKeyHex.isBlank()) {
            Log.w(TAG, "consumeBundle: local record has no owner entry with a signing key")
            return
        }
        if (!bundle.ownerIdentity.equals(local.ownerNoiseKeyHex, ignoreCase = true)) {
            Log.w(TAG, "consumeBundle: bundle-only owner differs from local record owner")
            return
        }
        fun senderIs(member: GroupMember): Boolean = when {
            senderNostrPubkeyHex != null ->
                member.nostrPubkeyHex.equals(senderNostrPubkeyHex, ignoreCase = true)
            senderPeerID != null ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
                    ?.equals(senderPeerID.lowercase()) == true
            else -> false
        }
        val sender = local.members.firstOrNull { senderIs(it) }
        if (sender == null || sender.status != GroupMemberStatus.ACTIVE) {
            Log.w(TAG, "consumeBundle: bundle-only sender is not an active member")
            return
        }
        val verifier: (ByteArray, ByteArray, ByteArray) -> Boolean =
            { signature, data, key -> encryptionService.verifyEd25519Signature(signature, data, key) }
        if (!bundle.verifySignature(ownerEntry.ed25519SigningKeyHex, verifier)) {
            Log.w(TAG, "consumeBundle: bundle-only signature invalid")
            return
        }
        val ownNoise = ownNoiseKeyHex()
        if (ownNoise == null || local.memberForNoiseKey(ownNoise)?.status != GroupMemberStatus.ACTIVE) {
            Log.w(TAG, "consumeBundle: we are not an active member of this group")
            return
        }
        val keyBytes = bundle.keyBytesOrNull() ?: run {
            Log.w(TAG, "consumeBundle: bundle-only key malformed")
            return
        }
        val previousVersion = retainedKeyVersions(bundle.groupId).maxOrNull() ?: 0
        if (bundle.keyVersion < previousVersion ||
            bundle.rosterRevision < local.rosterRevision
        ) {
            Log.w(
                TAG,
                "consumeBundle: stale bundle-only v${bundle.keyVersion} " +
                    "rev ${bundle.rosterRevision} (holding v$previousVersion rev ${local.rosterRevision})"
            )
            return
        }
        storeKeyVersion(bundle.groupId, bundle.keyVersion, keyBytes, bundle.rosterRevision)
        // Stored pull payload: replace only when this bundle is newer
        // than what we hold, so a responder serves the newest key it
        // has. An equal-state bundle-only must not evict a stored
        // snapshot payload (that snapshot is what lets a non-owner
        // serve a roster heal). A newer bundle-only does replace it:
        // serving a stale snapshot+bundle would hand the requester an
        // old key, while bundle-only at least advances the key and
        // the roster heals via delta lookback or a later pull.
        val storedPayload = storedJoinPayloadJson(bundle.groupId)
            ?.let { GroupChat.decodeJoinPayload(it) }
        if (storedPayload == null ||
            bundle.keyVersion > storedPayload.bundle.keyVersion ||
            (bundle.keyVersion == storedPayload.bundle.keyVersion &&
                bundle.rosterRevision > storedPayload.bundle.rosterRevision)
        ) {
            storeJoinPayloadJson(bundle.groupId, GroupChat.encodeJoinPayload(payload))
        }
        val advanced = bundle.keyVersion > previousVersion ||
            bundle.rosterRevision > local.rosterRevision
        val rosterMatches = bundle.rosterRevision == local.rosterRevision &&
            GroupChat.computeRosterHash(local, bundle.ownerEpoch, bundle.keyVersion) ==
            bundle.rosterHash
        Log.d(
            TAG,
            "consumeBundle: bundle-only ${bundle.groupId.take(16)}… v${bundle.keyVersion} " +
                "rev ${bundle.rosterRevision} rosterMatches=$rosterMatches"
        )
        updatePullState(bundle.groupId) { state ->
            state.copy(
                // Only a reconciled roster counts as a sync; a
                // mismatched one keeps the heal gate armed.
                lastSyncMs = if (advanced && rosterMatches) {
                    System.currentTimeMillis()
                } else {
                    state.lastSyncMs
                },
                newerVersionSeenMs = if (rosterMatches) {
                    state.newerVersionSeenMs
                } else {
                    System.currentTimeMillis()
                },
                pendingKeyVersion = if (rosterMatches) {
                    if (bundle.keyVersion >= state.pendingKeyVersion) 0
                    else state.pendingKeyVersion
                } else {
                    maxOf(state.pendingKeyVersion, bundle.keyVersion)
                }
            )
        }
        if (advanced) {
            try {
                onBundleAdvanced?.invoke(bundle.groupId)
            } catch (e: Exception) {
                Log.w(TAG, "consumeBundle: bundle-advanced callback failed: ${e.message}")
            }
        }
        if (!rosterMatches) {
            // Delta grace period, then pull if still unreconciled.
            scope.launch {
                delay(GROUP_BUNDLE_ONLY_DELTA_GRACE_MS)
                val current = getRecord(bundle.groupId) ?: return@launch
                // Reconciled when the delta landed (exact revision +
                // hash) or state already moved past this bundle.
                val reconciled = current.rosterRevision > bundle.rosterRevision ||
                    (current.rosterRevision == bundle.rosterRevision &&
                        GroupChat.computeRosterHash(
                            current, bundle.ownerEpoch, bundle.keyVersion
                        ) == bundle.rosterHash)
                if (!reconciled) {
                    Log.d(
                        TAG,
                        "consumeBundle: roster still unreconciled after delta grace " +
                            "for ${bundle.groupId.take(16)}…; pulling snapshot"
                    )
                    noteRosterSyncGap(bundle.groupId, bundle.keyVersion)
                }
            }
        }
    }

    // MARK: - Consume a removal notice DM (GroupRemovalNoticeConsumer)

    /**
     * A removal-notice DM is consumed (returns true) whenever its content
     * carries the removal prefix — valid or not — so it never reaches the
     * DM transcript. Verification is fail-closed: any check failing drops
     * the notice with a log line and the group stays.
     *
     * Checks: the group is known, the authenticated DM sender is the
     * record's owner, the notice's owner identity matches, the signature
     * verifies against the owner entry's Ed25519 key, and the notice is
     * not stale (its rosterRevision is at least the local record's). The
     * owner entry's signing key comes from the local record the owner
     * pushed to us — a notice for a group we never joined is ignored.
     * On success the group is deleted locally: record, keys, transcript,
     * and queued outbox entries.
     */
    override fun tryConsumeRemovalNotice(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean {
        if (!content.startsWith(GROUP_REMOVAL_DM_PREFIX)) return false
        Log.d(
            TAG,
            "consumeRemovalNotice: received removal notice DM (${content.length} chars) via " +
                if (senderNostrPubkeyHex != null) "nostr" else "mesh"
        )
        val notice = try {
            val encoded = content.removePrefix(GROUP_REMOVAL_DM_PREFIX)
            val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
            GroupChat.decodeRemovalNotice(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
        if (notice == null) {
            Log.w(TAG, "consumeRemovalNotice: malformed removal notice")
            return true
        }
        val record = getRecord(notice.groupId) ?: run {
            Log.w(TAG, "consumeRemovalNotice: unknown group ${notice.groupId.take(16)}…")
            return true
        }
        val ownerEntry = record.ownerEntry()
        if (ownerEntry == null || ownerEntry.ed25519SigningKeyHex.isBlank()) {
            Log.w(TAG, "consumeRemovalNotice: local record has no owner entry with a signing key")
            return true
        }
        if (!notice.ownerIdentity.equals(record.ownerNoiseKeyHex, ignoreCase = true)) {
            Log.w(TAG, "consumeRemovalNotice: notice owner is not the record owner")
            return true
        }
        val senderMatchesOwner = when {
            senderNostrPubkeyHex != null ->
                ownerEntry.nostrPubkeyHex.equals(senderNostrPubkeyHex, ignoreCase = true)
            senderPeerID != null ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(ownerEntry.noiseKeyHex)
                    ?.equals(senderPeerID.lowercase()) == true
            else -> false
        }
        if (!senderMatchesOwner) {
            Log.w(TAG, "consumeRemovalNotice: DM sender is not the group owner")
            return true
        }
        val verifier: (ByteArray, ByteArray, ByteArray) -> Boolean =
            { signature, data, key -> encryptionService.verifyEd25519Signature(signature, data, key) }
        if (!notice.verifySignature(ownerEntry.ed25519SigningKeyHex, verifier)) {
            Log.w(TAG, "consumeRemovalNotice: notice signature invalid")
            return true
        }
        if (notice.rosterRevision < record.rosterRevision) {
            Log.w(TAG, "consumeRemovalNotice: stale notice revision ${notice.rosterRevision}")
            return true
        }
        Log.d(TAG, "consumeRemovalNotice: removed from ${notice.groupId.take(16)}… at rev ${notice.rosterRevision}")
        deleteGroupLocally(notice.groupId)
        return true
    }

    // MARK: - Pull recovery (S3, user decisions 2026-12-15)
    //
    // Push is primary; pull is recovery. A member who missed a bundle
    // push requests the current bundle (+ snapshot from the owner or
     // a snapshot holder) by DM, trying the
    // owner first, then members in roster seq order, with a per-attempt
    // timeout ("online" cannot be known in advance). The responder
    // answers only an ACTIVE roster member, with the full current
    // bundle (+ snapshot when held) — owner-signed bytes, relayed
     // verbatim by a
    // non-owner. Removed/left/non-members get nothing. The bundle
    // carries the current key only: no pre-join or expired keys.

    /**
     * A pull-request DM is consumed whenever it carries the pull
     * prefix, valid or not. Authorization is fail-closed against the
     * local roster (see [authorizeGroupPull]); the sender is
     * authenticated by the DM channel (gift-wrap seal pubkey, or the
     * Noise-session peer ID over mesh).
     */
    override fun tryConsumePullRequest(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean {
        if (content.startsWith(GROUP_PULL_ACK_DM_PREFIX)) {
            return tryConsumePullAck(senderPeerID, senderNostrPubkeyHex, content)
        }
        if (!content.startsWith(GROUP_PULL_DM_PREFIX)) return false
        Log.d(
            TAG,
            "consumePullRequest: received pull request DM (${content.length} chars) via " +
                if (senderNostrPubkeyHex != null) "nostr" else "mesh"
        )
        val request = try {
            val encoded = content.removePrefix(GROUP_PULL_DM_PREFIX)
            val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
            GroupPullCodec.decode(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        } ?: run {
            Log.w(TAG, "consumePullRequest: malformed pull request")
            return true
        }
        val record = getRecord(request.groupId) ?: run {
            Log.d(TAG, "consumePullRequest: unknown group ${request.groupId.take(16)}…; denied")
            return true
        }
        // Resolve the authenticated sender to a roster Nostr pubkey.
        // Over Nostr it is the seal pubkey directly; over mesh the peer
        // ID maps back to the roster entry that derives it.
        val requesterPubkey = senderNostrPubkeyHex?.lowercase() ?: senderPeerID?.let { peerId ->
            record.members.firstOrNull { member ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
                    ?.equals(peerId.lowercase()) == true
            }?.nostrPubkeyHex
        }
        val ourVersion = retainedKeyVersions(request.groupId).maxOrNull() ?: 0
        when (val decision = authorizeGroupPull(record, requesterPubkey, request, ourVersion)) {
            is GroupPullDecision.Serve -> servePullRequest(record, decision.requester, request)
            is GroupPullDecision.DenyNotActiveMember ->
                Log.d(TAG, "consumePullRequest: denied for ${request.groupId.take(16)}…: ${decision.reason}")
            is GroupPullDecision.DenyAlreadyCurrent -> {
                Log.d(TAG, "consumePullRequest: requester already current at v$ourVersion; acking")
                sendPullAck(record, decision.requester, ourVersion)
            }
            is GroupPullDecision.ResponderBehind -> {
                Log.d(
                    TAG,
                    "consumePullRequest: requester knows v${request.knownKeyVersion}, " +
                        "we hold v$ourVersion; healing ourselves instead"
                )
                noteNewerKeyVersion(request.groupId, request.knownKeyVersion)
            }
        }
        return true
    }

    /**
     * Answer an authorized pull request by DM. The owner signs fresh
     * bundle + snapshot bytes at the current state (gzip above the
     * snapshot-push threshold); a non-owner relays the stored
     * owner-signed payload verbatim — it cannot mint a version. In a
     * large group that stored payload may be bundle-only (the newest
     * key, no roster): the requester's roster then heals via delta
     * lookback or a later pull that reaches the owner / a member
     * holding a snapshot payload. Rate-limited per requester +
     * group. Never logs key material.
     */
    private fun servePullRequest(record: GroupRecord, requester: GroupMember, request: GroupPullRequest) {
        val now = System.currentTimeMillis()
        val limiterKey = "${record.groupId}|${requester.noiseKeyHex.lowercase()}"
        if (!pullResponseLimiter.allow(limiterKey, now)) {
            Log.d(TAG, "servePull: rate-limited response to ${requester.noiseKeyHex.take(8)}…")
            return
        }
        val payloadJson: String = if (isOwner(record)) {
            val ownNoise = ownNoiseKeyHex() ?: return
            val currentVersion = retainedKeyVersions(record.groupId).maxOrNull() ?: return
            val keyBytes = keyBytes(record.groupId, currentVersion) ?: return
            val rosterHash = GroupChat.computeRosterHash(record, 1, currentVersion) ?: return
            val bundle = GroupKeyBundle(
                groupId = record.groupId,
                keyVersion = currentVersion,
                keyHex = keyBytes.hexEncodedString().lowercase(),
                rosterRevision = record.rosterRevision,
                rosterHash = rosterHash,
                ownerEpoch = 1,
                ownerIdentity = ownNoise,
                previousKeyVersion = (currentVersion - 1).coerceAtLeast(0),
                protocolVersion = GROUP_PROTOCOL_VERSION
            ).withSignature { data -> encryptionService.signData(data) } ?: run {
                Log.w(TAG, "servePull: bundle signing failed")
                return
            }
            val snapshot = GroupControlEvent(
                action = GroupControlEvent.ACTION_SNAPSHOT,
                groupId = record.groupId,
                ownerEpoch = 1,
                ownerIdentity = ownNoise,
                rosterRevision = record.rosterRevision,
                controlSequence = record.controlSequence,
                previousRosterHash = "",
                resultingRosterHash = rosterHash,
                currentKeyVersion = currentVersion,
                protocolVersion = GROUP_PROTOCOL_VERSION,
                deltaJson = GroupChat.encodeRecord(record)
            ).withSignature { data -> encryptionService.signData(data) } ?: run {
                Log.w(TAG, "servePull: snapshot signing failed")
                return
            }
            GroupChat.encodeJoinPayload(
                GroupJoinPayload(bundle, snapshot),
                gzip = !groupSnapshotPushToAll(record.members.size)
            ).also { storeJoinPayloadJson(record.groupId, it) }
        } else {
            storedJoinPayloadJson(record.groupId) ?: run {
                Log.d(
                    TAG,
                    "servePull: no stored owner-signed payload for ${record.groupId.take(16)}…; " +
                        "cannot relay (joined before S3 or never received a bundle)"
                )
                return
            }
        }
        val content = GROUP_BUNDLE_DM_PREFIX +
            Base64.encodeToString(payloadJson.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
        val sent = sendGroupDm(content, requester)
        Log.d(
            TAG,
            "servePull: ${record.groupId.take(16)}… bundle response to " +
                "${requester.noiseKeyHex.take(8)}… (asked from v${request.knownKeyVersion}) " +
                if (sent) "accepted" else "dropped (no route)"
        )
    }

    /**
     * Answer an already-current pull request with a small ack carrying
     * our version + revision, so the requester's chain ends here
     * instead of timing out on every responder. Rate-limited like
     * bundle responses (separate limiter, so an ack never blocks a
     * genuine bundle serve moments later).
     */
    private fun sendPullAck(record: GroupRecord, requester: GroupMember, ourVersion: Int) {
        val limiterKey = "${record.groupId}|${requester.noiseKeyHex.lowercase()}"
        if (!pullAckLimiter.allow(limiterKey, System.currentTimeMillis())) {
            Log.d(TAG, "servePull: rate-limited ack to ${requester.noiseKeyHex.take(8)}…")
            return
        }
        val ack = GroupPullAck(record.groupId, ourVersion, record.rosterRevision)
        val content = GROUP_PULL_ACK_DM_PREFIX + Base64.encodeToString(
            GroupPullAckCodec.encode(ack).toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP
        )
        val sent = sendGroupDm(content, requester)
        Log.d(
            TAG,
            "servePull: ack ${record.groupId.take(16)}… v$ourVersion rev ${record.rosterRevision} to " +
                "${requester.noiseKeyHex.take(8)}… " + if (sent) "accepted" else "dropped (no route)"
        )
    }

    /**
     * Consume an already-current ack. Fail closed: the group must be
     * known and the authenticated sender an ACTIVE roster member.
     * The ack only ends a pull chain early; it grants nothing, so a
     * forged ack's worst case is one delayed heal until the next
     * trigger. Always returns true (prefix matched) so the DM never
     * reaches the transcript.
     */
    private fun tryConsumePullAck(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean {
        val ack = try {
            val encoded = content.removePrefix(GROUP_PULL_ACK_DM_PREFIX)
            val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
            GroupPullAckCodec.decode(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        } ?: run {
            Log.w(TAG, "consumePullAck: malformed ack")
            return true
        }
        val record = getRecord(ack.groupId) ?: run {
            Log.d(TAG, "consumePullAck: unknown group ${ack.groupId.take(16)}…; ignored")
            return true
        }
        val sender = when {
            senderNostrPubkeyHex != null ->
                record.memberForNostrPubkey(senderNostrPubkeyHex.lowercase())
            senderPeerID != null -> record.members.firstOrNull { member ->
                ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
                    ?.equals(senderPeerID.lowercase()) == true
            }
            else -> null
        }
        if (sender == null || sender.status != GroupMemberStatus.ACTIVE) {
            Log.d(TAG, "consumePullAck: sender not an active member; ignored")
            return true
        }
        receivedPullAcks[ack.groupId] = ReceivedPullAck(ack, System.currentTimeMillis())
        Log.d(
            TAG,
            "pull: ack for ${ack.groupId.take(16)}… from ${sender.noiseKeyHex.take(8)}… " +
                "at v${ack.keyVersion} rev ${ack.rosterRevision}"
        )
        return true
    }

    /**
     * True when an ack received since [chainStartMs] confirms the
     * responder holds nothing newer than we do.
     */
    private fun ackConfirmsCurrent(groupId: String, chainStartMs: Long): Boolean {
        val received = receivedPullAcks[groupId] ?: return false
        if (received.receivedAtMs < chainStartMs) return false
        val heldVersion = retainedKeyVersions(groupId).maxOrNull() ?: 0
        val heldRevision = getRecord(groupId)?.rosterRevision ?: 0L
        return received.ack.keyVersion <= heldVersion &&
            received.ack.rosterRevision <= heldRevision
    }

    /**
     * Send one group DM to a roster member. Prefers the direct
     * gift-wrap sender (reaches non-contacts); falls back to the
     * router DM sender (mesh / contacts). False when neither is wired
     * or the send was dropped.
     */
    private fun sendGroupDm(content: String, recipient: GroupMember): Boolean {
        groupDmSender?.let { sender ->
            return try {
                sender.send(content, recipient.nostrPubkeyHex, recipient.noiseKeyHex)
            } catch (e: Exception) {
                Log.w(TAG, "sendGroupDm: direct send threw: ${e.message}")
                false
            }
        }
        val sender = dmSender ?: return false
        val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(recipient.noiseKeyHex)
            ?: return false
        return try {
            sender.send(
                content,
                peerId,
                contactNickname(recipient.noiseKeyHex) ?: recipient.nickname,
                UUID.randomUUID().toString()
            )
        } catch (e: Exception) {
            Log.w(TAG, "sendGroupDm: router send threw: ${e.message}")
            false
        }
    }

    /**
     * A group message or control event arrived under a key version we
     * do not hold: proof we missed a rotation. The message itself is
     * dropped (decision: drop + relay re-fetch after healing, no
     * undecrypted queue); this records the sighting and starts a pull
     * chain, subject to the chain cooldown.
     */
    fun noteNewerKeyVersion(groupId: String, seenKeyVersion: Int) {
        val record = getRecord(groupId) ?: return
        if (isOwner(record)) return
        val now = System.currentTimeMillis()
        updatePullState(groupId) { state ->
            state.copy(
                newerVersionSeenMs = now,
                pendingKeyVersion = maxOf(state.pendingKeyVersion, seenKeyVersion)
            )
        }
        if (shouldPullOnNewerVersion(pullState(groupId).lastChainStartMs, now)) {
            startPullChain(groupId, "newer key v$seenKeyVersion seen")
        } else {
            Log.d(TAG, "pull: newer v$seenKeyVersion for ${groupId.take(16)}…; chain cooldown, not pulling yet")
        }
    }

    /**
     * Heal check for one group, from group open / app start / relay
     * reconnect. The member actively DMs the owner (then members) to
     * confirm its version when the last advancing sync is older than
     * the stale threshold or a newer version was seen since — bounded
     * by the chain cooldown, and an already-current ack ends the chain
     * at the first responder. Gated-off decisions are logged: the
     * 2026-12-16 live test was undiagnosable because a closed gate
     * looked exactly like nothing happening.
     */
    fun maybeHealOnOpen(groupId: String, source: String = "group open") {
        val record = getRecord(groupId) ?: return
        if (isOwner(record)) return
        val state = pullState(groupId)
        val now = System.currentTimeMillis()
        if (shouldPullOnOpenOrStart(
                state.lastSyncMs, state.newerVersionSeenMs,
                state.lastChainStartMs, now
            )
        ) {
            startPullChain(groupId, "$source, sync stale or newer version pending")
        } else {
            val syncAgeMin = if (state.lastSyncMs == 0L) -1
            else (now - state.lastSyncMs) / 60_000
            Log.d(
                TAG,
                "pull: heal check ($source) for ${groupId.take(16)}… gated off " +
                    "(last advancing sync ${syncAgeMin}min ago, " +
                    "newerSeen=${state.newerVersionSeenMs > state.lastSyncMs}, " +
                    "chain ${if (state.lastChainStartMs == 0L) -1 else (now - state.lastChainStartMs) / 60_000}min ago)"
            )
        }
    }

    /** App-start heal check for every group this device belongs to. */
    fun healAllOnAppStart() = healAll("app start")

    /**
     * Relay-reconnect heal check for every group. Coming back online
     * is exactly when a missed rotation must heal: subscription
     * lookback may re-deliver the newer-version message (which also
     * triggers), but if it does not, this check still asks the owner.
     */
    fun healAllOnRelayReconnect() = healAll("relay reconnect")

    private fun healAll(source: String) {
        for (groupId in _groupRecords.value.keys) {
            runCatching { maybeHealOnOpen(groupId, source) }
        }
    }

    /**
     * One pull chain: ask responders in order (owner, then roster seq)
     * until a bundle lands that advances our key version or roster
     * revision, or every responder times out. One chain per group at a
     * time; chain starts are persisted for the cooldown. A responder
     * whose send drops immediately (no route) is skipped without
     * waiting out the timeout.
     */
    private fun startPullChain(groupId: String, reason: String) {
        synchronized(pullStateLock) {
            if (!pullChainsInFlight.add(groupId)) {
                Log.d(TAG, "pull: chain already in flight for ${groupId.take(16)}…")
                return
            }
        }
        scope.launch {
            try {
                val record = getRecord(groupId) ?: return@launch
                val startVersion = retainedKeyVersions(groupId).maxOrNull() ?: 0
                val startRevision = record.rosterRevision
                val chainStartMs = System.currentTimeMillis()
                updatePullState(groupId) { it.copy(lastChainStartMs = chainStartMs) }
                val responders = groupPullResponderOrder(record, ownNoiseKeyHex())
                Log.d(
                    TAG,
                    "pull: chain for ${groupId.take(16)}… ($reason), " +
                        "holding v$startVersion rev $startRevision, ${responders.size} responders"
                )
                for (responder in responders) {
                    if (hasAdvanced(groupId, startVersion, startRevision)) break
                    if (ackConfirmsCurrent(groupId, chainStartMs)) break
                    val request = GroupPullRequest(
                        groupId = groupId,
                        knownKeyVersion = retainedKeyVersions(groupId).maxOrNull() ?: 0,
                        knownRosterRevision = getRecord(groupId)?.rosterRevision ?: startRevision,
                        requestedAtMs = System.currentTimeMillis()
                    )
                    val content = GROUP_PULL_DM_PREFIX + Base64.encodeToString(
                        GroupPullCodec.encode(request).toByteArray(Charsets.UTF_8),
                        Base64.URL_SAFE or Base64.NO_WRAP
                    )
                    val sent = sendGroupDm(content, responder)
                    Log.d(
                        TAG,
                        "pull: asked ${responder.noiseKeyHex.take(8)}… " +
                            if (sent) "(waiting)" else "(send dropped, next responder)"
                    )
                    if (!sent) continue
                    val deadline = System.currentTimeMillis() + GROUP_PULL_ATTEMPT_TIMEOUT_MS
                    while (System.currentTimeMillis() < deadline) {
                        if (hasAdvanced(groupId, startVersion, startRevision)) break
                        if (ackConfirmsCurrent(groupId, chainStartMs)) break
                        delay(2_000L)
                    }
                }
                if (hasAdvanced(groupId, startVersion, startRevision)) {
                    Log.d(TAG, "pull: healed ${groupId.take(16)}… to v${retainedKeyVersions(groupId).maxOrNull()}")
                } else if (ackConfirmsCurrent(groupId, chainStartMs)) {
                    Log.d(TAG, "pull: confirmed current for ${groupId.take(16)}… at v$startVersion rev $startRevision")
                    // A confirmed-current check is a successful sync for
                    // gate purposes: do not re-ask every open.
                    updatePullState(groupId) { it.copy(lastSyncMs = System.currentTimeMillis()) }
                } else {
                    Log.d(
                        TAG,
                        "pull: chain for ${groupId.take(16)}… ended without a bundle " +
                            "(all responders offline, on an old build, or unreachable); " +
                            "next chain after ${GROUP_PULL_CHAIN_COOLDOWN_MS / 60_000} min cooldown"
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "pull: chain for ${groupId.take(16)}… failed: ${e.message}")
            } finally {
                synchronized(pullStateLock) { pullChainsInFlight.remove(groupId) }
            }
        }
    }

    /** True when a bundle landed since the chain started. */
    private fun hasAdvanced(groupId: String, startVersion: Int, startRevision: Long): Boolean {
        val version = retainedKeyVersions(groupId).maxOrNull() ?: 0
        val revision = getRecord(groupId)?.rosterRevision ?: startRevision
        return version > startVersion || revision > startRevision
    }

    /**
     * Delete a group locally — record, stored key material, transcript,
     * and queued outbox entries — as the removed member does on receipt of
     * a valid removal notice. No network traffic. Never throws.
     */
    fun deleteGroupLocally(groupId: String) {
        synchronized(recordsLock) {
            val updated = _groupRecords.value.toMutableMap()
            updated.remove(groupId)
            _groupRecords.value = updated
            dataManager.saveGroupRecords(updated)
        }
        synchronized(keysLock) {
            identityStore.removeSecureValue(keyStoreKey(groupId))
            identityStore.removeSecureValue("group_bundle_payload_$groupId")
        }
        synchronized(pullStateLock) {
            val states = loadPullStates()
            if (states.remove(groupId) != null) {
                dataManager.saveGroupPullState(gson.toJson(states))
            }
        }
        try {
            com.bitchat.android.services.AppStateStore.deletePrivateConversation(groupId)
        } catch (e: Exception) {
            Log.w(TAG, "deleteGroupLocally: deletePrivateConversation failed: ${e.message}")
        }
        val remaining = dataManager.loadGroupOutbox().filter { it.groupId != groupId }
        dataManager.saveGroupOutbox(remaining)
        dataManager.deleteGroupIcon(groupId)
        Log.d(TAG, "deleteGroupLocally: ${groupId.take(16)}… removed from this device")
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

/**
 * Active members (excluding self) of groups where [ownNoiseKeyHex] is
 * also an active member. Shared scope for roster-based identity
 * resolution: profile sync between group members who are not contacts.
 * Fail closed when own identity is unknown.
 */
internal fun sharedGroupMembers(
    records: Collection<GroupRecord>,
    ownNoiseKeyHex: String?
): List<GroupMember> {
    if (ownNoiseKeyHex.isNullOrBlank()) return emptyList()
    return records
        .filter { record ->
            record.members.any { member ->
                member.status == GroupMemberStatus.ACTIVE &&
                    member.noiseKeyHex.equals(ownNoiseKeyHex, ignoreCase = true)
            }
        }
        .flatMap { it.members }
        .filter { member ->
            member.status == GroupMemberStatus.ACTIVE &&
                !member.noiseKeyHex.equals(ownNoiseKeyHex, ignoreCase = true)
        }
}

/** Peer ID for [nostrPubkeyHex] among shared-group members, or null. */
internal fun groupMemberPeerIdForNostrPubkey(
    records: Collection<GroupRecord>,
    ownNoiseKeyHex: String?,
    nostrPubkeyHex: String
): String? {
    val member = sharedGroupMembers(records, ownNoiseKeyHex).firstOrNull {
        it.nostrPubkeyHex.equals(nostrPubkeyHex, ignoreCase = true)
    } ?: return null
    return ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
}

/** Nostr pubkey hex for [peerId] among shared-group members, or null. */
internal fun groupMemberNostrPubkeyHexForPeerId(
    records: Collection<GroupRecord>,
    ownNoiseKeyHex: String?,
    peerId: String
): String? {
    val member = sharedGroupMembers(records, ownNoiseKeyHex).firstOrNull {
        ContactIdentityResolver.peerIdForNoiseKeyHex(it.noiseKeyHex)
            ?.equals(peerId, ignoreCase = true) == true
    } ?: return null
    return member.nostrPubkeyHex.lowercase().takeIf { it.isNotBlank() }
}
