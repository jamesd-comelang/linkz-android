package com.bitchat.android.nostr

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.bitchat.android.geohash.ChannelID
import com.bitchat.android.geohash.GeohashNostrPrivacyPolicy
import com.bitchat.android.geohash.LiveLocationPrivacyGate
import com.bitchat.android.geohash.LocationChannelManager
import com.bitchat.android.mesh.PowerManager
import com.bitchat.android.services.GroupKeyManager
import com.bitchat.android.services.GroupMessageSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.security.SecureRandom
import kotlin.random.asKotlinRandom

/**
 * Process-owned Nostr connectivity and low-volume background subscriptions.
 *
 * Stable subscriptions dispatch directly to a process-owned event processor. The UI hydrates from
 * the process state store, so relay events remain useful without retaining a cleared ViewModel.
 */
object NostrBackgroundRuntime {
    private const val TAG = "NostrBackground"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val random = SecureRandom().asKotlinRandom()
    private val lock = Any()

    internal val participants = GeohashParticipantStore()

    @Volatile private var initialized = false
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var activeGeohash: String? = null
    @Volatile private var activeGeohashLiveToken: Long? = null
    @Volatile private var conversationGeohash: String? = null
    private val activeGroupIds = mutableSetOf<String>()
    private lateinit var application: Application
    private lateinit var subscriptions: NostrSubscriptionManager
    private lateinit var locationChannels: LocationChannelManager
    private lateinit var eventProcessor: NostrBackgroundEventProcessor

    fun initialize(app: Application) {
        synchronized(lock) {
            if (initialized) return
            application = app
            locationChannels = LocationChannelManager.getInstance(app)
            eventProcessor = NostrBackgroundEventProcessor(app, scope)
            subscriptions = NostrSubscriptionManager(
                app,
                owner = NostrRelayManager.OWNER_BACKGROUND
            )
            // Publish readiness only after every process-owned dependency is available.
            initialized = true
        }

        // Pull-recovery heal on relay reconnect + network regain.
        // Airplane-mode return can leave reconnect backoff at minutes
        // and the heal gate closed; both paths make coming back
        // online actively confirm group versions with the owner.
        val relayManager = NostrRelayManager.getInstance(app)
        relayManager.onFirstRelayConnected = {
            GroupKeyManager.getInstance(application).healAllOnRelayReconnect()
        }
        registerNetworkRegainCallback(app, relayManager)

        subscriptions.connect()
        subscribeAccountDm()
        refreshGroupSubscriptions()
        refreshMomentsSubscription()
        observeSelectedChannel()
        startPresenceScheduler()
        // Pull recovery (S3) app-start check: heals a group whose last
        // bundle sync is stale or that saw a newer key version before
        // shutdown. Delayed so relays have a chance to connect; the
        // per-attempt timeout covers a slow connect either way.
        scope.launch {
            delay(10_000)
            GroupKeyManager.getInstance(application).healAllOnAppStart()
        }
    }

    /**
     * Re-open one group's broadcast subscription so the 48h relay
     * lookback re-delivers stored events. Called after pull recovery
     * lands a newer bundle: messages dropped under the newer key
     * version are still on relays, and their event IDs were forgotten
     * by the handler, so this re-fetch actually delivers them.
     * Already-accepted messages dedup downstream by message ID.
     */
    fun resubscribeGroup(groupId: String) {
        if (!initialized) return
        subscriptions.unsubscribe(groupSubscriptionId(groupId))
        scope.launch {
            // Let the CLOSE frame be queued before replacing the ID.
            delay(100)
            subscriptions.subscribeGroupMessages(
                groupId = groupId,
                sinceMs = System.currentTimeMillis() - 172_800_000L,
                id = groupSubscriptionId(groupId),
                handler = { event -> eventProcessor.onGroupMessage(event) }
            )
            activeGroupIds += groupId
        }
    }

