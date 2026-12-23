package com.bitchat.android.model

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * LinkZ group chat — data model, envelope crypto, and wire codecs (plan v15).
 *
 * WeChat-style closed group chat: a private group of specific people, one
 * shared AES-GCM key, one encrypted broadcast event per message over Nostr.
 * Group messaging is Nostr-only; DMs keep the existing mesh-first path.
 *
 * This file lives in `model/` so the wear module compiles it too (see
 * `wear/build.gradle.kts` — the `model` sources are shared). It must stay wear-safe:
 * pure Kotlin + `java.security` / `javax.crypto` + Gson only. No Android
 * APIs, no app services. Anything that needs a Context, the relay manager,
 * or the encrypted store lives in `services/GroupKeyManager` or
 * `nostr/GroupMessageHandler`.
 *
 * Canonical serialization (signatures, AAD, roster hash): every signed or
 * authenticated byte string starts with a domain-separation label, then
 * each field as a 4-byte big-endian length followed by its UTF-8 bytes.
 * Length-prefixing keeps field boundaries unambiguous without a JSON
 * canonicalization step. The exact byte layout is part of the protocol:
 * changing it invalidates every outstanding signature, so change it only
 * with a protocol-version bump.
 */

// MARK: - Constants

/** Nostr event kind for group broadcast events. Confirmed by his decision 2026-12-08 (plan v15). */
const val GROUP_BROADCAST_KIND: Int = 1001

/** Protocol version of the group envelope and payloads. Independent of the Nostr event kind. */
const val GROUP_PROTOCOL_VERSION: Int = 1

/** Application envelope markers on the Nostr envelope: `[1-byte marker][envelope]`. Never a Noise payload type. */
const val GROUP_MESSAGE_MARKER: Byte = 0x35
const val GROUP_CONTROL_MARKER: Byte = 0x36

/** Prefix for a group ID: `group_` + 64 random hex chars (256-bit). Never derived from name/owner/members. */
const val GROUP_ID_PREFIX: String = "group_"

/** Group key size: 256-bit AES-GCM keys. */
const val GROUP_KEY_BYTES: Int = 32

/** GCM nonce size: fresh random 96-bit nonce per message, sent in clear. */
const val GROUP_NONCE_BYTES: Int = 12

/** GCM authentication tag size in bits. */
const val GROUP_GCM_TAG_BITS: Int = 128

/**
 * Ceiling on the complete `GroupMessagePayload` — the encoded `BitchatMessage`
 * binary plus the payload wrapper must total at most 4096 bytes. The wire
 * envelope adds ~29 bytes (1 marker + 1 version + 4 key version + 12 nonce +
 * 16 tag) on top of the plaintext.
 */
const val GROUP_MAX_PLAINTEXT_BYTES: Int = 4096

/** WeChat maximum group size (plan §1.2). The roster, key distribution, and UI must not hard-code a smaller cap. */
const val GROUP_MAX_MEMBERS: Int = 500

/** Creation-screen selection rule: the creator must select at least 2 invitees (creator + 2 = 3). */
const val GROUP_MIN_INVITEES: Int = 2

/**
 * Snapshot push threshold (snapshot-size scope v1, Option A). At or
 * below this roster size a membership change pushes bundle + full
 * snapshot to every member exactly as before (old builds included;
 * the snapshot DM stays under ~40 KB). Above it the snapshot is
 * O(N) per member — O(N^2) fan-out, ~93 MB per rotation at 500, and
 * a single copy crosses a 64 KB relay limit from ~175 members — so
 * membership changes push a bundle-only DM to existing members plus
 * the signed roster-delta broadcast, and the snapshot travels only
 * to a newly added member (bootstrap) and in S3 pull responses,
 * gzip-encoded (see [GroupChat.encodeJoinPayload]).
 */
const val GROUP_SNAPSHOT_PUSH_MAX_MEMBERS: Int = 100

/** True when [rosterSize] keeps the legacy bundle+snapshot push to all members. */
fun groupSnapshotPushToAll(rosterSize: Int): Boolean =
    rosterSize <= GROUP_SNAPSHOT_PUSH_MAX_MEMBERS

/** Explicit encoding marker value for a gzip join payload. Absent marker = plain JSON. */
const val GROUP_JOIN_ENCODING_GZIP: String = "gzip"

/**
 * Decompressed-size cap for a gzip join payload. A 500-member
 * snapshot payload is ~190 KB of JSON; 1 MB leaves generous headroom
 * while bounding a zip-bomb DM. Oversize decompression fails closed.
 */
const val GROUP_JOIN_MAX_DECOMPRESSED_BYTES: Int = 1_000_000

/** WeChat custom group-name limit (plan §1.5). Longer names are truncated at creation. */
const val GROUP_NAME_MAX_CHARS: Int = 30

/**
 * WeChat-style default group name: "Group Chat(N)", where N is the total
 * member count including the creator — e.g. "Group Chat(2)" for a group
 * the creator made with one invitee. A group with no custom name shows
 * this; a renamed group never matches [isDefaultGroupName].
 */
fun groupDefaultName(memberCount: Int): String = "Group Chat($memberCount)"

/** True when the name is still a WeChat-style default name. */
fun isDefaultGroupName(name: String): Boolean =
    name.matches(Regex("^Group Chat\\(\\d+\\)$"))

/** DM content prefix for a group key-bundle push. A DM whose content starts with this is a bundle, not a chat message. */
const val GROUP_BUNDLE_DM_PREFIX: String = "linkz-group-bundle-v1:"

/** DM content prefix for an owner-signed removal notice. A DM whose content starts with this is a notice, not a chat message. */
const val GROUP_REMOVAL_DM_PREFIX: String = "linkz-group-removed-v1:"

