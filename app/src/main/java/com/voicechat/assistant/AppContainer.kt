package com.voicechat.assistant

import android.content.Context
import android.os.Build
import com.voicechat.assistant.cloud.CloudStateStore
import com.voicechat.assistant.cloud.CloudSyncAvailability
import com.voicechat.assistant.cloud.CloudSyncService
import com.voicechat.assistant.cloud.OutboxStore
import com.voicechat.assistant.cloud.SyncRecorder
import com.voicechat.assistant.core.IssueReportStore
import com.voicechat.assistant.data.attachments.AttachmentManager
import com.voicechat.assistant.data.db.AppDatabase
import com.voicechat.assistant.data.prefs.SettingsRepository
import com.voicechat.assistant.data.repo.ChatRepository
import com.voicechat.assistant.memory.MemoryStore
import com.voicechat.assistant.realtime.RealtimeTransport
import com.voicechat.assistant.realtime.aoq.AoqTransport
import com.voicechat.assistant.realtime.handoff.ReasoningClient
import com.voicechat.assistant.realtime.tools.ToolRegistry
import com.voicechat.assistant.realtime.webrtc.WebRtcTransport
import com.voicechat.assistant.realtime.ws.WebSocketTransport
import com.voicechat.assistant.data.model.TransportKind
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Manual dependency container. One instance per process. */
class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    /** Long-lived scope for work that must outlive a screen (sync listeners, workers). */
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: AppDatabase by lazy { AppDatabase.build(appContext) }

    // Separate database instances also isolate every DAO query, deletion and memory tool.
    val tutorDatabase: AppDatabase by lazy { AppDatabase.build(appContext, "spanish-tutor.db") }

    val settings: SettingsRepository by lazy { SettingsRepository(appContext) }

    // ---- Cloud sync --------------------------------------------------------

    /** Whether this build can sync at all; answers without initialising Firebase. */
    val cloudSyncAvailability: CloudSyncAvailability by lazy { CloudSyncAvailability() }

    /** Device identity, cursors and per-field settings clocks. */
    val cloudState: CloudStateStore by lazy { CloudStateStore(appContext) }

    /** The durable upload queue, in the assistant database (it is account-level). */
    val outbox: OutboxStore by lazy { OutboxStore(database.syncOutboxDao()) }

    /**
     * One clock for the whole sync layer: the offset learned from a pull must
     * apply to the next local edit, which is only true when the recorders and the
     * service share the instance.
     */
    private val syncClock = com.voicechat.assistant.sync.SkewClock()

    val assistantRecorder: SyncRecorder by lazy {
        SyncRecorder(
            outbox = outbox,
            state = cloudState,
            mode = ConversationMode.ASSISTANT,
            clock = syncClock,
            defaultDeviceName = ::deviceModelName,
        )
    }

    val tutorRecorder: SyncRecorder by lazy {
        SyncRecorder(
            outbox = outbox,
            state = cloudState,
            mode = ConversationMode.SPANISH_TUTOR,
            clock = syncClock,
            defaultDeviceName = ::deviceModelName,
        )
    }

    val cloudSync: CloudSyncService by lazy {
        CloudSyncService(
            context = appContext,
            availability = cloudSyncAvailability,
            state = cloudState,
            outbox = outbox,
            databases = mapOf(
                ConversationMode.ASSISTANT to database,
                ConversationMode.SPANISH_TUTOR to tutorDatabase,
            ),
            settings = settings,
            tutorStore = tutorProgress,
            recorders = mapOf(
                ConversationMode.ASSISTANT to assistantRecorder,
                ConversationMode.SPANISH_TUTOR to tutorRecorder,
            ),
            defaultDeviceName = deviceModelName(),
            scope = syncScope,
            clock = syncClock,
        )
    }

    private fun deviceModelName(): String =
        Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android device"

    init {
        // The settings repository owns the DataStore the sync layer stamps; attach
        // the writer once so an edit is queued without the repository knowing what
        // Firestore is.
        settings.attachSync(assistantRecorder)
    }

    val chats: ChatRepository by lazy {
        ChatRepository(database, sync = assistantRecorder)
    }

    val attachments: AttachmentManager by lazy { AttachmentManager(appContext) }

    internal val issueReports: IssueReportStore by lazy { IssueReportStore(appContext) }

    /** Facts the assistant remembers between chats, stored in the same database. */
    val memory: MemoryStore by lazy {
        MemoryStore(database.memoryDao(), sync = assistantRecorder)
    }

    val tutorProgress: TutorStore by lazy { TutorStore(appContext, tutorRecorder) }

    val tutorMemory: MemoryStore by lazy {
        MemoryStore(tutorDatabase.memoryDao(), sync = tutorRecorder)
    }

    val tutorChats: ChatRepository by lazy {
        ChatRepository(
            db = tutorDatabase,
            onMessageSaved = { message ->
                try {
                    tutorProgress.record(message)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    com.voicechat.assistant.core.AppLog.warn(
                        com.voicechat.assistant.core.LogCategory.MEMORY,
                        "Could not retain tutor dialog",
                        error.message,
                    )
                }
            },
            sync = tutorRecorder,
        )
    }

    private val apiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .writeTimeout(40, TimeUnit.SECONDS)
            .build()
    }

    private val realtimeClient: OkHttpClient by lazy {
        apiClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            // Keep-alive heartbeat: a WebSocket ping every 10 s stops NAT/proxy
            // idle reaping and makes OkHttp fail a dead link within ~20 s, which
            // is what triggers RealtimeSession's automatic recovery.
            .pingInterval(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val tools: ToolRegistry by lazy {
        ToolRegistry(appContext, apiClient, memory = memory, tutorMemory = tutorMemory, tutorProgress = tutorProgress)
    }

    /** Higher-reasoning text model consulted for hard turns. */
    val reasoner: ReasoningClient by lazy { ReasoningClient(apiClient) }

    val tutorLearning by lazy { com.voicechat.assistant.tutor.TutorLearning(reasoner, tutorProgress) }

    fun createTransport(kind: TransportKind, scope: CoroutineScope): RealtimeTransport = when (kind) {
        TransportKind.WEBSOCKET -> WebSocketTransport(realtimeClient, appContext)
        TransportKind.WEBRTC -> WebRtcTransport(appContext, apiClient)
        TransportKind.AOQ -> AoqTransport(appContext, apiClient)
    }
}
