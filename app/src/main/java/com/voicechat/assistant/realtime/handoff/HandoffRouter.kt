package com.voicechat.assistant.realtime.handoff

/**
 * Decides whether a typed turn is worth pre-reasoning. Deliberately simple and
 * deterministic: the realtime model can always escalate by itself through the
 * `deep_reasoning` tool, this only guarantees an escalation for prompts that
 * clearly need one.
 */
object HandoffRouter {

    const val THRESHOLD = 2

    private val CODE = Regex(
        "```|\\bdef \\w|\\bclass \\w|\\bfunction \\w|\\bimport \\w|stack trace|" +
            "exception|compile error|\\bsql\\b|regex|\\bapi\\b.*\\bendpoint",
    )

    private val MATH = Regex(
        "\\b(prove|derive|derivation|calculate|compute|solve|step by step|" +
            "algorithm|complexity|probability|integral|derivative|equation|" +
            "matrix|simulate|simulation|estimate the|closed form|optimi[sz]e)\\b",
    )

    private val ANALYSIS = Regex(
        "\\b(design|architect\\w*|trade-?offs?|compare|comparing|evaluate|strategy|" +
            "plan|refactor|debug|root cause|analy[sz]e|analysis|explain why|" +
            "why does|why is|should i|pros and cons|critique|review my|migrate)\\b",
    )

    /** Short small-talk turns that must never escalate, however they are phrased. */
    private val TRIVIAL = Regex(
        "\\b(weather|temperature|forecast|what time|current date|what day|" +
            "hello|hi|hey|thanks|thank you|who are you|how are you|good morning)\\b",
    )