/** Domain labels for canonical serialization (see the file header). */
const val GROUP_BUNDLE_SIGN_DOMAIN: String = "LinkZ-Group-KeyBundle-v1"
const val GROUP_CONTROL_SIGN_DOMAIN: String = "LinkZ-Group-Control-v1"
const val GROUP_REMOVAL_NOTICE_SIGN_DOMAIN: String = "LinkZ-Group-RemovalNotice-v1"
const val GROUP_ENVELOPE_AAD_DOMAIN: String = "LinkZ-Group-Envelope-v1"
const val GROUP_ROSTER_HASH_DOMAIN: String = "LinkZ-Group-Roster-v1"

// MARK: - Roles, states, kinds

enum class GroupRole { OWNER, ADMIN, MEMBER }

/**
 * Roster entry status. There is NO pending status in v1: instant-add (plan
 * v14) makes a new member active immediately.
 */
enum class GroupMemberStatus { ACTIVE, REMOVED, LEFT }

/** Group lifecycle. Disband is terminal: a disbanded group never becomes active again. */
enum class GroupLifecycle { ACTIVE, DISBANDED }

/** Stored `kind` of a conversation row (plan Phase 1 migration, DATABASE_VERSION 4→5). */
enum class ConversationKind { DIRECT, GROUP }

// MARK: - Records

/**
 * One roster entry. A member carries THREE keys: the Noise (X25519) key,
 * the Nostr pubkey, and the Ed25519 signing public key. The binding is the
 * friend-flow attestation; see plan §1.1. `seq` is the immutable join order
 * assigned by the owner at add (creator = 1); it is also the succession order.
 *
 * [nickname] is the member's display name as the owner knows it, carried in
 * the roster so every member can show names for people who are not their
 * own contacts (WeChat shows group members' nicknames the same way). The
 * owner refreshes it on every membership change, so a rename propagates at
 * the next add/remove. It is display-only: deliberately NOT part of the
 * roster hash, so a snapshot written before this field existed still
 * verifies, and a wrong name can never break key or roster validation.
 * Empty means unknown. Records written before the field existed decode
 * with a null nickname (Gson absent-field behavior); the decode functions
 * normalize it to empty.
 */
data class GroupMember(
    val noiseKeyHex: String,
    val nostrPubkeyHex: String,
    val ed25519SigningKeyHex: String,
    val role: GroupRole = GroupRole.MEMBER,
    val status: GroupMemberStatus = GroupMemberStatus.ACTIVE,
    val joinedAt: Long = System.currentTimeMillis(),
    val seq: Int = 0,
    val nickname: String = ""
)

/** The latest owner announcement, persisted so the pinned notice survives a restart. Null when none. */
data class GroupAnnouncement(
    val text: String,
    val rosterRevision: Long,
    val controlSequence: Long,
    val timestamp: Long
)

/**
 * The authoritative group state. Pending invitees are NOT roster members and
 * never appear here. Removed/left entries stay as tombstones for historical
 * authorization. A removed member may be added back by the owner: the
 * tombstone flips to ACTIVE with a fresh key rotation (they hold keys only
 * from the re-join onward) and their removal cutoff is cleared.
 * [removalCutoffs] records, per removed member's Noise key hex (lowercase),
 * the highest per-sender sequence the owner had observed when that member
 * was removed (plan §1.4 sequence cutoff, decided 2026-12-09): a receiver
 * accepts an old-key message from the removed member at or below the cutoff
 * and drops any above it. Absent from S1 JSON — decoded as empty (see
 * [GroupChat.decodeRecord]).
 */
data class GroupRecord(
    val groupId: String,
    val groupName: String,
    val lifecycleStatus: GroupLifecycle = GroupLifecycle.ACTIVE,
    val ownerNoiseKeyHex: String,
    val members: List<GroupMember> = emptyList(),
    val latestAnnouncement: GroupAnnouncement? = null,
    val rosterRevision: Long = 1L,
    val controlSequence: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val removalCutoffs: Map<String, Long> = emptyMap()
) {
    /** The owner entry, or null when the roster is malformed. */
    fun ownerEntry(): GroupMember? =
        members.firstOrNull { it.noiseKeyHex.equals(ownerNoiseKeyHex, ignoreCase = true) }

    /** Active members only. Only active members may send group messages or receive group keys. */
    fun activeMembers(): List<GroupMember> =
        members.filter { it.status == GroupMemberStatus.ACTIVE }

    /** Roster entry for a Noise key hex, any status. */
    fun memberForNoiseKey(noiseKeyHex: String): GroupMember? =
        members.firstOrNull { it.noiseKeyHex.equals(noiseKeyHex, ignoreCase = true) }

    /** Roster entry for a Nostr pubkey hex, any status. */
    fun memberForNostrPubkey(nostrPubkeyHex: String): GroupMember? =
        members.firstOrNull { it.nostrPubkeyHex.equals(nostrPubkeyHex, ignoreCase = true) }

    /** The removal cutoff for a member's Noise key hex, or null when the member was never removed. */
    fun removalCutoffFor(noiseKeyHex: String): Long? =
        removalCutoffs[noiseKeyHex.lowercase()]
}

/**
 * An owner-signed group key bundle. Bundles travel ONLY by pairwise DM,
 * never on the group tag. `previousKeyVersion` is 0 when there is no previous
 * version (key version 1 at creation). The signature covers the canonical
 * bytes of every field ([canonicalBytesForSigning]); it is what makes
 * peer-served bundles safe — any member can relay the bytes, none can forge
 * a version.
 */
