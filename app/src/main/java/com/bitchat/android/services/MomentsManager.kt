package com.bitchat.android.services

import android.content.Context
import android.util.Log
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.model.MOMENTS_KIND
import com.bitchat.android.model.MOMENTS_MAX_TEXT_CHARS
import com.bitchat.android.model.Moments
import com.bitchat.android.model.MomentsEventType
import com.bitchat.android.model.MomentsInteractionPayload
import com.bitchat.android.model.MomentsKeyGrant
import com.bitchat.android.model.MomentsKeyRequest
import com.bitchat.android.model.MomentsManifestEntry
import com.bitchat.android.model.MomentsManifestPayload
import com.bitchat.android.model.MomentsPostPayload
import com.bitchat.android.model.MomentsRateLimiter
import com.bitchat.android.model.MomentsRepublishRequest
import com.bitchat.android.model.MomentsTombstonePayload
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.nostr.NostrTransport
import com.google.gson.Gson

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Calendar

/** One timeline row: a post plus its decryptable interactions. */
data class MomentsFeedItem(
    val postId: String,
    val authorPubkey: String,
    val createdAtMs: Long,
    val text: String?,               // null = locked (no key yet)
    val keyId: String,
    val likes: List<String>,         // liker pubkeys (decryptable only)
    val comments: List<MomentsComment>,
    val mine: Boolean
)

data class MomentsComment(
    val id: String, val authorPubkey: String, val text: String,
    val replyToPubkey: String, val createdAtMs: Long
)

/**
 * Moments M1 manager (plan v4): monthly key lifecycle, post/interaction
 * publish + cache, manifest publish/diff/re-publish, DM key request
 * auto-grant. All state in secure store JSON (keys + plaintext cache).
 * Fail closed: unknown author, bad signature, undecryptable interaction
 * are dropped or locked, never rendered as content.
 */
