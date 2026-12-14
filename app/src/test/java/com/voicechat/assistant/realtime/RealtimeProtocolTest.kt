package com.voicechat.assistant.realtime

import com.voicechat.assistant.data.model.SearchProvider
import com.voicechat.assistant.data.model.TransportKind
import com.voicechat.assistant.core.RealtimeDefaults
import com.voicechat.assistant.realtime.handoff.HandoffConfig
import com.voicechat.assistant.realtime.tools.SearchResponseParser
import com.voicechat.assistant.realtime.tools.ToolDefinitions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class RealtimeEventParserTest {

    @Test
    fun `parses session updated`() {
        val event = RealtimeEventParser.parse(
            """{"type":"session.updated","session":{"id":"sess_1","voice":"Herm"}}""",
        )
        assertEquals(RealtimeEvent.SessionUpdated("sess_1", "Herm", update = true), event)
    }

    @Test
    fun `session created is not a configuration confirmation`() {
        val event = RealtimeEventParser.parse(
            """{"type":"session.created","session":{"id":"sess_1","voice":"Tina"}}""",
        )
        assertEquals(RealtimeEvent.SessionUpdated("sess_1", "Tina", update = false), event)
    }

    @Test
    fun `parses transcript delta with stash`() {
        val event = RealtimeEventParser.parse(
            """{"type":"conversation.item.input_audio_transcription.delta","text":"hel","stash":"lo"}""",
        )
        assertEquals(RealtimeEvent.UserTranscriptDelta("hel", "lo"), event)
    }

    @Test
    fun `parses response done usage`() {
        val event = RealtimeEventParser.parse(
            """
            {"type":"response.done","response":{"id":"resp_1","status":"completed",
             "usage":{"input_tokens":336,"output_tokens":41,"total_tokens":377}}}
            """.trimIndent(),
        )
        val done = event as RealtimeEvent.ResponseDone
        assertEquals("resp_1", done.responseId)
        assertEquals("completed", done.status)
        assertEquals(336, done.usage?.inputTokens)
        assertEquals(41, done.usage?.outputTokens)
        assertEquals(377, done.usage?.totalTokens)
    }

    @Test
    fun `parses response done output item types`() {
        val done = RealtimeEventParser.parse(
            """
            {"type":"response.done","response":{"id":"resp_2","status":"completed",
             "output":[{"type":"message","role":"assistant"},{"type":"function_call","name":"web_search"}]}}
            """.trimIndent(),
        ) as RealtimeEvent.ResponseDone
        assertEquals(listOf("message", "function_call"), done.outputTypes)
    }

    @Test
    fun `a promise turn reports a message item only`() {
        val done = RealtimeEventParser.parse(
            """
            {"type":"response.done","response":{"id":"resp_3","status":"completed",
             "output":[{"type":"message","role":"assistant"}]}}
            """.trimIndent(),
        ) as RealtimeEvent.ResponseDone
        assertEquals(listOf("message"), done.outputTypes)
    }

    @Test
    fun `parses function call from output item`() {
        val event = RealtimeEventParser.parse(
            """
            {"type":"response.output_item.done","item":{"type":"function_call",
             "status":"completed","call_id":"call_1","name":"web_search",
             "arguments":"{\"query\":\"news\"}"}}
            """.trimIndent(),
        )
        val call = event as RealtimeEvent.FunctionCall
        assertEquals("call_1", call.callId)
        assertEquals("web_search", call.name)
        assertTrue(call.arguments.contains("news"))
    }

    @Test
    fun `in-progress function calls are ignored`() {
        val event = RealtimeEventParser.parse(
            """
            {"type":"conversation.item.created","item":{"type":"function_call",
             "status":"in_progress","call_id":"call_1","name":"web_search","arguments":""}}
            """.trimIndent(),
        )
        assertEquals(null, event)
    }

    @Test
    fun `function call arguments done carries the payload`() {
        val event = RealtimeEventParser.parse(
            """
            {"type":"response.function_call_arguments.done","call_id":"call_2",
             "name":"web_search","arguments":"{\"query\":\"weather\"}"}
            """.trimIndent(),
        )
        val call = event as RealtimeEvent.FunctionCall
        assertEquals("call_2", call.callId)
        assertEquals("web_search", call.name)
        assertTrue(call.arguments.contains("weather"))
    }

    @Test
    fun `decodes audio delta`() {
        val payload = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
        val event = RealtimeEventParser.parse(
            """{"type":"response.audio.delta","delta":"$payload"}""",
        )
        val audio = event as RealtimeEvent.AssistantAudioDelta
        assertEquals(4, audio.audio.size)
        assertEquals(3, audio.audio[2].toInt())
    }

    @Test
    fun `unknown events are preserved`() {
        val event = RealtimeEventParser.parse("""{"type":"something.new","value":1}""")
        val unknown = event as RealtimeEvent.Unknown
        assertEquals("something.new", unknown.type)
    }

    @Test
    fun `malformed payload does not throw`() {
        val event = RealtimeEventParser.parse("not json at all")
        assertTrue(event is RealtimeEvent.Unknown)
    }

    @Test
    fun `server error is surfaced`() {
        val event = RealtimeEventParser.parse(
            """{"type":"error","error":{"message":"invalid api key"}}""",
        )
        assertEquals(RealtimeEvent.Error("invalid api key"), event)
    }
}

