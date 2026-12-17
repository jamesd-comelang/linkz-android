package com.bitchat.android.ui

import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.services.PrivateMessageArrivalOrder
import java.util.Date
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Chats preview follows sent order: backfill never becomes the preview. */
class ConversationSummaryOrderTest {

    private fun message(id: String, content: String, sentAtMs: Long) =
        BitchatMessage(
            id = id,
            sender = "Alice",
            content = content,
            timestamp = Date(sentAtMs),
            isPrivate = true,
            senderPeerID = "peer1"
        )

    @Before
    fun setUp() = PrivateMessageArrivalOrder.clear()

    @After
    fun tearDown() = PrivateMessageArrivalOrder.clear()

    @Test
    fun `preview is latest sent message even when old message arrives last`() {
        val latest = message("latest", "see you tomorrow", 5_000L)
        val backfilled = message("backfilled", "old news", 1_000L)
        PrivateMessageArrivalOrder.record(latest.id, receivedAt = 5_100L)
        PrivateMessageArrivalOrder.record(backfilled.id, receivedAt = 9_000L)

        val summaries = buildConversationSummaries(
            unreadConversationIDs = emptySet(),
            privateChats = mapOf("peer1" to listOf(latest, backfilled)),
            currentUserIdentifiers = setOf("me"),
            canonicalize = { it },
            isMessageRead = { true }
        )

        assertEquals(1, summaries.size)
        assertEquals("see you tomorrow", summaries[0].latestMessagePreview)
        assertEquals(5_000L, summaries[0].latestMessageAt)
        assertEquals(0, summaries[0].unreadCount)
    }
}
