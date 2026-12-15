package com.bitchat.android.services

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.model.GROUP_ICON_MAX_JPEG_BYTES
import com.bitchat.android.model.GROUP_ICON_TARGET_JPEG_BYTES
import com.bitchat.android.model.GROUP_PROTOCOL_VERSION
import com.bitchat.android.model.GroupChat
import com.bitchat.android.model.GroupControlEvent
import com.bitchat.android.model.GroupIconCodec
import com.bitchat.android.model.GroupIconPayload
import com.bitchat.android.model.GroupLifecycle
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.model.groupIconInputHash
import com.bitchat.android.model.nextGroupIconVersion
import com.bitchat.android.model.shouldAcceptGroupIcon
import com.bitchat.android.ui.DataManager
import com.bitchat.android.ui.linkz.groupIconGridRows
import com.bitchat.android.ui.linkz.linkzAvatarColor
import com.bitchat.android.ui.linkz.selectGroupIconMembers
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owner-rendered group icon (his decision, 2026-12-15): the owner
 * renders the WeChat composite grid into one small JPEG and broadcasts
 * it as a hidden signed control event ([GroupControlEvent.ACTION_ICON])
 * whenever the render inputs change — creation, membership change, a
 * member photo/nickname update landing on the owner's phone, or the
 * owner's own photo/nickname change. Members store the newest icon and
 * display it in the Chats list; the locally composited grid remains the
 * fallback until an owner icon arrives (old group, owner offline).
 *
 * Why owner-rendered: local compositing shows a letter tile for any
 * member whose photo this phone never cached (Dave's phone had no
 * Anon photo — they are not contacts). The owner is contacts with
 * everyone by construction, so the owner's rendering is complete, and
 * one broadcast makes it identical everywhere. The icon travels
 * encrypted under the group key like every control event; receivers
 * accept it only from the roster owner (see GroupMessageHandler).
 *
 * Send discipline: checks are debounced per group and gated on an
 * input hash (tile order + names + photo hashes) persisted with the
 * last sent version, so profile-sync bursts coalesce and unchanged
 * inputs never re-send. A failed post does not persist the hash, so
 * the next trigger retries. Sent means the post call succeeded, not a
 * relay OK — same honesty rule as group messages; a member offline
 * past the 48h relay lookback heals on the next icon update, and the
 * local composite covers the gap meanwhile.
 */