class SessionPayloadsTest {

    private val config = SessionConfig(
        model = "qwen3.8-omni-flash-realtime",
        voice = "Tina",
        instructions = "Be helpful.",
        transport = TransportKind.WEBSOCKET,
        apiKey = "test",
        host = "ws-test.example.com",
        workspaceId = "ws-test",
        turnDetection = "semantic_vad",
        vadThreshold = 0.4f,
        silenceMs = 650,
        inputTranscription = true,
        toolsJson = """[{"type":"function","function":{"name":"web_search"}}]""",
        nativeSearch = false,
        searchSources = true,
        priceInputPerMillion = 1.0,
        priceOutputPerMillion = 2.0,
    )

    @Test
    fun `session update carries the current date for time dependent answers`() {
        val json = SessionPayloads.sessionUpdate(
            config,
            now = java.time.LocalDate.of(2026, 11, 14),
        )
        assertTrue(json.contains("Today is Saturday, 14 November 2026"))
        assertTrue(json.contains("never call an older story today's news"))
    }

    @Test
    fun `web search instructions refuse undated snippets as current information`() {
        val json = SessionPayloads.sessionUpdate(config)
        assertTrue(json.contains("published date"))
        assertTrue(json.contains("is not current"))
    }

    @Test
    fun `session update carries audio formats and asks for a brisk pace`() {
        val json = SessionPayloads.sessionUpdate(config)
        assertTrue(json.contains("brisk conversational pace"))
        assertTrue(json.contains("\"type\":\"session.update\""))
        assertTrue(json.contains("\"sample_rate\":16000"))
        assertTrue(json.contains("\"sample_rate\":24000"))
        assertTrue(json.contains("\"type\":\"semantic_vad\""))
        assertTrue(json.contains("\"silence_duration_ms\":650"))
        assertTrue(json.contains("\"prefix_padding_ms\":800"))
        assertTrue(json.contains("\"tools\""))
        assertTrue(!json.contains("enable_search"))
    }

