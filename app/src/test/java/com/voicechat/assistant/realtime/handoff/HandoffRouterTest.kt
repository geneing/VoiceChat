package com.voicechat.assistant.realtime.handoff

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffRouterTest {

    /** Typed users opt in to deterministic pre-reasoning; the defaults are off. */
    private val config = HandoffConfig(forceForTypedTurns = true)

    @Test
    fun `maths and derivations escalate`() {
        assertTrue(
            HandoffRouter.shouldEscalate(
                "Can you prove that the square root of 2 is irrational, step by step?",
                config,
            ),
        )
    }

    @Test
    fun `code questions escalate`() {
        assertTrue(
            HandoffRouter.shouldEscalate(
                "Why does this crash?\n```python\nprint(total / count)\n```",
                config,
            ),
        )
    }

    @Test
    fun `design and trade-off questions escalate`() {
        assertTrue(
            HandoffRouter.shouldEscalate(
                "Design a REST API for a todo app with auth, and explain the " +
                    "trade-offs between JWT and sessions.",
                config,
            ),
        )
    }

    @Test
    fun `attached documents escalate a short request`() {
        assertTrue(
            HandoffRouter.shouldEscalate(
                "Summarise the attached contract and list the risks.",
                config,
                documentAttached = true,
            ),
        )
    }

    @Test
    fun `small talk and current facts stay with the voice model`() {
        assertFalse(HandoffRouter.shouldEscalate("What's the weather like today?", config))
        assertFalse(HandoffRouter.shouldEscalate("hello there", config))
        assertFalse(HandoffRouter.shouldEscalate("Tell me a joke about cats", config))
        assertFalse(HandoffRouter.shouldEscalate("What time is it in Berlin right now?", config))
    }

    @Test
    fun `length alone is not enough`() {
        val long = "just chatting about the weekend plans and the family lunch ".repeat(5)
        assertTrue(long.length > 220)
        assertFalse(HandoffRouter.shouldEscalate(long, config))
    }

    @Test
    fun `the heuristic can be switched off`() {
        assertFalse(
            HandoffRouter.shouldEscalate(
                "Can you prove that the square root of 2 is irrational, step by step?",
                config.copy(forceForTypedTurns = false),
            ),
        )
    }

    @Test
    fun `no handoff config never escalates`() {
        assertFalse(
            HandoffRouter.shouldEscalate(
                "Can you prove that the square root of 2 is irrational, step by step?",
                null,
            ),
        )
    }

    @Test
    fun `a short hard question escalates and is pre-warmed`() {
        val short = "Can you prove that the square root of 2 is irrational, step by step?"
        assertTrue(HandoffRouter.shouldEscalate(short, config))
        assertTrue(HandoffRouter.shouldSpeculate(short, config))
    }

    @Test
    fun `a clearly hard voice transcript is pre-warmed`() {
        val hard = (
            "I need to work out how to derive the closed form for the recurrence we talked " +
                "about yesterday, then compute the expected number of comparisons for the " +
                "algorithm and show every step so I can follow the derivation at the board. "
            ).repeat(2)
        assertTrue(hard.length >= 400)
        assertTrue(HandoffRouter.shouldSpeculate(hard, config))
    }

    @Test
    fun `speculation is off when switched off or unconfigured`() {
        val hard = (
            "I need to work out how to derive the closed form for the recurrence we talked " +
                "about yesterday, then compute the expected number of comparisons for the " +
                "algorithm and show every step so I can follow the derivation at the board. "
            ).repeat(2)
        assertFalse(HandoffRouter.shouldSpeculate(hard, config.copy(speculativeVoice = false)))
        assertFalse(HandoffRouter.shouldSpeculate(hard, null))
        assertFalse(HandoffRouter.shouldSpeculate("what is the weather like", config))
    }

    @Test
    fun `a news-shaped deep reasoning task belongs to the news pipeline`() {
        assertTrue(HandoffRouter.isNewsTask("What's the news today?"))
        assertTrue(
            HandoffRouter.isNewsTask(
                "Get today's news digest for Sunday, December 6, 2026: the most impactful " +
                    "world news, the most impactful US and world market news (indices, " +
                    "bonds, technology and trends), and AI news (papers discussed on " +
                    "Reddit, model releases, open-source models).",
            ),
        )
        assertTrue(HandoffRouter.isNewsTask("Give me the headlines and the market wrap."))
    }

    @Test
    fun `maths and code stay with the reasoner even when they mention news`() {
        assertFalse(
            HandoffRouter.isNewsTask(
                "Prove that the square root of 2 is irrational, step by step.",
            ),
        )
        assertFalse(
            HandoffRouter.isNewsTask(
                "Write a Kotlin function that fetches the news and prints the headlines.",
            ),
        )
        assertFalse(HandoffRouter.isNewsTask("Refactor the trading dashboard module."))
    }

    @Test
    fun `a live lookup task is grounded with the app's search and fetch`() {
        assertTrue(
            HandoffRouter.isLiveLookupTask(
                "What are the top papers currently listed on the Hugging Face Papers page?",
            ),
        )
        assertTrue(
            HandoffRouter.isLiveLookupTask(
                "List the currently trending papers on the Hugging Face Papers page.",
            ),
        )
        assertTrue(HandoffRouter.isLiveLookupTask("What are the trending papers today?"))
        assertTrue(HandoffRouter.isLiveLookupTask("Show me the latest arXiv papers on diffusion."))
        assertTrue(HandoffRouter.isLiveLookupTask("Any new model releases this week?"))
        assertTrue(HandoffRouter.isLiveLookupTask("What is the price of Bitcoin right now?"))
        assertTrue(HandoffRouter.isLiveLookupTask("Who won the match last night?"))
        assertTrue(HandoffRouter.isLiveLookupTask("Read https://example.com/status and explain it."))
    }

    @Test
    fun `a summary of a specific work is grounded with the app's search`() {
        assertTrue(HandoffRouter.isLiveLookupTask("Can you summarise the book Dune for me?"))
        assertTrue(HandoffRouter.isLiveLookupTask("Give me a summary of Pride and Prejudice"))
        assertTrue(HandoffRouter.isLiveLookupTask("Summarize Dune"))
        assertTrue(HandoffRouter.isLiveLookupTask("Summarise the novel 'The Left Hand of Darkness'"))
        assertTrue(HandoffRouter.isLiveLookupTask("What happens at the end of the film Arrival?"))
        assertTrue(HandoffRouter.isLiveLookupTask("Who wrote Middlemarch?"))
        assertTrue(HandoffRouter.isLiveLookupTask("Recommend me a book about Roman Britain"))
        assertTrue(HandoffRouter.isLiveLookupTask("Summarize the paper on diffusion models"))
    }

    @Test
    fun `summarising pasted text and writing fiction are not lookups`() {
        val pasted = "Summarise this chapter: " + "The committee looked at the plan and nodded slowly. ".repeat(12)
        assertTrue(pasted.length > 400)
        assertFalse(HandoffRouter.isLiveLookupTask(pasted))
        assertFalse(HandoffRouter.isLiveLookupTask("Summarize this attached contract for me"))
        assertFalse(HandoffRouter.isLiveLookupTask("Summarize this article"))
        assertFalse(HandoffRouter.isLiveLookupTask("Summarise the attached essay"))
        assertFalse(HandoffRouter.isLiveLookupTask("Write a short story about a librarian"))
        assertFalse(HandoffRouter.isLiveLookupTask("Write a book summary template in Kotlin"))
    }

    @Test
    fun `reasoning and design tasks are not searched`() {
        assertFalse(HandoffRouter.isLiveLookupTask("Explain the attention mechanism in a transformer."))
        assertFalse(HandoffRouter.isLiveLookupTask("Write a function that downloads arXiv papers."))
        assertFalse(HandoffRouter.isLiveLookupTask("Prove the bound in the paper, step by step."))
        assertFalse(HandoffRouter.isLiveLookupTask("Design a REST API for a todo app with auth."))
        assertFalse(HandoffRouter.isLiveLookupTask("Compare JWT and session cookies for this app."))
    }

    @Test
    fun `a news task is answered by the digest the pipeline built`() {
        assertTrue(HandoffRouter.isNewsTask("What's the news today?"))
        val digest = NewsPrompt.toolOutput(
            "World: a dated story. Markets: the S&P 500 moved.",
            "qwen3.8-flash",
            java.time.LocalDate.of(2026, 12, 6),
        )
        assertTrue(digest.contains("\"ok\":true"))
        assertTrue(digest.contains("World: a dated story."))
        assertTrue(digest.contains("lead with the world news"))
    }

    @Test
    fun `a news handoff without a digest model is sent back to get_news`() {
        val output = NewsPrompt.redirectToNews()
        assertTrue(output.contains("\"redirect\":\"get_news\""))
        assertTrue(output.contains("Call get_news"))
        assertFalse(output.contains("I don't have access"))
    }

    @Test
    fun `a voice news turn that skipped the tool is retried once`() {
        assertTrue(
            HandoffRouter.needsNewsRetry(
                voiceTurn = true,
                usedTool = false,
                alreadyRetried = false,
                transcript = "What's the news today?",
                newsAvailable = true,
            ),
        )
        assertFalse(
            HandoffRouter.needsNewsRetry(
                voiceTurn = true,
                usedTool = false,
                alreadyRetried = true,
                transcript = "What's the news today?",
                newsAvailable = true,
            ),
        )
        assertFalse(
            HandoffRouter.needsNewsRetry(
                voiceTurn = false,
                usedTool = false,
                alreadyRetried = false,
                transcript = "What's the news today?",
                newsAvailable = true,
            ),
        )
        assertFalse(
            HandoffRouter.needsNewsRetry(
                voiceTurn = true,
                usedTool = true,
                alreadyRetried = false,
                transcript = "What's the news today?",
                newsAvailable = true,
            ),
        )
        assertFalse(
            HandoffRouter.needsNewsRetry(
                voiceTurn = true,
                usedTool = false,
                alreadyRetried = false,
                transcript = "Tell me a joke about cats",
                newsAvailable = true,
            ),
        )
        assertFalse(
            HandoffRouter.needsNewsRetry(
                voiceTurn = true,
                usedTool = false,
                alreadyRetried = false,
                transcript = "What's the news today?",
                newsAvailable = false,
            ),
        )
    }
}