data class GroupKeyBundle(
    val groupId: String,
    val keyVersion: Int,
    /** Hex of the 32-byte AES-GCM key. Hex (not base64) so the JSON stays printable. */
    val keyHex: String,
    val rosterRevision: Long,
    /** The resulting roster hash at [rosterRevision]. */
    val rosterHash: String,
    val ownerEpoch: Int,
    /** The owner's Noise key hex (the owner identity). */
    val ownerIdentity: String,
    val previousKeyVersion: Int = 0,
    val protocolVersion: Int = GROUP_PROTOCOL_VERSION,
    /** Hex of the owner's Ed25519 signature over [canonicalBytesForSigning]. Empty until signed. */
    val signatureHex: String = ""
) {
    /** Canonical bytes the owner signature covers. Domain-separated, length-prefixed, fixed field order. */
    fun canonicalBytesForSigning(): ByteArray = GroupChat.canonicalBytes(
        GROUP_BUNDLE_SIGN_DOMAIN,
        groupId,
        keyVersion.toString(),
        keyHex,
        rosterRevision.toString(),
        rosterHash,
        ownerEpoch.toString(),
        ownerIdentity,
        previousKeyVersion.toString(),
        protocolVersion.toString()
    )

    /** The key bytes, or null when [keyHex] is malformed. */
    fun keyBytesOrNull(): ByteArray? {
        val bytes = keyHex.hexToBytesOrNull() ?: return null
        if (bytes.size != GROUP_KEY_BYTES) return null
        return bytes
    }

    /**
     * Verify the bundle signature against the owner's Ed25519 signing public
     * key. [verifier] is `(signature, data, publicKeyBytes) -> Boolean` —
     * production passes `EncryptionService.verifyEd25519Signature`.
     */
    fun verifySignature(
        ownerSigningKeyHex: String,
        verifier: (ByteArray, ByteArray, ByteArray) -> Boolean
    ): Boolean {
        val signature = signatureHex.hexToBytesOrNull() ?: return false
        if (signature.isEmpty()) return false
        val publicKey = ownerSigningKeyHex.hexToBytesOrNull() ?: return false
        if (publicKey.isEmpty()) return false
        return try {
            verifier(signature, canonicalBytesForSigning(), publicKey)
        } catch (_: Exception) {
            false
        }
    }

    /** Copy with the owner's signature attached. [signer] is `(data) -> signature?` — production passes `EncryptionService.signData`. */
    fun withSignature(signer: (ByteArray) -> ByteArray?): GroupKeyBundle? {
        val signature = signer(canonicalBytesForSigning()) ?: return null
        return copy(signatureHex = signature.toHexString())
    }
}

/**
 * A signed group control event (plan §1.4). Normal events carry only their
 * action-specific delta, never the full roster — except `snapshot`, whose
 * [deltaJson] is the full [GroupRecord] JSON. In S1 only the `snapshot`
 * action is produced (at creation, sent by DM with the key bundle); other
 * actions and broadcast application land in S4.
 */
data class GroupControlEvent(
    val action: String,
    val groupId: String,
    val ownerEpoch: Int,
    val ownerIdentity: String,
    val rosterRevision: Long,
    val controlSequence: Long,
    val previousRosterHash: String,
    val resultingRosterHash: String,
    val currentKeyVersion: Int,
    val protocolVersion: Int = GROUP_PROTOCOL_VERSION,
    /** Action-specific delta JSON; for `snapshot`, the full [GroupRecord] JSON. */
    val deltaJson: String? = null,
    /** Hex of the owner's Ed25519 signature over [canonicalBytesForSigning]. Empty until signed. */
    val signatureHex: String = ""
) {
    companion object {
        const val ACTION_SNAPSHOT: String = "snapshot"
        const val ACTION_ROSTER_DELTA: String = "roster_delta"
        const val ACTION_RENAME: String = "rename"
        const val ACTION_REMOVE: String = "remove"
        const val ACTION_DISBAND: String = "disband"
        const val ACTION_ANNOUNCE: String = "announce"
        const val ACTION_TRANSFER: String = "transfer"
        const val ACTION_SUCCESSION: String = "succession"

        /**
         * Owner-rendered group icon (2026-12-15): [deltaJson] is a
         * [GroupIconPayload] JSON. Unlike roster actions this one is
         * applied by receivers today (S4 applies the rest); it does not
         * change the roster, so rosterRevision/controlSequence carry the
         * current values and previous/resulting hash are both current.
         */
        const val ACTION_ICON: String = "icon"

        /**
         * Per-member group alias （群昵称， 2026-12-15): [deltaJson] is a
         * [GroupAliasPayload] JSON. Unlike every other action this one
         * is sent by the member themself, not the owner, and receivers
         * authenticate it like a group message (Nostr signature +
         * roster match + group-key envelope), plus — since S5 — the
         * member's Ed25519 signature when their roster entry carries
         * the PoP-verified signing key. It does not change
         * the roster, so rosterRevision/controlSequence carry the
         * sender's current values and previous/resulting hash are both
         * current.
         */
        const val ACTION_ALIAS: String = "alias"
    }

    /** Canonical bytes the owner signature covers. Domain-separated, length-prefixed, fixed field order. */
    fun canonicalBytesForSigning(): ByteArray = GroupChat.canonicalBytes(
        GROUP_CONTROL_SIGN_DOMAIN,
        action,
        groupId,
        ownerEpoch.toString(),
        ownerIdentity,
        rosterRevision.toString(),
        controlSequence.toString(),
        previousRosterHash,
        resultingRosterHash,
        currentKeyVersion.toString(),
        protocolVersion.toString(),
        deltaJson ?: ""
    )

    /** Verify the control-event signature against the owner's Ed25519 signing public key. */
    fun verifySignature(
        ownerSigningKeyHex: String,
        verifier: (ByteArray, ByteArray, ByteArray) -> Boolean
    ): Boolean {
        val signature = signatureHex.hexToBytesOrNull() ?: return false
        if (signature.isEmpty()) return false
        val publicKey = ownerSigningKeyHex.hexToBytesOrNull() ?: return false
        if (publicKey.isEmpty()) return false
        return try {
            verifier(signature, canonicalBytesForSigning(), publicKey)
        } catch (_: Exception) {
            false
        }
    }

    /** Copy with the owner's signature attached. */
    fun withSignature(signer: (ByteArray) -> ByteArray?): GroupControlEvent? {
        val signature = signer(canonicalBytesForSigning()) ?: return null
        return copy(signatureHex = signature.toHexString())
    }
}

