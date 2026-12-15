package com.bitchat.android.services

import android.content.Context
import com.bitchat.android.identity.SecureIdentityStateManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Small encrypted, immediately observable preferences for conversation-list organization.
 *
 * Message history remains in SQLite; these compact sets and drafts belong in the app's existing
 * Keystore-backed preference store. Panic clearing the identity store also removes these values.
 */
internal class ConversationListPreferences private constructor(
    private val stateManager: SecureIdentityStateManager,
    private val canonicalize: (String) -> String
) {
    private constructor(context: Context) : this(
        SecureIdentityStateManager(context.applicationContext),
        ContactDirectory::canonicalConversationId
    )

    internal constructor(
        stateManager: SecureIdentityStateManager,
        testOnly: Boolean,
        canonicalize: (String) -> String = ContactDirectory::canonicalConversationId
    ) : this(stateManager, canonicalize) {
        require(testOnly) { "Injected conversation preferences are test-only" }
    }

    companion object {
        private const val PINNED_KEY = "conversation_pinned_v1"
        private const val MUTED_KEY = "conversation_muted_v1"
        private const val DRAFTS_KEY = "conversation_drafts_v1"
        // Group Chat Info rows with no behaviour behind them yet: "Save to
        // Contacts" has no saved-groups list to land in, and "Display
        // Members' Nicknames" is read by the group transcript (off hides
        // sender names). Both persist here, in the same encrypted store as
        // pin/mute, so a later slice can give Save to Contacts a home
        // without migrating values. Mute and Pin are NOT duplicated here:
        // they already live in this store and the Chats list, the unread
        // badge, and notification suppression all read them, groups included.
        private const val GROUP_SAVED_KEY = "conversation_group_saved_v1"
        private const val GROUP_NICKNAMES_HIDDEN_KEY =
            "conversation_group_nicknames_hidden_v1"
        // Chat Info local stores (2026-12-15): group remark （备注，
        // private to this device, replaces the group name in the
        // Chats list), per-group chat background preset id, and
        // per-member group aliases （群昵称， synced by broadcast but
        // stored locally — the roster stays owner-authoritative).
        private const val GROUP_REMARKS_KEY = "conversation_group_remarks_v1"
        private const val GROUP_BACKGROUNDS_KEY =
            "conversation_group_backgrounds_v1"
        private const val GROUP_ALIASES_KEY = "conversation_group_aliases_v1"
        private const val MAX_GROUP_REMARK_CHARS = 64
        private const val MAX_DRAFT_CHARS = 8_000
        private const val MAX_DRAFTS = 50
        private const val MAX_DRAFT_CHARS_TOTAL = 128_000

        @Volatile
        private var instance: ConversationListPreferences? = null

        fun getInstance(context: Context): ConversationListPreferences =
            instance ?: synchronized(this) {
                instance ?: ConversationListPreferences(context.applicationContext).also {
                    instance = it
                }
            }
    }

    private val _pinned = MutableStateFlow(loadSet(PINNED_KEY))
    val pinned: StateFlow<Set<String>> = _pinned.asStateFlow()
    private val _muted = MutableStateFlow(loadSet(MUTED_KEY))
    val muted: StateFlow<Set<String>> = _muted.asStateFlow()
    private val _drafts = MutableStateFlow(loadDrafts())
    val drafts: StateFlow<Map<String, String>> = _drafts.asStateFlow()
    // Groups the user marked "Save to Contacts" in Chat Info. No
    // behaviour reads this set yet — see the key comment above.
    private val _savedGroups = MutableStateFlow(loadSet(GROUP_SAVED_KEY))
    val savedGroups: StateFlow<Set<String>> = _savedGroups.asStateFlow()
    // Groups where "Display Members' Nicknames" is off. The group
    // transcript hides sender names for these; shown by default.
    private val _nicknamesHiddenGroups =
        MutableStateFlow(loadSet(GROUP_NICKNAMES_HIDDEN_KEY))
    val nicknamesHiddenGroups: StateFlow<Set<String>> =
        _nicknamesHiddenGroups.asStateFlow()

    /** One member's per-group alias plus its monotonic version. */
    data class GroupAliasEntry(val alias: String, val version: Long)

    // Group remark by groupId (lowercase). Local only, never synced.
    private val _groupRemarks = MutableStateFlow(loadStringMap(GROUP_REMARKS_KEY))
    val groupRemarks: StateFlow<Map<String, String>> = _groupRemarks.asStateFlow()

    // Chat background preset id by groupId (lowercase). Local only.
    private val _groupBackgrounds =
        MutableStateFlow(loadStringMap(GROUP_BACKGROUNDS_KEY))
    val groupBackgrounds: StateFlow<Map<String, String>> =
        _groupBackgrounds.asStateFlow()

    // Group aliases: groupId (lowercase) -> member Noise key hex
    // (lowercase) -> entry. Blank alias entries are kept: their
    // version is the tombstone that stops a stale replay resurrecting
    // a cleared alias.
    private val _groupAliases = MutableStateFlow(loadAliases())
    val groupAliases: StateFlow<Map<String, Map<String, GroupAliasEntry>>> =
        _groupAliases.asStateFlow()

    fun togglePinned(conversationID: String) {
        _pinned.value = _pinned.value.toggle(normalize(conversationID))
        saveSet(PINNED_KEY, _pinned.value)
    }

    fun toggleMuted(conversationID: String) {
        _muted.value = _muted.value.toggle(normalize(conversationID))
        saveSet(MUTED_KEY, _muted.value)
    }

    fun isMuted(conversationID: String): Boolean =
        normalize(conversationID) in _muted.value

    fun isPinned(conversationID: String): Boolean =
        normalize(conversationID) in _pinned.value

    fun toggleSaved(conversationID: String) {
        _savedGroups.value = _savedGroups.value.toggle(normalize(conversationID))
        saveSet(GROUP_SAVED_KEY, _savedGroups.value)
    }

    fun isSaved(conversationID: String): Boolean =
        normalize(conversationID) in _savedGroups.value

    fun toggleNicknamesHidden(conversationID: String) {
        _nicknamesHiddenGroups.value =
            _nicknamesHiddenGroups.value.toggle(normalize(conversationID))
        saveSet(GROUP_NICKNAMES_HIDDEN_KEY, _nicknamesHiddenGroups.value)
    }

    fun areNicknamesHidden(conversationID: String): Boolean =
        normalize(conversationID) in _nicknamesHiddenGroups.value

    /** Local remark for a group, or null when unset. */
    fun groupRemark(groupId: String): String? =
        _groupRemarks.value[normalize(groupId)]?.takeIf { it.isNotBlank() }

    /** Set or clear (blank) the local remark for a group. */
    fun setGroupRemark(groupId: String, remark: String) {
        val key = normalize(groupId)
        val trimmed = remark.trim().take(MAX_GROUP_REMARK_CHARS)
        _groupRemarks.value = if (trimmed.isEmpty()) {
            _groupRemarks.value - key
        } else {
            _groupRemarks.value + (key to trimmed)
        }
        saveStringMap(GROUP_REMARKS_KEY, _groupRemarks.value)
    }

    /** Chat background preset id for a group, or null for the default. */
    fun groupBackground(groupId: String): String? =
        _groupBackgrounds.value[normalize(groupId)]?.takeIf { it.isNotBlank() }

    /** Set or clear (null/blank) the chat background preset for a group. */
    fun setGroupBackground(groupId: String, presetId: String?) {
        val key = normalize(groupId)
        _groupBackgrounds.value = if (presetId.isNullOrBlank()) {
            _groupBackgrounds.value - key
        } else {
            _groupBackgrounds.value + (key to presetId)
        }
        saveStringMap(GROUP_BACKGROUNDS_KEY, _groupBackgrounds.value)
    }

    /** Stored alias entry for one member of a group, or null. */
    fun groupAlias(groupId: String, memberNoiseKeyHex: String): GroupAliasEntry? =
        _groupAliases.value[normalize(groupId)]
            ?.get(memberNoiseKeyHex.lowercase())

    /** Store an alias entry (blank alias = cleared tombstone). */
    fun setGroupAlias(
        groupId: String,
        memberNoiseKeyHex: String,
        alias: String,
        version: Long
    ) {
        val key = normalize(groupId)
        val memberKey = memberNoiseKeyHex.lowercase()
        val updated = _groupAliases.value.toMutableMap()
        updated[key] = (updated[key] ?: emptyMap()) +
            (memberKey to GroupAliasEntry(alias, version))
        _groupAliases.value = updated
        saveAliases()
    }

    fun draftFor(conversationID: String): String? =
        _drafts.value[normalize(conversationID)]

    fun setDraft(conversationID: String, text: String) {
        val key = normalize(conversationID)
        val updated = _drafts.value.toMutableMap()
        // Reinsert edited drafts at the end so bounded eviction approximates least-recently-used.
        updated.remove(key)
        val bounded = text.take(MAX_DRAFT_CHARS)
        if (bounded.isNotBlank()) updated[key] = bounded
        val retained = boundDrafts(updated)
        _drafts.value = retained
        saveDrafts(retained)
    }

    fun removeConversation(conversationID: String) {
        val key = normalize(conversationID)
        _pinned.value = _pinned.value - key
        _muted.value = _muted.value - key
        _drafts.value = _drafts.value - key
        _savedGroups.value = _savedGroups.value - key
        _nicknamesHiddenGroups.value = _nicknamesHiddenGroups.value - key
        _groupRemarks.value = _groupRemarks.value - key
        _groupBackgrounds.value = _groupBackgrounds.value - key
        _groupAliases.value = _groupAliases.value - key
        saveSet(PINNED_KEY, _pinned.value)
        saveSet(MUTED_KEY, _muted.value)
        saveSet(GROUP_SAVED_KEY, _savedGroups.value)
        saveSet(GROUP_NICKNAMES_HIDDEN_KEY, _nicknamesHiddenGroups.value)
        saveStringMap(GROUP_REMARKS_KEY, _groupRemarks.value)
        saveStringMap(GROUP_BACKGROUNDS_KEY, _groupBackgrounds.value)
        saveAliases()
        saveDrafts(_drafts.value)
    }

    /**
     * Re-key list preferences when a transient mesh ID becomes a stable contact identity.
     * Without this, pin, mute, and draft state appears to disappear after a Noise/favorite update.
     */
    fun canonicalizeAliases() {
        val canonicalPinned = _pinned.value.mapTo(linkedSetOf(), ::normalize)
        val canonicalMuted = _muted.value.mapTo(linkedSetOf(), ::normalize)
        val canonicalSavedGroups = _savedGroups.value.mapTo(linkedSetOf(), ::normalize)
        val canonicalNicknamesHidden =
            _nicknamesHiddenGroups.value.mapTo(linkedSetOf(), ::normalize)
        val canonicalDrafts = linkedMapOf<String, String>()
        _drafts.value.forEach { (conversationID, draft) ->
            canonicalDrafts[normalize(conversationID)] = draft
        }

        if (canonicalPinned != _pinned.value) {
            _pinned.value = canonicalPinned
            saveSet(PINNED_KEY, canonicalPinned)
        }
        if (canonicalMuted != _muted.value) {
            _muted.value = canonicalMuted
            saveSet(MUTED_KEY, canonicalMuted)
        }
        if (canonicalSavedGroups != _savedGroups.value) {
            _savedGroups.value = canonicalSavedGroups
            saveSet(GROUP_SAVED_KEY, canonicalSavedGroups)
        }
        if (canonicalNicknamesHidden != _nicknamesHiddenGroups.value) {
            _nicknamesHiddenGroups.value = canonicalNicknamesHidden
            saveSet(GROUP_NICKNAMES_HIDDEN_KEY, canonicalNicknamesHidden)
        }
        // Group-keyed maps: group ids are already canonical, but run
        // the same normalization so a legacy key form cannot strand
        // a remark/background/alias.
        val canonicalRemarks = _groupRemarks.value.mapKeys { normalize(it.key) }
        if (canonicalRemarks != _groupRemarks.value) {
            _groupRemarks.value = canonicalRemarks
            saveStringMap(GROUP_REMARKS_KEY, canonicalRemarks)
        }
        val canonicalBackgrounds =
            _groupBackgrounds.value.mapKeys { normalize(it.key) }
        if (canonicalBackgrounds != _groupBackgrounds.value) {
            _groupBackgrounds.value = canonicalBackgrounds
            saveStringMap(GROUP_BACKGROUNDS_KEY, canonicalBackgrounds)
        }
        val canonicalAliases = _groupAliases.value.mapKeys { normalize(it.key) }
        if (canonicalAliases != _groupAliases.value) {
            _groupAliases.value = canonicalAliases
            saveAliases()
        }
        if (canonicalDrafts != _drafts.value) {
            val bounded = boundDrafts(canonicalDrafts)
            _drafts.value = bounded
            saveDrafts(bounded)
        }
    }

    fun clearInMemory() {
        _pinned.value = emptySet()
        _muted.value = emptySet()
        _drafts.value = emptyMap()
        _savedGroups.value = emptySet()
        _nicknamesHiddenGroups.value = emptySet()
        _groupRemarks.value = emptyMap()
        _groupBackgrounds.value = emptyMap()
        _groupAliases.value = emptyMap()
    }

    fun clearAll(): Boolean {
        val cleared = stateManager.clearSecureValuesSynchronously(
            PINNED_KEY,
            MUTED_KEY,
            DRAFTS_KEY,
            GROUP_SAVED_KEY,
            GROUP_NICKNAMES_HIDDEN_KEY,
            GROUP_REMARKS_KEY,
            GROUP_BACKGROUNDS_KEY,
            GROUP_ALIASES_KEY
        )
        clearInMemory()
        return cleared
    }

    private fun loadSet(key: String): Set<String> = runCatching {
        val array = JSONArray(stateManager.getSecureValue(key) ?: return emptySet())
        buildSet {
            for (index in 0 until array.length()) add(normalize(array.getString(index)))
        }
    }.getOrDefault(emptySet())

    private fun saveSet(key: String, values: Set<String>) {
        stateManager.storeSecureValue(key, JSONArray(values.sorted()).toString())
    }

    private fun loadStringMap(key: String): Map<String, String> = runCatching {
        val json = JSONObject(stateManager.getSecureValue(key) ?: return emptyMap())
        buildMap {
            json.keys().forEach { mapKey ->
                json.optString(mapKey).takeIf { it.isNotBlank() }?.let { value ->
                    put(normalize(mapKey), value)
                }
            }
        }
    }.getOrDefault(emptyMap())

    private fun saveStringMap(key: String, values: Map<String, String>) {
        stateManager.storeSecureValue(
            key,
            JSONObject().apply {
                values.forEach { (mapKey, value) -> put(mapKey, value) }
            }.toString()
        )
    }

    private fun loadAliases(): Map<String, Map<String, GroupAliasEntry>> =
        runCatching {
            val json = JSONObject(
                stateManager.getSecureValue(GROUP_ALIASES_KEY) ?: return emptyMap()
            )
            buildMap {
                json.keys().forEach { groupKey ->
                    val members = json.optJSONObject(groupKey) ?: return@forEach
                    val entries = buildMap {
                        members.keys().forEach { memberKey ->
                            val entry = members.optJSONObject(memberKey)
                                ?: return@forEach
                            put(
                                memberKey.lowercase(),
                                GroupAliasEntry(
                                    alias = entry.optString("alias"),
                                    version = entry.optLong("version")
                                )
                            )
                        }
                    }
                    if (entries.isNotEmpty()) put(normalize(groupKey), entries)
                }
            }
        }.getOrDefault(emptyMap())

    private fun saveAliases() {
        stateManager.storeSecureValue(
            GROUP_ALIASES_KEY,
            JSONObject().apply {
                _groupAliases.value.forEach { (groupKey, members) ->
                    put(
                        groupKey,
                        JSONObject().apply {
                            members.forEach { (memberKey, entry) ->
                                put(
                                    memberKey,
                                    JSONObject()
                                        .put("alias", entry.alias)
                                        .put("version", entry.version)
                                )
                            }
                        }
                    )
                }
            }.toString()
        )
    }

    private fun loadDrafts(): Map<String, String> = runCatching {
        val json = JSONObject(stateManager.getSecureValue(DRAFTS_KEY) ?: return emptyMap())
        val loaded = buildMap {
            json.keys().forEach { key ->
                json.optString(key).takeIf(String::isNotBlank)?.let {
                    put(normalize(key), it.take(MAX_DRAFT_CHARS))
                }
            }
        }
        boundDrafts(loaded)
    }.getOrDefault(emptyMap())

    private fun saveDrafts(values: Map<String, String>) {
        stateManager.storeSecureValue(
            DRAFTS_KEY,
            JSONObject().apply {
                values.forEach { (key, value) -> put(key, value) }
            }.toString()
        )
    }

    private fun Set<String>.toggle(value: String): Set<String> =
        if (value in this) this - value else this + value

    private fun normalize(value: String): String =
        canonicalize(value).lowercase()

    private fun boundDrafts(values: Map<String, String>): Map<String, String> {
        val retained = LinkedHashMap(values)
        while (
            retained.size > MAX_DRAFTS ||
            retained.values.sumOf(String::length) > MAX_DRAFT_CHARS_TOTAL
        ) {
            val oldest = retained.keys.firstOrNull() ?: break
            retained.remove(oldest)
        }
        return retained
    }

}
