package com.bitchat.android.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.ConversationKind
import com.bitchat.android.model.GroupChat
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Robolectric tests for the ConversationKind migration (plan Phase 1,
 * DATABASE_VERSION 4→5): the stored `kind` column on `conversations`,
 * DIRECT by default, GROUP for `group_` conversations — both on fresh
 * databases and when migrating a v4 database.
 */
@RunWith(RobolectricTestRunner::class)
class ConversationKindMigrationTest {
    private lateinit var context: Context
    private lateinit var databaseName: String
    private lateinit var repository: ConversationRepository
    private val executor = Executors.newSingleThreadExecutor()
    private val dispatcher = executor.asCoroutineDispatcher()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        databaseName = "conversation-kind-test-${UUID.randomUUID()}.db"
    }

    @After
    fun tearDown() {
        if (::repository.isInitialized) repository.closeForTest()
        dispatcher.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun `fresh database stores DIRECT for DMs and GROUP for group conversations`() {
        repository = ConversationRepository(
            context = context,
            dispatcher = dispatcher,
            databaseName = databaseName,
            storageCipher = InMemoryConversationStorageCipher()
        )
        val dm = BitchatMessage(
            id = "dm-1",
            sender = "alice",
            content = "hi",
            timestamp = Date(100L),
            isPrivate = true
        )
        repository.upsertMessage(
            conversationID = "peer-alice",
            aliases = setOf("peer-alice"),
            displayName = "alice",
            message = dm,
            isRead = true
        )
        val groupId = GroupChat.generateGroupId()
        val gm = BitchatMessage(
            id = "gm-1",
            sender = "bob",
            content = "hi group",
            timestamp = Date(100L),
            isPrivate = true,
            senderPeerID = groupId
        )
        repository.upsertMessage(
            conversationID = groupId,
            aliases = setOf(groupId),
            displayName = "Test Group",
            message = gm,
            isRead = true
        )
        runBlocking { repository.awaitPendingWrites() }

        assertEquals(
            ConversationKind.DIRECT,
            runBlocking { repository.conversationKindAndWait("peer-alice") }
        )
        assertEquals(
            ConversationKind.GROUP,
            runBlocking { repository.conversationKindAndWait(groupId) }
        )
        // Unknown conversations default DIRECT.
        assertEquals(
            ConversationKind.DIRECT,
            runBlocking { repository.conversationKindAndWait("peer-nobody") }
        )
    }

    @Test
    fun `migration 4 to 5 adds kind column defaulting DIRECT and backfills group rows`() {
        val fixtureName = "conversation-kind-migration-${UUID.randomUUID()}.db"
        val groupId = GroupChat.generateGroupId()
        val db = context.openOrCreateDatabase(fixtureName, Context.MODE_PRIVATE, null)
        // v4 shape of the conversations table: no kind column.
        db.execSQL(
            "CREATE TABLE conversations (" +
                "conversation_id TEXT COLLATE NOCASE PRIMARY KEY NOT NULL, " +
                "display_name TEXT, " +
                "display_name_ciphertext BLOB, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "INSERT INTO conversations VALUES ('peer-alice', NULL, NULL, 1, 1)"
        )
        db.execSQL(
            "INSERT INTO conversations VALUES ('$groupId', NULL, NULL, 1, 1)"
        )
        db.version = 4
        db.close()

        val database = ConversationDatabase(
            context = context,
            databaseName = fixtureName,
            storageCipher = InMemoryConversationStorageCipher()
        )
        // Opening the helper runs onUpgrade(4, 5).
        database.writableDatabase
        val kinds = mutableMapOf<String, String?>()
        database.readableDatabase.rawQuery(
            "SELECT conversation_id, kind FROM conversations",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                kinds[cursor.getString(0)] = cursor.getString(1)
            }
        }
        assertEquals("DIRECT", kinds["peer-alice"])
        assertEquals("GROUP", kinds[groupId])
        database.close()
        context.deleteDatabase(fixtureName)
    }
}
