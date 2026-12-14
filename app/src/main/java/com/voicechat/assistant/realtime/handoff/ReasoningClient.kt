package com.voicechat.assistant.realtime.handoff

import com.voicechat.assistant.BuildConfig
import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.model.TokenUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Failure of a handoff. `cancelled` failures are expected when the user barges in. */
class HandoffException(
    message: String,
    val cancelled: Boolean = false,
) : Exception(message)

data class ReasoningResult(
    val model: String,
    val answer: String,
    val summary: String,
    val reasoning: String,
    val usage: TokenUsage,
    val reasoningTokens: Int,
    val elapsedMs: Long,
)

/**
 * Streams a completion from the higher-reasoning text model over the
 * OpenAI-compatible endpoint. The realtime session is only ever the *client* of
 * this service, so no OkHttp type escapes into the session state machine.
 *
 * Every call carries the app's information tools when [toolDefinitionsJson] and
 * [toolExecutor] are wired: the model can search, fetch and look up facts
 * itself (a book summary, a price, a page) instead of answering from memory
 * or refusing. Tool rounds append the assistant `tool_calls` and the `tool`
 * results and call again, up to [MAX_TOOL_ROUNDS] of them; usage is summed
 * across rounds so billing sees every request the provider charges for.
 */
class ReasoningClient(
    private val client: OkHttpClient,
    private val endpoint: String = BuildConfig.QWEN_OPENAI_BASE,
    private val toolDefinitionsJson: String? = null,
    private val toolExecutor: (suspend (config: HandoffConfig, name: String, argumentsJson: String) -> String)? = null,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    val configured: Boolean get() = endpoint.isNotBlank()

    private val toolsEnabled: Boolean get() = toolDefinitionsJson != null && toolExecutor != null

    /** Aborts every in-flight request; the awaiting suspensions then fail fast. */
    fun cancelAll() {
        activeCalls.toList().forEach { it.cancel() }
        activeCalls.clear()
    }

    /** Wire request for one handoff, exposed so a test can lock the auth header. */
    fun request(
        apiKey: String,
        config: HandoffConfig,
        messages: List<HandoffPrompt.Turn>,
    ): Request = requestRaw(apiKey, config, messages.map { HandoffPrompt.messageJson(it) })

    private fun requestRaw(
        apiKey: String,
        config: HandoffConfig,
        rawMessages: List<JsonObject>,
        sendTools: Boolean = toolsEnabled,
    ): Request = Request.Builder()
        .url(completionsUrl())
        .header("Authorization", "Bearer $apiKey")
        .post(
            HandoffPrompt.requestBodyRaw(
                config,
                rawMessages,
                toolsJson = toolDefinitionsJson.takeIf { sendTools },
            ).toRequestBody("application/json; charset=utf-8".toMediaType()),
        )
        .build()

    private fun completionsUrl(): String = "${endpoint.trimEnd('/')}/chat/completions"

    suspend fun answer(
        apiKey: String,
        config: HandoffConfig,
        transcript: List<HandoffPrompt.Turn>,
        task: String,
        depth: String = "detailed",
        reference: String? = null,
        onProgress: (Int) -> Unit = {},
    ): Result<ReasoningResult> {
        val messages = HandoffPrompt.messages(
            transcript,
            task,
            config.contextTurns,
            depth,
            reference,
        )
        return stream(apiKey, config, messages, sections = true, onProgress)
    }

    /**
     * One plain completion for the news digest: no handoff dossier and no
     * `## Answer` sections, because the whole reply is the digest.
     */
    suspend fun complete(
        apiKey: String,
        config: HandoffConfig,
        system: String,
        user: String,
        images: List<String> = emptyList(),
    ): Result<ReasoningResult> = stream(
        apiKey = apiKey,
        config = config,
        messages = listOf(HandoffPrompt.Turn("system", system), HandoffPrompt.Turn("user", user, images)),
        sections = false,
        onProgress = {},
    )

    private sealed interface Round {
        val inputTokens: Int
        val outputTokens: Int
        val totalTokens: Int
        val reasoningTokens: Int
    }

    private data class FinalRound(
        val text: String,
        override val inputTokens: Int,
        override val outputTokens: Int,
        override val totalTokens: Int,
        override val reasoningTokens: Int,
    ) : Round

    private data class ToolRound(
        val content: String,
        val calls: List<ToolCallData>,
        override val inputTokens: Int,
        override val outputTokens: Int,
        override val totalTokens: Int,
        override val reasoningTokens: Int,
    ) : Round

    private data class ToolCallData(val id: String, val name: String, val arguments: String)

    private class ToolCallAccumulator {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private suspend fun stream(
        apiKey: String,
        config: HandoffConfig,
        messages: List<HandoffPrompt.Turn>,
        sections: Boolean,
        onProgress: (Int) -> Unit,
    ): Result<ReasoningResult> = withContext(Dispatchers.IO) {
        if (!configured) {
            return@withContext Result.failure(
                HandoffException("Deep reasoning endpoint is not configured."),
            )
        }
        if (apiKey.isBlank()) {
            return@withContext Result.failure(HandoffException("API key is not configured."))
        }
        val startedAt = System.nanoTime()
        val rawMessages = messages.map { HandoffPrompt.messageJson(it) }.toMutableList()
        val reasoningAll = StringBuilder()
        var inputTokens = 0
        var outputTokens = 0
        var totalTokens = 0
        var reasoningTokens = 0
        var toolRounds = 0
        var sendTools = toolsEnabled

        for (roundIndex in 0..MAX_TOOL_ROUNDS) {
            var roundResult = executeRound(apiKey, config, rawMessages, reasoningAll, onProgress, sendTools)
            if (roundResult.isFailure && sendTools &&
                isToolRejection(roundResult.exceptionOrNull())
            ) {
                // This model rejects the tools parameter outright. Rather than
                // fail every call on it, retry this call without tools (native
                // search, where supported, then applies as before).
                AppLog.warn(
                    LogCategory.HANDOFF,
                    "Model rejected tools; retrying without",
                    "${config.resolvedModel}: ${roundResult.exceptionOrNull()?.message}",
                )
                sendTools = false
                roundResult = executeRound(apiKey, config, rawMessages, reasoningAll, onProgress, sendTools)
            }
            val parsed = roundResult.getOrElse { return@withContext Result.failure(it) }
            inputTokens += parsed.inputTokens
            outputTokens += parsed.outputTokens
            totalTokens += parsed.totalTokens
            reasoningTokens += parsed.reasoningTokens
            when (parsed) {
                is FinalRound -> {
                    val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                    onProgress(reasoningAll.length)
                    val text = parsed.text.trim()
                    val sectionsParsed = if (sections) {
                        HandoffPrompt.parseSections(text)
                    } else {
                        HandoffPrompt.Sections(text, "")
                    }
                    if (sectionsParsed.answer.isBlank()) {
                        return@withContext Result.failure(
                            HandoffException("Deep reasoning returned an empty answer after ${elapsedMs}ms."),
                        )
                    }
                    val total = if (totalTokens > 0) totalTokens else inputTokens + outputTokens
                    AppLog.info(
                        LogCategory.HANDOFF,
                        "Reasoning answer ready",
                        "model=${config.resolvedModel} ${elapsedMs}ms tokens=$total " +
                            "reasoning=$reasoningTokens toolRounds=$toolRounds",
                    )
                    return@withContext Result.success(
                        ReasoningResult(
                            model = config.resolvedModel,
                            answer = sectionsParsed.answer,
                            summary = sectionsParsed.summary.ifBlank {
                                HandoffPrompt.fallbackSummary(sectionsParsed.answer)
                            },
                            reasoning = reasoningAll.toString().trim(),
                            usage = TokenUsage(
                                inputTokens = inputTokens,
                                outputTokens = outputTokens,
                                totalTokens = total,
                            ),
                            reasoningTokens = reasoningTokens,
                            elapsedMs = elapsedMs,
                        ),
                    )
                }
                is ToolRound -> {
                    val executor = toolExecutor
                    if (!sendTools || executor == null || roundIndex == MAX_TOOL_ROUNDS) {
                        return@withContext Result.failure(
                            HandoffException("Deep reasoning asked for tools that are not available."),
                        )
                    }
                    toolRounds++
                    rawMessages.add(buildJsonObject {
                        put("role", "assistant")
                        if (parsed.content.isBlank()) {
                            put("content", JsonNull)
                        } else {
                            put("content", parsed.content)
                        }
                        putJsonArray("tool_calls") {
                            parsed.calls.forEach { call ->
                                addJsonObject {
                                    put("id", call.id)
                                    put("type", "function")
                                    putJsonObject("function") {
                                        put("name", call.name)
                                        put("arguments", call.arguments)
                                    }
                                }
                            }
                        }
                    })
                    for (call in parsed.calls) {
                        val resultText = try {
                            executor(config, call.name, call.arguments)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            AppLog.warn(LogCategory.HANDOFF, "Reasoning tool failed", "${call.name}: ${error.message}")
                            """{"ok":false,"error":"${error.message?.replace("\"", "'") ?: "tool failed"}"}"""
                        }
                        AppLog.info(
                            LogCategory.HANDOFF,
                            "Reasoning tool result",
                            "${call.name} -> ${resultText.length} chars",
                        )
                        rawMessages.add(buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", call.id)
                            put("content", resultText)
                        })
                    }
                }
            }
        }
        Result.failure(HandoffException("Deep reasoning exceeded its tool rounds."))
    }

    /** One HTTP round; failures are already mapped to [HandoffException]. */
    private suspend fun executeRound(
        apiKey: String,
        config: HandoffConfig,
        rawMessages: List<JsonObject>,
        reasoningAll: StringBuilder,
        onProgress: (Int) -> Unit,
        sendTools: Boolean = toolsEnabled,
    ): Result<Round> {
        val request = requestRaw(apiKey, config, rawMessages, sendTools)
        val timeoutClient = client.newBuilder()
            .readTimeout(config.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(config.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val call = timeoutClient.newCall(request)
        activeCalls.add(call)
        // A barge-in cancels this coroutine; that must abort the HTTP call too
        // instead of leaving it streaming into a result nobody reads.
        val onCancel = coroutineContext.job.invokeOnCompletion { call.cancel() }
        try {
            return call.execute().use { response ->
                if (!response.isSuccessful) {
                    val detail = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    AppLog.warn(
                        LogCategory.HANDOFF,
                        "Reasoning request rejected",
                        "http=${response.code} ${errorMessage(detail)}",
                    )
                    return@use Result.failure(
                        HandoffException(httpMessage(response.code, errorMessage(detail))),
                    )
                }
                val source = response.body?.source()
                    ?: return@use Result.failure(
                        HandoffException("Deep reasoning returned no response."),
                    )
                coroutineContext.ensureActive()
                parseRound(source, reasoningAll, onProgress)
            }
        } catch (error: IOException) {
            if (call.isCanceled() || !coroutineContext.isActive) {
                return Result.failure(HandoffException("Deep reasoning was cancelled.", cancelled = true))
            }
            AppLog.warn(LogCategory.HANDOFF, "Reasoning request failed", error.message)
            return Result.failure(HandoffException(timeoutOrNetworkMessage(error, config.timeoutMs)))
        } finally {
            onCancel.dispose()
            activeCalls.remove(call)
        }
    }

    private fun parseRound(
        source: BufferedSource,
        reasoningAll: StringBuilder,
        onProgress: (Int) -> Unit,
    ): Result<Round> {
        val answer = StringBuilder()
        val toolCalls = sortedMapOf<Int, ToolCallAccumulator>()
        var inputTokens = 0
        var outputTokens = 0
        var totalTokens = 0
        var reasoningTokens = 0
        var reportedAt = 0

        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) continue
            if (payload == "[DONE]") break

            val chunk = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                ?: continue
            chunk["error"]?.takeIf { it !is JsonNull }?.let { element ->
                val message = element.jsonObject["message"]?.jsonPrimitive?.contentOrNull
                return Result.failure(
                    HandoffException(message ?: "Deep reasoning returned an error."),
                )
            }
            chunk["usage"]?.takeIf { it !is JsonNull }?.let { element ->
                runCatching {
                    val usage = element.jsonObject
                    inputTokens = usage["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: inputTokens
                    outputTokens = usage["completion_tokens"]?.jsonPrimitive?.intOrNull ?: outputTokens
                    totalTokens = usage["total_tokens"]?.jsonPrimitive?.intOrNull ?: totalTokens
                    reasoningTokens = usage["completion_tokens_details"]
                        ?.jsonObject?.get("reasoning_tokens")
                        ?.jsonPrimitive?.intOrNull ?: reasoningTokens
                }
            }
            val delta = chunk["choices"]
                ?.takeIf { it !is JsonNull }
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("delta")
                ?.takeIf { it !is JsonNull }
                ?.jsonObject
                ?: continue
            delta["reasoning_content"]?.jsonPrimitive?.contentOrNull?.let { reasoningAll.append(it) }
            delta["content"]?.jsonPrimitive?.contentOrNull?.let { answer.append(it) }
            delta["tool_calls"]?.takeIf { it !is JsonNull }?.jsonArray?.forEach { element ->
                val call = element.jsonObject
                val index = call["index"]?.jsonPrimitive?.intOrNull ?: toolCalls.size
                val acc = toolCalls.getOrPut(index) { ToolCallAccumulator() }
                val id = call["id"]?.jsonPrimitive?.contentOrNull
                if (!id.isNullOrBlank()) acc.id = id
                val function = call["function"]?.takeIf { it !is JsonNull }?.jsonObject
                function?.get("name")?.jsonPrimitive?.contentOrNull?.let { acc.name.append(it) }
                function?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { acc.arguments.append(it) }
            }
            if (reasoningAll.length - reportedAt >= 240) {
                reportedAt = reasoningAll.length
                onProgress(reasoningAll.length)
            }
        }

        val calls = toolCalls.entries.mapNotNull { (index, acc) ->
            val name = acc.name.toString().trim()
            if (name.isEmpty()) {
                null
            } else {
                ToolCallData(
                    id = acc.id.ifBlank { "call_$index" },
                    name = name,
                    arguments = acc.arguments.toString().ifBlank { "{}" },
                )
            }
        }
        return Result.success(
            if (calls.isEmpty()) {
                FinalRound(answer.toString(), inputTokens, outputTokens, totalTokens, reasoningTokens)
            } else {
                ToolRound(answer.toString(), calls, inputTokens, outputTokens, totalTokens, reasoningTokens)
            },
        )
    }

    private fun errorMessage(body: String): String {
        if (body.isBlank()) return "no details"
        val parsed = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val message = parsed?.get("error")?.let { element ->
            runCatching { element.jsonObject["message"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        }
        return (message ?: body).take(200)
    }

    /**
     * True when the endpoint rejected this round for carrying tools (HTTP 400
     * naming tools/functions), as opposed to any other bad request. Matches on
     * the [httpMessage] rendering produced in this file.
     */
    private fun isToolRejection(error: Throwable?): Boolean {
        val message = error?.message ?: return false
        return message.contains("HTTP 400") &&
            (message.contains("tool", ignoreCase = true) ||
                message.contains("function", ignoreCase = true))
    }

    private fun httpMessage(code: Int, detail: String): String = when (code) {
        401, 403 -> "Deep reasoning key was rejected."
        404 -> "The reasoning model is not available on this workspace."
        429 -> "Deep reasoning is rate limited right now."
        500, 502, 503, 504 -> "Deep reasoning service is unavailable."
        else -> "Deep reasoning failed (HTTP $code): $detail"
    }

    private fun timeoutOrNetworkMessage(error: IOException, timeoutMs: Int): String {
        val text = error.message.orEmpty()
        return if (text.contains("timeout", ignoreCase = true)) {
            "Deep reasoning timed out after ${timeoutMs / 1000}s."
        } else {
            "Deep reasoning could not be reached."
        }
    }

    private companion object {
        /** Tool rounds per call, on top of the first request. Bounds cost and latency. */
        const val MAX_TOOL_ROUNDS = 3
    }
}
