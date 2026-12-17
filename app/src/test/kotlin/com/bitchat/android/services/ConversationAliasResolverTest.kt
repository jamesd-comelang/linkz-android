package com.bitchat.android.services

import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.ui.ChatState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Date

class ConversationAliasResolverTest {
    private lateinit var scope: CoroutineScope
    private lateinit var state: ChatState

    @Before
    fun setUp() {
        AppStateStore.clear()
        scope = CoroutineScope(SupervisorJob())
        state = ChatState(scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        AppStateStore.clear()
    }

    @Test
    fun `explicit alias merge restores clamped sent-time order for interleaved arrivals`() {
        // First arrival carries a far-future peer clock: merge order
        // clamps it to receipt + 5 minutes (400_000), so it lands after
        // the 200_000/300_000 messages, not at its raw stated time.
        val firstArrival = BitchatMessage(
            id = "alias-a-first",
            sender = "alice",
            content = "first arrival through alias A, clock far ahead",
            timestamp = Date(10_000_000)
        )
        val secondArrival = BitchatMessage(
            id = "alias-b-first",
            sender = "alice",
            content = "second arrival through alias B",
            timestamp = Date(200_000)
        )
        val thirdArrival = BitchatMessage(
            id = "alias-a-second",
            sender = "alice",
            content = "third arrival through alias A",
            timestamp = Date(300_000)
        )
        PrivateMessageArrivalOrder.record(firstArrival.id, receivedAt = 100_000L)
        PrivateMessageArrivalOrder.record(secondArrival.id, receivedAt = 200_100L)
        PrivateMessageArrivalOrder.record(thirdArrival.id, receivedAt = 300_100L)
        AppStateStore.addPrivateMessage("target-peer", firstArrival)
        AppStateStore.addPrivateMessage("source-alias", secondArrival)
        AppStateStore.addPrivateMessage("target-peer", thirdArrival)
        state.setPrivateChats(
            linkedMapOf(
                "target-peer" to listOf(firstArrival, thirdArrival),
                "source-alias" to listOf(secondArrival)
            )
        )

        ConversationAliasResolver.unifyChatsIntoPeer(
            state = state,
            targetPeerID = "target-peer",
            keysToMerge = listOf("source-alias")
        )

        assertEquals(
            listOf(secondArrival, thirdArrival, firstArrival),
            state.getPrivateChatsValue()["target-peer"]
        )
        assertEquals(
            listOf(secondArrival, thirdArrival, firstArrival),
            AppStateStore.privateMessages.value["target-peer"]
        )
    }
}
