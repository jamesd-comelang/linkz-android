package com.bitchat.android.qa

import java.security.MessageDigest

/**
 * In-memory fake Nostr relay for QA scenarios (docs/qa-harness.md).
 *
 * Stores every published event, delivers live to online subscribers
 * whose filter matches, and replays stored matches on reconnect
 * (events a phone already received are not redelivered).
 *
 * One deliberate modelling choice: DM events (kind [DM_KIND]) for an
 * offline phone are NOT retained for replay. That simulates the
 * production failure S3 pull recovery exists for — a bundle/key DM
 * push that never lands (relay retention, gift-wrap expiry) — while
 * broadcast events (group kind 1001, Moments kind 1042) replay like a
 * relay subscription backfill. It is a scenario tool, not a claim
 * about real relay behaviour.
 */
const val DM_KIND: Int = 4

data class RelayEvent(
    val id: String,
    val kind: Int,
    val authorPubkeyHex: String,
    val tags: Map<String, List<String>>,
    val content: String,
    val createdAtMs: Long
) {
    fun tag(name: String): String? = tags[name]?.firstOrNull()
}

/** Subscription filter: kinds + optional `#d` / `#p` tag values. */
data class RelayFilter(
    val kinds: Set<Int>,
    val dTag: String? = null,
    val pTag: String? = null
) {
    fun matches(event: RelayEvent): Boolean =
        event.kind in kinds &&
            (dTag == null || event.tag("d") == dTag) &&
            (pTag == null || event.tag("p") == pTag)
}

class FakeRelay {
    private val store = mutableListOf<RelayEvent>()
    private val subscribers = mutableListOf<FakePhone>()
    private val deliveredIds = mutableMapOf<String, MutableSet<String>>()
    private var counter = 0L

    fun subscribe(phone: FakePhone) {
        if (phone !in subscribers) subscribers.add(phone)
    }

    /** Publish one event; returns it with its relay-assigned id. */
    fun publish(
        kind: Int,
        authorPubkeyHex: String,
        tags: Map<String, List<String>> = emptyMap(),
        content: String,
        createdAtMs: Long = System.currentTimeMillis()
    ): RelayEvent {
        counter++
        val id = MessageDigest.getInstance("SHA-256")
            .digest("$counter|$kind|$authorPubkeyHex|$content".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val event = RelayEvent(id, kind, authorPubkeyHex, tags, content, createdAtMs)
        store.add(event)
        for (phone in subscribers.toList()) {
            if (phone.online && phone.filters.any { it.matches(event) }) {
                deliver(phone, event)
            }
        }
        return event
    }

    /** Reconnect replay: stored broadcast matches not yet delivered. */
    fun replayTo(phone: FakePhone) {
        for (event in store.toList()) {
            if (event.kind == DM_KIND) continue // missed DM pushes stay missed
            if (phone.filters.any { it.matches(event) }) deliver(phone, event)
        }
    }

    /** Redeliver one stored event (duplicate-delivery scenarios). */
    fun redeliver(phone: FakePhone, event: RelayEvent) {
        phone.onRelayEvent(event)
    }

    /** Simulate a relay losing one stored event (retention/expiry). */
    fun forget(eventId: String) {
        store.removeAll { it.id == eventId }
    }

    fun events(kind: Int? = null): List<RelayEvent> =
        store.filter { kind == null || it.kind == kind }

    private fun deliver(phone: FakePhone, event: RelayEvent) {
        val seen = deliveredIds.getOrPut(phone.name) { mutableSetOf() }
        if (!seen.add(event.id)) return
        phone.onRelayEvent(event)
    }
}
