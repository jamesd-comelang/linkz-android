package com.bitchat.android.model

import com.google.gson.Gson
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * LinkZ Moments （朋友圈） M1 — pure model, crypto, wire codecs (plan v4).
 *
 * Monthly AES-256-GCM key per author; 1 ciphertext copy per post on
 * relays, tagged with a short key ID (hash). Friends fetch keys by DM;
 * author auto-grants mutual friends, silently denies everyone else.
 * Likes/comments encrypt under the commenter's monthly key, so mutual
 * visibility is cryptographic. Manifest (post IDs + hash, encrypted)
 * makes feed gaps detectable; author re-publishes missing posts.
 *
 * Lives in `model/` (wear-shared): pure Kotlin + java.security /
 * javax.crypto / Gson only, no Android APIs. Context, relays, storage
 * live in `services/MomentsManager` + `nostr/MomentsHandler`.
 */

/** Custom kind for Moments events. Distinct from group kind 1001. */
const val MOMENTS_KIND: Int = 1042

const val MOMENTS_KEY_REQUEST_PREFIX: String = "linkz-moments-key-request-v1:"
const val MOMENTS_KEY_GRANT_PREFIX: String = "linkz-moments-key-grant-v1:"
const val MOMENTS_REPUBLISH_PREFIX: String = "linkz-moments-republish-v1:"

const val MOMENTS_MAX_TEXT_CHARS: Int = 1500

enum class MomentsEventType(val wire: String) {
    POST("post"), MANIFEST("manifest"), LIKE("like"),
    COMMENT("comment"), TOMBSTONE("tombstone");

    companion object {
        fun fromWire(w: String?): MomentsEventType? = entries.firstOrNull { it.wire == w }
    }
}

data class MomentsPostPayload(
    val text: String = "",
    val createdAtMs: Long = 0
)

data class MomentsManifestPayload(
    val sequence: Long = 0,
    /** Post event IDs, newest first. Tombstoned IDs stay listed with flag. */
    val entries: List<MomentsManifestEntry> = emptyList()
) {
    fun hash(): String = Moments.manifestHash(entries)
}

data class MomentsManifestEntry(
    val postId: String = "",
    val createdAtMs: Long = 0,
    val tombstoned: Boolean = false
)

data class MomentsInteractionPayload(
    /** "like" / "comment" / "unlike" / "delete_comment" */
    val action: String = "",
    val text: String = "",
    val replyToPubkey: String = "",
    val createdAtMs: Long = 0
)

data class MomentsTombstonePayload(
    /** Target post or interaction event ID. */
    val targetId: String = "",
    val createdAtMs: Long = 0
)

data class MomentsKeyRequest(
    val keyIds: List<String> = emptyList()
)

data class MomentsKeyGrant(
    /** keyId -> base64url key bytes. */
    val keys: Map<String, String> = emptyMap()
)

data class MomentsRepublishRequest(
    val postIds: List<String> = emptyList()
)

/** Result of comparing a local post set against an author manifest. */
data class MomentsManifestDiff(
    val missingPostIds: List<String>,
    val tombstonedPostIds: List<String>,
    val complete: Boolean
)

object Moments {
    private val gson = Gson()
    private val random = SecureRandom()
    private const val PADDING_BUCKET = 256
    private const val NONCE_BYTES = 12
    private const val KEY_BYTES = 32

    fun freshKey(): ByteArray = ByteArray(KEY_BYTES).also { random.nextBytes(it) }

    /** Short key ID: first 8 hex of SHA-256(key). Identifies, never derives. */
    fun keyId(key: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(key)
            .joinToString("") { "%02x".format(it) }.take(8)

    /**
     * Seal [plaintextJson]: 4-byte length + JSON + zero padding to a
     * 256-byte bucket, AES-256-GCM, fresh nonce. Wire = base64url
     * (nonce || ciphertext). AAD binds author + type + keyId so a relay
     * cannot re-tag ciphertext under another author/type/key period.
     */
    fun seal(key: ByteArray, authorPubkey: String, type: MomentsEventType,
             plaintextJson: String): String {
        val body = plaintextJson.toByteArray(Charsets.UTF_8)
        val paddedSize = ((4 + body.size + PADDING_BUCKET - 1) / PADDING_BUCKET) * PADDING_BUCKET
        val padded = ByteArray(paddedSize)
        padded[0] = (body.size ushr 24).toByte(); padded[1] = (body.size ushr 16).toByte()
        padded[2] = (body.size ushr 8).toByte(); padded[3] = body.size.toByte()
        body.copyInto(padded, 4)
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad(authorPubkey, type, keyId(key)))
        val ct = cipher.doFinal(padded)
        return b64(nonce + ct)
    }