    @Test
    fun `the news tool replaces web search for news turns`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(toolsJson = ToolDefinitions.json(includeWebSearch = true)),
        )
        assertTrue(json.contains("call get_news"))
        assertTrue(json.contains("never use web_search for it"))
        assertTrue(json.contains("say plainly when the digest says a section was empty"))
    }

    @Test
    fun `native search ships without the client web search tool`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                toolsJson = ToolDefinitions.json(includeWebSearch = false),
                nativeSearch = true,
            ),
        )
        assertTrue(json.contains("\"enable_search\":true"))
        assertTrue(json.contains("get_current_datetime"))
        assertTrue(json.contains("get_location"))
        assertTrue(!json.contains("web_search"))
    }

    @Test
    fun `client web search is offered and required for current information`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(toolsJson = ToolDefinitions.json(includeWebSearch = true)),
        )
        assertTrue(json.contains("web_search"))
        assertTrue(json.contains("Mandatory web search"))
        assertTrue(json.contains("call the web_search function before answering"))
        assertTrue(json.contains("specific book, film, paper, article or podcast"))
        assertTrue(json.contains("never say you do not have reliable"))
        assertTrue(!json.contains("enable_search"))
    }

    @Test
    fun `reasoning model tools are information only`() {
        val json = ToolDefinitions.reasoningJson()
        assertTrue(json.contains("\"name\":\"web_search\""))
        assertTrue(json.contains("\"name\":\"fetch_url\""))
        assertTrue(json.contains("\"name\":\"get_weather\""))
        // get_news is not offered to the reasoning model, so its web_search
        // schema must not point at it.
        assertTrue(!json.contains("Use get_news for news"))
        assertTrue(!json.contains("\"name\":\"deep_reasoning\""))
        assertTrue(!json.contains("\"name\":\"get_news\""))
        assertTrue(!json.contains("\"name\":\"call_phone\""))
        assertTrue(!json.contains("\"name\":\"start_navigation\""))
        assertTrue(!json.contains("\"name\":\"switch_conversation_mode\""))
        assertTrue(!json.contains("\"name\":\"remember_fact\""))
    }

    @Test
    fun `native search gets current information instruction`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                toolsJson = ToolDefinitions.json(includeWebSearch = false),
                nativeSearch = true,
            ),
        )
        assertTrue(json.contains("enabled native web search"))
        assertTrue(!json.contains("Mandatory web search"))
    }

    @Test
    fun `handoff tool is offered and instructed when configured`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                toolsJson = ToolDefinitions.json(includeWebSearch = true, includeHandoff = true),
                handoff = HandoffConfig(model = "qwen-flash"),
            ),
        )
        assertTrue(json.contains("deep_reasoning"))
        assertTrue(json.contains("\"required\":[\"task\"]"))
        assertTrue(json.contains("Deep reasoning:"))
        assertTrue(json.contains("spoken_summary"))
    }

    @Test
    fun `news stays with get_news when the reasoner has native search`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                toolsJson = ToolDefinitions.json(includeWebSearch = true, includeHandoff = true),
                handoff = HandoffConfig(model = "qwen3.8-flash", nativeWebSearch = true),
            ),
        )
        // The instruction the model actually saw on AOQ before the fix: it was
        // told to prefer the reasoner for news, and answered from memory.
        assertTrue(json.contains("call get_news once for any request about the news"))
        assertTrue(json.contains("Never route a news request to deep_reasoning"))
        assertTrue(json.contains("News, headlines and the market are never its job"))
        // The reasoner's own search index can be weeks stale, so live lookups
        // are grounded with the app's search and page text.
        assertTrue(json.contains("grounds a live-facts task with its own search results"))
        assertTrue(json.contains("keeps news with get_news"))
    }

    @Test
    fun `pages can be fetched and live handoffs are grounded`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                toolsJson = ToolDefinitions.json(includeWebSearch = true, includeHandoff = true),
                handoff = HandoffConfig(model = "qwen3.8-flash", nativeWebSearch = true),
            ),
        )
        assertTrue(json.contains("\"name\":\"fetch_url\""))
        assertTrue(json.contains("a list, a table or what a page " +
            "says today is only on the page"))
        assertTrue(json.contains("Never say a page cannot be accessed without calling it first"))
        assertTrue(json.contains("is grounded with the app's own"))
        assertTrue(json.contains("Open the most relevant result with " +
            "fetch_url when the answer needs the page itself"))
        assertTrue(!json.contains("get_ai_papers"))
        assertTrue(json.contains("grounds a live-facts task with its own search results"))
    }

    @Test
    fun `handoff tool and instruction stay out when disabled`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(toolsJson = ToolDefinitions.json(includeWebSearch = true)),
        )
        assertTrue(!json.contains("deep_reasoning"))
        assertTrue(!json.contains("Deep reasoning:"))
    }

    @Test
    fun `remembered facts ride in the instructions before the date`() {
        val json = SessionPayloads.sessionUpdate(
            config,
            memoryBlock = "What you remember about the user:\n- The user lives in Berlin.",
        )

        assertTrue(json.contains("The user lives in Berlin."))
        assertTrue(
            json.indexOf("The user lives in Berlin.") < json.indexOf("Today is"),
        )
    }

    @Test
    fun `memory tools are offered with required arguments`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                toolsJson = ToolDefinitions.json(
                    includeWebSearch = true,
                    includeMemory = true,
                ),
            ),
        )

        assertTrue(json.contains("recall_memory"))
        assertTrue(json.contains("remember_fact"))
        assertTrue(json.contains("forget_fact"))
        assertTrue(json.contains("\"required\":[\"fact\"]"))
        assertTrue(json.contains("\"required\":[\"query\"]"))
        assertTrue(json.contains("Device memory:"))
        assertTrue(json.contains("never a password, key or card number"))
    }

    @Test
    fun `memory tools and instructions stay out when memory is off`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(toolsJson = ToolDefinitions.json(includeWebSearch = true)),
        )

        assertTrue(!json.contains("recall_memory"))
        assertTrue(!json.contains("remember_fact"))
        assertTrue(!json.contains("Device memory:"))
    }

    @Test
    fun `tool sessions forbid ending a turn on a promise`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(toolsJson = ToolDefinitions.json(includeWebSearch = true)),
        )
        assertTrue(json.contains("never end a turn by saying you will look something up"))
        assertTrue(json.contains("continues the previous request"))
    }

    @Test
    fun `a session without tools carries no tool narration rule`() {
        val json = SessionPayloads.sessionUpdate(config.copy(toolsJson = null))
        assertTrue(!json.contains("never end a turn by saying you will look something up"))
    }

    @Test
    fun `nudge asks for the tool call or the answer`() {
        val payload = SessionPayloads.responseNudge(listOf("text", "audio"), "Answer now.")
        assertTrue(payload.contains("\"type\":\"response.create\""))
        assertTrue(payload.contains("\"modalities\":[\"text\",\"audio\"]"))
        assertTrue(payload.contains("\"instructions\":\"Answer now.\""))
    }

    @Test
    fun `turn detection travels on websocket and aoq but not webrtc`() {
        val base = config.copy(voice = RealtimeDefaults.CLONED_OMNI_VOICE)
        val websocket = SessionPayloads.sessionUpdate(base.copy(transport = TransportKind.WEBSOCKET))
        val aoq = SessionPayloads.sessionUpdate(base.copy(transport = TransportKind.AOQ))
        assertEquals(websocket, aoq)
        assertTrue(websocket.contains("\"turn_detection\""))
        assertTrue(websocket.contains("\"voice\":\"${RealtimeDefaults.CLONED_OMNI_VOICE}\""))

        // The WebRTC m-line is live before the data channel can carry the
        // update, so a turn_detection field would make the server reject the
        // whole update and keep its default voice.
        val webrtc = SessionPayloads.sessionUpdate(base.copy(transport = TransportKind.WEBRTC))
        assertFalse(webrtc.contains("\"turn_detection\""))
        assertTrue(webrtc.contains("\"voice\":\"${RealtimeDefaults.CLONED_OMNI_VOICE}\""))
        assertTrue(webrtc.contains("\"instructions\""))
        assertTrue(webrtc.contains("\"tools\""))
    }

    @Test
    fun `semantic turn patience travels only to the semantic detectors`() {
        val semantic = SessionPayloads.sessionUpdate(
            config.copy(turnDetection = "semantic_vad", eagerness = "high"),
        )
        assertTrue(semantic.contains("\"eagerness\":\"high\""))

        val acoustic = SessionPayloads.sessionUpdate(
            config.copy(turnDetection = "server_vad", eagerness = "high"),
        )
        assertFalse(acoustic.contains("\"eagerness\""))
        assertTrue(acoustic.contains("\"threshold\":0.4"))

        val smart = SessionPayloads.sessionUpdate(
            config.copy(turnDetection = "smart_turn_v2", eagerness = "high"),
        )
        assertFalse(smart.contains("\"eagerness\""))
        assertFalse(smart.contains("\"threshold\""))
    }

    @Test
    fun `each mode pins its transcription language`() {
        val tutor = SessionPayloads.sessionUpdate(
            config.copy(spanishTutor = true, transcriptionLanguage = "es"),
        )
        assertTrue(
            tutor.contains(
                "\"input_audio_transcription\":{\"model\":\"qwen3-asr-flash-realtime\",\"language\":\"es\"}",
            ),
        )

        val assistant = SessionPayloads.sessionUpdate(config.copy(transcriptionLanguage = "en"))
        assertTrue(assistant.contains("\"language\":\"en\""))

        // Blank keeps the vendor's auto-detection for any other caller.
        val auto = SessionPayloads.sessionUpdate(config)
        assertFalse(auto.contains("\"language\":\""))
    }

    @Test
    fun `a clone recorded for the other mode never reaches the payload`() {
        val tutorClone = RealtimeDefaults.CLONED_TUTOR_VOICE
        val assistant = SessionPayloads.sessionUpdate(
            config.copy(transport = TransportKind.AOQ, voice = tutorClone),
        )
        assertTrue(assistant.contains("\"voice\":\"${RealtimeDefaults.CLONED_OMNI_VOICE}\""))
        assertFalse(assistant.contains(tutorClone))

        val tutor = SessionPayloads.sessionUpdate(
            config.copy(
                transport = TransportKind.WEBRTC,
                voice = RealtimeDefaults.CLONED_OMNI_VOICE_HANK,
                spanishTutor = true,
            ),
        )
        assertTrue(tutor.contains("\"voice\":\"${RealtimeDefaults.CLONED_TUTOR_VOICE}\""))
        assertFalse(tutor.contains(RealtimeDefaults.CLONED_OMNI_VOICE_HANK))
    }

    @Test
    fun `a voice from another model never reaches the payload`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                model = RealtimeDefaults.AUDIO_MODEL,
                transport = TransportKind.WEBRTC,
                voice = RealtimeDefaults.CLONED_OMNI_VOICE,
            ),
        )
        assertTrue(json.contains("\"voice\":\"longanqian_v3.1\""))
        assertFalse(json.contains(RealtimeDefaults.CLONED_OMNI_VOICE))
    }

    @Test
    fun `the resolved voice fills both voice fields`() {
        val json = SessionPayloads.sessionUpdate(config)
        assertEquals(2, Regex("\"voice\":\"${RealtimeDefaults.CLONED_OMNI_VOICE}\"").findAll(json).count())
        assertFalse(json.contains("\"voice\":\"Tina\""))
    }

    @Test
    fun `parses Exa search results`() {
        val results = SearchResponseParser.exa(
            """{"results":[{"title":"Headline","url":"https://example.com/story","highlights":["First highlight.","Second highlight."]}]}""",
        )
        assertEquals(1, results.size)
        assertEquals("Headline", results.single().title)
        assertEquals("https://example.com/story", results.single().url)
        assertEquals("First highlight. Second highlight.", results.single().snippet)
    }

    @Test
    fun `parses Brave search results`() {
        val results = SearchResponseParser.brave(
            """{"web":{"results":[{"title":"Headline","url":"https://example.com/story","description":"A summary."}]}}""",
        )
        assertEquals(1, results.size)
        assertEquals("Headline", results.single().title)
        assertEquals("https://example.com/story", results.single().url)
        assertEquals("A summary.", results.single().snippet)
    }

    @Test
    fun `search provider defaults to Exa`() {
        assertEquals(SearchProvider.EXA, SessionConfig(
            model = "test",
            voice = "Tina",
            instructions = "",
            transport = TransportKind.WEBSOCKET,
            apiKey = "",
            host = "",
            workspaceId = "",
        ).searchProvider)
    }

    @Test
    fun `smart turn is sent for audio model`() {
        val json = SessionPayloads.sessionUpdate(
            config.copy(
                model = "qwen-audio-3.1-realtime-flash",
                turnDetection = "smart_turn_v2",
            ),
        )
        assertTrue(json.contains("\"type\":\"smart_turn_v2\""))
        assertTrue(!json.contains("\"silence_duration_ms\""))
        assertTrue(!json.contains("\"prefix_padding_ms\""))
        assertTrue(json.contains("brisk conversational pace"))
    }

    @Test
    fun `text turn asks for text modality only`() {
        val events = SessionPayloads.textTurn("hello")
        assertEquals(2, events.size)
        assertTrue(events[0].contains("\"input_text\""))
        assertTrue(events[1].contains("\"modalities\":[\"text\"]"))
        assertTrue(!events[1].contains("audio"))
    }

    @Test
    fun `image turn sends silence, image, commit, text then response`() {
        val events = SessionPayloads.textTurn("look", listOf("AAAA"))
        assertEquals(5, events.size)
        assertTrue(events[0].contains("input_audio_buffer.append"))
        assertTrue(events[1].contains("input_image_buffer.append"))
        assertTrue(events[2].contains("input_audio_buffer.commit"))
        assertTrue(events[3].contains("conversation.item.create"))
        assertTrue(events[4].contains("\"modalities\":[\"text\"]"))
    }
}

