package com.bitchat.android.model

import com.google.gson.Gson
import java.util.Base64

/**
 * Owner-rendered group icon (his decision, 2026-12-15): the owner renders
 * the WeChat-style composite grid (first 9 active members by join order)
 * into one small JPEG and broadcasts it as a hidden group control event
 * ([GroupControlEvent.ACTION_ICON]) whenever the inputs change. Every
 * member displays the owner's rendering, so the icon is identical on
 * every phone even when a member has not cached another member's profile
 * photo — the failure mode of each phone compositing locally.
 *
 * This file is the pure payload/acceptance logic. It lives in `model/`
 * (wear-shared), so it stays wear-safe: pure Kotlin + Gson + java.util.
 * Rendering, storage, and transport live in `services/GroupIconManager`;
 * authentication (owner-only sender, Ed25519 signature) lives in
 * `nostr/GroupMessageHandler`.
 */

/**
 * Hard cap on the rendered icon JPEG. The icon rides one encrypted
 * kind-1001 broadcast: JPEG → base64 in the control-event JSON (×4/3) →
 * AES-GCM envelope → base64 event content (×4/3), so a 24 KiB JPEG is a
 * ~43 KiB event — inside common relay event-size limits with headroom,
 * no chunking needed. The renderer re-encodes smaller until it fits
 * [GROUP_ICON_TARGET_JPEG_BYTES]; anything over this cap is dropped
 * fail-closed on receipt.
 */
const val GROUP_ICON_MAX_JPEG_BYTES: Int = 32 * 1024

/** Renderer target: first encode at or under this size wins. */
const val GROUP_ICON_TARGET_JPEG_BYTES: Int = 24 * 1024

/**
 * The icon delta carried in [GroupControlEvent.deltaJson] for
 * [GroupControlEvent.ACTION_ICON]. [iconVersion] is monotonic per group
 * (see [nextGroupIconVersion]); [inputHash] is the owner's hash of the
 * render inputs (member order + names + photo hashes), persisted by the
 * owner so unchanged inputs never re-send. [jpegBase64] is standard
 * base64 of the rendered square JPEG.
 */
data class GroupIconPayload(
    val iconVersion: Long,
    val inputHash: String,
    val jpegBase64: String
) {
    /** Decoded JPEG bytes, or null when malformed or over the cap. Fail closed. */
    fun jpegBytesOrNull(): ByteArray? {
        if (iconVersion <= 0L) return null
        if (inputHash.length != 64 || !inputHash.all { it in '0'..'9' || it in 'a'..'f' }) return null
        // Bound the base64 length before decoding so a hostile payload
        // cannot make the receiver allocate unbounded memory.
        if (jpegBase64.length > (GROUP_ICON_MAX_JPEG_BYTES * 4 / 3) + 8) return null
        val bytes = try {
            Base64.getDecoder().decode(jpegBase64)
        } catch (_: Exception) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > GROUP_ICON_MAX_JPEG_BYTES) return null
        // JPEG SOI marker; full decode validation happens in the manager.
        if (bytes.size < 3 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
        return bytes
    }
}

object GroupIconCodec {
    private val gson = Gson()

    fun encode(payload: GroupIconPayload): String = gson.toJson(payload)

    /** Decode an icon delta. Malformed JSON or invalid fields yield null. */
    fun decode(json: String?): GroupIconPayload? {
        if (json.isNullOrBlank()) return null
        return try {
            gson.fromJson(json, GroupIconPayload::class.java)
                ?.takeIf { it.jpegBytesOrNull() != null }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Next icon version for the owner to send. Versions are epoch seconds,
 * floored at `lastSent + 1`: monotonic on one device even for two sends
 * in the same second, and a reinstalled owner (persisted counter lost)
 * still produces versions newer than anything members stored, instead
 * of restarting at 1 and being ignored as stale forever.
 */
fun nextGroupIconVersion(lastSentVersion: Long, nowEpochSeconds: Long): Long =
    maxOf(lastSentVersion + 1, nowEpochSeconds)

/**
 * Member-side acceptance: strictly newer wins. Equal (duplicate echo,
 * relay replay) and older (stale catch-up after a newer icon) are
 * ignored, so the displayed icon never rolls back.
 */
fun shouldAcceptGroupIcon(storedVersion: Long, incomingVersion: Long): Boolean =
    incomingVersion > storedVersion && incomingVersion > 0L

/**
 * Hash of the render inputs, in tile order. [tileInputs] is one string
 * per tile committing to everything that changes the rendering: member
 * identity, display name/initial, and photo hash (or its absence). Any
 * membership, rename, or photo change changes the hash; identical
 * inputs hash identically, so the owner can skip re-sending.
 */
fun groupIconInputHash(tileInputs: List<String>): String? =
    GroupChat.sha256Hex(
        GroupChat.canonicalBytes(
            "LinkZ-Group-Icon-Input-v1",
            tileInputs.size.toString(),
            *tileInputs.toTypedArray()
        )
    )
