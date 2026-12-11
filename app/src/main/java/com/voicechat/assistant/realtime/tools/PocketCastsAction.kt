package com.voicechat.assistant.realtime.tools

/** Actions [DeviceActions.pocketCasts] can carry out on the device itself. */
private val DEVICE_ACTIONS = setOf(
    "open",
    "open_episode",
    "play_search",
    "resume",
    "pause",
    "next",
    "skip_forward",
    "skip_backward",
)

/**
 * Normalizes the action the model sends for "Play <podcast>". There is no
 * single action name for that request, so a bare "play" (or an omitted action)
 * with a query becomes a playback search, and an omitted action without a
 * query just opens the app. Anything unrecognised returns null so the caller
 * reports it instead of silently doing nothing.
 */
internal fun resolvePocketCastsAction(action: String, query: String): String? {
    val normalized = action.trim().lowercase().replace('-', '_').replace(' ', '_')
    return when {
        normalized in setOf("", "play", "play_now", "start") ->
            if (query.isNotBlank()) "play_search" else "open"
        normalized in DEVICE_ACTIONS -> normalized
        else -> null
    }
}