class GroupIconManager private constructor(
    private val appContext: Context
) {
    companion object {
        private const val TAG = "GroupIcon"

        /** Rendered icon edge. Displayed at 48dp, so 192px is 4x — crisp on xxhdpi+. */
        private const val ICON_PX = 192

        /** Coalesce window for trigger bursts (photo sync landing member by member). */
        private const val DEBOUNCE_MS = 2_500L

        @Volatile
        private var INSTANCE: GroupIconManager? = null

        fun getInstance(context: Context): GroupIconManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: GroupIconManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val dataManager = DataManager(appContext)
    private val keyManager = GroupKeyManager.getInstance(appContext)
    private val encryptionService = EncryptionService(appContext)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _groupIcons = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())

    /** Stored owner icon per groupId, for the Chats list. Absent = local composite fallback. */
    val groupIcons: StateFlow<Map<String, ImageBitmap>> = _groupIcons.asStateFlow()

    private val pendingChecks = ConcurrentHashMap<String, Job>()

    init {
        scope.launch {
            val loaded = mutableMapOf<String, ImageBitmap>()
            for (groupId in dataManager.listGroupIconGroupIds()) {
                dataManager.loadGroupIconBitmap(groupId)?.let { loaded[groupId] = it.asImageBitmap() }
            }
            if (loaded.isNotEmpty()) _groupIcons.value = loaded
        }
    }

    // MARK: - Owner side: trigger checks

    /**
     * Schedule an icon check for [groupId] (owner only; no-op otherwise).
     * Safe to call on every plausible trigger — debounce plus the input
     * hash make redundant checks free.
     */
    fun scheduleIconCheck(groupId: String) {
        pendingChecks.remove(groupId)?.cancel()
        pendingChecks[groupId] = scope.launch {
            delay(DEBOUNCE_MS)
            runCatching { checkAndSendIcon(groupId) }
                .onFailure { Log.w(TAG, "icon check failed for ${groupId.take(16)}…: ${it.message}") }
        }
    }

    /** Schedule a check for every group this device owns (startup, profile updates). */
    fun scheduleAllOwnedIconChecks() {
        val ownNoise = keyManager.ownNoiseKeyHex() ?: return
        for ((groupId, record) in keyManager.groupRecordsFlow.value) {
            if (record.ownerNoiseKeyHex.equals(ownNoise, ignoreCase = true)) {
                scheduleIconCheck(groupId)
            }
        }
    }

    /**
     * Render and broadcast the icon when this device owns [groupId] and
     * the inputs changed since the last successful send. Returns true
     * when an icon was posted.
     */
    internal fun checkAndSendIcon(groupId: String): Boolean {
        val record = keyManager.getRecord(groupId) ?: return false
        val ownNoise = keyManager.ownNoiseKeyHex() ?: return false
        if (!record.ownerNoiseKeyHex.equals(ownNoise, ignoreCase = true)) return false
        if (record.lifecycleStatus != GroupLifecycle.ACTIVE) return false

        val tiles = buildTiles(record, ownNoise)
        if (tiles.isEmpty()) return false
        val inputHash = groupIconInputHash(tiles.map { it.inputKey }) ?: return false
        val stored = dataManager.loadGroupIconRecord(groupId)
        if (stored != null && stored.inputHash == inputHash &&
            dataManager.loadGroupIconBitmap(groupId) != null
        ) {
            return false
        }

        val jpeg = renderIconJpeg(tiles) ?: run {
            Log.w(TAG, "icon render failed for ${groupId.take(16)}…")
            return false
        }
        val version = nextGroupIconVersion(
            lastSentVersion = stored?.version ?: 0L,
            nowEpochSeconds = System.currentTimeMillis() / 1000
        )
        val keyVersion = keyManager.retainedKeyVersions(groupId).maxOrNull() ?: run {
            Log.w(TAG, "icon send: no key for ${groupId.take(16)}…")
            return false
        }
        val rosterHash = GroupChat.computeRosterHash(record, 1, keyVersion) ?: return false
        val payload = GroupIconPayload(
            iconVersion = version,
            inputHash = inputHash,
            jpegBase64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        )
        val event = GroupControlEvent(
            action = GroupControlEvent.ACTION_ICON,
            groupId = groupId,
            ownerEpoch = 1,
            ownerIdentity = ownNoise,
            rosterRevision = record.rosterRevision,
            controlSequence = record.controlSequence,
            previousRosterHash = rosterHash,
            resultingRosterHash = rosterHash,
            currentKeyVersion = keyVersion,
            protocolVersion = GROUP_PROTOCOL_VERSION,
            deltaJson = GroupIconCodec.encode(payload)
        ).withSignature { data -> encryptionService.signData(data) } ?: run {
            Log.w(TAG, "icon send: signing failed for ${groupId.take(16)}…")
            return false
        }
        val sender = GroupMessageSender.getInstance(appContext as Application)
        if (!sender.postControlEvent(event)) {
            // Hash not persisted: the next trigger retries the same icon.
            Log.w(TAG, "icon send: post failed for ${groupId.take(16)}… v$version")
            return false
        }
        // Display our own rendering from the same store members use.
        if (dataManager.saveGroupIcon(groupId, version, inputHash, jpeg)) {
            publishIcon(groupId, jpeg)
        }
        Log.d(TAG, "icon sent: ${groupId.take(16)}… v$version ${jpeg.size} bytes, ${tiles.size} tiles")
        return true
    }

    // MARK: - Member side: accept

    /**
     * Store an owner icon the handler has authenticated (owner sender +
     * Ed25519 signature + group-key decrypt). Newer version wins;
     * stale/duplicate/malformed drops. Returns true when stored.
     */
    fun acceptIcon(groupId: String, payload: GroupIconPayload): Boolean {
        val jpeg = payload.jpegBytesOrNull() ?: return false
        val stored = dataManager.loadGroupIconRecord(groupId)
        if (!shouldAcceptGroupIcon(stored?.version ?: 0L, payload.iconVersion)) {
            Log.d(TAG, "icon ignored: ${groupId.take(16)}… v${payload.iconVersion} not newer than ${stored?.version ?: 0L}")
            return false
        }
        // Full decode validation before anything is stored or shown:
        // a truncated/non-image payload must never replace a good icon.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
            bounds.outWidth > 512 || bounds.outHeight > 512
        ) {
            Log.w(TAG, "icon dropped: ${groupId.take(16)}… undecodable or oversized image")
            return false
        }
        if (!dataManager.saveGroupIcon(groupId, payload.iconVersion, payload.inputHash, jpeg)) {
            return false
        }
        publishIcon(groupId, jpeg)
        Log.d(TAG, "icon stored: ${groupId.take(16)}… v${payload.iconVersion} ${jpeg.size} bytes")
        return true
    }

    private fun publishIcon(groupId: String, jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        _groupIcons.value = _groupIcons.value + (groupId to bitmap.asImageBitmap())
    }

    // MARK: - Rendering

    /** One tile's render inputs. [inputKey] commits to everything visible. */
    private data class IconTileInput(
        val name: String,
        val colorKey: String,
        val photo: Bitmap?,
        val inputKey: String
    )

    /**
     * Tiles in icon order with the same name/photo resolution the local
     * composite uses (buildGroupIconTiles), sourced from disk instead of
     * UI flows: own nickname/photo for self; cached profile nickname +
     * photo for members, roster nickname as the name fallback.
     */
    private fun buildTiles(record: GroupRecord, ownNoise: String): List<IconTileInput> =
        selectGroupIconMembers(record.members).map { member ->
            val isSelf = member.noiseKeyHex.equals(ownNoise, ignoreCase = true)
            val peerId = ContactIdentityResolver.peerIdForNoiseKeyHex(member.noiseKeyHex)
            @Suppress("SENSELESS_COMPARISON")
            val rosterNickname = member.nickname?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
            val name: String
            val photo: Bitmap?
            val photoHash: String
            if (isSelf) {
                name = dataManager.loadNickname().takeIf { it.isNotBlank() }
                    ?: rosterNickname ?: member.noiseKeyHex.take(8)
                photo = dataManager.loadAvatarBitmap()
                photoHash = dataManager.getProfilePhotoHashHex() ?: "none"
            } else {
                val profile = peerId?.let { dataManager.loadPeerProfile(it) }
                name = profile?.nickname?.takeIf { it.isNotBlank() }
                    ?: rosterNickname ?: member.noiseKeyHex.take(8)
                photo = peerId?.let { dataManager.loadPeerPhotoBitmap(it) }
                // Hash the actual cached bytes when present so the input
                // hash tracks the rendering even if the profile record's
                // hash field is missing or stale.
                val photoBytes = peerId?.let { dataManager.getProfilePhotoBytesForPeer(it) }
                photoHash = when {
                    photoBytes != null -> GroupChat.sha256Hex(photoBytes) ?: "unhashed"
                    else -> profile?.photoHashHex ?: "none"
                }
            }
            IconTileInput(
                name = name,
                colorKey = peerId ?: member.noiseKeyHex,
                photo = photo,
                inputKey = listOf(
                    member.seq.toString(),
                    member.noiseKeyHex.lowercase(),
                    name,
                    photoHash
                ).joinToString("|")
            )
        }

    /**
     * Draw the grid exactly as LinkzGroupIcon lays it out (48dp space:
     * 2dp padding, 2dp gaps, short rows centered, light grey ground,
     * initial on the member color at 16% alpha) and JPEG-encode it,
     * stepping size/quality down until it fits the transport target.
     * A 192px photo grid at quality 80 lands around 8–20 KB; the steps
     * below keep even noisy photos inside one broadcast event.
     */
    private fun renderIconJpeg(tiles: List<IconTileInput>): ByteArray? {
        val attempts = listOf(ICON_PX to 80, ICON_PX to 65, 160 to 65, 128 to 60)
        var smallest: ByteArray? = null
        for ((px, quality) in attempts) {
            val bitmap = drawIconBitmap(tiles, px)
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            bitmap.recycle()
            if (!ok) continue
            val bytes = out.toByteArray()
            if (smallest == null || bytes.size < smallest.size) smallest = bytes
            if (bytes.size <= GROUP_ICON_TARGET_JPEG_BYTES) return bytes
        }
        return smallest?.takeIf { it.size <= GROUP_ICON_MAX_JPEG_BYTES }
    }

    private fun drawIconBitmap(tiles: List<IconTileInput>, px: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // WeChat grey ground; the Chats row clips the outer corners.
        canvas.drawColor(android.graphics.Color.rgb(0xED, 0xED, 0xED))
        val rows = groupIconGridRows(tiles.size)
        val base = rows.maxOrNull() ?: 1
        val scale = px / 48f
        val padding = 2f * scale
        val gap = 2f * scale
        val tile = (px - padding * 2 - gap * (base - 1)) / base
        val gridHeight = tile * rows.size + gap * (rows.size - 1)
        var y = (px - gridHeight) / 2f
        var index = 0
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        for (rowCount in rows) {
            val rowWidth = tile * rowCount + gap * (rowCount - 1)
            var x = (px - rowWidth) / 2f
            repeat(rowCount) {
                val tileInput = tiles[index++]
                val rect = RectF(x, y, x + tile, y + tile)
                val color = linkzAvatarColor(tileInput.colorKey).toArgb()
                val photo = tileInput.photo
                if (photo != null) {
                    canvas.save()
                    canvas.clipRect(rect)
                    // Center-crop the photo to the square tile.
                    val side = minOf(photo.width, photo.height)
                    val src = Rect(
                        (photo.width - side) / 2,
                        (photo.height - side) / 2,
                        (photo.width + side) / 2,
                        (photo.height + side) / 2
                    )
                    canvas.drawBitmap(photo, src, rect, paint)
                    canvas.restore()
                } else {
                    paint.color = android.graphics.Color.argb(
                        (0.16f * 255).toInt(),
                        android.graphics.Color.red(color),
                        android.graphics.Color.green(color),
                        android.graphics.Color.blue(color)
                    )
                    canvas.drawRect(rect, paint)
                    val initial = tileInput.name.trim().firstOrNull()?.uppercase() ?: "#"
                    textPaint.color = color
                    textPaint.textSize = tile * 0.55f
                    val baseline = y + tile / 2f -
                        (textPaint.descent() + textPaint.ascent()) / 2f
                    canvas.drawText(initial, x + tile / 2f, baseline, textPaint)
                }
                x += tile + gap
            }
            y += tile + gap
        }
        return bitmap
    }
}