class ApiEndpointsTest {

    @Test
    fun `workspace is prefixed to the host`() {
        assertEquals(
            "ws-abc.ap-southeast-1.maas.aliyuncs.com",
            ApiEndpoints.host("ap-southeast-1.maas.aliyuncs.com", "ws-abc"),
        )
    }

    @Test
    fun `workspace is not prefixed twice`() {
        assertEquals(
            "ws-abc.ap-southeast-1.maas.aliyuncs.com",
            ApiEndpoints.host("ws-abc.ap-southeast-1.maas.aliyuncs.com", "ws-abc"),
        )
    }

    @Test
    fun `scheme and path are stripped from the host`() {
        assertEquals(
            "ws-abc.example.com",
            ApiEndpoints.host("https://ws-abc.example.com/api", "ws-abc"),
        )
    }

    @Test
    fun `websocket url includes model`() {
        assertEquals(
            "wss://ws-abc.example.com/api-ws/v1/realtime?model=qwen3.8-omni-flash-realtime",
            ApiEndpoints.webSocketUrl("example.com", "ws-abc", "qwen3.8-omni-flash-realtime"),
        )
    }

    @Test
    fun `webrtc signalling url`() {
        assertEquals(
            "https://ws-abc.example.com/api/v1/webrtc/realtime?model=qwen-audio-3.1-realtime-flash",
            ApiEndpoints.webRtcSignalingUrl(
                "example.com",
                "ws-abc",
                "qwen-audio-3.1-realtime-flash",
            ),
        )
    }
}