/**
 * One removed member in a roster delta: the Noise key hex plus the
 * sequence cutoff the owner had observed for them at removal (plan §1.4).
 */
data class GroupRemovedEntry(
    val noiseKeyHex: String,
    val cutoffSequence: Long
)

/**
 * The action-specific delta of a membership control event (plan §1.4):
 * members added and members removed by one roster revision. The roster
 * itself travels in snapshots; a delta carries only what changed.
 */
data class GroupRosterDelta(
    val added: List<GroupMember> = emptyList(),
    val removed: List<GroupRemovedEntry> = emptyList()
)

/**
 * An owner-signed removal notice, sent to the removed member by pairwise
 * DM (plan §1.5). The transition itself is encrypted under the new key the
 * removed member never receives, so without this notice they could not
 * learn of the removal. The signature is what stops any member from
 * griefing another into deleting their local copy: an unsigned notice is
 * ignored. Carries the group, the roster revision of the removal, and the
 * owner identity; the receiver verifies it against the owner entry's
 * Ed25519 key in its local record.
 */
data class GroupRemovalNotice(
    val groupId: String,
    val rosterRevision: Long,
    /** The owner's Noise key hex (the owner identity). */
    val ownerIdentity: String,
    /** Hex of the owner's Ed25519 signature over [canonicalBytesForSigning]. Empty until signed. */
    val signatureHex: String = ""
) {
    /** Canonical bytes the owner signature covers. Domain-separated, length-prefixed, fixed field order. */
    fun canonicalBytesForSigning(): ByteArray = GroupChat.canonicalBytes(
        GROUP_REMOVAL_NOTICE_SIGN_DOMAIN,
        groupId,
        rosterRevision.toString(),
        ownerIdentity
    )

    /** Verify the notice signature against the owner's Ed25519 signing public key. */
    fun verifySignature(
        ownerSigningKeyHex: String,
        verifier: (ByteArray, ByteArray, ByteArray) -> Boolean
    ): Boolean {
        val signature = signatureHex.hexToBytesOrNull() ?: return false
        if (signature.isEmpty()) return false
        val publicKey = ownerSigningKeyHex.hexToBytesOrNull() ?: return false
        if (publicKey.isEmpty()) return false
        return try {
            verifier(signature, canonicalBytesForSigning(), publicKey)
        } catch (_: Exception) {
            false
        }
    }

    /** Copy with the owner's signature attached. */
    fun withSignature(signer: (ByteArray) -> ByteArray?): GroupRemovalNotice? {
        val signature = signer(canonicalBytesForSigning()) ?: return null
        return copy(signatureHex = signature.toHexString())
    }
}
/**
 * What a bundle DM carries. [snapshot] is null in a bundle-only push
 * (large groups above [GROUP_SNAPSHOT_PUSH_MAX_MEMBERS]): the signed
 * bundle delivers the new key + roster hash, the roster itself
 * arrives via the signed delta broadcast, and a member whose roster
 * does not reconcile pulls a snapshot (S3). Bootstrap and pull
 * responses always carry the snapshot. Gson omits a null snapshot,
 * so a bundle+snapshot payload at/below the threshold encodes
 * byte-identically to before this field became nullable.
 */
data class GroupJoinPayload(
    val bundle: GroupKeyBundle,
    val snapshot: GroupControlEvent? = null
)

/**
 * One durable group-outbox entry (plan v15 Phase 1). The sealed envelope
 * bytes are persisted BEFORE the send attempt, so a crash or a failed
 * send can be retried later by resending the exact bytes — never
 * re-encrypting. `envelopeBase64` is standard Base64 of the full wire
 * bytes (`[marker][envelope]`). An entry is deleted once its send call
 * succeeds (Sent); it never becomes Delivered.
 */
data class GroupOutboxEntry(
    val groupId: String,
    val messageId: String,
    val envelopeBase64: String,
    val sequenceNumber: Long,
    val createdAtMs: Long,
    val attempts: Int = 0
)

// MARK: - Group message payload (AES-GCM plaintext)

/**
 * The versioned plaintext of one group message. It wraps the
 * `BitchatMessage` binary encoding — which already carries the
 * sender-stamped timestamp and the message ID, so no separate timestamp
 * field is needed — plus a per-sender sequence number scoped to
 * (group, sender, keyVersion), for replay detection. Reply references are
 * S7 and are NOT in this version.
 *
 * Binary layout, big-endian: `[payloadVersion: 1][sequenceNumber: 8][messageBytes: rest]`.
 * The complete payload must total at most [GROUP_MAX_PLAINTEXT_BYTES].
 */
object GroupMessagePayload {
    const val PAYLOAD_VERSION: Int = 1

    data class Decoded(val sequenceNumber: Long, val messageBytes: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Decoded) return false
            return sequenceNumber == other.sequenceNumber && messageBytes.contentEquals(other.messageBytes)
        }

        override fun hashCode(): Int {
            var result = sequenceNumber.hashCode()
            result = 31 * result + messageBytes.contentHashCode()
            return result
        }
    }

    /** Encode, or null when the payload would exceed the ceiling. Never truncate. */
    fun encode(sequenceNumber: Long, messageBytes: ByteArray): ByteArray? {
        val total = 1 + 8 + messageBytes.size
        if (total > GROUP_MAX_PLAINTEXT_BYTES) return null
        val out = ByteArray(total)
        out[0] = PAYLOAD_VERSION.toByte()
        for (i in 0 until 8) out[1 + i] = (sequenceNumber ushr (56 - 8 * i)).toByte()
        messageBytes.copyInto(out, 9)
        return out
    }

    /** Decode, or null on any malformation (short input, wrong version, over-ceiling). Fail closed. */
    fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size < 9 || bytes.size > GROUP_MAX_PLAINTEXT_BYTES) return null
        if (bytes[0].toInt() != PAYLOAD_VERSION) return null
        var sequence = 0L
        for (i in 0 until 8) sequence = (sequence shl 8) or (bytes[1 + i].toLong() and 0xFF)
        return Decoded(sequence, bytes.copyOfRange(9, bytes.size))
    }
}

