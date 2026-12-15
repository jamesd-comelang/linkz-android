package com.bitchat.android.ui.linkz

import com.bitchat.android.model.BitchatMessage
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Chat Info -> Search Chat History: local keyword + sender filter. */
class LinkzGroupSearchTest {

    private fun message(
        id: String,
        sender: String,
        content: String,
        atMs: Long
    ) = BitchatMessage(
        id = id,
        sender = sender,
        content = content,
        timestamp = Date(atMs),
        isPrivate = true,
        senderPeerID = "group_test"
    )

    private val messages = listOf(
        message("1", "Alice", "Trailhead at nine", 1_000L),
        message("2", "Bob", "Bring the TRAIL map", 2_000L),
        message("3", "Alice", "Lunch after", 3_000L),
        message("4", "system", "Alice invited Bob to the group chat", 4_000L)
    )

    @Test
    fun `keyword search is case-insensitive and newest first`() {
        val results = searchGroupMessages(messages, "trail", null)
        assertEquals(listOf("2", "1"), results.map { it.id })
    }

    @Test
    fun `sender filter narrows results and blank query lists recent`() {
        val results = searchGroupMessages(messages, "", "Alice")
        assertEquals(listOf("3", "1"), results.map { it.id })
    }

    @Test
    fun `system messages never match and no match is empty`() {
        assertTrue(searchGroupMessages(messages, "invited", null).isEmpty())
        assertTrue(searchGroupMessages(messages, "zzz", null).isEmpty())
    }

    @Test
    fun `sender name matches as keyword too`() {
        val results = searchGroupMessages(messages, "bob", null)
        assertEquals(listOf("2"), results.map { it.id })
    }
}