    /**
     * A task that asks for the news. The reasoner has no live news source of its
     * own — measured on AOQ, a news task sent there came back as "I don't have
     * access to real-time information" and that refusal was spoken — so such a
     * task belongs to the app's `get_news` digest, whose dated items are usually
     * already warm.
     */
    private val NEWS_TASK = Regex(
        "\\b(news|headlines?|breaking|top stories|current events|what'?s happening|" +
            "market wrap|market report|market update|stock market|world events)\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * A task whose answer depends on what is true right now. The reasoning model
     * has no live source of its own — measured on AOQ (2026-12-09) with
     * `enable_search` on, it answered "I'm unable to access the live Hugging
     * Face Papers page" — so the app runs its own search and fetch and hands the
     * material to it. Code and maths stay pure reasoning.
     */
    private val LIVE = Regex(
        "\\b(" +
            "today|tonight|right now|currently|at the moment|latest|current|" +
            "trending|recent|this week|this month|this year|yesterday|last night|" +
            "new (model|paper|release|version)|releases?|launch(?:ed|es)?|" +
            "price|cost|stock|score|schedule|available|in stock|" +
            "who (is|are|won|leads?)|when (is|are|does|did)|what happened|" +
            "hugging ?face|arxiv|papers? page|headlines?|news|live" +
            ")\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * A question about a specific published work: its summary, plot, author,
     * ending, or a recommendation of one. The reasoner has no reliable memory
     * of an arbitrary title and answers "I don't have reliable information"
     * (measured for a book summary request), while the app's own search and
     * page fetch return a synopsis it can ground on. Only short asks match: a
     * long text is a pasted document to summarise, not a lookup.
     */
    private val WORK = Regex(
        "\\b(summar\\w*|recap|plot)\\b[^.]{0,60}\\b(" +
            "books?|novels?|memoirs?|biograph\\w*|papers?|articles?|essays?|" +
            "films?|movies?|documentar\\w*|series|podcasts?|lectures?|talks?|plays?|poems?" +
            ")\\b|" +
            "\\b(who (wrote|is the author of)|author of|" +
            "when (was|were)[^.]{0,40}\\b(published|released|written)\\b|" +
            "publication (date|year)|" +
            "ending of (the )?(books?|films?|movies?|novels?)|" +
            "what happens (in|at the end of)[^.]{0,40}\\b(books?|novels?|films?|movies?)\\b)\\b|" +
            "\\brecommend\\w*\\b[^.]{0,50}\\b(books?|novels?|films?|movies?|podcasts?|shows?|series|papers?)\\b|" +
            "\\b(books?|novels?|films?|movies?) recommendations?\\b",
        RegexOption.IGNORE_CASE,
    )

    /** "Summarise Dune" / "give me a summary of The Left Hand of Darkness": a capitalised title, no work noun. */
    private val TITLED_WORK = Regex(
        "(?i:\\b(?:summar\\w*|recap))(\\s+of)?\\s+(me\\s+)?(the\\s+)?" +
            "[A-Z][A-Za-z0-9'’.-]*(\\s+[A-Z][A-Za-z0-9'’.-]*){0,5}",
    )

    /** Titles of attached material ("Summarise The Attached Contract") are documents, not lookups. */
    private val TITLED_BAD = Regex("\\b(this|attached|following|above)\\b", RegexOption.IGNORE_CASE)

    /** Pasted documents to summarise are far longer than any lookup ask. */
    private const val WORK_MAX_CHARS = 400

    private val URL = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    fun shouldEscalate(
        text: String,
        config: HandoffConfig?,
        documentAttached: Boolean = false,
    ): Boolean {
        if (config == null || !config.forceForTypedTurns) return false
        return score(text, documentAttached) >= THRESHOLD
    }

    /**
     * Voice speculation uses the same bar as escalation: a warm call the model
     * never uses is cancelled as soon as the turn ends, so the only cost is the
     * tokens it streamed before then. Warming at a higher bar made the lane
     * almost never fire for natural speech.
     */
    fun shouldSpeculate(text: String, config: HandoffConfig?): Boolean {
        if (config == null || !config.speculativeVoice) return false
        return score(text) >= THRESHOLD
    }

    /**
     * A `deep_reasoning` task that is really a news request: it must be answered
     * from the news digest, never from the reasoning model's memory. A hard
     * technical request that merely mentions news (a function that fetches it,
     * a maths proof about it) is still reasoning work.
     */
    fun isNewsTask(task: String): Boolean {
        val text = task.trim()
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        if (CODE.containsMatchIn(lower) || MATH.containsMatchIn(lower)) return false
        return NEWS_TASK.containsMatchIn(lower)
    }

    /**
     * A task the app's own search and fetch can ground: today's facts, or a
     * question about a specific published work (summary, plot, author,
     * recommendation). A book summary matches neither "today" nor "latest",
     * and without grounding the reasoner answered that it had no reliable
     * information about the book.
     */
    fun isLiveLookupTask(task: String): Boolean {
        val text = task.trim()
        if (text.isEmpty()) return false
        val lower = text.lowercase()
        if (CODE.containsMatchIn(lower) || MATH.containsMatchIn(lower)) return false
        if (URL.containsMatchIn(lower)) return true
        if (LIVE.containsMatchIn(lower)) return true
        if (text.length > WORK_MAX_CHARS) return false
        // "Summarize this article" names attached material, not a work to look
        // up: searching the instruction itself would attach irrelevant hits as
        // the only source. Same guard as TITLED_WORK below.
        if (WORK.findAll(lower).any { !TITLED_BAD.containsMatchIn(it.value) }) return true
        return TITLED_WORK.findAll(text).any { !TITLED_BAD.containsMatchIn(it.value) }
    }

    /**
     * A voice news turn that ended without calling a tool: the realtime model
     * answered from the conversation ("I just told you") instead of fetching
     * the digest. It gets one corrective response; without it a repeat ask
     * never re-enters the news path.
     */
    fun needsNewsRetry(
        voiceTurn: Boolean,
        usedTool: Boolean,
        alreadyRetried: Boolean,
        transcript: String,
        newsAvailable: Boolean,
    ): Boolean {
        if (!voiceTurn || usedTool || alreadyRetried || !newsAvailable) return false
        return isNewsTask(transcript)
    }

    fun score(text: String, documentAttached: Boolean = false): Int {
        val prompt = text.trim()
        if (prompt.length < 40) return 0
        val lower = prompt.lowercase()
        if (prompt.length < 160 && TRIVIAL.containsMatchIn(lower)) return 0

        var score = when {
            prompt.length >= 400 -> 2
            prompt.length >= 220 -> 1
            else -> 0
        }
        if (CODE.containsMatchIn(lower)) score += 2
        if (MATH.containsMatchIn(lower)) score += 2
        score += ANALYSIS.findAll(lower).count().coerceAtMost(2)
        if (prompt.count { it == '?' } >= 2) score += 1
        if (prompt.count { it == '.' || it == '?' || it == '!' } >= 3) score += 1
        if (documentAttached) score += 2
        return score
    }
}