// MARK: - Envelope (Nostr wire bytes)

/**
 * The Nostr wire envelope, parsed but not yet decrypted:
 * `[marker: 1][protocolVersion: 1][keyVersion: 4 BE][nonce: 12][ciphertext+tag]`.
 * The marker tells a group message (0x35) from a control event (0x36).
 */
data class WireEnvelope(
    val marker: Byte,
    val protocolVersion: Int,
    val keyVersion: Int,
    val nonce: ByteArray,
    val ciphertext: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireEnvelope) return false
        return marker == other.marker &&
            protocolVersion == other.protocolVersion &&
            keyVersion == other.keyVersion &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int {
        var result = marker.hashCode()
        result = 31 * result + protocolVersion
        result = 31 * result + keyVersion
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }
}

object GroupChat {
    private val gson = Gson()

    // MARK: - Canonical serialization

    /**
     * Domain-separated, length-prefixed canonical bytes for one string field
     * list. Every signed/authenticated byte string in the group protocol is
     * built with this: the domain label first, then each field as a 4-byte
     * big-endian length followed by UTF-8 bytes.
     */
    fun canonicalBytes(domain: String, vararg fields: String): ByteArray {
        val domainBytes = domain.toByteArray(Charsets.UTF_8)
        val fieldBytes = fields.map { it.toByteArray(Charsets.UTF_8) }
        val total = 4 + domainBytes.size + fieldBytes.sumOf { 4 + it.size }
        val out = ByteArray(total)
        var o = 0
        fun putInt(value: Int) {
            out[o++] = (value ushr 24).toByte()
            out[o++] = (value ushr 16).toByte()
            out[o++] = (value ushr 8).toByte()
            out[o++] = value.toByte()
        }
        putInt(domainBytes.size)
        domainBytes.copyInto(out, o); o += domainBytes.size
        for (bytes in fieldBytes) {
            putInt(bytes.size)
            bytes.copyInto(out, o); o += bytes.size
        }
        return out
    }

