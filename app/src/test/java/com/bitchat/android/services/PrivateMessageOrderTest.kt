package com.bitchat.android.services

import com.bitchat.android.model.BitchatMessage
import java.util.Date
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Transcript order is clamped sender time, arrival sequence tiebreak.
 * Offline backfill delivers old messages late and out of order; the
 * transcript must still read chronologically.
 */
class PrivateMessageOrderTest {

    private fun message(id: String, sentAtMs: Long) = BitchatMessage(
        id = id,
        sender = "Alice",
        content = id,
        timestamp = Date(sentAtMs),
        isPrivate = true
    )

    @Before
    fun setUp() = PrivateMessageArrivalOrder.clear()

    @After
    fun tearDown() = PrivateMessageArrivalOrder.clear()

    @Test
    fun `backfill inserts land in sent order not arrival order`() {
        // Newest arrives first (live), older history backfills after.
        val live = message("live", 5_000L)
        val old1 = message("old1", 1_000L)
        val old2 = message("old2", 3_000L)
        PrivateMessageArrivalOrder.record(live.id, receivedAt = 5_100L)
        PrivateMessageArrivalOrder.record(old2.id, receivedAt = 9_000L)
        PrivateMessageArrivalOrder.record(old1.id, receivedAt = 9_100L)

        val ordered = PrivateMessageArrivalOrder.order(listOf(live, old2, old1))

        assertEquals(listOf("old1", "old2", "live"), ordered.map { it.id })
    }

    @Test
    fun `same sent millisecond falls back to arrival sequence`() {
        val first = message("first", 2_000L)
        val second = message("second", 2_000L)
        PrivateMessageArrivalOrder.record(first.id, receivedAt = 2_100L)
        PrivateMessageArrivalOrder.record(second.id, receivedAt = 2_200L)

        val ordered = PrivateMessageArrivalOrder.order(listOf(second, first))

        assertEquals(listOf("first", "second"), ordered.map { it.id })
    }

    @Test
    fun `future sender clock is clamped to receipt plus allowance`() {
        val skewed = message("skewed", 10_000_000L)
        val normal = message("normal", 400_000L)
        PrivateMessageArrivalOrder.record(skewed.id, receivedAt = 100_000L)
        PrivateMessageArrivalOrder.record(normal.id, receivedAt = 400_100L)

        // Ordering time clamps; the displayed timestamp does not move.
        assertEquals(
            100_000L + PrivateMessageArrivalOrder.FUTURE_SKEW_ALLOWANCE_MS,
            PrivateMessageArrivalOrder.orderingTime(skewed)
        )
        assertEquals(10_000_000L, skewed.timestamp.time)
        val ordered = PrivateMessageArrivalOrder.order(listOf(normal, skewed))
        assertEquals(listOf("skewed", "normal"), ordered.map { it.id })
    }

    @Test
    fun `small clock drift inside allowance keeps sent order`() {
        val ahead = message("ahead", 160_000L)
        val behind = message("behind", 150_000L)
        PrivateMessageArrivalOrder.record(ahead.id, receivedAt = 100_000L)
        PrivateMessageArrivalOrder.record(behind.id, receivedAt = 100_100L)

        assertEquals(160_000L, PrivateMessageArrivalOrder.orderingTime(ahead))
        val ordered = PrivateMessageArrivalOrder.order(listOf(ahead, behind))
        assertEquals(listOf("behind", "ahead"), ordered.map { it.id })
    }

    @Test
    fun `unrecorded messages order by raw sent time`() {
        val ordered = PrivateMessageArrivalOrder.order(
            listOf(message("b", 2_000L), message("a", 1_000L))
        )
        assertEquals(listOf("a", "b"), ordered.map { it.id })
    }
}