    /** Open sealed wire. Null on any failure — fail closed, never partial. */
    fun open(key: ByteArray, authorPubkey: String, type: MomentsEventType,
             wire: String): String? = try {
        val raw = unb64(wire) ?: return null
        if (raw.size <= NONCE_BYTES + 16) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, raw.copyOfRange(0, NONCE_BYTES)))
        cipher.updateAAD(aad(authorPubkey, type, keyId(key)))
        val padded = cipher.doFinal(raw.copyOfRange(NONCE_BYTES, raw.size))
        if (padded.size < 4) return null
        val len = ((padded[0].toInt() and 0xff) shl 24) or ((padded[1].toInt() and 0xff) shl 16) or
            ((padded[2].toInt() and 0xff) shl 8) or (padded[3].toInt() and 0xff)
        if (len < 0 || 4 + len > padded.size) return null
        String(padded, 4, len, Charsets.UTF_8)
    } catch (_: Exception) { null }

    private fun aad(author: String, type: MomentsEventType, keyId: String): ByteArray =
        "linkz-moments-v1|$author|${type.wire}|$keyId".toByteArray(Charsets.UTF_8)

    fun manifestHash(entries: List<MomentsManifestEntry>): String {
        val canonical = entries.joinToString("\n") {
            "${it.postId}|${it.createdAtMs}|${if (it.tombstoned) 1 else 0}"
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Diff local held post IDs against the author's manifest. */
    fun diffManifest(localPostIds: Set<String>,
                     manifest: MomentsManifestPayload): MomentsManifestDiff {
        val missing = manifest.entries
            .filter { !it.tombstoned && it.postId !in localPostIds }
            .map { it.postId }
        val tombstoned = manifest.entries
            .filter { it.tombstoned && it.postId in localPostIds }
            .map { it.postId }
        return MomentsManifestDiff(missing, tombstoned, missing.isEmpty())
    }

    /**
     * Key-grant authorization (plan §3.3/§6): mutual friend only, and
     * not blocked, not on 不让他看 list, not 仅聊天. Everyone else gets
     * silent deny — no reply, no UI.
     */
    fun canGrantKey(isMutualFriend: Boolean, isBlocked: Boolean,
                    hideFromThem: Boolean, chatOnly: Boolean): Boolean =
        isMutualFriend && !isBlocked && !hideFromThem && !chatOnly

    /** Block-list fingerprint: SHA-256 of the Noise public key, hex. */
    fun fingerprintHex(noiseKeyHex: String): String? {
        val clean = noiseKeyHex.trim().lowercase()
        if (clean.length != 64 || clean.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            return null
        }
        val bytes = ByteArray(32) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Is this key requester blocked? The block list is keyed by Noise
     * fingerprint (plus a Nostr-pubkey set for geohash blocks), while a
     * Moments request arrives by Nostr pubkey — so the caller supplies
     * every Noise key known for that pubkey (contacts/favorites, group
     * rosters). Any match on either set = blocked, fail closed.
     */
    fun isBlockedRequester(requesterPubkeyHex: String,
                           blockedPubkeyHexes: Set<String>,
                           blockedFingerprints: Set<String>,
                           requesterNoiseKeyHexes: Collection<String>): Boolean {
        if (requesterPubkeyHex.lowercase() in
            blockedPubkeyHexes.mapTo(HashSet()) { it.lowercase() }) return true
        val blocked = blockedFingerprints.mapTo(HashSet()) { it.lowercase() }
        return requesterNoiseKeyHexes.any { noiseHex ->
            fingerprintHex(noiseHex)?.let { it in blocked } == true
        }
    }

    /** Calendar-month key period label, e.g. "2026-12". */
    fun periodLabel(year: Int, month: Int): String = "%04d-%02d".format(year, month)

    fun encodePost(p: MomentsPostPayload): String = gson.toJson(p)
    fun decodePost(json: String): MomentsPostPayload? =
        try { gson.fromJson(json, MomentsPostPayload::class.java) } catch (_: Exception) { null }
    fun encodeManifest(p: MomentsManifestPayload): String = gson.toJson(p)
    fun decodeManifest(json: String): MomentsManifestPayload? =
        try { gson.fromJson(json, MomentsManifestPayload::class.java) } catch (_: Exception) { null }
    fun encodeInteraction(p: MomentsInteractionPayload): String = gson.toJson(p)
    fun decodeInteraction(json: String): MomentsInteractionPayload? =
        try { gson.fromJson(json, MomentsInteractionPayload::class.java) } catch (_: Exception) { null }
    fun encodeTombstone(p: MomentsTombstonePayload): String = gson.toJson(p)
    fun decodeTombstone(json: String): MomentsTombstonePayload? =
        try { gson.fromJson(json, MomentsTombstonePayload::class.java) } catch (_: Exception) { null }

    fun encodeKeyRequest(r: MomentsKeyRequest): String =
        MOMENTS_KEY_REQUEST_PREFIX + b64(gson.toJson(r).toByteArray(Charsets.UTF_8))
    fun decodeKeyRequest(content: String): MomentsKeyRequest? {
        if (!content.startsWith(MOMENTS_KEY_REQUEST_PREFIX)) return null
        val raw = unb64(content.removePrefix(MOMENTS_KEY_REQUEST_PREFIX)) ?: return null
        return try { gson.fromJson(String(raw, Charsets.UTF_8), MomentsKeyRequest::class.java) }
        catch (_: Exception) { null }
    }
    fun encodeKeyGrant(g: MomentsKeyGrant): String =
        MOMENTS_KEY_GRANT_PREFIX + b64(gson.toJson(g).toByteArray(Charsets.UTF_8))
    fun decodeKeyGrant(content: String): MomentsKeyGrant? {
        if (!content.startsWith(MOMENTS_KEY_GRANT_PREFIX)) return null
        val raw = unb64(content.removePrefix(MOMENTS_KEY_GRANT_PREFIX)) ?: return null
        return try { gson.fromJson(String(raw, Charsets.UTF_8), MomentsKeyGrant::class.java) }
        catch (_: Exception) { null }
    }
    fun encodeRepublishRequest(r: MomentsRepublishRequest): String =
        MOMENTS_REPUBLISH_PREFIX + b64(gson.toJson(r).toByteArray(Charsets.UTF_8))
    fun decodeRepublishRequest(content: String): MomentsRepublishRequest? {
        if (!content.startsWith(MOMENTS_REPUBLISH_PREFIX)) return null
        val raw = unb64(content.removePrefix(MOMENTS_REPUBLISH_PREFIX)) ?: return null
        return try { gson.fromJson(String(raw, Charsets.UTF_8), MomentsRepublishRequest::class.java) }
        catch (_: Exception) { null }
    }

    fun b64(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64(s: String): ByteArray? =
        try { Base64.getUrlDecoder().decode(s) } catch (_: Exception) { null }
}

/**
 * Simple sliding-window rate limiter for key grants / re-publish
 * requests (plan §10 proposals: grant 1/hour/requester, re-publish
 * 1/day/requester). Pure, clock injected for tests.
 */
class MomentsRateLimiter(
    private val maxPerWindow: Int,
    private val windowMs: Long
) {
    private val hits = mutableMapOf<String, MutableList<Long>>()

    @Synchronized
    fun tryAcquire(id: String, nowMs: Long): Boolean {
        val list = hits.getOrPut(id) { mutableListOf() }
        list.removeAll { nowMs - it >= windowMs }
        if (list.size >= maxPerWindow) return false
        list.add(nowMs)
        return true
    }
}