    /** Lowercase hex SHA-256, or null on failure. */
    fun sha256Hex(bytes: ByteArray): String? {
        return try {
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The canonical roster hash. It commits to the roster, group name, owner
     * identity, owner epoch, current key version, latest announcement,
     * lifecycle status, and removal cutoffs — everything the owner
     * signature must cover except the revision/sequence fields themselves
     * (to avoid circular hashing). Members are hashed in `seq` order;
     * cutoffs in Noise-key order. Member nicknames are deliberately NOT
     * hashed: they are display-only, and excluding them keeps snapshots
     * written before the field existed verifiable (see [GroupMember]).
     */
    fun computeRosterHash(
        record: GroupRecord,
        ownerEpoch: Int,
        currentKeyVersion: Int
    ): String? {
        val announcement = record.latestAnnouncement
        val memberFields = record.members
            .sortedBy { it.seq }
            .joinToString("|") { member ->
                listOf(
                    member.noiseKeyHex.lowercase(),
                    member.nostrPubkeyHex.lowercase(),
                    member.ed25519SigningKeyHex.lowercase(),
                    member.role.name,
                    member.status.name,
                    member.joinedAt.toString(),
                    member.seq.toString()
                ).joinToString(",")
            }
        val cutoffFields = record.removalCutoffs
            .entries
            .sortedBy { it.key.lowercase() }
            .joinToString("|") { (noiseKeyHex, cutoff) -> "${noiseKeyHex.lowercase()}=$cutoff" }
        val bytes = canonicalBytes(
            GROUP_ROSTER_HASH_DOMAIN,
            record.groupId,
            record.groupName,
            record.lifecycleStatus.name,
            record.ownerNoiseKeyHex.lowercase(),
            ownerEpoch.toString(),
            currentKeyVersion.toString(),
            announcement?.text ?: "",
            announcement?.rosterRevision?.toString() ?: "",
            announcement?.controlSequence?.toString() ?: "",
            announcement?.timestamp?.toString() ?: "",
            memberFields,
            cutoffFields
        )
        return sha256Hex(bytes)
    }

    // MARK: - Group IDs

    /** A fresh group ID: `group_` + 64 random hex chars (256-bit, from SecureRandom). */
    fun generateGroupId(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return GROUP_ID_PREFIX + bytes.toHexString()
    }

    /** Strict validation: the `group_` prefix plus exactly 64 hex chars. */
    fun isValidGroupId(id: String): Boolean {
        if (!id.startsWith(GROUP_ID_PREFIX)) return false
        val hex = id.removePrefix(GROUP_ID_PREFIX)
        if (hex.length != 64) return false
        return hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    /** Lenient prefix check for routing (is this conversation a group?). The strict check is [isValidGroupId]. */
    fun isGroupId(id: String): Boolean = id.startsWith(GROUP_ID_PREFIX)

    // MARK: - JSON codecs (records, bundles, control events, join payloads)

    fun encodeRecord(record: GroupRecord): String = gson.toJson(record)

    /**
     * Normalize Gson absent-field nulls in a decoded record: `removalCutoffs`
     * (absent in S1 records) and member `nickname` (absent in records
     * written before roster nicknames) decode as null instead of applying
     * the Kotlin default. Never let those nulls reach a caller.
     */
    private fun GroupRecord.normalized(): GroupRecord = copy(
        removalCutoffs = removalCutoffs ?: emptyMap(),
        members = members.map { member ->
            if (member.nickname == null) member.copy(nickname = "") else member
        }
    )

    /**
     * Decode a record. A record written before `removalCutoffs` or member
     * `nickname` existed decodes with nulls in those fields — see
     * [normalized].
     */
    fun decodeRecord(json: String): GroupRecord? {
        return try {
            gson.fromJson(json, GroupRecord::class.java)
                ?.normalized()
                ?.takeIf { isValidGroupId(it.groupId) }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeBundle(bundle: GroupKeyBundle): String = gson.toJson(bundle)

    fun decodeBundle(json: String): GroupKeyBundle? {
        return try {
            gson.fromJson(json, GroupKeyBundle::class.java)
                ?.takeIf { isValidGroupId(it.groupId) && it.keyBytesOrNull() != null }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeControlEvent(event: GroupControlEvent): String = gson.toJson(event)

    fun decodeControlEvent(json: String): GroupControlEvent? {
        return try {
            gson.fromJson(json, GroupControlEvent::class.java)
                ?.takeIf { isValidGroupId(it.groupId) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Encode a join payload. Plain (default) is the payload JSON
     * exactly as before. With [gzip] the payload JSON is gzipped and
     * wrapped as `{"encoding":"gzip","data":"<base64>"}` — the
     * explicit marker is what a receiver keys on; there is no
     * sniffing. Used for the snapshot-bearing sends that remain in
     * large groups (bootstrap, pull response): ~187 KB of snapshot
     * JSON at 500 members compresses to ~87 KB on the wire.
     */
    fun encodeJoinPayload(payload: GroupJoinPayload, gzip: Boolean = false): String {
        val json = gson.toJson(payload)
        if (!gzip) return json
        val compressed = ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        val wrapper = JsonObject()
        wrapper.addProperty("encoding", GROUP_JOIN_ENCODING_GZIP)
        wrapper.addProperty("data", Base64.getEncoder().encodeToString(compressed))
        return gson.toJson(wrapper)
    }

    /**
     * Decode a join payload, plain or gzip-wrapped. Fail closed:
     * unknown encoding marker, corrupt gzip/Base64, nested gzip, a
     * missing bundle, or decompressed output over
     * [GROUP_JOIN_MAX_DECOMPRESSED_BYTES] all decode as null. A
     * payload without the marker is plain JSON, exactly as old
     * builds send it; a null snapshot (bundle-only) is valid here —
     * whether bundle-only is acceptable is the consumer's call.
     */
    fun decodeJoinPayload(json: String): GroupJoinPayload? {
        return try {
            val plain = unwrapJoinPayload(json) ?: return null
            val payload = gson.fromJson(plain, GroupJoinPayload::class.java)
                ?: return null
            @Suppress("SENSELESS_COMPARISON")
            if (payload.bundle == null) return null
            payload.takeIf { isValidGroupId(it.bundle.groupId) }
        } catch (_: Exception) {
            null
        }
    }

    /** Plain payload JSON, decompressing the gzip wrapper when present; null = malformed. */
    private fun unwrapJoinPayload(json: String): String? {
        val root = try {
            JsonParser.parseString(json)
        } catch (_: Exception) {
            return null
        }
        if (!root.isJsonObject) return null
        val obj = root.asJsonObject
        if (!obj.has("encoding")) return json
        val encoding = obj.get("encoding")?.takeIf { it.isJsonPrimitive }?.asString
        if (encoding != GROUP_JOIN_ENCODING_GZIP) return null
        val data = obj.get("data")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        // Bound the compressed input too: a legitimate 500-member
        // payload is ~87 KB of Base64; 2M chars is far beyond it.
        if (data.length > 2_000_000) return null
        val compressed = try {
            Base64.getDecoder().decode(data)
        } catch (_: Exception) {
            return null
        }
        val decompressed = try {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > GROUP_JOIN_MAX_DECOMPRESSED_BYTES) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            return null
        }
        val plain = String(decompressed, Charsets.UTF_8)
        // No nesting: the inner payload must not itself be a wrapper.
        val inner = try {
            JsonParser.parseString(plain)
        } catch (_: Exception) {
            return null
        }
        if (!inner.isJsonObject || inner.asJsonObject.has("encoding")) return null
        return plain
    }

    /** Encode a group-records map (groupId → record) for DataManager prefs. */
    fun encodeRecords(records: Map<String, GroupRecord>): String = gson.toJson(records)

    /** Decode a group-records map. Malformed entries are dropped, never fatal. S1 JSON normalizes like [decodeRecord]. */
    fun decodeRecords(json: String?): Map<String, GroupRecord> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            val type = com.google.gson.reflect.TypeToken.getParameterized(
                Map::class.java, String::class.java, GroupRecord::class.java
            ).type
            val parsed: Map<String, GroupRecord> = gson.fromJson(json, type) ?: return emptyMap()
            parsed.filterKeys { isValidGroupId(it) }
                .mapValues { (_, record) -> record.normalized() }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun encodeRosterDelta(delta: GroupRosterDelta): String = gson.toJson(delta)

    /** Decode a roster delta. Malformed JSON yields null; absent lists normalize to empty, absent nicknames to "". */
    fun decodeRosterDelta(json: String?): GroupRosterDelta? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, GroupRosterDelta::class.java)?.let {
                it.copy(
                    added = (it.added ?: emptyList()).map { member ->
                        if (member.nickname == null) member.copy(nickname = "") else member
                    },
                    removed = it.removed ?: emptyList()
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeRemovalNotice(notice: GroupRemovalNotice): String = gson.toJson(notice)

    /** Decode a removal notice. Malformed JSON or a bad group ID yields null. */
    fun decodeRemovalNotice(json: String?): GroupRemovalNotice? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, GroupRemovalNotice::class.java)
                ?.takeIf { isValidGroupId(it.groupId) }
        } catch (_: Exception) {
            null
        }
    }

    /** Encode a group-outbox list for DataManager prefs. */
    fun encodeOutbox(entries: List<GroupOutboxEntry>): String = gson.toJson(entries)

    /** Decode a group-outbox list. Malformed JSON yields an empty outbox, never a crash. */
    fun decodeOutbox(json: String?): List<GroupOutboxEntry> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val type = com.google.gson.reflect.TypeToken.getParameterized(
                List::class.java, GroupOutboxEntry::class.java
            ).type
            gson.fromJson<List<GroupOutboxEntry>>(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    // MARK: - AES-GCM envelope

    /** A fresh random 96-bit nonce from SecureRandom. Never derived from anything repeatable. */
    fun freshNonce(random: SecureRandom = SecureRandom()): ByteArray {
        val nonce = ByteArray(GROUP_NONCE_BYTES)
        random.nextBytes(nonce)
        return nonce
    }

    /**
     * Seal one group message (or control plaintext) into Nostr wire bytes:
     * `[0x35/0x36 marker][protocolVersion][keyVersion][nonce][AES-GCM ciphertext+tag]`.
     * The AAD binds (protocolVersion, groupId, canonicalSenderIdentity,
     * keyVersion), where the sender identity is the roster's Noise key hex —
     * never a transport key. Returns null on any crypto failure. AES-GCM
     * with the wrong key fails authentication on open — the decrypt call
     * throws and returns no plaintext, never garbage.
     */
    fun sealEnvelope(
        marker: Byte,
        keyBytes: ByteArray,
        nonce: ByteArray,
        groupId: String,
        senderNoiseKeyHex: String,
        keyVersion: Int,
        plaintext: ByteArray,
        protocolVersion: Int = GROUP_PROTOCOL_VERSION
    ): ByteArray? {
        if (keyBytes.size != GROUP_KEY_BYTES) return null
        if (nonce.size != GROUP_NONCE_BYTES) return null
        return try {
            val aad = canonicalBytes(
                GROUP_ENVELOPE_AAD_DOMAIN,
                protocolVersion.toString(),
                groupId,
                senderNoiseKeyHex.lowercase(),
                keyVersion.toString()
            )
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GROUP_GCM_TAG_BITS, nonce)
            )
            cipher.updateAAD(aad)
            val ciphertext = cipher.doFinal(plaintext)
            val out = ByteArray(1 + 1 + 4 + GROUP_NONCE_BYTES + ciphertext.size)
            var o = 0
            out[o++] = marker
            out[o++] = protocolVersion.toByte()
            out[o++] = (keyVersion ushr 24).toByte()
            out[o++] = (keyVersion ushr 16).toByte()
            out[o++] = (keyVersion ushr 8).toByte()
            out[o++] = keyVersion.toByte()
            nonce.copyInto(out, o); o += GROUP_NONCE_BYTES
            ciphertext.copyInto(out, o)
            out
        } catch (_: Exception) {
            null
        }
    }

    /** Parse Nostr wire bytes into a [WireEnvelope], or null on any malformation. Fail closed. */
    fun parseWireEnvelope(wireBytes: ByteArray): WireEnvelope? {
        val minSize = 1 + 1 + 4 + GROUP_NONCE_BYTES + 16 // marker + version + keyVersion + nonce + GCM tag
        if (wireBytes.size < minSize) return null
        val marker = wireBytes[0]
        if (marker != GROUP_MESSAGE_MARKER && marker != GROUP_CONTROL_MARKER) return null
        val protocolVersion = wireBytes[1].toInt() and 0xFF
        if (protocolVersion != GROUP_PROTOCOL_VERSION) return null
        var keyVersion = 0
        for (i in 0 until 4) keyVersion = (keyVersion shl 8) or (wireBytes[2 + i].toInt() and 0xFF)
        if (keyVersion < 1) return null
        val nonce = wireBytes.copyOfRange(6, 6 + GROUP_NONCE_BYTES)
        val ciphertext = wireBytes.copyOfRange(6 + GROUP_NONCE_BYTES, wireBytes.size)
        return WireEnvelope(marker, protocolVersion, keyVersion, nonce, ciphertext)
    }

    /**
     * Open a parsed envelope: AES-GCM-decrypt with [keyBytes] and the AAD
     * rebuilt from the resolved canonical sender identity. Returns the
     * plaintext, or null when the tag check fails (wrong key, tampered
     * ciphertext, tampered AAD) — never partial plaintext.
     */
    fun openEnvelope(
        envelope: WireEnvelope,
        keyBytes: ByteArray,
        groupId: String,
        senderNoiseKeyHex: String
    ): ByteArray? {
        if (keyBytes.size != GROUP_KEY_BYTES) return null
        return try {
            val aad = canonicalBytes(
                GROUP_ENVELOPE_AAD_DOMAIN,
                envelope.protocolVersion.toString(),
                groupId,
                senderNoiseKeyHex.lowercase(),
                envelope.keyVersion.toString()
            )
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GROUP_GCM_TAG_BITS, envelope.nonce)
            )
            cipher.updateAAD(aad)
            cipher.doFinal(envelope.ciphertext)
        } catch (_: Exception) {
            null
        }
    }

    // MARK: - Key retention

    /**
     * Precise retention rule (his call, 2026-11-30): keep exactly 2 key
     * versions — the current version and the one before it. A version is
     * deleted as soon as it is superseded by 2 newer versions. No
     * time-based retention: the 48h message window does not keep keys alive.
     */
    fun isKeyVersionRetained(version: Int, currentVersion: Int): Boolean =
        version == currentVersion || version == currentVersion - 1

    /** The versions kept for [currentVersion]: current + previous (version 1 has no previous). */
    fun retainedVersions(currentVersion: Int): Set<Int> =
        if (currentVersion <= 1) setOf(1) else setOf(currentVersion, currentVersion - 1)
}

/**
 * Hex helpers. Top-level (not `GroupChat` members) so the data classes
 * above can use them too. Same bytes as ProfileSync's copies, duplicated
 * here so this file stands alone.
 */
internal fun ByteArray.toHexString(): String {
    val hex = CharArray(size * 2)
    val digits = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        hex[i * 2] = digits[v ushr 4]
        hex[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(hex)
}

internal fun String.hexToBytesOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    if (any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
    return try {
        val out = ByteArray(length / 2)
        for (i in out.indices) {
            out[i] = substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        out
    } catch (_: Exception) {
        null
    }
}

/**
 * DM content that carries a group key bundle. Implemented by
 * `services/GroupKeyManager`. Both DM receive paths (mesh `MessageHandler`
 * and Nostr `NostrDirectMessageHandler`) consult it before treating a
 * private message as a chat message: a consumed bundle never reaches the
 * DM transcript. The interface lives in `model/` (wear-safe) so the shared
 * mesh code can hold it; the manager itself is app-only.
 *
 * @param senderPeerID the mesh peer ID when the DM arrived over BLE, else null.
 * @param senderNostrPubkeyHex the verified Nostr pubkey when the DM arrived over Nostr, else null.
 * @return true when [content] was a group-bundle DM (valid or not) and must not be rendered.
 */
fun interface GroupBundleConsumer {
    fun tryConsumeBundle(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean
}

/**
 * DM content that carries an owner-signed removal notice. Implemented by
 * `services/GroupKeyManager` and consulted by both DM receive paths next
 * to the bundle consumer: a consumed notice never reaches the DM
 * transcript. Same contract as [GroupBundleConsumer] — true when the
 * content carried the removal prefix (valid or not).
 */
fun interface GroupRemovalNoticeConsumer {
    fun tryConsumeRemovalNotice(
        senderPeerID: String?,
        senderNostrPubkeyHex: String?,
        content: String
    ): Boolean
}

/**
 * Per-sender replay tracking for one group (plan §1.4): the 1024-sequence
 * sliding window IS the eligibility rule. Below the window is dropped as
 * too old, immediately. Inside the window duplicates are dropped, above the
 * highest is accepted and the window advances. A gap is flagged, never a
 * reason to drop a valid message. Message IDs are deduped separately
 * (bounded set) — the primary guard if a counter ever resets. State lives
 * as long as its key version: one tracker per (group, sender, keyVersion).
 *
 * Pure Kotlin; the handler owns persistence of the highest sequences
 * (message IDs are already deduped persistently by AppStateStore).
 */
class GroupReplayTracker {
    companion object {
        /** Sliding-window size in sequences (plan Phase 2 default). */
        const val WINDOW_SIZE: Long = 1024L

        /** Bound on remembered message IDs per tracker (memory cap). */
        const val MAX_SEEN_MESSAGE_IDS: Int = 2000
    }

    private val seenMessageIds = LinkedHashSet<String>()
    private val highestByKey = mutableMapOf<String, Long>()
    private val seenSequencesByKey = mutableMapOf<String, MutableSet<Long>>()

    private fun key(senderNoiseKeyHex: String, keyVersion: Int): String =
        "${senderNoiseKeyHex.lowercase()}|$keyVersion"

    /**
     * True when this message should be accepted (and its state recorded).
     * False for a duplicate message ID, a duplicate sequence, or a sequence
     * below the window. Sequences above the highest advance the window and
     * prune sequences that fall out of it.
     */
    fun shouldAccept(
        senderNoiseKeyHex: String,
        keyVersion: Int,
        sequenceNumber: Long,
        messageId: String
    ): Boolean {
        if (messageId.isBlank()) return false
        val k = key(senderNoiseKeyHex, keyVersion)
        // Message IDs are scoped per (sender, key version): two senders may
        // legitimately use the same message ID.
        if (!seenMessageIds.add("$k|$messageId")) return false
        if (seenMessageIds.size > MAX_SEEN_MESSAGE_IDS) {
            val eldest = seenMessageIds.iterator().next()
            seenMessageIds.remove(eldest)
        }
        val highest = highestByKey[k]
        if (highest == null) {
            highestByKey[k] = sequenceNumber
            seenSequencesByKey.getOrPut(k) { mutableSetOf() }.add(sequenceNumber)
            return true
        }
        if (sequenceNumber > highest) {
            highestByKey[k] = sequenceNumber
            val seen = seenSequencesByKey.getOrPut(k) { mutableSetOf() }
            seen.add(sequenceNumber)
            // Prune sequences that fell out of the window.
            val floor = sequenceNumber - WINDOW_SIZE + 1
            seen.removeAll { it < floor }
            return true
        }
        if (sequenceNumber < highest - WINDOW_SIZE + 1) {
            // Below the window: too old, dropped immediately.
            return false
        }
        val seen = seenSequencesByKey.getOrPut(k) { mutableSetOf() }
        if (!seen.add(sequenceNumber)) return false
        return true
    }

    /** Highest sequence seen per (sender, keyVersion), for persistence. */
    fun highestSequences(): Map<String, Long> = highestByKey.toMap()

    /**
     * Restore highest sequences persisted by an earlier process lifetime.
     * Fail closed: only the highest survives a restart, so every sequence at
     * or below it in the window is treated as already seen. Otherwise a
     * replayed late message would be accepted as new.
     */
    fun restoreHighestSequences(restored: Map<String, Long>) {
        for ((k, highest) in restored) {
            val current = highestByKey[k]
            if (current == null || highest > current) {
                highestByKey[k] = highest
                val seen = seenSequencesByKey.getOrPut(k) { mutableSetOf() }
                val floor = maxOf(1L, highest - WINDOW_SIZE + 1)
                for (seq in floor..highest) seen.add(seq)
            }
        }
    }
}
