package com.bitchat.android.net

/**
 * Pure, clock-injectable bookkeeping for the Tor fail-safe.
 *
 * Tor mode defaults to ON and the SOCKS proxy address is published before
 * Tor finishes bootstrapping, so a Tor that never comes up leaves every
 * relay connection failing at a dead proxy with no visible error. This
 * tracker decides when that failure has lasted "a while" and Tor should
 * be turned off automatically. It holds no Android state and takes the
 * clock as a parameter so the rules are unit-testable on the JVM.
 *
 * Two rules share one window ([autoDisableAfterMs]):
 * 1. Bootstrap overdue: Tor mode has been on since [enabledAtMs] and Tor
 *    still is not ready. Internal Arti restarts do not reset the clock —
 *    the budget is wall-clock time since Tor was turned on.
 * 2. SOCKS failures: repeated proxy-dead failures while Tor was up
 *    (ready) mean Tor broke after working. Only the proxy-dead
 *    signature counts — see [isProxyDeadFailure]: one relay's circuit
 *    build failing ("SOCKS server general failure") is a per-relay
 *    failure and is ignored. Failures that arrive while Tor is still
 *    bootstrapping do not count here — the bootstrap rule owns that
 *    period, so a slow first bootstrap is never punished.
 */
class TorFailureTracker(
    private val autoDisableAfterMs: Long,
    private val socksFailuresToDisable: Int
) {
    companion object {
        /**
         * True when a relay connect failed because the Tor SOCKS proxy
         * itself is dead — NOT when one relay failed through a live Tor.
         *
         * The JDK maps SOCKS error replies to messages ([SocksSocketImpl]
         * reply-code switch), and the two cases look very different:
         * - Proxy dead / Tor refusing connects: `SocketException:
         *   "SOCKS: Connection refused"` (reply code 5), or a plain
         *   `ConnectException: "Connection refused"` when the SOCKS
         *   listener itself is gone (the TCP connect to 127.0.0.1 fails).
         *   Both mean Tor cannot carry traffic at all.
         * - One relay's circuit build failing (e.g. Tor END MISC): the
         *   proxy answers with reply code 1, which the JDK reports as
         *   `"SOCKS server general failure"`. Other relays keep working
         *   through the same Tor, so this is a per-relay failure and
         *   must never trip the fail-safe.
         * `ConnectException` is a `SocketException`, so one check covers
         * both dead-proxy shapes. The cause chain is walked because
         * OkHttp may wrap the failure.
         */
        fun isProxyDeadFailure(error: Throwable): Boolean {
            var current: Throwable? = error
            while (current != null) {
                if (current is java.net.SocketException &&
                    current.message?.contains("Connection refused") == true
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }

    private val socksFailureTimes = ArrayDeque<Long>()

    /** True once Tor has been on since [enabledAtMs] without becoming ready. */
    @Synchronized
    fun isBootstrapOverdue(enabledAtMs: Long, nowMs: Long, ready: Boolean): Boolean =
        !ready && nowMs - enabledAtMs >= autoDisableAfterMs

    /**
     * Records a SOCKS connect failure at [nowMs]. Returns true when enough
     * failures have arrived inside the window to call Tor broken.
     */
    @Synchronized
    fun recordSocksFailure(nowMs: Long): Boolean {
        socksFailureTimes.addLast(nowMs)
        while (socksFailureTimes.isNotEmpty() &&
            nowMs - socksFailureTimes.first() > autoDisableAfterMs
        ) {
            socksFailureTimes.removeFirst()
        }
        return socksFailureTimes.size >= socksFailuresToDisable
    }

    @Synchronized
    fun reset() {
        socksFailureTimes.clear()
    }
}
