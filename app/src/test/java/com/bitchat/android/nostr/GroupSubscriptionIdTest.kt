package com.bitchat.android.nostr

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupSubscriptionIdTest {

    @Test
    fun `group subscription id stays within the NIP-01 64 char cap`() {
        val groupId = "group_" + "a".repeat(64)
        val id = NostrBackgroundRuntime.groupSubscriptionId(groupId)
        assertTrue("subscription id too long: ${id.length}", id.length <= 64)
        assertEquals("grp-" + "a".repeat(40), id)
    }

    @Test
    fun `closed response parses subscription id and reason`() {
        val json = JsonParser.parseString(
            """["CLOSED","grp-abc","error: subscription id too long"]"""
        ).asJsonArray
        val response = NostrResponse.fromJsonArray(json)
        assertTrue(response is NostrResponse.Closed)
        response as NostrResponse.Closed
        assertEquals("grp-abc", response.subscriptionId)
        assertEquals("error: subscription id too long", response.message)
    }
}
