package com.voicechat.assistant.sync

import com.voicechat.assistant.data.model.SearchProvider
import com.voicechat.assistant.data.prefs.AppSettings
import com.voicechat.assistant.realtime.handoff.ReasoningModels
import kotlinx.serialization.json.JsonObject

/**
 * The preferences that travel between devices, and the two that never do.
 *
 * Deliberately absent:
 *
 * - `apiKeyOverride` (and every other credential) is never written to a synced
 *   document. A Firestore rule could keep it private, but the safest place for a
 *   key is the device that typed it. The build-time key in `BuildConfig` is not
 *   an `AppSettings` field and is not synced either.
 * - `transport` is a device capability, not a preference: AOQ has no x86_64
 *   library, so a tablet that synced an AOQ choice from the phone would have no
 *   way to talk. Each device keeps its own transport.
 * - `aoqTokenUrl` points at a private AppServer endpoint; a second device should
 *   not inherit it silently.
 * - `debugCategories`, `protocolDump` and `fileLogging` are debug controls that
 *   belong to the device being debugged.
 * - Lifetime usage totals stay per device, so two devices cannot double count
 *   the same account's spending.
 */
enum class SyncedPreference(val wire: String) {
    MODEL("model"),
    VOICE("voice"),
    TUTOR_VOICE("tutor_voice"),
    INSTRUCTIONS("instructions"),
    WORKSPACE_ID("workspace_id"),
    HOST("host"),
    TURN_DETECTION("turn_detection"),
    VAD_THRESHOLD("vad_threshold"),
    SILENCE_MS("silence_ms"),
    ON_DEVICE_VAD("on_device_vad"),
    VAD_SENSITIVITY_DB("vad_sensitivity_db"),
    INPUT_TRANSCRIPTION("input_transcription"),
    TOOLS_ENABLED("tools_enabled"),
    NATIVE_SEARCH("native_search"),
    SEARCH_SOURCES("search_sources"),
    SEARCH_PROVIDER("search_provider"),
    LANGUAGE_HINT("language_hint"),
    MEMORY_ENABLED("memory_enabled"),
    MEMORY_PER_TURN("memory_per_turn"),
    PRICE_INPUT("price_input_per_million"),
    PRICE_OUTPUT("price_output_per_million"),
    HANDOFF_ENABLED("handoff_enabled"),
    HANDOFF_MODEL("handoff_model"),
    HANDOFF_HEURISTIC("handoff_heuristic"),
    HANDOFF_SPECULATIVE_VOICE("handoff_speculative_voice"),
    HANDOFF_THINKING_BUDGET("handoff_thinking_budget"),
    HANDOFF_TIMEOUT_MS("handoff_timeout_ms"),
    HANDOFF_CONTEXT_TURNS("handoff_context_turns"),
    HANDOFF_PRICE_INPUT("handoff_price_input_per_million"),
    HANDOFF_PRICE_OUTPUT("handoff_price_output_per_million"),
    SHOW_METRICS_IN_CHAT("show_metrics_in_chat"),
    ;

    companion object {
        fun fromWire(wire: String): SyncedPreference? = entries.firstOrNull { it.wire == wire }

        val wireNames: Set<String> = entries.map { it.wire }.toSet()
    }
}

data class PreferenceChange(val preference: SyncedPreference, val value: String)

data class SettingsMerge(
    val settings: AppSettings,
    /** Fields where the server version won and was applied. */
    val accepted: List<String> = emptyList(),
    /** Fields where this device's newer value was kept. */
    val keptLocal: List<String> = emptyList(),
)

/**
 * Mapping between [AppSettings] and the settings document.
 *
 * Each preference is one entry with its own clock, which is what makes the merge
 * per field: two devices editing different settings both keep their change. The
 * value is a string on the wire and is parsed back defensively, so a document
 * from a newer build (an unknown value, a new field) changes nothing instead of
 * crashing the settings screen.
 */
object SettingsSync {

