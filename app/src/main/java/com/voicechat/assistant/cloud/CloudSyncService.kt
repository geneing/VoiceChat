package com.voicechat.assistant.cloud

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.db.AppDatabase
import com.voicechat.assistant.data.prefs.SettingsRepository
import com.voicechat.assistant.sync.DevicePresence
import com.voicechat.assistant.sync.OutboxEntry
import com.voicechat.assistant.sync.OutboxOp
import com.voicechat.assistant.sync.PullReport
import com.voicechat.assistant.sync.SettingsSync
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncEngine
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.SyncRemoteException
import com.voicechat.assistant.sync.SettingsPayload
import com.voicechat.assistant.sync.SkewClock
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/** The signed-in person, as far as the UI needs to know. */
data class SignedInAccount(
    val uid: String,
    val email: String?,
    val displayName: String?,
)

sealed interface SyncRunResult {
    data object Success : SyncRunResult
    data object NotConfigured : SyncRunResult
    data object SignedOut : SyncRunResult
    data object AlreadyRunning : SyncRunResult
    data class Failure(val message: String, val retryable: Boolean) : SyncRunResult
}

/**
 * The one object the UI and the worker talk to.
 *
 * It owns the Firebase handles, but only ever creates them when the build is
 * configured and sign-in is registered ([CloudSyncAvailability]). A signed-out
 * or unconfigured build therefore makes no Firestore call at all — the cycle
 * returns before it builds a remote, and the listeners are never registered.
 *
 * Concurrency: one cycle at a time ([cycleMutex]) and one local application at a
 * time ([applyMutex]). Listener deliveries take only [applyMutex], so a live
 * update is not blocked behind a slow catch-up pull.
 */