    private fun registerNetworkRegainCallback(
        app: Application,
        relayManager: NostrRelayManager
    ) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            val connectivity =
                app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return
            connectivity.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        relayManager.onNetworkRegained()
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "network callback registration failed: ${e.message}")
        }
    }

    fun resetSubscriptions() {
        if (!initialized) return
        subscriptions.unsubscribeAllOwned()
        scope.launch {
            // Let CLOSE frames be queued before replacing the deterministic IDs.
            delay(100)
            subscribeAccountDm()
            refreshGroupSubscriptions()
            activeGeohash?.let { geohash ->
                subscribeSelectedGeohash(geohash, activeGeohashLiveToken)
            }
        }
    }

    fun ensureConversationDm(geohash: String) {
        if (!initialized || geohash == conversationGeohash) return
        val selectedLiveToken = activeGeohashLiveToken
        val selectedChannelSubscriptionIsUsable =
            geohash == activeGeohash &&
                (selectedLiveToken == null ||
                    LiveLocationPrivacyGate.accepts(selectedLiveToken))
        if (selectedChannelSubscriptionIsUsable) return
        conversationGeohash?.let { subscriptions.unsubscribe("geo-dm-conversation-$it") }
        conversationGeohash = geohash
        subscribeGeohashDm(
            geohash = geohash,
            subscriptionId = "geo-dm-conversation-$geohash",
            liveLocationToken = null
        )
    }

    private fun subscribeAccountDm() {
        val identity = NostrIdentityBridge.getCurrentNostrIdentity(application) ?: return
        subscriptions.subscribeGiftWraps(
            pubkey = identity.publicKeyHex,
            sinceMs = System.currentTimeMillis() - 172_800_000L,
            id = "chat-messages",
            handler = { event ->
                eventProcessor.onAccountDm(event, identity)
            }
        )
        subscribeInviteDm()
    }

    /**
     * Group broadcast subscriptions (plan v15, Phase 3): one kind-1001
     * subscription per group the device belongs to, tagged `#d` = groupId,
     * with the same 48h lookback as DMs. Re-run whenever the group set
     * changes (create / add / leave / disband): subscriptions for groups
     * no longer held are closed, new ones opened. Also retries the durable
     * group outbox now that the transport is (re)established.
     */
    /**
     * Subscription ID for a group's broadcast feed. NIP-01 caps subscription
     * IDs at 64 chars; "group-" + the full 70-char groupId is 76, and relays
     * refuse the REQ (replying CLOSED), so no group message ever arrives.
     * 40 hex chars of the groupId (160 bits) keeps IDs unique in practice.
     */
    internal fun groupSubscriptionId(groupId: String): String =
        "grp-" + groupId.removePrefix("group_").take(40)

    fun refreshGroupSubscriptions() {
        if (!initialized) return
        val current = GroupKeyManager.getInstance(application)
            .groupRecordsFlow.value.keys
        val removed = activeGroupIds - current
        removed.forEach { subscriptions.unsubscribe(groupSubscriptionId(it)) }
        activeGroupIds.removeAll(removed)
        val added = current - activeGroupIds
        added.forEach { groupId ->
            subscriptions.subscribeGroupMessages(
                groupId = groupId,
                sinceMs = System.currentTimeMillis() - 172_800_000L,
                id = groupSubscriptionId(groupId),
                handler = { event -> eventProcessor.onGroupMessage(event) }
            )
            activeGroupIds += groupId
        }
        scope.launch {
            GroupMessageSender.getInstance(application).retryOutbox()
        }
    }

    /**
     * Gift-wrap subscription for a live one-time invite code, so friend
     * requests can arrive while the app runs in the background. Re-run
     * whenever the invite is created, regenerated, or consumed.
     */
    /** Moments subscription: kind 1042 from mutual friends + self, 60-day lookback. */
    fun refreshMomentsSubscription() {
        if (!initialized) return
        val authors = com.bitchat.android.services.MomentsManager
            .getInstance(application).friendPubkeys()
        if (authors.isEmpty()) return
        subscriptions.unsubscribe("moments-feed")
        subscriptions.subscribeMoments(
            authors = authors,
            sinceMs = System.currentTimeMillis() - 60L * 86_400_000,
            id = "moments-feed",
            handler = { event -> eventProcessor.onMomentsEvent(event) }
        )
    }

    fun refreshInviteSubscription() {
        if (!initialized) return
        subscriptions.unsubscribe("invite-messages")
        scope.launch {
            // Let the CLOSE frame be queued before replacing the subscription.
            delay(100)
            subscribeInviteDm()
        }
    }

    private fun subscribeInviteDm() {
        val invite = InviteCodeManager.getLiveInvite(application) ?: return
        subscriptions.subscribeGiftWraps(
            pubkey = invite.publicKeyHex,
            sinceMs = System.currentTimeMillis() - 172_800_000L,
            id = "invite-messages",
            handler = { event ->
                eventProcessor.onInviteRequest(event, invite)
            }
        )
    }

    private fun observeSelectedChannel() {
        scope.launch {
            locationChannels.selectedChannel.collectLatest { channel ->
                val locationChannel = channel as? ChannelID.Location
                val next = locationChannel?.channel?.geohash
                val nextToken = locationChannel?.let {
                    locationChannels.liveLocationTokenForSelectedChannel(it.channel)
                }
                val previous = activeGeohash
                if (previous == next && activeGeohashLiveToken == nextToken) {
                    return@collectLatest
                }

                previous?.let {
                    subscriptions.unsubscribe("geohash-$it")
                    subscriptions.unsubscribe("geo-dm-$it")
                }
                activeGeohash = next
                activeGeohashLiveToken = nextToken
                if (conversationGeohash == next) {
                    subscriptions.unsubscribe("geo-dm-conversation-$next")
                    conversationGeohash = null
                }
                next?.let { geohash ->
                    val isLiveDerived =
                        locationChannels.isSelectedChannelLiveDerived(locationChannel.channel)
                    if (!isLiveDerived || nextToken != null) {
                        subscribeSelectedGeohash(geohash, nextToken)
                    }
                }
            }
        }
    }

    private fun subscribeSelectedGeohash(
        geohash: String,
        liveLocationToken: Long?
    ) {
        subscriptions.subscribeGeohashMessages(
            geohash = geohash,
            sinceMs = System.currentTimeMillis() - 3_600_000L,
            limit = 200,
            id = "geohash-$geohash",
            handler = { event -> eventProcessor.onGeohashMessage(event, geohash) },
            liveLocationToken = liveLocationToken
        )
        subscribeGeohashDm(geohash, "geo-dm-$geohash", liveLocationToken)
    }

    private fun subscribeGeohashDm(
        geohash: String,
        subscriptionId: String,
        liveLocationToken: Long?
    ) {
        scope.launch {
            val subscribe = {
                val identity = NostrIdentityBridge.deriveIdentity(geohash, application)
                subscriptions.subscribeGiftWraps(
                    pubkey = identity.publicKeyHex,
                    sinceMs = System.currentTimeMillis() - 172_800_000L,
                    id = subscriptionId,
                    handler = { event ->
                        eventProcessor.onGeohashDm(event, geohash, identity)
                    },
                    liveLocationToken = liveLocationToken
                )
                GeohashAliasRegistry.put(
                    "nostr_${identity.publicKeyHex.take(16)}",
                    identity.publicKeyHex
                )
            }

            if (liveLocationToken == null) {
                subscribe()
            } else {
                LiveLocationPrivacyGate.runIfAllowed(liveLocationToken, subscribe)
            }
        }
    }

    private fun startPresenceScheduler() {
        val powerManager = PowerManager.getInstance(application)
        scope.launch {
            val nostrSchedule = powerManager.profile
                .map { it.nostr }
                .distinctUntilChanged()
            combine(
                locationChannels.availableChannels,
                LiveLocationPrivacyGate.enabled,
                nostrSchedule
            ) { channels, liveLocationEnabled, schedule ->
                val targets = GeohashNostrPrivacyPolicy.livePresenceTargets(
                    availableChannels = channels,
                    liveLocationEnabled = liveLocationEnabled
                )
                targets to schedule
            }.collectLatest { (targets, schedule) ->
                if (targets.isEmpty()) return@collectLatest
                while (true) {
                    val waitMs = if (schedule.presenceHeartbeatMaxMs > schedule.presenceHeartbeatMinMs) {
                        random.nextLong(
                            schedule.presenceHeartbeatMinMs,
                            schedule.presenceHeartbeatMaxMs + 1
                        )
                    } else {
                        schedule.presenceHeartbeatMinMs
                    }
                    delay(waitMs)

                    // Send every target in one wake window; do not spread the batch over seconds.
                    targets.forEach { geohash ->
                        try {
                            val token = LiveLocationPrivacyGate.captureToken()
                                ?: return@forEach
                            if (geohash !in GeohashNostrPrivacyPolicy.livePresenceTargets(
                                    availableChannels = locationChannels.availableChannels.value,
                                    liveLocationEnabled = true
                                )
                            ) return@forEach

                            var identity: NostrIdentity? = null
                            LiveLocationPrivacyGate.runIfAllowed(token) {
                                identity = NostrIdentityBridge.deriveIdentity(geohash, application)
                            }
                            val preparedIdentity = identity ?: return@forEach
                            if (!LiveLocationPrivacyGate.accepts(token)) return@forEach
                            val event = NostrProtocol.createGeohashPresenceEvent(
                                geohash,
                                preparedIdentity
                            )
                            LiveLocationPrivacyGate.runIfAllowed(token) {
                                NostrRelayManager.getInstance(application).sendEventToGeohash(
                                    event = event,
                                    geohash = geohash,
                                    includeDefaults = false,
                                    nRelays = 5,
                                    liveLocationToken = token
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Presence heartbeat failed for $geohash: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    fun conversationGeohash(conversationKey: String): String? =
        if (initialized) eventProcessor.conversationGeohash(conversationKey)
        else GeohashConversationRegistry.get(conversationKey)

    fun displayNameForNostrPubkey(pubkeyHex: String): String? =
        if (initialized) eventProcessor.displayNameForNostrPubkey(pubkeyHex) else null

    fun displayNameForGeohashConversation(
        pubkeyHex: String,
        sourceGeohash: String
    ): String? = if (initialized) {
        eventProcessor.displayNameForGeohashConversation(pubkeyHex, sourceGeohash)
    } else {
        null
    }
}
