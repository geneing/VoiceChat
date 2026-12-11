package com.voicechat.assistant.realtime

import com.voicechat.assistant.core.RealtimeDefaults
import com.voicechat.assistant.data.model.SearchProvider
import com.voicechat.assistant.data.model.TransportKind
import com.voicechat.assistant.realtime.handoff.HandoffConfig
import java.net.URLEncoder

/**
 * URL construction is deliberately pure so it can be unit tested and reused by
 * both transports.
 */
object ApiEndpoints {

    const val WS_PATH = "/api-ws/v1/realtime"
    const val WEBRTC_PATH = "/api/v1/webrtc/realtime"

    fun host(configHost: String, workspaceId: String): String {
        var host = configHost.trim()
        host = host.removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("wss://")
            .removePrefix("ws://")
            .trimEnd('/')
        if (host.contains('/')) host = host.substringBefore('/')
        val workspace = workspaceId.trim().trimEnd('.')
        if (workspace.isBlank()) return host.ifBlank { "dashscope.aliyuncs.com" }
        if (host.isBlank()) return if (host.isEmpty()) "dashscope.aliyuncs.com" else host
        if (host == workspace || host.startsWith("$workspace.")) return host
        return "$workspace.$host"
    }

    fun webSocketUrl(
        host: String,
        workspaceId: String,
        model: String,
    ): String = "wss://${host(host, workspaceId)}$WS_PATH?model=${encode(model)}"

    fun webRtcSignalingUrl(
        host: String,
        workspaceId: String,
        model: String,
    ): String = "https://${host(host, workspaceId)}$WEBRTC_PATH?model=${encode(model)}"

    fun aoqBootstrapUrl(
        host: String,
        workspaceId: String,
        model: String,
    ): String = "https://${host(host, workspaceId)}$WEBRTC_PATH?model=${encode(model)}"

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun urlFor(config: SessionConfig): String = when (config.transport) {
        TransportKind.WEBSOCKET -> webSocketUrl(config.host, config.workspaceId, config.model)
        TransportKind.WEBRTC -> webRtcSignalingUrl(config.host, config.workspaceId, config.model)
        TransportKind.AOQ -> aoqBootstrapUrl(config.host, config.workspaceId, config.model)
    }
}

data class SessionConfig(
    val model: String,
    val voice: String,
    val instructions: String,
    val transport: TransportKind,
    val apiKey: String,
    val host: String,
    val workspaceId: String,
    val aoqTokenUrl: String = "",
    val turnDetection: String = "semantic_vad",
    val vadThreshold: Float = 0.5f,
    val silenceMs: Int = 600,
    /**
     * Turn-taking patience for the semantic detectors (`semantic_vad`,
     * `semantic_vad_ec`): `auto`, `low`, `medium` or `high`. Measured against
     * the live API on 2026-12-09: the field is accepted on any value, never
     * rejected, and is not echoed by `session.updated`, so a model may ignore
     * it. It is the only turn-taking knob the semantic detectors take besides
     * their acoustic fields, so it is exposed rather than assumed away.
     */
    val eagerness: String = "auto",
    /**
     * Language of the input transcription model. Blank leaves the vendor's
     * auto-detection on, which mislabels short answers ("el pan" came back as
     * "Ti arrotondiamo."), so both modes pin one: English for the assistant,
     * Spanish for the tutor. This only affects the transcript the app stores
     * and shows; the realtime model hears the audio itself.
     */
    val transcriptionLanguage: String = "",
    /** Gate captured audio on the device so silence is never billed. */
    val onDeviceVad: Boolean = true,
    /** Speech must exceed the measured noise floor by this many dB. */
    val vadSensitivityDb: Float = 9f,
    /**
     * Audio the server keeps before it flags speech start. The vendor default is
     * 300 ms, which is shorter than the semantic VAD's own reaction time and
     * clips the first word of a turn.
     */
    val prefixPaddingMs: Int = 800,
    val inputTranscription: Boolean = true,
    val transcriptionModel: String = "qwen3-asr-flash-realtime",
    val toolsJson: String? = null,
    /** Deep-reasoning handoff. `null` means the session has no such tool. */
    val handoff: HandoffConfig? = null,
    /**
     * News digest composition. `null` means `get_news` answers with the app's
     * dated items only (no large-model digest).
     */
    val news: NewsConfig? = null,
    val nativeSearch: Boolean = false,
    val searchSources: Boolean = true,
    val searchProvider: SearchProvider = SearchProvider.EXA,
    val priceInputPerMillion: Double = 0.0,
    val priceOutputPerMillion: Double = 0.0,
    val languageHint: String = "",
    val spanishTutor: Boolean = false,
) {
    val endpoint: String get() = ApiEndpoints.urlFor(this)    /**
     * How long the on-device gate keeps streaming after the last syllable. The
     * gate must never close a turn earlier than the server would, otherwise a
     * natural pause splits one sentence into two turns: `smart_turn` waits about
     * three seconds, the acoustic modes use [silenceMs].
     */
    fun voiceGateHangoverMs(): Int = if (turnDetection.startsWith("smart_turn")) {
        SMART_TURN_HANGOVER_MS
    } else {
        (silenceMs + ACOUSTIC_HANGOVER_MARGIN_MS).coerceIn(1_200, 6_000)
    }

    companion object {
        private const val SMART_TURN_HANGOVER_MS = 3_200
        private const val ACOUSTIC_HANGOVER_MARGIN_MS = 800
    }
}

/**
 * How a news turn is composed: the large text model writes the digest, and the
 * app's dated news items ([com.voicechat.assistant.realtime.tools.ToolRegistry])
 * are the only source of facts.
 */
data class NewsConfig(
    val model: HandoffConfig,
)
