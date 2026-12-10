package com.bitchat.android.model

import com.bitchat.android.util.AppConstants
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks distinct peers heard from on the #mesh timeline.
 *
 * User rule (2026-12-08): the #mesh header count must only change when a peer
 * actually pings us on #mesh — an actual #mesh chat message (BLE MESSAGE
 * 0x02). Periodic ANNOUNCE heartbeats, BLE connects, and scans do not count.
 *
 * Entries expire on the same stale-peer timeout PeerManager uses
 * ([AppConstants.Mesh.STALE_PEER_TIMEOUT_MS]); no new constant is introduced.
 * The tracker is pure Kotlin with no Android dependency so it is unit-testable
 * without Robolectric. Callers pass `nowMs` explicitly in tests; production
 * callers use the default wall clock.
 *
 * The single process-wide instance lives in [com.bitchat.android.services.AppStateStore],
 * so the #mesh header and the mesh foreground-service notification share one
 * heard set. Recording happens at message admission
 * ([com.bitchat.android.services.IncomingMessageAdmission]), which runs on
 * transport workers even with no UI alive.
 */
class MeshHeardTracker {

    private val lastHeardMsByPeer = ConcurrentHashMap<String, Long>()

    /**
     * Records that [peerID] sent a #mesh chat message at [nowMs], then drops
     * entries older than the stale-peer timeout. Returns the currently heard
     * peer set after pruning.
     */
    fun record(peerID: String, nowMs: Long = System.currentTimeMillis()): Set<String> {
        if (peerID.isNotBlank()) {
            lastHeardMsByPeer[peerID] = nowMs
        }
        return prune(nowMs)
    }

    /**
     * Drops heard entries older than the stale-peer timeout. Returns the
     * currently heard peer set after pruning.
     */
    fun prune(nowMs: Long = System.currentTimeMillis()): Set<String> {
        lastHeardMsByPeer.entries.removeIf { (_, lastHeardMs) ->
            nowMs - lastHeardMs > AppConstants.Mesh.STALE_PEER_TIMEOUT_MS
        }
        return lastHeardMsByPeer.keys.toSet()
    }

    /** Currently heard peers, after pruning stale entries. */
    fun heardPeerIDs(nowMs: Long = System.currentTimeMillis()): Set<String> = prune(nowMs)

    /** Drops every heard entry. Used by tests and the panic wipe. */
    fun clear() {
        lastHeardMsByPeer.clear()
    }
}
