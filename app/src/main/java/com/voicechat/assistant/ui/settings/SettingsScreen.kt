package com.voicechat.assistant.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voicechat.assistant.BuildConfig
import com.voicechat.assistant.core.Formatters
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.core.RealtimeDefaults
import com.voicechat.assistant.data.model.SearchProvider
import com.voicechat.assistant.data.model.TransportKind
import com.voicechat.assistant.data.prefs.AppSettings
import com.voicechat.assistant.realtime.handoff.ReasoningModels
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.ui.AppViewModel
import kotlinx.coroutines.delay

@Composable
fun SettingsScreen(
    viewModel: AppViewModel,
    onOpenLogs: () -> Unit,
    onOpenUsage: () -> Unit,
    onOpenMemory: () -> Unit,
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val usage by viewModel.usageTotals.collectAsStateWithLifecycle()
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var locationGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        locationGranted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
    }
    var contactsGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED)
    }
    var callsGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED)
    }
    val contactsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { contactsGranted = it }
    val callLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { callsGranted = it }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            SettingsSection("Phone tools", "Enable these while parked to call or prepare WhatsApp drafts by name.") {
                TextButton(
                    onClick = { contactsLauncher.launch(Manifest.permission.READ_CONTACTS) },
                    enabled = !contactsGranted,
                ) { Text(if (contactsGranted) "Contacts access enabled" else "Allow contacts access") }
                TextButton(
                    onClick = { callLauncher.launch(Manifest.permission.CALL_PHONE) },
                    enabled = !callsGranted,
                ) { Text(if (callsGranted) "Hands-free calls enabled" else "Allow hands-free calls") }
            }
        }
        item {
            SettingsSection("Connection", "How the app reaches Qwen") {
                Text(
                    "Transport",
                    style = MaterialTheme.typography.labelLarge,
                )
                TransportKind.entries.forEach { kind ->
                    val supported = kind in settings.modelInfo.supportedTransports
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = supported) {
                                viewModel.updateSettings { it.copy(transport = kind) }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = settings.transport == kind,
                            onClick = {
                                viewModel.updateSettings { it.copy(transport = kind) }
                            },
                            enabled = supported,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                kind.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (supported) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Text(
                                if (supported) {
                                    kind.detail
                                } else {
                                    "${kind.detail} Not supported by ${settings.modelInfo.label}."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                DropdownSetting(
                    label = "Model",
                    value = settings.modelInfo.label,
                    options = RealtimeDefaults.models.map { it.label to it.id },
                    onSelect = { id ->
                        val info = RealtimeDefaults.models.firstOrNull { it.id == id }
                        val supportsTools = info?.supportsTools == true
                        viewModel.updateSettings { current ->
                            current.copy(
                                model = id,
                                voice = info?.defaultVoiceFor(ConversationMode.ASSISTANT)
                                    ?: current.voice,
                                tutorVoice = info?.defaultVoiceFor(ConversationMode.SPANISH_TUTOR)
                                    ?: current.tutorVoice,
                                turnDetection = info?.defaultTurnDetection
                                    ?: current.turnDetection,
                                toolsEnabled = current.toolsEnabled && supportsTools,
                                nativeSearch = current.nativeSearch && supportsTools,
                            )
                        }
                    },
                )
                Text(
                    settings.modelInfo.description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DropdownSetting(
                    label = "Voice · ${mode.label}",
                    value = settings.modelInfo.labelFor(
                        settings.modelInfo.resolveVoice(settings.voiceFor(mode), mode),
                    ),
                    options = settings.modelInfo.voiceOptions(mode),
                    onSelect = { voice ->
                        viewModel.updateSettings { current ->
                            if (mode == ConversationMode.SPANISH_TUTOR) {
                                current.copy(tutorVoice = voice)
                            } else {
                                current.copy(voice = voice)
                            }
                        }
                    },
                )
                Text(
                    buildString {
                        append(
                            "Default: ${
                                settings.modelInfo.labelFor(
                                    settings.modelInfo.defaultVoiceFor(mode),
                                )
                            } · ",
                        )
                        if (settings.modelInfo.clonesFor(mode).isNotEmpty()) {
                            append("only the ${mode.label.lowercase()} voices ")
                            append("(${settings.modelInfo.clonesFor(mode).size})")
                        } else {
                            append("${settings.modelInfo.voices.size} system voices")
                        }
                        append(
                            " for this model. Each mode keeps its own voice, and an " +
                                "unsupported voice falls back to the default.",
                        )
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DebouncedTextField(
                    initial = settings.workspaceId,
                    label = "Workspace ID",
                    placeholder = "ws-…",
                    onCommit = { value -> viewModel.updateSettings { it.copy(workspaceId = value.trim()) } },
                )
                DebouncedTextField(
                    initial = settings.host,
                    label = "API host",
                    placeholder = "ws-….ap-southeast-1.maas.aliyuncs.com",
                    onCommit = { value -> viewModel.updateSettings { it.copy(host = value.trim()) } },
                )
                DebouncedTextField(
                    initial = settings.apiKeyOverride,
                    label = "API key override",
                    placeholder = if (BuildConfig.QWEN_API_KEY.isNotBlank()) {
                        "Embedded key is configured"
                    } else {
                        "sk-…"
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    onCommit = { value -> viewModel.updateSettings { it.copy(apiKeyOverride = value.trim()) } },
                )
                Text(
                    text = when {
                        settings.apiKeyOverride.isNotBlank() -> "Using the key entered above."
                        BuildConfig.QWEN_API_KEY.isNotBlank() -> "Using the key embedded at build time."
                        else -> "No key configured. Enter one above."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (settings.transport == TransportKind.AOQ) {
                    DebouncedTextField(
                        initial = settings.aoqTokenUrl,
                        label = "AOQ token service URL (optional)",
                        placeholder = "https://your-appserver.example/aoq-token",
                        onCommit = { value -> viewModel.updateSettings { it.copy(aoqTokenUrl = value.trim()) } },
                    )
                    Text(
                        "Leave blank to perform the documented token exchange in-app with the " +
                            "API key. Set an HTTPS AppServer to keep the key off the device; " +
                            "it must return the same aoqTokenForClient/sid/relay JSON.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Endpoint: ${viewModel.endpointPreview()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = viewModel::testConnection) {
                        Icon(Icons.Default.Speed, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Test connection")
                    }
                }
            }
        }

        item {
            SettingsSection("Conversation", "Prompt and turn taking") {
                DropdownSetting(
                    label = "Prompt preset",
                    value = "Apply a preset…",
                    options = viewModel.promptPresets.map { it.label to it.label },
                    onSelect = { label ->
                        viewModel.promptPresets.firstOrNull { it.label == label }?.let { preset ->
                            viewModel.updateSettings { it.copy(instructions = preset.prompt) }
                        }
                    },
                )
                DebouncedTextField(
                    initial = settings.instructions,
                    label = "System prompt",
                    singleLine = false,
                    minLines = 6,
                    onCommit = { value -> viewModel.updateSettings { it.copy(instructions = value) } },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            viewModel.updateSettings {
                                it.copy(instructions = viewModel.defaultPrompt)
                            }
                        },
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Reset prompt")
                    }
                }
                DebouncedTextField(
                    initial = settings.languageHint,
                    label = "Preferred language (optional)",
                    placeholder = "e.g. Ukrainian, English",
                    onCommit = { value -> viewModel.updateSettings { it.copy(languageHint = value.trim()) } },
                )
                Text(
                    "Speech pace is set by the system prompt (\"Speak at a faster rate\"). " +
                        "There is no local playback-rate control: the realtime API ignores " +
                        "server-side speed hints and this device rejects AudioTrack playback " +
                        "rate changes.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DropdownSetting(
                    label = "Turn detection",
                    value = settings.turnDetection,
                    options = settings.modelInfo.turnDetectionOptions.map { it to it },
                    onSelect = { value -> viewModel.updateSettings { it.copy(turnDetection = value) } },
                )
                Text(
                    if (settings.modelInfo.id == RealtimeDefaults.AUDIO_MODEL) {
                        "smart_turn_v2 is recommended for Qwen Audio: it combines " +
                            "acoustics with semantics and ignores filler and echo. " +
                            "The app also runs the platform echo canceller in voice mode."
                    } else {
                        "semantic_vad filters filler sounds. semantic_vad_ec also makes " +
                            "barge-in easier. If short answers are never picked up, " +
                            "switch to server_vad, which is purely acoustic."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (settings.turnDetection.startsWith("semantic_vad")) {
                    DropdownSetting(
                        label = "Semantic turn patience",
                        value = settings.eagerness,
                        options = listOf(
                            "auto" to "Auto",
                            "low" to "Low",
                            "medium" to "Medium",
                            "high" to "High",
                        ),
                        onSelect = { value ->
                            viewModel.updateSettings { it.copy(eagerness = value) }
                        },
                    )
                    Text(
                        "Low waits longest for you to finish a thought; high ends the " +
                            "turn soonest, so a one-word reply is not held open waiting " +
                            "for more. The server accepts it on every semantic model but " +
                            "may ignore it.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (settings.transport == TransportKind.AOQ) {
                    Text(
                        "AOQ opens with " +
                            settings.modelInfo.defaultTurnDetectionFor(TransportKind.AOQ) +
                            ": it cannot run the on-device gate, and the semantic " +
                            "detector silently ignored short answers on it.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SliderSetting(
                    label = "VAD threshold",
                    valueText = String.format(java.util.Locale.US, "%.2f", settings.vadThreshold),
                    value = settings.vadThreshold,
                    min = 0.05f,
                    max = 1f,
                    step = 0.05f,
                    onCommit = { value -> viewModel.updateSettings { it.copy(vadThreshold = value) } },
                )
                if (!settings.turnDetection.startsWith("smart_turn")) {
                    SliderSetting(
                        label = "Silence before reply",
                        valueText = "${settings.silenceMs} ms",
                        value = settings.silenceMs.toFloat(),
                        min = 200f,
                        max = 2000f,
                        step = 100f,
                        onCommit = { value ->
                            viewModel.updateSettings { it.copy(silenceMs = value.toInt()) }
                        },
                    )
                } else {
                    Text(
                        "Smart turn detection decides when you have finished speaking; " +
                            "no fixed silence timer is used.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SwitchSetting(
                    title = "On-device voice gate",
                    subtitle = "Streams audio only while you speak, so silence and room " +
                        "noise never leave the phone. WebSocket only; keeps 1 s of audio " +
                        "from before you started talking and 1.5 s of silence after you stop.",
                    checked = settings.onDeviceVad,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(onDeviceVad = value) }
                    },
                )
                if (settings.onDeviceVad) {
                    SliderSetting(
                        label = "Voice gate trigger above noise",
                        valueText = String.format(
                            java.util.Locale.US,
                            "%.0f dB",
                            settings.vadSensitivityDb,
                        ),
                        value = settings.vadSensitivityDb,
                        min = 3f,
                        max = 18f,
                        step = 1f,
                        onCommit = { value ->
                            viewModel.updateSettings { it.copy(vadSensitivityDb = value) }
                        },
                    )
                    Text(
                        "The trigger follows the measured ambient noise, so it adapts " +
                            "when you move to a quieter or louder room. Lower is more " +
                            "sensitive; raise it if background noise keeps opening the gate.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SwitchSetting(
                    title = "Transcribe my voice",
                    subtitle = "Shows your speech as text in the chat.",
                    checked = settings.inputTranscription,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(inputTranscription = value) }
                    },
                )
                val modelInfo = settings.modelInfo
                val clientToolsOn = settings.toolsEnabled && modelInfo.supportsTools
                val searchBlocked = clientToolsOn && !modelInfo.supportsToolsWithSearch
                val nativeSearchOn = modelInfo.resolveNativeSearch(settings.nativeSearch, clientToolsOn)
                SwitchSetting(
                    title = "Client tools",
                    subtitle = if (modelInfo.supportsTools) {
                        "Date and time, plus location, through function calling."
                    } else {
                        "Not supported by ${modelInfo.label}."
                    },
                    checked = clientToolsOn,
                    enabled = modelInfo.supportsTools,
                    onCheckedChange = { value -> viewModel.updateSettings { it.copy(toolsEnabled = value) } },
                )
                SwitchSetting(
                    title = "Native web search",
                    subtitle = when {
                        !modelInfo.supportsTools -> "Not supported by ${modelInfo.label}."
                        searchBlocked ->
                            "${modelInfo.label} cannot search on the server while client " +
                                "tools are on. Its web search runs on the device instead."
                        else -> "Server-side search, on by default. Replaces the client web search tool."
                    },
                    checked = nativeSearchOn,
                    enabled = modelInfo.supportsTools && !searchBlocked,
                    onCheckedChange = { value -> viewModel.updateSettings { it.copy(nativeSearch = value) } },
                )
                DropdownSetting(
                    label = "Client web search provider",
                    value = settings.searchProvider.label,
                    enabled = !nativeSearchOn && clientToolsOn,
                    options = SearchProvider.entries.map { provider ->
                        val keyMissing = when (provider) {
                            SearchProvider.EXA -> BuildConfig.EXA_API_KEY.isBlank()
                            SearchProvider.BRAVE -> BuildConfig.BRAVE_SEARCH_API_KEY.isBlank()
                            SearchProvider.DUCKDUCKGO -> false
                        }
                        (if (keyMissing) "${provider.label} (key missing)" else provider.label) to provider.name
                    },
                    onSelect = { value ->
                        SearchProvider.entries.firstOrNull { it.name == value }?.let { provider ->
                            viewModel.updateSettings { it.copy(searchProvider = provider) }
                        }
                    },
                )
                SwitchSetting(
                    title = "Include search sources",
                    subtitle = "Ask the server for source links when native search is on.",
                    checked = settings.searchSources,
                    enabled = nativeSearchOn,
                    onCheckedChange = { value -> viewModel.updateSettings { it.copy(searchSources = value) } },
                )
            }
        }

        item {
            SettingsSection("Tools", "Device capabilities the model can use") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.LocationOn,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Location access", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (locationGranted) "Granted — the model can read your last known location."
                            else "Not granted — get_location returns an error.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!locationGranted) {
                        OutlinedButton(
                            onClick = {
                                locationLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    ),
                                )
                            },
                        ) { Text("Grant") }
                    }
                }
                Text(
                    "Client web_search supports Exa (default; key from secrets/exa.key), " +
                        "Brave Search (key from secrets/brave.key), and DuckDuckGo. Native " +
                        "search runs on the server instead where supported; Qwen3.8 Omni " +
                        "uses the selected client provider when client tools are enabled.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SettingsSection("Memory", "What the assistant remembers about you") {
                SwitchSetting(
                    title = "Remember facts between chats",
                    subtitle = "Your name, home, preferences, people, routines and projects " +
                        "are learned on the device and reused later. No model runs locally; " +
                        "nothing is uploaded as memory.",
                    checked = settings.memoryEnabled,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(memoryEnabled = value) }
                    },
                )
                SwitchSetting(
                    title = "Use memory in typed turns",
                    subtitle = "The few facts relevant to a typed message ride along with it. " +
                        "Voice turns use the session context and the recall_memory tool, " +
                        "because the server transcribes what you say.",
                    checked = settings.memoryPerTurn,
                    enabled = settings.memoryEnabled,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(memoryPerTurn = value) }
                    },
                )
                Text(
                    "Facts are stored in the app's database and never sent anywhere as a " +
                        "collection. The ones used in a turn travel to the model as prompt " +
                        "text; passwords, keys and card numbers are never stored.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenMemory) { Text("Manage memory") }
                    OutlinedButton(onClick = viewModel::clearMemory) { Text("Erase all") }
                }
            }
        }

        item {
            SettingsSection("Deep reasoning", "Escalate hard turns to a stronger model") {
                SwitchSetting(
                    title = "Deep reasoning handoff",
                    subtitle = "Hard turns — code, multi-step math, planning, long documents — " +
                        "are worked out by a stronger text model, then answered in the same " +
                        "conversation. Voice and text both work; nothing reconnects.",
                    checked = settings.handoffEnabled,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(handoffEnabled = value) }
                    },
                )
                DropdownSetting(
                    label = "Reasoning model",
                    value = ReasoningModels.info(settings.handoffModel).label,
                    enabled = settings.handoffEnabled,
                    options = ReasoningModels.models.map { it.label to it.id },
                    onSelect = { id ->
                        viewModel.updateSettings { it.copy(handoffModel = id) }
                    },
                )
                Text(
                    ReasoningModels.info(settings.handoffModel).description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchSetting(
                    title = "Force it for hard typed questions",
                    subtitle = "Typed prompts about code, maths, comparisons or long documents " +
                        "are reasoned about before the turn is sent, instead of waiting for " +
                        "the voice model to decide. Slower to start, but deterministic.",
                    checked = settings.handoffHeuristic,
                    enabled = settings.handoffEnabled,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(handoffHeuristic = value) }
                    },
                )
                SwitchSetting(
                    title = "Start it early for voice",
                    subtitle = "When a finished voice question looks hard, the reasoning model " +
                        "starts working while the assistant says it is thinking, so the " +
                        "spoken answer has no pause. Wasted tokens when the model decides " +
                        "not to use it.",
                    checked = settings.handoffSpeculativeVoice,
                    enabled = settings.handoffEnabled,
                    onCheckedChange = { value ->
                        viewModel.updateSettings { it.copy(handoffSpeculativeVoice = value) }
                    },
                )
                SliderSetting(
                    label = "Thinking budget",
                    valueText = if (settings.handoffThinkingBudget <= 0) {
                        "off"
                    } else {
                        "${settings.handoffThinkingBudget} tokens"
                    },
                    value = settings.handoffThinkingBudget.toFloat(),
                    min = ReasoningModels.MIN_THINKING_BUDGET.toFloat(),
                    max = ReasoningModels.MAX_THINKING_BUDGET.toFloat(),
                    step = 256f,
                    onCommit = { value ->
                        viewModel.updateSettings { it.copy(handoffThinkingBudget = value.toInt()) }
                    },
                )
                SliderSetting(
                    label = "Handoff timeout",
                    valueText = "${settings.handoffTimeoutMs / 1000} s",
                    value = settings.handoffTimeoutMs.toFloat(),
                    min = ReasoningModels.MIN_TIMEOUT_MS.toFloat(),
                    max = ReasoningModels.MAX_TIMEOUT_MS.toFloat(),
                    step = 5_000f,
                    onCommit = { value ->
                        viewModel.updateSettings { it.copy(handoffTimeoutMs = value.toInt()) }
                    },
                )
                SliderSetting(
                    label = "Conversation context",
                    valueText = "${settings.handoffContextTurns} turns",
                    value = settings.handoffContextTurns.toFloat(),
                    min = 0f,
                    max = 16f,
                    step = 1f,
                    onCommit = { value ->
                        viewModel.updateSettings { it.copy(handoffContextTurns = value.toInt()) }
                    },
                )
                Text(
                    "Reasoning model price / 1M tokens (USD)",
                    style = MaterialTheme.typography.labelLarge,
                )
                DebouncedTextField(
                    initial = formatPrice(settings.handoffPriceInputPerMillion),
                    label = "Input price",
                    keyboardType = KeyboardType.Decimal,
                    onCommit = { value ->
                        viewModel.updateSettings {
                            it.copy(handoffPriceInputPerMillion = value.toDoubleOrNull() ?: 0.0)
                        }
                    },
                )
                DebouncedTextField(
                    initial = formatPrice(settings.handoffPriceOutputPerMillion),
                    label = "Output price",
                    keyboardType = KeyboardType.Decimal,
                    onCommit = { value ->
                        viewModel.updateSettings {
                            it.copy(handoffPriceOutputPerMillion = value.toDoubleOrNull() ?: 0.0)
                        }
                    },
                )
                Text(
                    "The handoff is a client tool, so it needs Tools enabled above. While " +
                        "client tools are on, Qwen3.8 Omni searches on the device instead of " +
                        "running the server-side agent mode, which keeps this tool available. " +
                        "Reasoning tokens are billed as output, so the thinking budget caps " +
                        "both the wait and the cost; a voice question that looks hard is " +
                        "pre-warmed and costs a little even when the model answers it itself.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SettingsSection("Metrics & cost", "Latency, tokens and estimates") {
                Text(
                    "Input price / 1M tokens (USD)",
                    style = MaterialTheme.typography.labelLarge,
                )
                DebouncedTextField(
                    initial = formatPrice(settings.priceInputPerMillion),
                    label = "Input price",
                    keyboardType = KeyboardType.Decimal,
                    onCommit = { value ->
                        viewModel.updateSettings { it.copy(priceInputPerMillion = value.toDoubleOrNull() ?: 0.0) }
                    },
                )
                DebouncedTextField(
                    initial = formatPrice(settings.priceOutputPerMillion),
                    label = "Output price",
                    keyboardType = KeyboardType.Decimal,
                    onCommit = { value ->
                        viewModel.updateSettings { it.copy(priceOutputPerMillion = value.toDoubleOrNull() ?: 0.0) }
                    },
                )
                Text(
                    "Cost is estimated from response usage. Enter the current Model Studio " +
                        "prices; with 0 it shows tokens only.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SwitchSetting(
                    title = "Show metrics in chat",
                    subtitle = "TTFT, tokens and cost under each answer.",
                    checked = settings.showMetricsInChat,
                    onCheckedChange = { value -> viewModel.updateSettings { it.copy(showMetricsInChat = value) } },
                )
                Text(
                    "Lifetime: ${Formatters.tokens((usage.inputTokens + usage.outputTokens).toInt())} tokens · " +
                        Formatters.cost(usage.costUsd),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenUsage) { Text("Usage details") }
                    OutlinedButton(onClick = viewModel::resetUsage) { Text("Reset counters") }
                }
            }
        }

        item {
            SettingsSection("Debug", "Protocol and audio tracing") {
                SwitchSetting(
                    title = "Log event payloads",
                    subtitle = "Dumps protocol events with binary payloads redacted.",
                    checked = settings.protocolDump,
                    onCheckedChange = { value -> viewModel.updateSettings { it.copy(protocolDump = value) } },
                )
                SwitchSetting(
                    title = "Write log file",
                    subtitle = "Rotating app.log in app storage (1 MB × 2).",
                    checked = settings.fileLogging,
                    onCheckedChange = { value -> viewModel.updateSettings { it.copy(fileLogging = value) } },
                )
                Text("Categories", style = MaterialTheme.typography.labelLarge)
                Column {
                    LogCategory.entries.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { category ->
                                FilterChip(
                                    selected = category in settings.debugCategories,
                                    onClick = {
                                        viewModel.updateSettings { current ->
                                            val next = current.debugCategories.toMutableSet()
                                            if (category in next) next.remove(category) else next.add(category)
                                            current.copy(debugCategories = next)
                                        }
                                    },
                                    label = { Text(category.name.lowercase()) },
                                )
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpenLogs) {
                        Icon(Icons.Default.Terminal, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Open logs")
                    }
                    OutlinedButton(onClick = viewModel::clearLogs) { Text("Clear logs") }
                }
            }
        }

        item {
            SettingsSection("About", null) {
                Text(
                    "VoiceChat ${BuildConfig.VERSION_NAME} · Qwen realtime",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Single session for text and voice. Audio answers are paired with a " +
                        "live transcript. Barge-in mutes playback instantly.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (settings.apiKey.isBlank()) "API key: missing" else "API key: configured",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    subtitle: String?,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (!subtitle.isNullOrBlank()) {
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun DebouncedTextField(
    initial: String,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    onCommit: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    LaunchedEffect(text, initial) {
        if (text != initial) {
            delay(450)
            onCommit(text)
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else 12,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = visualTransformation,
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
private fun DropdownSetting(
    label: String,
    value: String,
    enabled: Boolean = true,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        androidx.compose.foundation.layout.Box {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    value,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (text, id) ->
                    DropdownMenuItem(
                        text = { Text(text) },
                        onClick = {
                            expanded = false
                            onSelect(id)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SwitchSetting(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun SliderSetting(
    label: String,
    valueText: String,
    value: Float,
    min: Float,
    max: Float,
    step: Float,
    onCommit: (Float) -> Unit,
) {
    var local by remember(value) { mutableFloatStateOf(value) }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(valueText, style = MaterialTheme.typography.labelMedium)
        }
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onCommit(local) },
            valueRange = min..max,
            steps = (((max - min) / step).toInt() - 1).coerceAtLeast(0),
        )
    }
}

private fun formatPrice(value: Double): String =
    if (value <= 0.0) "" else java.math.BigDecimal(value).stripTrailingZeros().toPlainString()
