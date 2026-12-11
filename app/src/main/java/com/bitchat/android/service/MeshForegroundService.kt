package com.bitchat.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.bitchat.android.MainActivity
import com.bitchat.android.R
import com.bitchat.android.mesh.BluetoothMeshService
import com.bitchat.android.nostr.NostrRelayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class MeshForegroundService : Service() {

    companion object {
        // Versioned channel id: a channel's importance is frozen at creation,
        // so quieting the notification needs a new id. The legacy channel is
        // deleted in createChannel().
        private const val CHANNEL_ID = "linkz_mesh_service_v2"
        private const val LEGACY_CHANNEL_ID = "bitchat_mesh_service"
        private const val NOTIFICATION_ID = 10001

        const val ACTION_START = "com.bitchat.android.service.START"
        const val ACTION_STOP = "com.bitchat.android.service.STOP"
        const val ACTION_QUIT = "com.bitchat.android.service.QUIT"
        const val ACTION_UPDATE_NOTIFICATION = "com.bitchat.android.service.UPDATE_NOTIFICATION"

        fun start(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply { action = ACTION_START }

            // Only launch as an FGS when onStartCommand can promote immediately.
            val shouldStartForeground = shouldStartAsForeground(context)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (shouldStartForeground) {
                    context.startForegroundService(intent)
                } else {
                    android.util.Log.i(
                        "MeshForegroundService",
                        "Not starting service on API>=26 (shouldStartForeground=$shouldStartForeground)"
                    )
                }
            } else {
                if (MeshServicePreferences.isBackgroundEnabled(true)) {
                    context.startService(intent)
                } else {
                    android.util.Log.i("MeshForegroundService", "Background disabled; not starting service (pre-O)")
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        private fun shouldStartAsForeground(context: Context): Boolean {
            return MeshServicePreferences.isBackgroundEnabled(true) &&
                    hasBluetoothPermissionsStatic(context)
        }

        private fun hasBluetoothPermissionsStatic(ctx: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_ADVERTISE) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                val fine = androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val coarse = androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                fine || coarse
            }
        }

    }

    private lateinit var notificationManager: NotificationManagerCompat
    private lateinit var peerAvailabilityNotifier: PeerAvailabilityNotifier
    private var updateJob: Job? = null
    private var notificationStateJob: Job? = null
    private val meshService: BluetoothMeshService?
        get() = MeshServiceHolder.meshService
    private val unifiedMeshService: com.bitchat.android.mesh.MeshService?
        get() = MeshServiceHolder.unifiedMeshService
    private val serviceJob = Job()
    // Service lifecycle callbacks and notification state are main-thread confined.
    private val scope = CoroutineScope(Dispatchers.Main.immediate + serviceJob)
    private var isInForeground: Boolean = false
    private var isShuttingDown: Boolean = false
    private var lastNotificationContent: String? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = NotificationManagerCompat.from(this)
        peerAvailabilityNotifier = PeerAvailabilityNotifier(
            context = applicationContext,
            scope = scope,
            isAppCurrentlyInBackground = {
                !ProcessLifecycleOwner.get()
                    .lifecycle
                    .currentState
                    .isAtLeast(Lifecycle.State.STARTED)
            }
        )
        createChannel()

        // Ensure mesh service exists in holder (create if needed)
        val existing = MeshServiceHolder.meshService
        if (existing != null) {
            Log.d("MeshForegroundService", "Using existing BluetoothMeshService from holder")
        } else {
            val created = MeshServiceHolder.getOrCreate(applicationContext)
            Log.i("MeshForegroundService", "Created new BluetoothMeshService via holder")
            MeshServiceHolder.attach(created)
        }
        MeshServiceHolder.getUnifiedOrCreate(applicationContext)

        // Notification content is driven by peer-state changes, not a permanent timer.
        updateJob = scope.launch {
            com.bitchat.android.services.AppStateStore.peers
                .map { peers -> peers.distinct().size }
                .distinctUntilChanged()
                .collect { peerCount ->
                    peerAvailabilityNotifier.onPeerCountChanged(
                        peerCount = peerCount,
                        isAppInBackground = !ProcessLifecycleOwner.get()
                            .lifecycle
                            .currentState
                            .isAtLeast(Lifecycle.State.STARTED)
                    )
                    if (isInForeground) updateNotification(force = false)
                }
        }

        // Rebuild the notification when the #mesh heard set or the Nostr
        // connection changes: the text shows the heard-peer count, or no
        // count at all while any relay is connected (same rule as the #mesh
        // header). The raw connected-peer count is deliberately not used.
        notificationStateJob = scope.launch {
            combine(
                com.bitchat.android.services.AppStateStore.meshHeardPeers,
                NostrRelayManager.shared.isConnected
            ) { _, _ -> Unit }
                .collect {
                    if (isInForeground) updateNotification(force = false)
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isShuttingDown && intent?.action == ACTION_START) {
            AppShutdownCoordinator.cancelPendingShutdown()
            isShuttingDown = false
        }
        if (isShuttingDown && intent?.action != ACTION_QUIT) {
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                // Stop FGS and mesh cleanly
                updateJob?.cancel()
                updateJob = null
                notificationStateJob?.cancel()
                notificationStateJob = null
                try { com.bitchat.android.services.MessageRouter.tryGetInstance()?.stopOutboxScheduler() } catch (_: Exception) { }
                try { unifiedMeshService?.stopServices() ?: meshService?.stopServices() } catch (_: Exception) { }
                try { MeshServiceHolder.clear() } catch (_: Exception) { }
                try { stopForeground(true) } catch (_: Exception) { }
                clearMeshNotifications()
                isInForeground = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_QUIT -> {
                isShuttingDown = true
                updateJob?.cancel()
                updateJob = null
                notificationStateJob?.cancel()
                notificationStateJob = null
                try { stopForeground(true) } catch (_: Exception) { }
                clearMeshNotifications()
                isInForeground = false
                // Fully stop all background activity, stop Tor (without changing setting), then kill the app
                AppShutdownCoordinator.requestFullShutdownAndKill(
                    app = application,
                    mesh = unifiedMeshService,
                    notificationManager = notificationManager,
                    stopForeground = {
                        try { stopForeground(true) } catch (_: Exception) { }
                        isInForeground = false
                    },
                    stopService = { stopSelf() }
                )
                return START_NOT_STICKY
            }
            ACTION_UPDATE_NOTIFICATION -> {
                // If we became eligible and are not in foreground yet, promote once
                if (MeshServicePreferences.isBackgroundEnabled(true) && hasAllRequiredPermissions() && !isInForeground) {
                    val content = notificationContent()
                    startForegroundCompat(buildNotification(content))
                    isInForeground = true
                    lastNotificationContent = content
                } else {
                    updateNotification(force = true)
                }
            }
            else -> { /* ACTION_START or null */ }
        }

        // Ensure mesh is running (only after permissions are granted)
        ensureMeshStarted()

        // Promote exactly once when eligible, otherwise stay background (or stop).
        // POST_NOTIFICATIONS is intentionally not an eligibility requirement: Android 13+
        // still allows foreground services and exposes them in the system task manager.
        if (MeshServicePreferences.isBackgroundEnabled(true) && hasAllRequiredPermissions() && !isInForeground) {
            val content = notificationContent()
            startForegroundCompat(buildNotification(content))
            isInForeground = true
            lastNotificationContent = content
        }

        return START_STICKY
    }

    private fun ensureMeshStarted() {
        if (isShuttingDown) return
        try {
            com.bitchat.android.wifiaware.WifiAwareController.startIfPossible()
        } catch (e: Exception) {
            android.util.Log.e("MeshForegroundService", "Failed to ensure Wi-Fi Aware transport: ${e.message}")
        }

        try {
            android.util.Log.d("MeshForegroundService", "Ensuring mesh service is started")
            val service = MeshServiceHolder.getUnifiedOrCreate(applicationContext)
            service.startServices()
        } catch (e: Exception) {
            android.util.Log.e("MeshForegroundService", "Failed to start mesh service: ${e.message}")
        }
    }

    private fun updateNotification(force: Boolean) {
        if (isShuttingDown) {
            clearMeshNotifications()
            return
        }
        if (MeshServicePreferences.isBackgroundEnabled(true) && hasAllRequiredPermissions()) {
            val content = notificationContent()
            if (lastNotificationContent != content) {
                startForegroundCompat(buildNotification(content))
                lastNotificationContent = content
            }
        } else if (force) {
            // If disabled and forced, make sure to remove any prior foreground state
            try { stopForeground(false) } catch (_: Exception) { }
            clearMeshNotifications()
            isInForeground = false
            lastNotificationContent = null
        }
    }

    private fun clearMeshNotifications() {
        notificationManager.cancel(NOTIFICATION_ID)
        peerAvailabilityNotifier.clear()
    }

    private fun hasAllRequiredPermissions(): Boolean {
        // For starting FGS with connectedDevice|dataSync, we need:
        // - Foreground service permissions (declared in manifest)
        // - One of the device-related permissions (we request BL perms at runtime)
        // POST_NOTIFICATIONS controls notification-drawer visibility, not FGS eligibility.
        return hasBluetoothPermissions()
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_ADVERTISE) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            // Prior to S, scanning requires location permissions
            val fine = androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val coarse = androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            fine || coarse
        }
    }

    /**
     * Current notification text. Shows the #mesh heard-peer count, and no
     * count at all while any Nostr relay is connected (same rule as the
     * #mesh header). Reading the heard set also prunes stale entries.
     */
    private fun notificationContent(): String {
        val heardPeers = com.bitchat.android.services.AppStateStore.getMeshHeardPeers().size
        val nostrConnected = NostrRelayManager.shared.isConnected.value
        return meshNotificationContent(
            heardPeers = heardPeers,
            isNostrConnected = nostrConnected,
            plainText = getString(R.string.mesh_service_notification_content_plain),
            withPeersText = getString(R.string.mesh_service_notification_content, heardPeers)
        )
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        // Action: Quit Bitchat
        val quitIntent = Intent(this, MeshForegroundService::class.java).apply { action = ACTION_QUIT }
        val quitPendingIntent = PendingIntent.getService(
            this, 1, quitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val title = getString(R.string.app_name)

        // Android requires a visible notification for a foreground service,
        // so this cannot be removed outright while the mesh runs in the
        // background. Make it as quiet as the platform allows instead:
        // secret on a secure lock screen, silent, no timestamp, no badge,
        // collapsed under the shade's silent heading. Message notifications
        // are untouched on their own channels.
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setBadgeIconType(NotificationCompat.BADGE_ICON_NONE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            // Add an action button that appears when notification is expanded
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notification_action_quit_bitchat),
                quitPendingIntent
            )
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Retire the old, more visible channel. Existing installs keep a
            // channel's importance after creation, so the quiet settings
            // above only take effect on the new channel id.
            manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.mesh_service_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = getString(R.string.mesh_service_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            val type = if (hasLocationPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            try {
                startForeground(NOTIFICATION_ID, notification, type)
            } catch (e: SecurityException) {
                // Fallback for cases where "While In Use" permission exists but background start is restricted
                if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0) {
                     android.util.Log.w("MeshForegroundService", "Failed to start with LOCATION type, falling back to CONNECTED_DEVICE: ${e.message}")
                     startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                } else {
                    throw e
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        updateJob?.cancel()
        updateJob = null
        notificationStateJob?.cancel()
        notificationStateJob = null
        // Cancel the service coroutine scope to prevent leaks
        try { serviceJob.cancel() } catch (_: Exception) { }
        // Best-effort ensure we are not marked foreground
        if (isInForeground) {
            try { stopForeground(true) } catch (_: Exception) { }
            isInForeground = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/**
 * Picks the mesh foreground-service notification text. While any Nostr relay
 * is connected the peer count is omitted entirely — the mesh status must not
 * shout "0 peers" when Nostr is carrying the chat. Otherwise the text shows
 * the #mesh heard-peer count. Pure so it is unit-testable without Android.
 */
internal fun meshNotificationContent(
    heardPeers: Int,
    isNostrConnected: Boolean,
    plainText: String,
    withPeersText: String
): String = if (isNostrConnected) plainText else withPeersText