    fun value(preference: SyncedPreference, settings: AppSettings): String = when (preference) {
        SyncedPreference.MODEL -> settings.model
        SyncedPreference.VOICE -> settings.voice
        SyncedPreference.TUTOR_VOICE -> settings.tutorVoice
        SyncedPreference.INSTRUCTIONS -> settings.instructions
        SyncedPreference.WORKSPACE_ID -> settings.workspaceId
        SyncedPreference.HOST -> settings.host
        SyncedPreference.TURN_DETECTION -> settings.turnDetection
        SyncedPreference.VAD_THRESHOLD -> settings.vadThreshold.toString()
        SyncedPreference.SILENCE_MS -> settings.silenceMs.toString()
        SyncedPreference.ON_DEVICE_VAD -> settings.onDeviceVad.toString()
        SyncedPreference.VAD_SENSITIVITY_DB -> settings.vadSensitivityDb.toString()
        SyncedPreference.INPUT_TRANSCRIPTION -> settings.inputTranscription.toString()
        SyncedPreference.TOOLS_ENABLED -> settings.toolsEnabled.toString()
        SyncedPreference.NATIVE_SEARCH -> settings.nativeSearch.toString()
        SyncedPreference.SEARCH_SOURCES -> settings.searchSources.toString()
        SyncedPreference.SEARCH_PROVIDER -> settings.searchProvider.name
        SyncedPreference.LANGUAGE_HINT -> settings.languageHint
        SyncedPreference.MEMORY_ENABLED -> settings.memoryEnabled.toString()
        SyncedPreference.MEMORY_PER_TURN -> settings.memoryPerTurn.toString()
        SyncedPreference.PRICE_INPUT -> settings.priceInputPerMillion.toString()
        SyncedPreference.PRICE_OUTPUT -> settings.priceOutputPerMillion.toString()
        SyncedPreference.HANDOFF_ENABLED -> settings.handoffEnabled.toString()
        SyncedPreference.HANDOFF_MODEL -> settings.handoffModel
        SyncedPreference.HANDOFF_HEURISTIC -> settings.handoffHeuristic.toString()
        SyncedPreference.HANDOFF_SPECULATIVE_VOICE -> settings.handoffSpeculativeVoice.toString()
        SyncedPreference.HANDOFF_THINKING_BUDGET -> settings.handoffThinkingBudget.toString()
        SyncedPreference.HANDOFF_TIMEOUT_MS -> settings.handoffTimeoutMs.toString()
        SyncedPreference.HANDOFF_CONTEXT_TURNS -> settings.handoffContextTurns.toString()
        SyncedPreference.HANDOFF_PRICE_INPUT -> settings.handoffPriceInputPerMillion.toString()
        SyncedPreference.HANDOFF_PRICE_OUTPUT -> settings.handoffPriceOutputPerMillion.toString()
        SyncedPreference.SHOW_METRICS_IN_CHAT -> settings.showMetricsInChat.toString()
    }