class MomentsManager private constructor(private val appContext: Context) {
    companion object {
        private const val TAG = "Moments"
        private const val STORE_KEY = "moments_state_v1"
        @Volatile private var INSTANCE: MomentsManager? = null
        fun getInstance(context: Context): MomentsManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: MomentsManager(context.applicationContext).also { INSTANCE = it }
            }
    }

    private val gson = Gson()
    private val store = SecureIdentityStateManager(appContext)
    private val lock = Any()
    private val grantLimiter = MomentsRateLimiter(4, 3600_000)
    private val republishLimiter = MomentsRateLimiter(4, 86_400_000)
    private val requestLimiter = MomentsRateLimiter(1, 300_000)

    private data class CachedEvent(
        val id: String = "", val author: String = "", val type: String = "",
        val keyId: String = "", val targetId: String = "",
        val createdAtMs: Long = 0, val content: String = "",
        val eventJson: String = "", var tombstoned: Boolean = false
    )

    private data class State(
        var ownKeys: MutableMap<String, String> = mutableMapOf(), // keyId -> b64
        var currentKeyId: String = "",
        var currentPeriod: String = "",
        var friendKeys: MutableMap<String, MutableMap<String, String>> = mutableMapOf(),
        var events: MutableList<CachedEvent> = mutableListOf(),
        var hideFrom: MutableSet<String> = mutableSetOf(),   // 不让他看
        var dontSee: MutableSet<String> = mutableSetOf(),    // 不看他
        var chatOnly: MutableSet<String> = mutableSetOf(),   // 仅聊天
        var manifestSeq: Long = 0,
        var lastOpenedMs: Long = 0,
        var lastRepublishMs: Long = 0
    )

    private var state: State = load()
    private val _feed = MutableStateFlow<List<MomentsFeedItem>>(emptyList())
    val feed: StateFlow<List<MomentsFeedItem>> = _feed
    private val _hasUnread = MutableStateFlow(false)
    val hasUnread: StateFlow<Boolean> = _hasUnread

    private fun load(): State = try {
        store.getSecureValue(STORE_KEY)?.let {
            gson.fromJson(it, State::class.java)
        } ?: State()
    } catch (_: Exception) { State() }

    private fun save() {
        try { store.storeSecureValue(STORE_KEY, gson.toJson(state)) }
        catch (e: Exception) { Log.w(TAG, "save failed: ${e.message}") }
    }

    fun ownPubkey(): String? =
        NostrIdentityBridge.getCurrentNostrIdentity(appContext)?.publicKeyHex

    /** Mutual-friend pubkey hexes (+ self) — subscription authors. */
    fun friendPubkeys(): List<String> {
        val friends = FavoritesPersistenceService.shared.getMutualFavorites()
            .mapNotNull { it.peerNostrPublicKey?.let { npub ->
                ContactIdentityResolver.nostrPubkeyHex(npub) } }
        return (friends + listOfNotNull(ownPubkey())).distinct()
    }

    private fun isMutualFriend(pubkeyHex: String): Boolean =
        FavoritesPersistenceService.shared.getMutualFavorites().any {
            it.peerNostrPublicKey?.let { npub ->
                ContactIdentityResolver.nostrPubkeyHex(npub) } == pubkeyHex
        }

    private fun favoriteFor(pubkeyHex: String) =
        FavoritesPersistenceService.shared.getMutualFavorites().firstOrNull {
            it.peerNostrPublicKey?.let { npub ->
                ContactIdentityResolver.nostrPubkeyHex(npub) } == pubkeyHex
        }

    // ---- key lifecycle ----

    /** Current monthly key, rotating on calendar-month change. */
    private fun currentKey(): ByteArray = synchronized(lock) {
        val cal = Calendar.getInstance()
        val period = Moments.periodLabel(
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
        if (state.currentPeriod != period || state.currentKeyId.isEmpty()) {
            rotateLocked(period)
        }
        Moments.unb64(state.ownKeys[state.currentKeyId] ?: "") ?: run {
            rotateLocked(period)
            Moments.unb64(state.ownKeys[state.currentKeyId]!!)!!
        }
    }

    private fun rotateLocked(period: String) {
        val key = Moments.freshKey()
        state.currentKeyId = Moments.keyId(key)
        state.currentPeriod = period
        state.ownKeys[state.currentKeyId] = Moments.b64(key)
        save()
        Log.i(TAG, "key rotated, period $period id ${state.currentKeyId}")
    }

    /** Instant rotate: block / settings change / 不让他看 (decided). */
    fun rotateNow(reason: String) {
        synchronized(lock) { rotateLocked(state.currentPeriod) }
        Log.i(TAG, "instant rotate: $reason")
        publishManifest()
    }

    fun setHideFrom(pubkeyHex: String, hide: Boolean) {
        synchronized(lock) {
            if (hide) state.hideFrom.add(pubkeyHex) else state.hideFrom.remove(pubkeyHex)
            save()
        }
        if (hide) rotateNow("hide-from")
    }

    fun setDontSee(pubkeyHex: String, hide: Boolean) {
        synchronized(lock) {
            if (hide) state.dontSee.add(pubkeyHex) else state.dontSee.remove(pubkeyHex)
            save()
        }
        refreshFeed()
    }

    fun setChatOnly(pubkeyHex: String, chatOnly: Boolean) {
        synchronized(lock) {
            if (chatOnly) state.chatOnly.add(pubkeyHex) else state.chatOnly.remove(pubkeyHex)
            save()
        }
        if (chatOnly) rotateNow("chat-only")
    }

    fun isHideFrom(p: String) = synchronized(lock) { p in state.hideFrom }
    fun isDontSee(p: String) = synchronized(lock) { p in state.dontSee }
    fun isChatOnly(p: String) = synchronized(lock) { p in state.chatOnly }

    // ---- publish ----

    private fun publish(type: MomentsEventType, plaintextJson: String,
                        targetId: String = ""): NostrEvent? {
        val identity = NostrIdentityBridge.getCurrentNostrIdentity(appContext)
            ?: return null
        val key = currentKey()
        val tags = mutableListOf(
            listOf("t", "linkz-moments"),
            listOf("d", type.wire),
            listOf("k", Moments.keyId(key))
        )
        if (targetId.isNotEmpty()) tags.add(listOf("e", targetId))
        val event = NostrEvent(
            pubkey = identity.publicKeyHex,
            createdAt = (System.currentTimeMillis() / 1000).toInt(),
            kind = MOMENTS_KIND, tags = tags,
            content = Moments.seal(key, identity.publicKeyHex, type, plaintextJson)
        ).sign(identity.privateKeyHex)
        cacheEvent(event, type, Moments.keyId(key), targetId)
        NostrRelayManager.getInstance(appContext as android.app.Application)
            .sendEvent(event)
        return event
    }

    fun postText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > MOMENTS_MAX_TEXT_CHARS) return false
        val event = publish(MomentsEventType.POST, Moments.encodePost(
            MomentsPostPayload(trimmed, System.currentTimeMillis()))) ?: return false
        Log.i(TAG, "posted ${event.id.take(8)}")
        publishManifest()
        refreshFeed()
        return true
    }

    fun like(postId: String, postAuthor: String) {
        publish(MomentsEventType.LIKE, Moments.encodeInteraction(
            MomentsInteractionPayload("like", "", "", System.currentTimeMillis())), postId)
        refreshFeed()
    }

    fun comment(postId: String, text: String, replyToPubkey: String = "") {
        if (text.isBlank()) return
        publish(MomentsEventType.COMMENT, Moments.encodeInteraction(
            MomentsInteractionPayload("comment", text.trim(), replyToPubkey,
                System.currentTimeMillis())), postId)
        refreshFeed()
    }

    /** Delete own post: tombstone + manifest update (decided). */
    fun deletePost(postId: String) {
        publish(MomentsEventType.TOMBSTONE, Moments.encodeTombstone(
            MomentsTombstonePayload(postId, System.currentTimeMillis())), postId)
        synchronized(lock) {
            state.events.firstOrNull { it.id == postId }?.tombstoned = true
            save()
        }
        publishManifest()
        refreshFeed()
    }

    fun publishManifest() {
        val own = ownPubkey() ?: return
        val entries = synchronized(lock) {
            state.events.filter { it.author == own && it.type == "post" }
                .sortedByDescending { it.createdAtMs }
                .map { MomentsManifestEntry(it.id, it.createdAtMs, it.tombstoned) }
        }
        val seq = synchronized(lock) { ++state.manifestSeq; save(); state.manifestSeq }
        publish(MomentsEventType.MANIFEST, Moments.encodeManifest(
            MomentsManifestPayload(seq, entries)))
    }

    /** Re-send own recent events + manifest so relay copies survive pruning. */
    fun republishRecentIfDue() {
        val now = System.currentTimeMillis()
        val due = synchronized(lock) { now - state.lastRepublishMs > 86_400_000 }
        if (!due) return
        val own = ownPubkey() ?: return
        val cutoff = now - 60L * 86_400_000
        val events = synchronized(lock) {
            state.events.filter { it.author == own && it.createdAtMs >= cutoff &&
                !it.tombstoned && it.eventJson.isNotEmpty() }
        }
        events.forEach { cached ->
            NostrEvent.fromJsonString(cached.eventJson)?.let {
                NostrRelayManager.getInstance(appContext as android.app.Application)
                    .sendEvent(it)
            }
        }
        synchronized(lock) { state.lastRepublishMs = now; save() }
        Log.i(TAG, "re-published ${events.size} own events")
    }

    // ---- receive ----

    private fun cacheEvent(event: NostrEvent, type: MomentsEventType,
                           keyId: String, targetId: String) {
        synchronized(lock) {
            if (state.events.any { it.id == event.id }) return
            state.events.add(CachedEvent(
                id = event.id, author = event.pubkey, type = type.wire,
                keyId = keyId, targetId = targetId,
                createdAtMs = event.createdAt * 1000L, content = event.content,
                eventJson = gson.toJson(event)))
            save()
        }
    }

    /** Incoming kind-1042 event. Signature + friend author required. */
    fun onEvent(event: NostrEvent) {
        if (event.kind != MOMENTS_KIND) return
        if (!event.isValidSignature()) {
            Log.w(TAG, "drop: bad signature ${event.id.take(8)}"); return
        }
        val own = ownPubkey()
        if (event.pubkey != own && !isMutualFriend(event.pubkey)) {
            Log.d(TAG, "drop: non-friend author"); return
        }
        val type = MomentsEventType.fromWire(
            event.tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1)) ?: return
        val keyId = event.tags.firstOrNull { it.firstOrNull() == "k" }
            ?.getOrNull(1) ?: return
        val targetId = event.tags.firstOrNull { it.firstOrNull() == "e" }
            ?.getOrNull(1) ?: ""
        val isNew = synchronized(lock) { state.events.none { it.id == event.id } }
        cacheEvent(event, type, keyId, targetId)
        if (type == MomentsEventType.TOMBSTONE) applyTombstone(event)
        if (type == MomentsEventType.MANIFEST && event.pubkey != own) {
            checkManifest(event, keyId)
        }
        if (isNew && event.pubkey != own) {
            val opened = synchronized(lock) { state.lastOpenedMs }
            if (event.createdAt * 1000L > opened) _hasUnread.value = true
        }
        refreshFeed()
    }

    private fun keyFor(author: String, keyId: String): ByteArray? = synchronized(lock) {
        if (author == ownPubkey()) {
            state.ownKeys[keyId]?.let { Moments.unb64(it) }
        } else {
            state.friendKeys[author]?.get(keyId)?.let { Moments.unb64(it) }
        }
    }

    private fun applyTombstone(event: NostrEvent) {
        val key = keyFor(event.pubkey,
            event.tags.firstOrNull { it.firstOrNull() == "k" }?.getOrNull(1) ?: "")
            ?: return
        val json = Moments.open(key, event.pubkey, MomentsEventType.TOMBSTONE,
            event.content) ?: return
        val payload = Moments.decodeTombstone(json) ?: return
        synchronized(lock) {
            // Only the target's own author may tombstone it.
            state.events.firstOrNull {
                it.id == payload.targetId && it.author == event.pubkey
            }?.tombstoned = true
            save()
        }
    }

    private fun checkManifest(event: NostrEvent, keyId: String) {
        val key = keyFor(event.pubkey, keyId)
        if (key == null) { requestKey(event.pubkey, listOf(keyId)); return }
        val json = Moments.open(key, event.pubkey, MomentsEventType.MANIFEST,
            event.content) ?: return
        val manifest = Moments.decodeManifest(json) ?: return
        val local = synchronized(lock) {
            state.events.filter { it.author == event.pubkey && it.type == "post" }
                .map { it.id }.toSet()
        }
        val diff = Moments.diffManifest(local, manifest)
        if (diff.tombstonedPostIds.isNotEmpty()) {
            synchronized(lock) {
                state.events.filter { it.id in diff.tombstonedPostIds }
                    .forEach { it.tombstoned = true }
                save()
            }
        }
        if (!diff.complete) {
            Log.i(TAG, "manifest diff: ${diff.missingPostIds.size} missing from " +
                event.pubkey.take(8))
            requestRepublish(event.pubkey, diff.missingPostIds)
        }
    }

    // ---- DM key request / grant / re-publish ----

    private fun sendDm(pubkeyHex: String, content: String): Boolean {
        val favorite = favoriteFor(pubkeyHex) ?: return false
        val noiseHex = ContactIdentityResolver.noiseKeyHex(favorite.peerNoisePublicKey)
        val ownNoise = GroupKeyManager.getInstance(appContext).ownNoiseKeyHex()
        return NostrTransport.getInstance(appContext)
            .sendGroupDm(content, pubkeyHex, noiseHex, ownNoise)
    }

    fun requestKey(authorPubkey: String, keyIds: List<String>) {
        if (authorPubkey == ownPubkey()) return
        if (!requestLimiter.tryAcquire(authorPubkey, System.currentTimeMillis())) return
        Log.i(TAG, "requesting key ${keyIds.firstOrNull()} from ${authorPubkey.take(8)}")
        sendDm(authorPubkey, Moments.encodeKeyRequest(MomentsKeyRequest(keyIds)))
    }

    fun requestRepublish(authorPubkey: String, postIds: List<String>) {
        if (!requestLimiter.tryAcquire("repub:$authorPubkey",
                System.currentTimeMillis())) return
        sendDm(authorPubkey, Moments.encodeRepublishRequest(
            MomentsRepublishRequest(postIds.take(100))))
    }

    /** DM consumer: returns true when content was a Moments DM (never rendered). */
    fun tryConsumeDm(senderPubkey: String, content: String): Boolean {
        Moments.decodeKeyRequest(content)?.let { req ->
            handleKeyRequest(senderPubkey, req); return true
        }
        Moments.decodeKeyGrant(content)?.let { grant ->
            handleKeyGrant(senderPubkey, grant); return true
        }
        Moments.decodeRepublishRequest(content)?.let { req ->
            handleRepublishRequest(senderPubkey, req); return true
        }
        return false
    }

    /**
     * Block check for a requester known only by Nostr pubkey: geohash
     * block set is pubkey-keyed; the main block list is Noise-fingerprint
     * keyed, so resolve the requester's Noise keys from contacts and
     * group rosters. A blocked mutual favorite must not be granted the
     * new key after rotation. Any lookup failure = not blocked here,
     * but mutual-friend + hide/chat-only checks still apply.
     */
    private fun isBlocked(requester: String): Boolean = try {
        val dataManager = com.bitchat.android.ui.DataManager(appContext).apply {
            loadBlockedUsers(); loadGeohashBlockedUsers()
        }
        val noiseKeys = mutableListOf<String>()
        FavoritesPersistenceService.shared.getAllRelationships()
            .filter { it.peerNostrPublicKey?.let { npub ->
                ContactIdentityResolver.nostrPubkeyHex(npub) } == requester }
            .forEach { noiseKeys.add(ContactIdentityResolver.noiseKeyHex(it.peerNoisePublicKey)) }
        GroupKeyManager.getInstance(appContext).groupRecordsFlow.value.values
            .forEach { record ->
                record.members.filter { it.nostrPubkeyHex.equals(requester, true) }
                    .forEach { noiseKeys.add(it.noiseKeyHex) }
            }
        Moments.isBlockedRequester(
            requester, dataManager.geohashBlockedUsers,
            dataManager.blockedUsers, noiseKeys)
    } catch (e: Exception) {
        Log.w(TAG, "block check failed: ${e.message}"); false
    }

    private fun authorized(requester: String): Boolean = synchronized(lock) {
        Moments.canGrantKey(
            isMutualFriend = isMutualFriend(requester),
            isBlocked = isBlocked(requester),
            hideFromThem = requester in state.hideFrom,
            chatOnly = requester in state.chatOnly)
    }

    private fun handleKeyRequest(requester: String, req: MomentsKeyRequest) {
        if (!authorized(requester)) {
            Log.i(TAG, "key request silently denied ${requester.take(8)}"); return
        }
        if (!grantLimiter.tryAcquire(requester, System.currentTimeMillis())) {
            Log.i(TAG, "key grant rate-limited ${requester.take(8)}"); return
        }
        val keys = synchronized(lock) {
            req.keyIds.mapNotNull { id -> state.ownKeys[id]?.let { id to it } }.toMap()
        }
        if (keys.isEmpty()) return
        Log.i(TAG, "granting ${keys.size} key(s) to ${requester.take(8)}")
        sendDm(requester, Moments.encodeKeyGrant(MomentsKeyGrant(keys)))
    }

    private fun handleKeyGrant(author: String, grant: MomentsKeyGrant) {
        if (!isMutualFriend(author)) {
            Log.w(TAG, "key grant from non-friend dropped"); return
        }
        synchronized(lock) {
            val map = state.friendKeys.getOrPut(author) { mutableMapOf() }
            grant.keys.forEach { (id, b64) ->
                val bytes = Moments.unb64(b64)
                if (bytes != null && bytes.size == 32 && Moments.keyId(bytes) == id) {
                    map[id] = b64
                }
            }
            save()
        }
        Log.i(TAG, "keys received from ${author.take(8)}")
        refreshFeed()
    }

    private fun handleRepublishRequest(requester: String, req: MomentsRepublishRequest) {
        if (!authorized(requester)) return
        if (!republishLimiter.tryAcquire(requester, System.currentTimeMillis())) return
        val own = ownPubkey() ?: return
        val events = synchronized(lock) {
            state.events.filter { it.author == own && it.id in req.postIds &&
                !it.tombstoned && it.eventJson.isNotEmpty() }
        }
        events.forEach { cached ->
            NostrEvent.fromJsonString(cached.eventJson)?.let {
                NostrRelayManager.getInstance(appContext as android.app.Application)
                    .sendEvent(it)
            }
        }
        publishManifest()
        Log.i(TAG, "re-published ${events.size} requested posts")
    }

    // ---- feed ----

    fun markOpened() {
        synchronized(lock) { state.lastOpenedMs = System.currentTimeMillis(); save() }
        _hasUnread.value = false
        // Locked posts: retry key requests on open (rate-limited).
        val locked = synchronized(lock) {
            state.events.filter { it.type == "post" && !it.tombstoned }
                .filter { keyFor(it.author, it.keyId) == null }
                .groupBy { it.author }
        }
        locked.forEach { (author, events) ->
            requestKey(author, events.map { it.keyId }.distinct())
        }
        republishRecentIfDue()
    }

    fun refreshFeed() {
        val own = ownPubkey()
        val dontSee = synchronized(lock) { state.dontSee.toSet() }
        val events = synchronized(lock) { state.events.toList() }
        val interactions = events.filter {
            (it.type == "like" || it.type == "comment") && !it.tombstoned }
        val items = events
            .filter { it.type == "post" && !it.tombstoned && it.author !in dontSee }
            .sortedByDescending { it.createdAtMs }
            .map { post ->
                val key = keyFor(post.author, post.keyId)
                val text = key?.let {
                    Moments.open(it, post.author, MomentsEventType.POST, post.content)
                }?.let { Moments.decodePost(it)?.text }
                val likes = mutableListOf<String>()
                val comments = mutableListOf<MomentsComment>()
                interactions.filter { it.targetId == post.id }
                    .sortedBy { it.createdAtMs }
                    .forEach { inter ->
                        val ikey = keyFor(inter.author, inter.keyId) ?: return@forEach
                        val type = MomentsEventType.fromWire(inter.type) ?: return@forEach
                        val json = Moments.open(ikey, inter.author, type,
                            inter.content) ?: return@forEach
                        val payload = Moments.decodeInteraction(json) ?: return@forEach
                        when (payload.action) {
                            "like" -> if (inter.author !in likes) likes.add(inter.author)
                            "unlike" -> likes.remove(inter.author)
                            "comment" -> comments.add(MomentsComment(
                                inter.id, inter.author, payload.text,
                                payload.replyToPubkey, inter.createdAtMs))
                        }
                    }
                MomentsFeedItem(post.id, post.author, post.createdAtMs, text,
                    post.keyId, likes, comments, post.author == own)
            }
        _feed.value = items
    }
}
