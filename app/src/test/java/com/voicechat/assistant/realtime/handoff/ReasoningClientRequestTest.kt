package com.voicechat.assistant.realtime.handoff

import com.voicechat.assistant.realtime.tools.ToolDefinitions
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningClientRequestTest {

    private val client = ReasoningClient(
        client = OkHttpClient(),
        endpoint = "https://reasoning.test/compatible-mode/v1",
    )

    private val messages = listOf(
        HandoffPrompt.Turn("system", "consultant"),
        HandoffPrompt.Turn("user", "Task: derive x"),
    )

    private fun bodyOf(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun `request authorizes with the workspace key`() {
        val request = client.request("test-key", HandoffConfig(), messages)
        assertEquals("Bearer test-key", request.header("Authorization"))
        assertEquals(
            "https://reasoning.test/compatible-mode/v1/chat/completions",
            request.url.toString(),
        )
        assertEquals("POST", request.method)
    }

    @Test
    fun `request streams and asks for usage`() {
        val body = Json.parseToJsonElement(
            bodyOf(client.request("test-key", HandoffConfig(), messages)),
        ).jsonObject
        assertTrue(body.getValue("stream").jsonPrimitive.content.toBoolean())
        assertEquals(
            "true",
            body.getValue("stream_options").jsonObject.getValue("include_usage")
                .jsonPrimitive.content,
        )
        assertEquals(ReasoningModels.DEFAULT_ID, body.getValue("model").jsonPrimitive.content)
    }

    @Test
    fun `budgeted thinking sends enable_thinking and the budget`() {
        val config = HandoffConfig(model = "qwen3.8-flash", thinkingBudget = 1_024)
        val body = Json.parseToJsonElement(
            bodyOf(client.request("test-key", config, messages)),
        ).jsonObject
        assertEquals("true", body.getValue("enable_thinking").jsonPrimitive.content)
        assertEquals(1_024, body.getValue("thinking_budget").jsonPrimitive.content.toInt())
    }

    @Test
    fun `a zero budget turns thinking off without sending a budget`() {
        val config = HandoffConfig(model = "qwen3.8-flash", thinkingBudget = 0)
        val body = Json.parseToJsonElement(
            bodyOf(client.request("test-key", config, messages)),
        ).jsonObject
        assertEquals("false", body.getValue("enable_thinking").jsonPrimitive.content)
        assertFalse(body.containsKey("thinking_budget"))
    }

    @Test
    fun `always-thinking models never receive a budget they reject`() {
        val config = HandoffConfig(model = "qwq-plus-2025-03-05", thinkingBudget = 2_048)
        val body = Json.parseToJsonElement(
            bodyOf(client.request("test-key", config, messages)),
        ).jsonObject
        assertFalse(body.containsKey("thinking_budget"))
        assertFalse(body.containsKey("enable_thinking"))
        assertTrue(config.thinking)
    }

    @Test
    fun `non-thinking models send no thinking fields`() {
        val config = HandoffConfig(model = "qwen-max", thinkingBudget = 2_048)
        val body = Json.parseToJsonElement(
            bodyOf(client.request("test-key", config, messages)),
        ).jsonObject
        assertFalse(body.containsKey("thinking_budget"))
        assertFalse(body.containsKey("enable_thinking"))
        assertFalse(config.thinking)
    }

    @Test
    fun `wired tools are offered and supersede native search`() {
        val withTools = ReasoningClient(
            client = OkHttpClient(),
            endpoint = "https://reasoning.test/compatible-mode/v1",
            toolDefinitionsJson = ToolDefinitions.reasoningJson(),
            toolExecutor = { _, _, _ -> "{}" },
        )
        val config = HandoffConfig(model = "qwen3.8-flash", nativeWebSearch = true)
        val body = Json.parseToJsonElement(bodyOf(withTools.request("test-key", config, messages))).jsonObject
        val tools = body.getValue("tools").jsonArray
        val names = tools.map {
            it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
        }
        assertTrue("web_search" in names)
        assertTrue("fetch_url" in names)
        assertEquals("auto", body.getValue("tool_choice").jsonPrimitive.content)
        assertFalse(body.containsKey("enable_search"))
    }

    @Test
    fun `definitions without an executor send no tools and keep native search`() {
        val bare = ReasoningClient(
            client = OkHttpClient(),
            endpoint = "https://reasoning.test/compatible-mode/v1",
            toolDefinitionsJson = ToolDefinitions.reasoningJson(),
        )
        val config = HandoffConfig(model = "qwen3.8-flash", nativeWebSearch = true)
        val body = Json.parseToJsonElement(bodyOf(bare.request("test-key", config, messages))).jsonObject
        assertFalse(body.containsKey("tools"))
        assertEquals("true", body.getValue("enable_search").jsonPrimitive.content)
    }

    @Test
    fun `a tool call executes and the final round answers from its result`() = runBlocking {
        val requests = mutableListOf<String>()
        val toolSse = """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"web_search","arguments":""}}]},"finish_reason":null}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"query\":\"Dune book summary\"}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]
        """.trimIndent()
        val finalSse = """
            data: {"choices":[{"delta":{"content":"## Answer\nDune follows Paul Atreides on Arrakis."},"finish_reason":null}]}

            data: {"choices":[{"delta":{"content":"\n\n## Spoken summary\nPaul on Arrakis."},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

            data: [DONE]
        """.trimIndent()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body?.writeTo(buffer)
            requests.add(buffer.readUtf8())
            val sse = if (requests.size == 1) toolSse else finalSse
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(sse.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        var executed: String? = null
        val reasoning = ReasoningClient(
            client = http,
            endpoint = "https://reasoning.test/compatible-mode/v1",
            toolDefinitionsJson = ToolDefinitions.reasoningJson(),
            toolExecutor = { _, name, arguments ->
                executed = "$name $arguments"
                """{"results":"Dune is about Paul Atreides on Arrakis."}"""
            },
        )
        val result = reasoning.answer("test-key", HandoffConfig(), emptyList(), "Summarize the book Dune").getOrThrow()
        assertTrue(executed.orEmpty().contains("web_search"))
        assertTrue(executed.orEmpty().contains("Dune book summary"))
        assertEquals(2, requests.size)
        assertTrue(requests[0].contains("\"tools\""))
        assertTrue(requests[1].contains("\"tool_call_id\":\"call_1\""))
        assertTrue(requests[1].contains("Paul Atreides on Arrakis"))
        assertTrue(result.answer.contains("Arrakis"))
        assertEquals(15, result.usage.totalTokens)
    }

    @Test
    fun `a model rejecting tools is retried once without them`() = runBlocking {
        val requests = mutableListOf<String>()
        val finalSse = """
            data: {"choices":[{"delta":{"content":"## Answer\nAnswered without tools."},"finish_reason":"stop"}]}

            data: [DONE]
        """.trimIndent()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body?.writeTo(buffer)
            val body = buffer.readUtf8()
            requests.add(body)
            if (body.contains("\"tools\"")) {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(400)
                    .message("Bad Request")
                    .body("""{"error":{"message":"tools parameter is not supported for this model"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(finalSse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
        }.build()
        val reasoning = ReasoningClient(
            client = http,
            endpoint = "https://reasoning.test/compatible-mode/v1",
            toolDefinitionsJson = ToolDefinitions.reasoningJson(),
            toolExecutor = { _, _, _ -> "{}" },
        )
        val result = reasoning.answer("test-key", HandoffConfig(), emptyList(), "Summarize the book Dune").getOrThrow()
        assertEquals(2, requests.size)
        assertTrue(requests[0].contains("\"tools\""))
        assertTrue(!requests[1].contains("\"tools\""))
        assertTrue(result.answer.contains("without tools"))
    }

    @Test
    fun `an unknown stored model falls back to the default`() {
        val body = Json.parseToJsonElement(
            bodyOf(client.request("test-key", HandoffConfig(model = "qwen-retired"), messages)),
        ).jsonObject
        assertEquals(ReasoningModels.DEFAULT_ID, body.getValue("model").jsonPrimitive.content)
    }
}
