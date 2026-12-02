package com.voicechat.assistant.sync

import com.voicechat.assistant.data.prefs.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSyncTest {

    private fun settings() = AppSettings().copy(
        voice = "qwen-omni-vc-herm",
        instructions = "Answer briefly.",
        vadThreshold = 0.42f,
        memoryPerTurn = false,
    )

    @Test
    fun `the synced snapshot never contains a secret or a device-local setting`() {
        val wire = SettingsSync.snapshot(settings()).keys
        assertFalse("the API key must never leave the device", wire.contains("api_key_override"))
        assertFalse("a private AppServer endpoint is not a preference", wire.contains("aoq_token_url"))
        assertFalse("transport is a device capability", wire.contains("transport"))
        assertFalse(wire.contains("debug_categories"))
        assertFalse(wire.contains("protocol_dump"))
        assertFalse(wire.contains("file_logging"))
        assertTrue(wire.contains("voice"))
        assertTrue(wire.contains("instructions"))
        assertTrue(wire.contains("tutor_voice"))
    }

    @Test
    fun `every synced preference is a known wire name`() {
        val snapshot = SettingsSync.snapshot(settings())
        assertEquals(SyncedPreference.entries.size, snapshot.size)
        snapshot.keys.forEach { assertTrue(SyncedPreference.fromWire(it) != null) }
    }

    @Test
    fun `only changed fields are reported`() {
        val before = AppSettings()
        val after = before.copy(voice = "other", memoryEnabled = false)
        val changes = SettingsSync.changes(before, after)
        assertEquals(setOf("voice", "memory_enabled"), changes.map { it.preference.wire }.toSet())
    }

    @Test
    fun `a change round trips through a wire value`() {
        val before = AppSettings()
        val after = before.copy(vadThreshold = 0.61f, searchProvider = com.voicechat.assistant.data.model.SearchProvider.BRAVE)
        val changes = SettingsSync.changes(before, after)
        var restored = before
        changes.forEach { restored = SettingsSync.apply(restored, it.preference, it.value) }
        assertEquals(after.vadThreshold, restored.vadThreshold, 0.0001f)
        assertEquals(after.searchProvider, restored.searchProvider)
    }

    @Test
    fun `an unreadable value leaves the current setting alone`() {
        val before = AppSettings()
        assertEquals(before, SettingsSync.apply(before, SyncedPreference.VAD_THRESHOLD, "not a number"))
        assertEquals(before, SettingsSync.apply(before, SyncedPreference.SILENCE_MS, "-5"))
        assertEquals(before, SettingsSync.apply(before, SyncedPreference.SEARCH_PROVIDER, "MADE_UP"))
    }

    @Test
    fun `applying remote fields touches only those fields`() {
        // The repository writes the result inside the DataStore edit; a value that
        // is not in the map (the API key, a setting changed in that window) must
        // survive untouched.
        val before = AppSettings().copy(
            voice = "herm",
            apiKeyOverride = "typed-on-this-device",
            instructions = "keep my prompt",
        )
        val after = SettingsSync.applyFields(before, mapOf("voice" to "zach"))
        assertEquals("zach", after.voice)
        assertEquals("typed-on-this-device", after.apiKeyOverride)
        assertEquals("keep my prompt", after.instructions)
    }

    @Test
    fun `an unknown wire name in a remote batch is ignored`() {
        val before = AppSettings()
        assertEquals(before, SettingsSync.applyFields(before, mapOf("navigation_bar" to "blue")))
    }

    @Test
    fun `a value out of range is clamped, not rejected`() {
        val applied = SettingsSync.apply(AppSettings(), SyncedPreference.VAD_THRESHOLD, "9.5")
        assertEquals(1f, applied.vadThreshold, 0.0001f)
    }

    @Test
    fun `a field changed on both devices resolves independently`() {
        val local = AppSettings().copy(voice = "local-voice", instructions = "local prompt")
        val localStamps = mapOf(
            "voice" to PreferenceValue("local-voice", 900, DEVICE_A),
            "instructions" to PreferenceValue("local prompt", 100, DEVICE_A),
        )
        val remote = SettingsPayload(
            fields = mapOf(
                "voice" to PreferenceValue("remote-voice", 500, DEVICE_B),
                "instructions" to PreferenceValue("remote prompt", 800, DEVICE_B),
            ),
        )
        val merged = SettingsSync.merge(local, localStamps, remote)
        assertEquals("the newer local voice is kept", "local-voice", merged.settings.voice)
        assertEquals("the newer remote prompt is applied", "remote prompt", merged.settings.instructions)
        assertEquals(listOf("instructions"), merged.accepted)
        assertEquals(listOf("voice"), merged.keptLocal)
    }

    @Test
    fun `a server field this device never had is applied`() {
        val merged = SettingsSync.merge(
            local = AppSettings(),
            localStamps = emptyMap(),
            remote = SettingsPayload(fields = mapOf("memory_enabled" to PreferenceValue("false", 10, DEVICE_B))),
        )
        assertFalse(merged.settings.memoryEnabled)
        assertEquals(listOf("memory_enabled"), merged.accepted)
    }

    @Test
    fun `an unknown future field is ignored`() {
        val merged = SettingsSync.merge(
            local = AppSettings(),
            localStamps = emptyMap(),
            remote = SettingsPayload(fields = mapOf("font_size" to PreferenceValue("18", 10, DEVICE_B))),
        )
        assertEquals(AppSettings(), merged.settings)
        assertTrue(merged.accepted.isEmpty())
    }

    @Test
    fun `a pending local field is never dropped on an equal timestamp`() {
        val local = AppSettings().copy(voice = "local-voice")
        val merged = SettingsSync.merge(
            local = local,
            localStamps = mapOf("voice" to PreferenceValue("local-voice", 500, DEVICE_A)),
            remote = SettingsPayload(fields = mapOf("voice" to PreferenceValue("remote-voice", 500, DEVICE_B))),
            pendingFields = setOf("voice"),
        )
        assertEquals("local-voice", merged.settings.voice)
        assertEquals(listOf("voice"), merged.keptLocal)
    }

    @Test
    fun `a newer remote field supersedes the pending one`() {
        val local = AppSettings().copy(voice = "local-voice")
        val merged = SettingsSync.merge(
            local = local,
            localStamps = mapOf("voice" to PreferenceValue("local-voice", 100, DEVICE_A)),
            remote = SettingsPayload(fields = mapOf("voice" to PreferenceValue("remote-voice", 900, DEVICE_B))),
            pendingFields = setOf("voice"),
        )
        assertEquals("remote-voice", merged.settings.voice)
        assertEquals(listOf("voice"), merged.accepted)
    }

    @Test
    fun `stamps after a change cover exactly the changed fields`() {
        val changed = listOf(PreferenceChange(SyncedPreference.VOICE, "new-voice"))
        val stamps = SettingsSync.stampsAfter(
            stamps = mapOf("model" to PreferenceValue("old-model", 1, DEVICE_A)),
            changed = changed,
            at = 700,
            deviceId = DEVICE_A,
        )
        assertEquals(2, stamps.size)
        assertEquals(PreferenceValue("new-voice", 700, DEVICE_A), stamps["voice"])
        assertEquals(PreferenceValue("old-model", 1, DEVICE_A), stamps["model"])
    }

    @Test
    fun `a field wins on the server only when its stamp is newer`() {
        // Nothing stored yet: write it.
        assertTrue(SettingsSync.fieldWins(PreferenceValue("local", 500, DEVICE_A), null))
        // Newer than what the server holds.
        assertTrue(
            SettingsSync.fieldWins(
                PreferenceValue("local", 500, DEVICE_A),
                PreferenceValue("remote", 400, DEVICE_B),
            ),
        )
        // Older: the transaction must not write it.
        assertFalse(
            SettingsSync.fieldWins(
                PreferenceValue("local", 400, DEVICE_A),
                PreferenceValue("remote", 500, DEVICE_B),
            ),
        )
        // Equal timestamps fall back to the device id, and both phones agree: the
        // greater id wins, whoever is asking.
        assertTrue(
            SettingsSync.fieldWins(
                PreferenceValue("local", 500, DEVICE_B),
                PreferenceValue("remote", 500, DEVICE_A),
            ),
        )
        assertFalse(
            SettingsSync.fieldWins(
                PreferenceValue("local", 500, DEVICE_A),
                PreferenceValue("remote", 500, DEVICE_B),
            ),
        )
    }

    @Test
    fun `the document carries one stamp per field and a newest-field header`() {
        val settings = settings()
        val stamps = SyncedPreference.entries.associate { preference ->
            preference.wire to PreferenceValue(SettingsSync.value(preference, settings), if (preference.wire == "voice") 800 else 400, DEVICE_B)
        }
        val record = SettingsSync.record(stamps)
        assertEquals(800L, record.updatedAt)
        assertEquals(DEVICE_B, record.updatedBy)
        assertEquals(SyncedPreference.entries.size, (SyncMapper.settings(record)?.fields ?: emptyMap()).size)
    }
}
