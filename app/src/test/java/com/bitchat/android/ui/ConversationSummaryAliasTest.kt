package com.bitchat.android.ui

import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.GroupMember
import com.bitchat.android.model.GroupMemberStatus
import com.bitchat.android.model.GroupRecord
import com.bitchat.android.services.ConversationListPreferences
import com.bitchat.android.services.PrivateMessageArrivalOrder
import java.util.Date
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Chats-list group preview prefix: alias over stamped nickname. */
class ConversationSummaryAliasTest {

    private val groupId = "group_" + "a".repeat(64)
    private val davePubkey = "b".repeat(64)
    private val daveNoise = "c".repeat(64)

    private fun groupMessage(
        sender: String = "Dave",
        pubkey: String? = davePubkey,
        content: String = "hello"
    ) = BitchatMessage(
        id = "m1",
        sender = sender,
        content = content,
        timestamp = Date(5_000L),
        isPrivate = true,
        senderPeerID = groupId,
        senderNostrPubkey = pubkey
    )

    private fun preview(
        message: BitchatMessage,
        aliases: Map<String, Map<String, String>> = emptyMap(),
        conversationID: String = groupId
    ): String = buildConversationSummaries(
        unreadConversationIDs = emptySet(),
        privateChats = mapOf(conversationID to listOf(message)),
        currentUserIdentifiers = setOf("me"),
        canonicalize = { it },
        isMessageRead = { true },
        groupNames = mapOf(groupId to "Hike"),
        groupSenderAliases = aliases
    ).single().latestMessagePreview

    @Before
    fun setUp() = PrivateMessageArrivalOrder.clear()

    @After
    fun tearDown() = PrivateMessageArrivalOrder.clear()

    @Test
    fun `alias prefixes preview over nickname`() {
        val aliases = mapOf(groupId to mapOf(davePubkey to "Ace"))
        assertEquals("Ace: hello", preview(groupMessage(), aliases))
    }

    @Test
    fun `no alias and blank alias fall back to nickname`() {
        assertEquals("Dave: hello", preview(groupMessage()))
        val blank = mapOf(groupId to mapOf(davePubkey to "  "))
        assertEquals("Dave: hello", preview(groupMessage(), blank))
    }

    @Test
    fun `null sender pubkey falls back to nickname`() {
        // Messages received before sender pubkeys were stamped.
        val aliases = mapOf(groupId to mapOf(davePubkey to "Ace"))
        assertEquals("Dave: hello", preview(groupMessage(pubkey = null), aliases))
    }

    @Test
    fun `outgoing and system previews have no prefix`() {
        val aliases = mapOf(groupId to mapOf(davePubkey to "Ace"))
        assertEquals("hello", preview(groupMessage(sender = "me"), aliases))
        assertEquals(
            "hello",
            preview(groupMessage(sender = "system"), aliases)
        )
    }

    @Test
    fun `alias change recomputes preview`() {
        val message = groupMessage()
        assertEquals("Dave: hello", preview(message))
        val aliases = mapOf(groupId to mapOf(davePubkey to "Ace"))
        assertEquals("Ace: hello", preview(message, aliases))
    }

    @Test
    fun `dm preview unchanged by group aliases`() {
        val dm = BitchatMessage(
            id = "m2",
            sender = "Dave",
            content = "hello",
            timestamp = Date(5_000L),
            isPrivate = true,
            senderPeerID = "peer1",
            senderNostrPubkey = davePubkey
        )
        val aliases = mapOf(groupId to mapOf(davePubkey to "Ace"))
        assertEquals("hello", preview(dm, aliases, conversationID = "peer1"))
    }

    @Test
    fun `sender aliases rekey active members only and drop blanks`() {
        val record = GroupRecord(
            groupId = groupId,
            groupName = "Hike",
            ownerNoiseKeyHex = "d".repeat(64),
            members = listOf(
                GroupMember(daveNoise, davePubkey, "", seq = 2),
                GroupMember(
                    "e".repeat(64), "f".repeat(64), "",
                    status = GroupMemberStatus.REMOVED, seq = 3
                ),
                GroupMember("1".repeat(64), "2".repeat(64), "", seq = 4)
            )
        )
        val stored = mapOf(
            groupId to mapOf(
                daveNoise to ConversationListPreferences.GroupAliasEntry("Ace", 1L),
                "e".repeat(64) to
                    ConversationListPreferences.GroupAliasEntry("Gone", 1L),
                "1".repeat(64) to
                    ConversationListPreferences.GroupAliasEntry(" ", 1L)
            )
        )

        assertEquals(
            mapOf(groupId to mapOf(davePubkey to "Ace")),
            buildGroupSenderAliases(mapOf(groupId to record), stored)
        )
    }
}