    /** Applies one wire value, leaving the current value when it cannot be read. */
    fun apply(settings: AppSettings, preference: SyncedPreference, raw: String): AppSettings =
        when (preference) {
            SyncedPreference.MODEL -> settings.copy(model = raw.ifBlank { settings.model })
            SyncedPreference.VOICE -> settings.copy(voice = raw.ifBlank { settings.voice })
            SyncedPreference.TUTOR_VOICE ->
                settings.copy(tutorVoice = raw.ifBlank { settings.tutorVoice })
            SyncedPreference.INSTRUCTIONS ->
                settings.copy(instructions = raw.ifBlank { settings.instructions })
            SyncedPreference.WORKSPACE_ID ->
                settings.copy(workspaceId = raw.ifBlank { settings.workspaceId })
            SyncedPreference.HOST -> settings.copy(host = raw.ifBlank { settings.host })
            SyncedPreference.TURN_DETECTION ->
                settings.copy(turnDetection = raw.ifBlank { settings.turnDetection })
            SyncedPreference.VAD_THRESHOLD -> raw.toFloatOrNull()
                ?.takeIf { it.isFinite() }
                ?.let { settings.copy(vadThreshold = it.coerceIn(0f, 1f)) }
                ?: settings
            SyncedPreference.SILENCE_MS -> raw.toIntOrNull()
                ?.takeIf { it in 0..5_000 }
                ?.let { settings.copy(silenceMs = it) }
                ?: settings
            SyncedPreference.ON_DEVICE_VAD ->
                raw.toBooleanOrNull()?.let { settings.copy(onDeviceVad = it) } ?: settings
            SyncedPreference.VAD_SENSITIVITY_DB -> raw.toFloatOrNull()
                ?.takeIf { it.isFinite() }
                ?.let { settings.copy(vadSensitivityDb = it.coerceIn(0f, 40f)) }
                ?: settings
            SyncedPreference.INPUT_TRANSCRIPTION ->
                raw.toBooleanOrNull()?.let { settings.copy(inputTranscription = it) } ?: settings
            SyncedPreference.TOOLS_ENABLED ->
                raw.toBooleanOrNull()?.let { settings.copy(toolsEnabled = it) } ?: settings
            SyncedPreference.NATIVE_SEARCH ->
                raw.toBooleanOrNull()?.let { settings.copy(nativeSearch = it) } ?: settings
            SyncedPreference.SEARCH_SOURCES ->
                raw.toBooleanOrNull()?.let { settings.copy(searchSources = it) } ?: settings
            SyncedPreference.SEARCH_PROVIDER -> SearchProvider.entries
                .firstOrNull { it.name == raw }
                ?.let { settings.copy(searchProvider = it) }
                ?: settings
            SyncedPreference.LANGUAGE_HINT -> settings.copy(languageHint = raw)
            SyncedPreference.MEMORY_ENABLED ->
                raw.toBooleanOrNull()?.let { settings.copy(memoryEnabled = it) } ?: settings
            SyncedPreference.MEMORY_PER_TURN ->
                raw.toBooleanOrNull()?.let { settings.copy(memoryPerTurn = it) } ?: settings
            SyncedPreference.PRICE_INPUT -> raw.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0 }
                ?.let { settings.copy(priceInputPerMillion = it) }
                ?: settings
            SyncedPreference.PRICE_OUTPUT -> raw.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0 }
                ?.let { settings.copy(priceOutputPerMillion = it) }
                ?: settings
            SyncedPreference.HANDOFF_ENABLED ->
                raw.toBooleanOrNull()?.let { settings.copy(handoffEnabled = it) } ?: settings
            SyncedPreference.HANDOFF_MODEL ->
                settings.copy(handoffModel = ReasoningModels.resolve(raw))
            SyncedPreference.HANDOFF_HEURISTIC ->
                raw.toBooleanOrNull()?.let { settings.copy(handoffHeuristic = it) } ?: settings
            SyncedPreference.HANDOFF_SPECULATIVE_VOICE -> raw.toBooleanOrNull()
                ?.let { settings.copy(handoffSpeculativeVoice = it) }
                ?: settings
            SyncedPreference.HANDOFF_THINKING_BUDGET -> raw.toIntOrNull()
                ?.takeIf { it in 0..100_000 }
                ?.let { settings.copy(handoffThinkingBudget = it) }
                ?: settings
            SyncedPreference.HANDOFF_TIMEOUT_MS -> raw.toIntOrNull()
                ?.takeIf { it in 1_000..600_000 }
                ?.let { settings.copy(handoffTimeoutMs = it) }
                ?: settings
            SyncedPreference.HANDOFF_CONTEXT_TURNS -> raw.toIntOrNull()
                ?.takeIf { it in 0..100 }
                ?.let { settings.copy(handoffContextTurns = it) }
                ?: settings
            SyncedPreference.HANDOFF_PRICE_INPUT -> raw.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0 }
                ?.let { settings.copy(handoffPriceInputPerMillion = it) }
                ?: settings
            SyncedPreference.HANDOFF_PRICE_OUTPUT -> raw.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0 }
                ?.let { settings.copy(handoffPriceOutputPerMillion = it) }
                ?: settings
            SyncedPreference.SHOW_METRICS_IN_CHAT ->
                raw.toBooleanOrNull()?.let { settings.copy(showMetricsInChat = it) } ?: settings
        }

    /** Everything that would be uploaded, as wire name -> value. */
    fun snapshot(settings: AppSettings): Map<String, String> =
        SyncedPreference.entries.associate { it.wire to value(it, settings) }

    /** The fields that differ between two snapshots; what the settings screen enqueues. */
    fun changes(before: AppSettings, after: AppSettings): List<PreferenceChange> {
        val old = snapshot(before)
        val new = snapshot(after)
        return SyncedPreference.entries.mapNotNull { preference ->
            val value = new.getValue(preference.wire)
            if (old[preference.wire] == value) null else PreferenceChange(preference, value)
        }
    }

    /**
     * The whole settings document as one [SyncRecord]. Its `fields` map is what a
     * pull merges; the top-level stamp is the newest field, for logging.
     */
    fun record(stamps: Map<String, PreferenceValue>): SyncRecord {
        val fields = stamps.filterKeys { it in SyncedPreference.wireNames }
        val newest = fields.values.maxByOrNull { it.t } ?: PreferenceValue("", 0, "")
        return SyncRecord(
            key = SyncKey.settings(SyncKey.SETTINGS_RECORD_ID),
            stamp = VersionStamp(newest.t, newest.d),
            payload = SyncMapper.encode(
                SettingsPayload(
                    fields = fields,
                    updatedAt = newest.t,
                    updatedBy = newest.d,
                ),
            ),
        )
    }

    /** One field's outbox entry. */
    fun fieldRecord(preference: SyncedPreference, value: PreferenceValue): SyncRecord = SyncRecord(
        key = SyncKey.settings(preference.wire),
        stamp = VersionStamp(value.t, value.d),
        payload = SyncMapper.encode(
            SettingsPayload(fields = mapOf(preference.wire to value)),
        ),
    )

    /**
     * True when this device's version of one field beats the server's, by the same
     * rule as every other record. Used by the Firestore transaction, which must
     * not let a stale field overwrite a newer one written by another device.
     *
     * A tie is broken by the device id only: "a pending local change wins a tie"
     * belongs to the pull, where the losing queue entry is reported; on the server
     * both phones must pick the same winner or they would overwrite each other on
     * every cycle.
     */
    fun fieldWins(local: PreferenceValue, remote: PreferenceValue?): Boolean {
        if (remote == null) return true
        val localRecord = SyncRecord(
            key = SyncKey.settings("field"),
            stamp = VersionStamp(local.t, local.d),
            payload = JsonObject(emptyMap()),
        )
        val remoteRecord = SyncRecord(
            key = SyncKey.settings("field"),
            stamp = VersionStamp(remote.t, remote.d),
            payload = JsonObject(emptyMap()),
        )
        return MergeResolver.decide(localRecord, remoteRecord, localPending = false).winner == MergeWinner.LOCAL
    }

    fun fieldStamp(
        preference: SyncedPreference,
        settings: AppSettings,
        updatedAt: Long,
        deviceId: String,
    ): PreferenceValue = PreferenceValue(
        v = value(preference, settings),
        t = updatedAt,
        d = deviceId,
    )

    /** Applies a batch of wire values, leaving every other preference untouched. */
    fun applyFields(settings: AppSettings, values: Map<String, String>): AppSettings {
        var result = settings
        values.forEach { (wire, value) ->
            val preference = SyncedPreference.fromWire(wire) ?: return@forEach
            result = apply(result, preference, value)
        }
        return result
    }

    /**
     * Merges the server's settings document into this device's.
     *
     * Every field goes through [MergeResolver] like any other record: the newer
     * stamp wins, an equal stamp is broken by the device id, and a field this
     * device changed but has not uploaded yet ([pendingFields]) is never thrown
     * away on a tie. A field the server does not have, or that this build does not
     * know, is left alone.
     */
    fun merge(
        local: AppSettings,
        localStamps: Map<String, PreferenceValue>,
        remote: SettingsPayload,
        pendingFields: Set<String> = emptySet(),
    ): SettingsMerge {
        var merged = local
        val accepted = mutableListOf<String>()
        val kept = mutableListOf<String>()
        for ((wire, remoteValue) in remote.fields) {
            val preference = SyncedPreference.fromWire(wire) ?: continue
            val localStamp = localStamps[wire]
            val localRecord = localStamp?.let { fieldRecord(preference, it) }
            val remoteRecord = fieldRecord(preference, remoteValue)
            val decision = MergeResolver.decide(
                local = localRecord,
                remote = remoteRecord,
                localPending = wire in pendingFields,
            )
            if (decision.applyRemote) {
                merged = apply(merged, preference, remoteValue.v)
                accepted += wire
            } else if (decision.winner == MergeWinner.LOCAL) {
                kept += wire
            }
        }
        return SettingsMerge(merged, accepted, kept)
    }

    /** The local stamp map a merge needs, after this device changed [changed] at [at]. */
    fun stampsAfter(
        stamps: Map<String, PreferenceValue>,
        changed: List<PreferenceChange>,
        at: Long,
        deviceId: String,
    ): Map<String, PreferenceValue> {
        val next = stamps.toMutableMap()
        changed.forEach { change ->
            next[change.preference.wire] = PreferenceValue(change.value, at, deviceId)
        }
        return next
    }

    private fun String.toBooleanOrNull(): Boolean? = when (lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }

    /** Not used by the engine, but keeps the empty-body case honest in tests. */
    fun emptyDocument(): JsonObject = SyncMapper.encode(SettingsPayload())
}
