package com.voicechat.assistant.realtime.handoff

import com.voicechat.assistant.data.model.SearchProvider
import java.time.LocalDate

/**
 * One composed news digest, kept for the same window as the dated search
 * sections it was built from.
 *
 * A second news question inside that window must be answered with the same
 * dated stories. Without this the realtime model answers the repeat from the
 * conversation and says "I just told you", which is a vague, dateless recap
 * instead of the digest.
 */
class NewsDigestCache(private val ttlMs: Long = TTL_MS) {

    data class Digest(val text: String, val model: String, val asOf: LocalDate)

    private data class Entry(val digest: Digest, val provider: SearchProvider, val atMs: Long)

    private var entry: Entry? = null

    /** The digest for [provider] and [today], or null when it is too old to serve. */
    fun get(
        provider: SearchProvider,
        today: LocalDate,
        nowMs: Long = System.currentTimeMillis(),
    ): Digest? {
        val current = entry ?: return null
        if (current.provider != provider) return null
        if (current.digest.asOf != today) return null
        if (nowMs - current.atMs >= ttlMs) return null
        return current.digest
    }

    fun put(
        provider: SearchProvider,
        digest: Digest,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        entry = Entry(digest, provider, nowMs)
    }

    fun clear() {
        entry = null
    }

    companion object {
        /** Matches the section cache: a digest and its items are equally fresh. */
        const val TTL_MS = 10 * 60 * 1000L
    }
}
