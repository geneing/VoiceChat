package com.voicechat.assistant.realtime.handoff

import com.voicechat.assistant.data.model.SearchProvider
import java.time.LocalDate
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewsDigestCacheTest {

    private val today = LocalDate.of(2026, 12, 7)
    private val digest = NewsDigestCache.Digest(
        "World: coalition talks resume, 7 December 2026. Markets: the S&P 500 fell 1.2%.",
        "qwen3.8-flash",
        today,
    )

    @Test
    fun `a repeat news question inside the window gets the same digest`() {
        val cache = NewsDigestCache()
        cache.put(SearchProvider.EXA, digest, nowMs = 1_000)
        val hit = cache.get(SearchProvider.EXA, today, nowMs = 1_000 + 9 * 60_000)
        assertNotNull(hit)
        val output = NewsPrompt.toolOutput(hit!!.text, hit.model, hit.asOf)
        assertTrue(output.contains("coalition talks resume"))
        assertTrue(output.contains("1.2%"))
    }

    @Test
    fun `the digest expires with the section cache`() {
        val cache = NewsDigestCache()
        cache.put(SearchProvider.EXA, digest, nowMs = 0)
        assertNull(cache.get(SearchProvider.EXA, today, nowMs = NewsDigestCache.TTL_MS))
    }

    @Test
    fun `another provider or day does not reuse the digest`() {
        val cache = NewsDigestCache()
        cache.put(SearchProvider.EXA, digest, nowMs = 0)
        assertNull(cache.get(SearchProvider.BRAVE, today, nowMs = 1_000))
        assertNull(cache.get(SearchProvider.EXA, today.plusDays(1), nowMs = 1_000))
    }
}