class CloudSyncService(
    private val context: Context,
    private val availability: CloudSyncAvailability,
    private val state: CloudStateStore,
    private val outbox: OutboxStore,
    private val databases: Map<ConversationMode, AppDatabase>,
    private val settings: SettingsRepository,
    private val tutorStore: TutorStore,
    private val recorders: Map<ConversationMode, SyncRecorder>,
    private val defaultDeviceName: String,
    private val scope: CoroutineScope,
) {

    private companion object {
        /** How long a tombstone is kept when a device never comes back (see TombstonePolicy). */
        const val TOMBSTONE_PURGE_BATCH = 100
    }

    private val clock = SkewClock()
    private val cycleMutex = Mutex()
    private val applyMutex = Mutex()

    private val _status = MutableStateFlow(availability.status())
    val status: StateFlow<CloudSyncStatus> = _status.asStateFlow()

    private val _account = MutableStateFlow<SignedInAccount?>(null)
    val account: StateFlow<SignedInAccount?> = _account.asStateFlow()

    private val _deviceName = MutableStateFlow("")
    val deviceName: StateFlow<String> = _deviceName.asStateFlow()

    private val _lastSyncAt = MutableStateFlow(0L)
    val lastSyncAt: StateFlow<Long> = _lastSyncAt.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Pending uploads, for the "changes waiting" line in Settings. */
    val pending: Flow<Int> = outbox.pending

    private var authListener: FirebaseAuth.AuthStateListener? = null
    private var listeners = mutableListOf<ListenerRegistration>()
    private var started = false

    private val localSources: CompositeSyncLocalSource by lazy {
        val byMode = ConversationMode.entries.associateWith { mode ->
            RoomSyncLocalSource(
                db = databases.getValue(mode),
                mode = mode,
                onQueueDelete = { key ->
                    // A duplicate that lost the merge is deleted on the server too.
                    val recorder = recorders[mode]
                    if (recorder != null) {
                        val at = recorder.stamp()
                        outbox.enqueue(
                            OutboxEntry(
                                key = key,
                                op = OutboxOp.DELETE,
                                updatedAt = at.updatedAt,
                                updatedBy = at.updatedBy,
                                enqueuedAt = at.updatedAt,
                            ),
                        )
                    }
                },
            )
        }
        CompositeSyncLocalSource(
            byMode = byMode,
            progress = TutorProgressLocalSource(tutorStore),
        )
    }

    val isConfigured: Boolean get() = availability.isConfigured()
    val isSignInReady: Boolean get() = availability.isSignInReady()
    val isSignedIn: Boolean get() = _account.value != null

    // ---- lifecycle ---------------------------------------------------------

    /** Called once from the Application. Safe to call on a build without Firebase. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            val device = state.ensureDevice(defaultDeviceName)
            _deviceName.value = device.deviceName
            _lastSyncAt.value = device.lastSyncAt
            _status.value = availability.status()

            // Offline queue -> schedule a one-shot upload as soon as something is
            // waiting. The collector runs for the life of the process.
            launch {
                outbox.pending.collect { count ->
                    if (count > 0 && isSignInReady && isSignedIn) {
                        SyncWorker.enqueueOneShot(context)
                    }
                }
            }

            if (!availability.isSignInReady()) {
                AppLog.info(LogCategory.SYNC, "Cloud sync off", availability.status().message)
                return@launch
            }
            val auth = authOrNull() ?: return@launch
            val listener = FirebaseAuth.AuthStateListener { current ->
                scope.launch { onAuthState(current.currentUser) }
            }
            authListener = listener
            auth.addAuthStateListener(listener)
            onAuthState(auth.currentUser)
            SyncWorker.schedulePeriodic(context)
        }
    }

    fun onAppStart() {
        scope.launch {
            val device = state.snapshot()
            if (SyncScheduling.shouldSyncOnStart(isSignInReady, isSignedIn)) {
                syncNow(SyncTrigger.START)
            } else {
                AppLog.debug(
                    LogCategory.SYNC,
                    "Start sync skipped",
                    "configured=${isSignInReady} signedIn=$isSignedIn last=${device.lastSyncAt}",
                )
            }
        }
    }

    fun onForeground() {
        scope.launch {
            if (SyncScheduling.shouldSyncOnForeground(
                    configured = isSignInReady,
                    signedIn = isSignedIn,
                    lastSyncAt = _lastSyncAt.value,
                    now = System.currentTimeMillis(),
                    inFlight = _busy.value,
                )
            ) {
                syncNow(SyncTrigger.FOREGROUND)
            }
        }
    }

    fun onNetworkAvailable() {
        scope.launch {
            if (SyncScheduling.shouldSyncOnNetwork(isSignInReady, isSignedIn, _busy.value)) {
                syncNow(SyncTrigger.NETWORK)
            }
        }
    }

    // ---- sign-in -----------------------------------------------------------

    suspend fun signIn(activity: android.app.Activity): String? {
        if (!availability.isSignInReady()) {
            return availability.status().message ?: CloudSyncMessages.NOT_CONFIGURED
        }
        val result = GoogleSignIn(activity).signIn()
        when (result) {
            is SignInResult.Failed -> return result.message
            SignInResult.Cancelled -> return "Sign-in cancelled."
            is SignInResult.Success -> Unit
        }
        val auth = authOrNull() ?: return CloudSyncMessages.NOT_CONFIGURED
        return try {
            val credential = GoogleAuthProvider.getCredential(result.idToken, null)
            val user = auth.signInWithCredential(credential).await()
            onAuthState(user.user)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: FirebaseAuthException) {
            AppLog.warn(LogCategory.SYNC, "Google sign-in failed", error.errorCode)
            CloudSyncMessages.forSignInError(null)
        } catch (error: Exception) {
            AppLog.warn(LogCategory.SYNC, "Google sign-in failed", error.javaClass.simpleName)
            CloudSyncMessages.forSignInError(null)
        }
    }

    suspend fun signOut() {
        runCatching { authOrNull()?.signOut() }
        stopListeners()
        _account.value = null
        _status.value = availability.status()
        // The queue belongs to the account: never upload one person's changes into
        // another's, and never leave a stale change to be attributed later. The
        // rows themselves stay, so the app looks exactly as it did.
        outbox.clear()
        state.clearCursors()
        _lastSyncAt.value = 0L
        SyncWorker.cancel(context)
        AppLog.info(LogCategory.SYNC, "Signed out of cloud sync")
    }

    suspend fun renameDevice(name: String) {
        state.setDeviceName(name)
        _deviceName.value = state.snapshot().deviceName
        val uid = _account.value?.uid ?: return
        val remote = remoteOrNull(uid) ?: return
        runCatching { remote.touchDevice(state.snapshot().deviceId, _deviceName.value, System.currentTimeMillis()) }
    }

    // ---- the cycle ---------------------------------------------------------

    suspend fun syncNow(trigger: SyncTrigger = SyncTrigger.MANUAL): SyncRunResult {
        if (!availability.isSignInReady()) return SyncRunResult.NotConfigured
        val uid = _account.value?.uid ?: authOrNull()?.currentUser?.uid ?: return SyncRunResult.SignedOut
        if (!cycleMutex.tryLock()) return SyncRunResult.AlreadyRunning
        _busy.value = true
        _status.value = _status.value.copy(state = CloudSyncState.SYNCING)
        return try {
            runCycle(uid)
            val at = System.currentTimeMillis()
            state.setLastSync(at)
            _lastSyncAt.value = at
            _status.value = readyStatus(at)
            AppLog.info(
                LogCategory.SYNC,
                "Sync finished",
                "trigger=$trigger pending=${outbox.pendingCount()}",
            )
            SyncRunResult.Success
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncRemoteException) {
            fail(error.message ?: "sync failed", error.retryable)
        } catch (error: com.google.firebase.firestore.FirebaseFirestoreException) {
            // Permission denied and a stale token cannot be fixed by retrying.
            val failure = CloudSyncMessages.forFirestoreCode(error.code.name, error.message)
            _status.value = _status.value.copy(state = CloudSyncState.ERROR, message = failure.message)
            AppLog.warn(LogCategory.SYNC, "Sync failed", "${error.code.name} retryable=${failure.retryable}")
            SyncRunResult.Failure(failure.message, failure.retryable)
        } catch (error: Exception) {
            fail(error.message ?: error.javaClass.simpleName, retryable = true)
        } finally {
            cycleMutex.unlock()
            _busy.value = false
        }
    }

    private fun fail(detail: String, retryable: Boolean): SyncRunResult.Failure {
        val message = CloudSyncMessages.forSyncError(detail)
        _status.value = _status.value.copy(state = CloudSyncState.ERROR, message = message)
        AppLog.warn(LogCategory.SYNC, "Sync failed", "$detail retryable=$retryable")
        return SyncRunResult.Failure(message, retryable)
    }

    private fun readyStatus(lastSyncAt: Long = _lastSyncAt.value): CloudSyncStatus = CloudSyncStatus(
        state = CloudSyncState.READY,
        accountEmail = _account.value?.email,
        deviceName = _deviceName.value,
        lastSyncAt = lastSyncAt,
    )

    private suspend fun runCycle(uid: String) {
        val remote = remoteOrNull(uid)
            ?: throw SyncRemoteException("Firebase is not available", retryable = false)
        val engine = SyncEngine(remote, localSources, outbox, clock)
        val device = state.ensureDevice(defaultDeviceName)
        remote.touchDevice(device.deviceId, device.deviceName, System.currentTimeMillis())

        pullSettings(remote)

        val plan = SyncPlan.cycle()
        val watermarks = state.snapshot().watermarks.toMutableMap()

        val progress = engine.pull(
            SyncCollection.TUTOR_PROGRESS,
            ConversationMode.SPANISH_TUTOR,
            since = watermarks[CloudStateCodec.watermarkKey(
                SyncCollection.TUTOR_PROGRESS,
                ConversationMode.SPANISH_TUTOR,
            )] ?: 0L,
        )
        recordWatermark(watermarks, progress)

        plan.targets.forEach { target ->
            val report = applyMutex.withLock {
                engine.pull(
                    target.collection,
                    target.mode,
                    since = watermarks[CloudStateCodec.watermarkKey(target.collection, target.mode)] ?: 0L,
                )
            }
            recordWatermark(watermarks, report)
        }

        state.setWatermarks(watermarks)

        // Push after pulling, so a change made here is compared with what is
        // actually on the server (the write transaction re-checks anyway).
        val flush = engine.flush()
        if (flush.failed > 0) {
            throw SyncRemoteException(flush.lastError ?: "upload failed", retryable = true)
        }

        purgeTombstones(engine, remote)
    }

    private suspend fun pullSettings(remote: FirestoreSyncRemote) {
        val payload = remote.readSettings() ?: return
        applyRemoteSettings(payload)
    }

    private suspend fun applyRemoteSettings(payload: SettingsPayload) {
        val local = settings.current()
        val localStamps = state.snapshot().settingsStamps
        val pendingFields = outbox.snapshot()
            .filter { it.key.collection == SyncCollection.SETTINGS }
            .mapNotNull { it.key.field }
            .toSet()
        val merged = SettingsSync.merge(local, localStamps, payload, pendingFields)
        if (merged.accepted.isEmpty()) return
        settings.applyRemote { merged.settings }
        val applied = merged.accepted.mapNotNull { wire ->
            payload.fields[wire]?.let { value -> wire to value }
        }.toMap()
        recorders[ConversationMode.ASSISTANT]?.settingsApplied(applied)
        AppLog.info(LogCategory.SYNC, "Applied ${applied.size} setting(s) from the account")
    }

    private fun recordWatermark(watermarks: MutableMap<String, Long>, report: PullReport) {
        val next = report.nextWatermark ?: return
        val key = CloudStateCodec.watermarkKey(report.collection, report.mode)
        val current = watermarks[key] ?: 0L
        if (next > current) watermarks[key] = next
    }

    private suspend fun purgeTombstones(engine: SyncEngine, remote: FirestoreSyncRemote) {
        val devices: List<DevicePresence> = runCatching { remote.devices() }.getOrDefault(emptyList())
        SyncPlan.recordCollections.forEach { collection ->
            ConversationMode.entries.forEach { mode ->
                runCatching {
                    engine.purgeTombstones(collection, mode, devices, TOMBSTONE_PURGE_BATCH)
                }.onFailure { error ->
                    AppLog.warn(LogCategory.SYNC, "Tombstone purge skipped", error.message)
                }
            }
        }
    }

    // ---- listeners ---------------------------------------------------------

    private suspend fun onAuthState(user: FirebaseUser?) {
        if (user == null) {
            stopListeners()
            _account.value = null
            _status.value = availability.status()
            return
        }
        val account = SignedInAccount(user.uid, user.email, user.displayName)
        val changed = _account.value?.uid != account.uid
        _account.value = account
        _status.value = readyStatus()
        if (changed) {
            startListeners(account.uid)
        }
        syncNow(SyncTrigger.START)
    }

    private fun startListeners(uid: String) {
        stopListeners()
        val remote = remoteOrNull(uid) ?: return
        val targets = SyncPlan.recordCollections.flatMap { collection ->
            ConversationMode.entries.map { mode -> collection to mode }
        }
        targets.forEach { (collection, mode) ->
            listeners += remote.listen(
                collection = collection,
                mode = mode,
                onChange = { records -> scope.launch { applyRemoteRecords(records) } },
                onError = { detail ->
                    AppLog.warn(LogCategory.SYNC, "Listener failed", detail)
                },
            )
        }
        listeners += remote.listen(
            collection = SyncCollection.TUTOR_PROGRESS,
            mode = ConversationMode.SPANISH_TUTOR,
            onChange = { records -> scope.launch { applyRemoteRecords(records) } },
            onError = { detail -> AppLog.warn(LogCategory.SYNC, "Progress listener failed", detail) },
        )
        listeners += remote.listen(
            collection = SyncCollection.SETTINGS,
            mode = null,
            onChange = { records ->
                val payload = records.firstOrNull()?.let { record ->
                    SyncMapper.decode<SettingsPayload>(record.payload)
                }
                if (payload != null) {
                    scope.launch {
                        applyMutex.withLock { applyRemoteSettings(payload) }
                    }
                }
            },
            onError = { detail -> AppLog.warn(LogCategory.SYNC, "Settings listener failed", detail) },
        )
        AppLog.info(LogCategory.SYNC, "Listening for account changes", "${listeners.size} listeners")
    }

    private suspend fun applyRemoteRecords(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        applyMutex.withLock {
            val remote = remoteOrNull(_account.value?.uid ?: return@withLock) ?: return@withLock
            val engine = SyncEngine(remote, localSources, outbox, clock)
            engine.apply(records)
        }
    }

    private fun stopListeners() {
        listeners.forEach { runCatching { it.remove() } }
        listeners = mutableListOf()
    }

    // ---- Firebase handles --------------------------------------------------

    private fun authOrNull(): FirebaseAuth? =
        if (!availability.isSignInReady()) null else runCatching { FirebaseAuth.getInstance() }.getOrNull()

    private fun remoteOrNull(uid: String): FirestoreSyncRemote? {
        if (!availability.isSignInReady()) return null
        return runCatching { FirestoreSyncRemote(FirebaseFirestore.getInstance(), uid) }.getOrNull()
    }
}

/** Why a cycle started; only used for logging and the scheduling policy. */
enum class SyncTrigger { START, FOREGROUND, NETWORK, MANUAL, WORKER }
