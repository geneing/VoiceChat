package com.voicechat.assistant.realtime.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageFetcherTest {

    @Test
    fun `only public http and https links are opened`() {
        assertEquals("https://huggingface.co/papers", PageFetcher.resolveUrl("huggingface.co/papers"))
        assertEquals("http://example.com/a?b=1", PageFetcher.resolveUrl(" http://example.com/a?b=1 "))
        assertEquals("https://example.com", PageFetcher.resolveUrl("<https://example.com>"))

        assertNull(PageFetcher.resolveUrl("file:///etc/passwd"))
        assertNull(PageFetcher.resolveUrl("javascript:alert(1)"))
        assertNull(PageFetcher.resolveUrl("http://localhost:8080/status"))
        assertNull(PageFetcher.resolveUrl("http://router.local/admin"))
        assertNull(PageFetcher.resolveUrl("http://printer.internal/"))
        assertNull(PageFetcher.resolveUrl(""))
    }

    @Test
    fun `the device and the local network are never reachable`() {
        assertNull(PageFetcher.resolveUrl("http://127.0.0.1:8080/"))
        assertNull(PageFetcher.resolveUrl("http://192.168.1.1/"))
        assertNull(PageFetcher.resolveUrl("http://10.0.0.5/admin"))
        assertNull(PageFetcher.resolveUrl("http://172.20.1.1/"))
        assertNull(PageFetcher.resolveUrl("http://169.254.169.254/latest/meta-data/"))
        assertNull(PageFetcher.resolveUrl("http://[::1]:9000/"))
        assertNull(PageFetcher.resolveUrl("http://router/"))
        assertNull(PageFetcher.resolveUrl("http://2130706433/"))
        assertNull(PageFetcher.resolveUrl("https://user:pass@example.com/"))
        assertEquals("https://example.com/ok", PageFetcher.resolveUrl("https://example.com/ok"))
    }

    @Test
    fun `html becomes readable text without scripts or styles`() {
        val html = """
            <html><head><title> Daily &amp; Papers </title>
            <style>body { color: red }</style>
            <script>window.x = "<p>not text</p>"</script></head>
            <body>
              <!-- a comment -->
              <h1>Trending</h1>
              <p>First paper &ndash; 21 upvotes</p>
              <ul><li>Second paper</li><li>Third &#8211; paper</li></ul>
            </body></html>
        """.trimIndent()

        val text = PageFetcher.htmlToText(html)

        assertTrue(text.contains("Trending"))
        assertTrue(text.contains("First paper – 21 upvotes"))
        assertTrue(text.contains("Second paper"))
        assertTrue(text.contains("Third – paper"))
        assertFalse(text.contains("color: red"))
        assertFalse(text.contains("window.x"))
        assertFalse(text.contains("<!--"))
        assertFalse(text.contains("<p>"))
    }

    @Test
    fun `json stays json and long text is clipped at a word boundary`() {
        val json = """[{"title":"A paper","upvotes":21}]"""
        assertEquals(json, PageFetcher.text(json, "application/json"))

        val long = "word ".repeat(4_000)
        val clipped = PageFetcher.text(long, "text/plain")
        assertTrue(clipped.length <= PageFetcher.MAX_CHARS)
        assertTrue(clipped.endsWith("word"))
    }

    @Test
    fun `named and numeric entities are decoded`() {
        assertEquals("a & b < c > d ' e \" f", PageFetcher.decode("a &amp; b &lt; c &gt; d &#39; e &quot; f"))
        assertEquals("café · 2026", PageFetcher.decode("caf&eacute; &middot; 2026"))
        assertEquals("&bogus; stays", PageFetcher.decode("&bogus; stays"))
    }
}
