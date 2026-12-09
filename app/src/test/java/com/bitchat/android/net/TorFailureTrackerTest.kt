package com.bitchat.android.net

import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the Tor fail-safe rules ([TorFailureTracker]). No Android
 * APIs are used, so these run on the JVM in CI.
 *
 * The window is 120s and the SOCKS threshold is 3 here, matching
 * [com.bitchat.android.util.AppConstants.Tor] — the values are passed in
 * so the rules, not the constants, are what is tested.
 */
class TorFailureTrackerTest {

    private fun tracker() = TorFailureTracker(
        autoDisableAfterMs = 120_000L,
        socksFailuresToDisable = 3
    )

    @Test
    fun `bootstrap overdue only after the window without readiness`() {
        val t = tracker()
        assertFalse(t.isBootstrapOverdue(enabledAtMs = 0L, nowMs = 119_999L, ready = false))
        assertTrue(t.isBootstrapOverdue(enabledAtMs = 0L, nowMs = 120_000L, ready = false))
        assertTrue(t.isBootstrapOverdue(enabledAtMs = 0L, nowMs = 300_000L, ready = false))
    }

    @Test
    fun `bootstrap never overdue once Tor is ready`() {
        val t = tracker()
        assertFalse(t.isBootstrapOverdue(enabledAtMs = 0L, nowMs = 300_000L, ready = true))
    }

    @Test
    fun `three SOCKS failures inside the window trip the fail-safe`() {
        val t = tracker()
        assertFalse(t.recordSocksFailure(nowMs = 0L))
        assertFalse(t.recordSocksFailure(nowMs = 1_000L))
        assertTrue(t.recordSocksFailure(nowMs = 2_000L))
    }

    @Test
    fun `stale SOCKS failures outside the window do not count`() {
        val t = tracker()
        assertFalse(t.recordSocksFailure(nowMs = 0L))
        assertFalse(t.recordSocksFailure(nowMs = 1_000L))
        // Both earlier failures are older than the 120s window now.
        assertFalse(t.recordSocksFailure(nowMs = 121_001L))
        assertFalse(t.recordSocksFailure(nowMs = 122_000L))
        assertTrue(t.recordSocksFailure(nowMs = 123_000L))
    }

    @Test
    fun `reset clears the SOCKS failure count`() {
        val t = tracker()
        t.recordSocksFailure(nowMs = 0L)
        t.recordSocksFailure(nowMs = 1_000L)
        t.reset()
        assertFalse(t.recordSocksFailure(nowMs = 2_000L))
        assertFalse(t.recordSocksFailure(nowMs = 3_000L))
    }

    // Proxy-dead signature: what Tor returns when it cannot carry
    // traffic at all (the S26 failure), or when the SOCKS listener
    // itself is gone.
    @Test
    fun `proxy-dead SOCKS refusal counts`() {
        assertTrue(
            TorFailureTracker.isProxyDeadFailure(
                SocketException("SOCKS: Connection refused")
            )
        )
        assertTrue(
            TorFailureTracker.isProxyDeadFailure(
                ConnectException("Connection refused")
            )
        )
    }

    @Test
    fun `proxy-dead failure found through a wrapper cause`() {
        val wrapped = IOException("connect failed").apply {
            initCause(ConnectException("Connection refused"))
        }
        assertTrue(TorFailureTracker.isProxyDeadFailure(wrapped))
    }

    // Per-relay failures through a live Tor must never count: a circuit
    // build failing (reply code 1) is "SOCKS server general failure",
    // and unreachable destinations are that relay's problem, not Tor's.
    @Test
    fun `per-relay SOCKS failures do not count`() {
        assertFalse(
            TorFailureTracker.isProxyDeadFailure(
                SocketException("SOCKS server general failure")
            )
        )
        assertFalse(
            TorFailureTracker.isProxyDeadFailure(
                SocketException("SOCKS: Host unreachable")
            )
        )
        assertFalse(
            TorFailureTracker.isProxyDeadFailure(
                SocketException("SOCKS: Network unreachable")
            )
        )
        assertFalse(
            TorFailureTracker.isProxyDeadFailure(
                SocketTimeoutException("Connect timed out")
            )
        )
        assertFalse(
            TorFailureTracker.isProxyDeadFailure(
                IOException("Connection refused")
            )
        )
    }
}
