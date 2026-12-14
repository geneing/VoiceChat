package com.voicechat.assistant.realtime.handoff

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * Request building, answer parsing and result shaping for the handoff. Pure so
 * the protocol can be asserted in unit tests without a network or a device.
 */
object HandoffPrompt {

    const val ANSWER_HEADING = "## Answer"
    const val SUMMARY_HEADING = "## Spoken summary"

    private const val MAX_TURN_CHARS = 1_200
    private const val MAX_SUMMARY_CHARS = 420
    private const val MAX_REFERENCE_CHARS = 12_000

    /** One conversation turn. `role` is `user` or `assistant`. */
    data class Turn(val role: String, val text: String, val images: List<String> = emptyList())

    data class Sections(val answer: String, val summary: String)

    val SYSTEM: String = """
        You are the deep-reasoning consultant for a voice assistant. The
        assistant has handed you a task that needs more careful work than it can
        do in one conversational step. You never talk to the user directly: the
        assistant reads your answer and speaks it.

        Work the task out properly. Be correct and complete, show the essential
        steps, and never invent facts, sources or tool results. You have tools
        (web_search, fetch_url and lookups): use them yourself for a summary of
        a specific book, film, paper or article, current facts, prices or a
        page's contents instead of refusing or guessing. When the task
        needs information you do not have, say exactly what is missing instead of
        guessing. When the app attached live material, treat it as the only
        source of current facts: use its dates, numbers and links, prefer it over
        your own memory, and say plainly when it does not cover the task. When
        the material covers a specific book, film, paper or article, summarise
        it from the material: do not refuse for lack of reliable information
        about the work, and say only what the material leaves out. Use
        markdown in the answer; the spoken summary must stay plain text.

        Reply exactly in this shape:

        $ANSWER_HEADING
        <the full answer, as detailed as the task needs>

        $SUMMARY_HEADING
        <3-6 sentences the assistant can read aloud: lead with the result, keep
        numbers and names exact, no markdown, no lists>
    """.trimIndent()

    /**
     * Assembled chat messages: one system prompt plus one user dossier holding
     * the recent conversation, [reference] (live search results and page text the
     * app fetched for a current-facts task) and the task itself.
     */
    fun messages(
        transcript: List<Turn>,
        task: String,
        contextTurns: Int,
        depth: String = "detailed",
        reference: String? = null,
        now: ZonedDateTime = ZonedDateTime.now(),
    ): List<Turn> {
        val recent = if (contextTurns <= 0) emptyList() else transcript.takeLast(contextTurns)
        val dossier = buildString {
            if (recent.isNotEmpty()) {
                append("Conversation so far:\n")
                recent.forEach { turn ->
                    append(turn.role)
                    append(": ")
                    append(turn.text.trim().take(MAX_TURN_CHARS))
                    append('\n')
                }
                append('\n')
            }
            if (!reference.isNullOrBlank()) {
                append("Live material the app fetched just now (its own search results and page text; ")
                append("this is the only current source you have for the task):\n")
                append(reference.take(MAX_REFERENCE_CHARS))
                append("\n\n")
            }
            append("Task: ")
            append(task.trim())
            append("\nDepth: ")
            append(depth)
            append("\nCurrent date and time: ")
            append(now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            append(" (")
            append(now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US))
            append(')')
        }
        return listOf(Turn("system", SYSTEM), Turn("user", dossier))
    }

    /** One wire message; tool rounds append raw assistant/tool objects alongside these. */
    fun messageJson(message: Turn): JsonObject = buildJsonObject {
        put("role", message.role)
        if (message.images.isEmpty()) put("content", message.text) else putJsonArray("content") {
            addJsonObject { put("type", "text"); put("text", message.text) }
            message.images.forEach { image ->
                addJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") { put("url", "data:image/jpeg;base64,$image") }
                }
            }
        }
    }

    /** OpenAI-compatible streaming body for `/chat/completions`. */
    fun requestBody(config: HandoffConfig, messages: List<Turn>, toolsJson: String? = null): String =
        requestBodyRaw(config, messages.map { messageJson(it) }, toolsJson)

    /**
     * Body for raw wire messages (tool rounds). [toolsJson] is a JSON array of
     * OpenAI function definitions; when present the app tools supersede the
     * endpoint's native search, so `enable_search` is left out. Production
     * wiring always sends tools, so the native-search branch below only runs
     * for executor-less clients and for the tools-rejected retry fallback.
     */
    fun requestBodyRaw(config: HandoffConfig, rawMessages: List<JsonObject>, toolsJson: String? = null): String = buildJsonObject {
        put("model", config.resolvedModel)
        putJsonArray("messages") { rawMessages.forEach { add(it) } }
        put("stream", true)
        val tools = toolsJson?.takeIf { it.isNotBlank() }
        if (tools != null) {
            put("tools", Json.parseToJsonElement(tools))
            put("tool_choice", "auto")
        } else if (config.nativeWebSearch && config.modelInfo.supportsNativeSearch) {
            put("enable_search", true)
        }
        putJsonObject("stream_options") { put("include_usage", true) }
        when (config.modelInfo.thinkingMode) {
            // Only hybrid models take a budget; the others reject or ignore it.
            ThinkingMode.BUDGET -> if (config.thinking) {
                put("enable_thinking", true)
                put("thinking_budget", config.thinkingBudget)
            } else {
                put("enable_thinking", false)
            }
            ThinkingMode.ALWAYS, ThinkingMode.NONE -> Unit
        }
        put("max_tokens", config.maxAnswerTokens)
        put("temperature", 0.3)
    }.toString()

    /**
     * `function_call_output` payload handed back to the realtime model.
     *
     * For a spoken turn the full answer is left out ([includeAnswer] = false):
     * the realtime model only reads `spoken_summary`, and a long answer in the
     * tool result is what makes it read a wall of text aloud. The full answer is
     * still stored in the chat card.
     */
    fun toolOutput(trace: HandoffTrace, includeAnswer: Boolean = true): String = buildJsonObject {
        put("ok", !trace.failed)
        put("model", trace.model)
        if (trace.failed) {
            put("error", trace.error ?: "Deep reasoning failed")
            put(
                "hint",
                "If the question needs current information, try an available search tool. " +
                    "Otherwise answer from your own knowledge and briefly say deep reasoning was unavailable.",
            )
        } else {
            put("spoken_summary", trace.summary)
            if (includeAnswer) {
                put("answer", trace.answer)
            } else {
                put("answer_omitted", "shown in the chat")
            }
        }
        put("reasoning_tokens", trace.reasoningTokens)
        put("elapsed_ms", trace.elapsedMs)
    }.toString()

    fun toolError(model: String, reason: String, elapsedMs: Long): String = toolOutput(
        HandoffTrace(
            model = model,
            task = "",
            answer = "",
            summary = "",
            reasoning = "",
            usage = com.voicechat.assistant.data.model.TokenUsage(),
            reasoningTokens = 0,
            elapsedMs = elapsedMs,
            costUsd = 0.0,
            error = reason,
        ),
    )

    /**
     * Answer and spoken summary split out of the model output. Falls back to the
     * whole text and its first sentences when the model ignores the headings.
     */
    fun parseSections(text: String): Sections {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return Sections("", "")
        val answerAt = trimmed.indexOf(ANSWER_HEADING, ignoreCase = true)
        val summaryAt = trimmed.indexOf(SUMMARY_HEADING, ignoreCase = true)
        if (answerAt >= 0 && summaryAt > answerAt) {
            val answer = trimmed.substring(answerAt + ANSWER_HEADING.length, summaryAt).trim()
            val summary = trimmed.substring(summaryAt + SUMMARY_HEADING.length).trim()
            if (answer.isNotEmpty()) return Sections(answer, summary.ifBlank { fallbackSummary(answer) })
        }
        if (answerAt >= 0) {
            val answer = trimmed.substring(answerAt + ANSWER_HEADING.length).trim()
            if (answer.isNotEmpty()) return Sections(answer, fallbackSummary(answer))
        }
        return Sections(trimmed, fallbackSummary(trimmed))
    }

    fun fallbackSummary(answer: String): String {
        val clean = answer
            .replace(Regex("[`*#>_~]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return ""
        val sentences = clean.split(Regex("(?<=[.!?])\\s+"))
        return sentences.take(2).joinToString(" ").take(MAX_SUMMARY_CHARS).trim()
    }

    /**
     * Typed turns are pre-reasoned by the app, so the reference answer rides in
     * the same user item: one user item keeps the wire shape identical to a
     * normal text turn.
     */
    fun questionWithReference(question: String, answer: String): String = buildString {
        append(question.trim())
        append("\n\n[Deep-reasoning reference — the user does not see this block. ")
        append("Base your reply on it, lead with the conclusion, keep it short for ")
        append("speech, and do not read it verbatim or mention that another model ")
        append("was consulted.]\n")
        append(answer.trim().take(MAX_REFERENCE_CHARS))
    }

    /** Compact markdown stored as the `Deep reasoning` chat message. */
    fun cardText(trace: HandoffTrace): String {
        val header = buildString {
            append("Deep reasoning · ")
            append(trace.model)
            append(" · ")
            append(formatSeconds(trace.elapsedMs))
            if (trace.reasoningTokens > 0) {
                append(" · ")
                append(trace.reasoningTokens)
                append(" reasoning tokens")
            }
        }
        if (trace.failed) {
            return "$header\n\n${trace.error ?: "Deep reasoning failed"}"
        }
        return buildString {
            append(header)
            append("\n\n")
            append(trace.answer.ifBlank { trace.summary })
            if (trace.reasoning.isNotBlank()) {
                append("\n\n---\nReasoning trace\n\n")
                append(trace.reasoning.trim())
            }
        }
    }

    fun formatSeconds(ms: Long): String =
        if (ms < 1_000) "${ms}ms" else String.format(Locale.US, "%.1fs", ms / 1000.0)
}
