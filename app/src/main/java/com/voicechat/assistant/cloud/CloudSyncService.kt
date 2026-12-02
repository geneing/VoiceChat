package com.voicechat.assistant.cloud

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.db.AppDatabase
import com.voicechat.assistant.data.prefs.SettingsRepository
import com.voicechat.assistant.sync.DevicePresence
import com.voicechat.assistant.sync.PullReport
import com.voicechat.assistant.sync.SettingsPayload
import com.voicechat.assistant.sync.SettingsSync
import com.voicechat.assistant.sync.SkewClock
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncEngine
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncMapper
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.SyncRemoteException
import com.voicechat.assistant.sync.SyncRemoteFailure
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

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

    /** A different account is signed in and the upload of the local library waits for the user. */
    data object AwaitingConfirmation : SyncRunResult
    data class Failure(val message: String, val retryable: Boolean) : SyncRunResult
}

/**
 * The one object the UI and the worker talk to.
 *
 * It owns the Firebase handles, but only ever creates them when the build is
 * configured and sign-in is registered ([CloudSyncAvailability]). A signed-out
 * or unconfigured build therefore makes no Firestore call at all — the cycle
 * returns before it builds a remote, the listeners are never registered, and the
 * recorders' gate keeps the outbox empty.
 *
 * Every cycle runs on [Dispatchers.IO]; the UI only collects state.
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
    private val clock: SkewClock = SkewClock(),
) {

    private companion object {
        /** How many tombstones one purge batch may look at. */
        const val TOMBSTONE_PURGE_BATCH = 100


    }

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

    /**
     * Set when a different account than the last one this device used is signed
     * in: the local library is not uploaded until the user confirms which account
     * receives it.
     */
    private val _pendingAccount = MutableStateFlow<SignedInAccount?>(null)
    val pendingAccount: StateFlow<SignedInAccount?> = _pendingAccount.asStateFlow()

    /** Pending uploads, for the "changes waiting" line in Settings. */
    val pending: Flow<Int> = outbox.pending

    private var authListener: FirebaseAuth.AuthStateListener? = null
    private var listeners = mutableListOf<ListenerRegistration>()
    private var started = false

    private val localByMode: Map<ConversationMode, RoomSyncLocalSource> by lazy {
        ConversationMode.entries.associateWith { mode ->
            RoomSyncLocalSource(
                db = databases.getValue(mode),
                mode = mode,
                onQueueDelete = { key ->
                    // A duplicate that lost the merge is deleted on the server too.
                    val recorder = recorders[mode]
                    if (recorder != null && recorder.enabled) {
                        val at = recorder.stamp()
                        outbox.enqueue(
                            com.voicechat.assistant.sync.OutboxEntry(
                                key = key,
                                op = com.voicechat.assistant.sync.OutboxOp.DELETE,
                                updatedAt = at.updatedAt,
                                updatedBy = at.updatedBy,
                                enqueuedAt = at.updatedAt,
                            ),
                        )
                    }
                },
            )
        }
    }

    private val localSources: CompositeSyncLocalSource by lazy {
        CompositeSyncLocalSource(
            byMode = localByMode,
            progress = TutorProgressLocalSource(tutorStore),
        )
    }

    val isConfigured: Boolean get() = availability.isConfigured()
    val isSignInReady: Boolean get() = availability.isSignInReady()
    val isSignedIn: Boolean get() = _account.value != null

    /** Entries still queued, used by the worker to ask for another attempt. */
    suspend fun pendingCount(): Int = outbox.pendingCount()

    /**
     * The signed-in state a worker should trust: the auth listener can be a beat
     * behind a cold start, and a worker that only read [isSignedIn] would report
     * "signed out" (success) instead of retrying a failed first sync.
     */
    val isSignedInNow: Boolean
        get() = AccountPresence.isSignedIn(_account.value?.uid, authOrNull()?.currentUser?.uid)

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
            updateRecorderGate()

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
            if (SyncScheduling.shouldSyncOnStart(isSignInReady, isSignedIn)) {
                syncNow(SyncTrigger.START)
            } else {
                AppLog.debug(
                    LogCategory.SYNC,
                    "Start sync skipped",
                    "configured=$isSignInReady signedIn=$isSignedIn",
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
        } catch (error: com.google.firebase.auth.FirebaseAuthException) {
            AppLog.warn(LogCategory.SYNC, "Google sign-in failed", error.errorCode)
            CloudSyncMessages.forSignInError(null)
        } catch (error: Exception) {
            AppLog.warn(LogCategory.SYNC, "Google sign-in failed", error.javaClass.simpleName)
            CloudSyncMessages.forSignInError(null)
        }
    }

    /**
     * Sign-out as a whole, not one field at a time:
     *
     * - the running cycle is awaited, so nothing writes state underneath it;
     * - the workers are cancelled and the recorder gate closes first, so no new
     *   change is queued while the queue is being discarded;
     * - the queue is **drained** (not just cleared) and the seed cursors are
     *   rewound past exactly the rows it held, because a first seed is flushed 200
     *   per cycle: clearing the tail while the cursors sat past it would lose those
     *   rows for good;
     * - the account's server state (watermarks, last sync) is forgotten, while
     *   everything that describes this device (id, name, per-field settings stamps)
     *   is kept.
     *
     * Signing in again re-walks only the unflushed tail and re-pulls the account
     * (the watermarks are gone), which is idempotent.
     */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        cycleMutex.withLock {
            val uid = _account.value?.uid
            SyncWorker.cancel(context)
            // Close the gate before draining so a late repository write cannot slip
            // into the queue after it is emptied.
            _account.value = null
            _pendingAccount.value = null
            updateRecorderGate()
            runCatching { authOrNull()?.signOut() }
            stopListeners()
            _status.value = availability.status()
            // Cursors first, queue second: a kill between the two must leave the
            // queue intact with the cursors in front of it (re-walked on the next
            // sign-in), never an empty queue with the cursors at the end.
            val discarded = if (uid != null) {
                SignOut.discardQueue(
                    cursors = state.seedCursors(uid),
                    snapshot = { outbox.snapshot() },
                    drain = { outbox.drain() },
                    persist = { cursors -> state.applySignOut(uid, cursors) },
                )
            } else {
                // No account was signed in (defensive; the UI cannot reach sign-out
                // without one), so there is no uid to rewind: the queue is dropped
                // as-is. Nothing points at those rows either, so this path is only
                // safe because the recorder gate refused to queue without an account.
                outbox.clear()
                null
            }
            _lastSyncAt.value = 0L
            AppLog.info(
                LogCategory.SYNC,
                "Signed out of cloud sync",
                "cursors=${discarded?.positions?.size ?: 0}",
            )
        }
    }

    suspend fun renameDevice(name: String) = withContext(Dispatchers.IO) {
        state.setDeviceName(name)
        _deviceName.value = state.snapshot().deviceName
        val uid = _account.value?.uid ?: return@withContext
        val remote = remoteOrNull(uid) ?: return@withContext
        try {
            remote.touchDevice(
                deviceId = state.snapshot().deviceId,
                deviceName = _deviceName.value,
                email = _account.value?.email,
                displayName = _account.value?.displayName,
                now = clock.now(),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncRemoteException) {
            AppLog.warn(LogCategory.SYNC, "Could not rename the device on the account", error.message)
        }
    }

    // ---- the cycle ---------------------------------------------------------

    suspend fun syncNow(trigger: SyncTrigger = SyncTrigger.MANUAL): SyncRunResult =
        withContext(Dispatchers.IO) {
            if (!availability.isSignInReady()) return@withContext SyncRunResult.NotConfigured
            if (_pendingAccount.value != null) return@withContext SyncRunResult.AwaitingConfirmation
            val uid = _account.value?.uid
                ?: authOrNull()?.currentUser?.uid
                ?: return@withContext SyncRunResult.SignedOut
            if (!cycleMutex.tryLock()) return@withContext SyncRunResult.AlreadyRunning
            _busy.value = true
            _status.value = _status.value.copy(state = CloudSyncState.SYNCING)
            try {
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
                // Nothing is scheduled from inside the cycle: an enqueue with
                // ExistingWorkPolicy.KEEP is a no-op while this very worker runs, so
                // the worker itself asks for another attempt when entries remain
                // (see SyncWorker).
                SyncRunResult.Success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SyncRemoteException) {
                when (error.failure) {
                    SyncRemoteFailure.ACCOUNT_DENIED -> {
                        // Permission denied or a stale token: actionable text, no retry.
                        val mapped = CloudSyncMessages.forFirestoreCode(error.code, error.message)
                        _status.value = _status.value.copy(
                            state = CloudSyncState.ERROR,
                            message = mapped.message,
                        )
                        AppLog.warn(
                            LogCategory.SYNC,
                            "Sync refused by the account",
                            "${error.code} ${error.message}",
                        )
                        SyncRunResult.Failure(mapped.message, mapped.retryable)
                    }
                    SyncRemoteFailure.MISCONFIGURED ->
                        SyncRunResult.Failure(CloudSyncMessages.NOT_CONFIGURED, retryable = false)
                            .also { _status.value = _status.value.copy(state = CloudSyncState.ERROR, message = CloudSyncMessages.NOT_CONFIGURED) }
                    else -> fail(error.message ?: "sync failed", retryable = true)
                }
            } catch (error: com.google.firebase.firestore.FirebaseFirestoreException) {
                // Defensive: the adapter translates these, but the cycle also
                // touches the SDK directly through the listeners' registration.
                val failure = CloudSyncMessages.forFirestoreCode(error.code.name, error.message)
                _status.value = _status.value.copy(state = CloudSyncState.ERROR, message = failure.message)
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
            ?: throw SyncRemoteException("Firebase is not available", SyncRemoteFailure.MISCONFIGURED)
        val engine = SyncEngine(remote, localSources, outbox, clock)
        val device = state.ensureDevice(defaultDeviceName)
        remote.touchDevice(
            deviceId = device.deviceId,
            deviceName = device.deviceName,
            email = _account.value?.email,
            displayName = _account.value?.displayName,
            now = clock.now(),
        )

        pullSettings(remote)

        val plan = SyncPlan.cycle()
        val watermarks = state.snapshot().watermarks.toMutableMap()
        val reports = mutableListOf<PullReport>()

        val progress = applyMutex.withLock {
            engine.pull(
                SyncCollection.TUTOR_PROGRESS,
                ConversationMode.SPANISH_TUTOR,
                since = watermarks[CloudStateCodec.watermarkKey(
                    SyncCollection.TUTOR_PROGRESS,
                    ConversationMode.SPANISH_TUTOR,
                )] ?: 0L,
            )
        }
        reports += progress
        recordWatermark(watermarks, progress)

        plan.targets.forEach { target ->
            val report = applyMutex.withLock {
                engine.pull(
                    target.collection,
                    target.mode,
                    since = watermarks[CloudStateCodec.watermarkKey(target.collection, target.mode)] ?: 0L,
                )
            }
            reports += report
            recordWatermark(watermarks, report)
        }

        state.setWatermarks(watermarks)
        // Counts what a pull kept and superseded, so a conflict is visible in the
        // log instead of being silently lost.
        AppLog.debug(LogCategory.SYNC, "Pull report", SyncReport.summary(reports))

        // Everything this device had before sign-in (and everything written while
        // signed out) goes into the outbox once, before the first flush.
        seed(uid, remote)

        // Push after pulling, so a change made here is compared with what is
        // actually on the server (the write transaction re-checks anyway).
        val flush = engine.flush()
        if (flush.skipped > 0) {
            AppLog.warn(
                LogCategory.SYNC,
                "Skipped ${flush.skipped} document(s) the server refused",
                flush.lastError,
            )
        }
        if (flush.failed > 0) {
            if (flush.denied) {
                // The account may not write at all: surface it, do not report success.
                throw SyncRemoteException(
                    flush.lastError ?: "the account may not write",
                    SyncRemoteFailure.ACCOUNT_DENIED,
                    code = flush.failureCode,
                )
            }
            throw SyncRemoteException(
                flush.lastError ?: "upload failed",
                SyncRemoteFailure.TRANSIENT,
                code = flush.failureCode,
            )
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
        // Only the accepted fields are written, inside the repository's edit.
        val values = merged.accepted.mapNotNull { wire ->
            payload.fields[wire]?.let { value -> wire to value.v }
        }.toMap()
        settings.applyRemoteFields(values)
        val applied = merged.accepted.mapNotNull { wire ->
            payload.fields[wire]?.let { value -> wire to value }
        }.toMap()
        recorders[ConversationMode.ASSISTANT]?.settingsApplied(applied)
        AppLog.info(LogCategory.SYNC, "Applied ${applied.size} setting(s) from the account")
    }

    /**
     * The seed step: upload this device's existing library, and whatever it wrote
     * while signed out.
     *
     * `SyncSeeder` pages forward with a `(updatedAt, id)` cursor, refuses to run
     * when the queue gate is closed (a worker that beats the auth listener), and
     * stops when the outbox is full. The cursor only ever moves to the last row the
     * queue accepted, so a refused tail is resumed by the next cycle instead of
     * being left behind the cursor forever.
     */
    private suspend fun seed(uid: String, remote: FirestoreSyncRemote) {
        val cursors = state.seedCursors(uid)
        val seeder = SyncSeeder(
            gateOpen = { recorders.values.any { it.enabled } },
            page = { mode, collection, at, limit ->
                localByMode[mode]?.page(collection, mode, at, limit).orEmpty()
            },
            enqueue = { mode, record ->
                val recorder = recorders[mode] ?: return@SyncSeeder SyncSeeder.SeedEnqueue.GATE_CLOSED
                val stamped = if (record.updatedBy.isBlank()) {
                    val stamp = recorder.stamp()
                    record.copy(stamp = record.stamp.copy(updatedBy = stamp.updatedBy))
                } else {
                    record
                }
                recorder.seed(stamped)
            },
        )
        val rows = seeder.seed(cursors)
        if (!rows.advanced) {
            AppLog.info(LogCategory.SYNC, "Seed skipped: the upload queue is closed")
            return
        }
        var queued = rows.queued
        var positions = rows.cursors

        if (rows.stoppedByFullQueue) {
            AppLog.warn(
                LogCategory.SYNC,
                "Seed stopped: the outbox is full",
                "queued=$queued",
            )
        } else {
            tutorStore.syncRecord()?.let { record ->
                val tutorCursor = positions.get(
                    ConversationMode.SPANISH_TUTOR,
                    SyncCollection.TUTOR_PROGRESS,
                )
                if (record.updatedAt > tutorCursor.updatedAt) {
                    val recorder = recorders[ConversationMode.SPANISH_TUTOR]
                    val stamp = recorder?.stamp()
                    if (recorder != null && stamp != null) {
                        val seeded = if (record.updatedBy.isBlank()) {
                            record.copy(stamp = record.stamp.copy(updatedBy = stamp.updatedBy))
                        } else {
                            record
                        }
                        when (recorder.seed(seeded)) {
                            SyncSeeder.SeedEnqueue.QUEUED -> {
                                positions = positions.with(
                                    ConversationMode.SPANISH_TUTOR,
                                    SyncCollection.TUTOR_PROGRESS,
                                    SeedCursor(record.updatedAt, record.key.recordId),
                                )
                                queued++
                            }
                            SyncSeeder.SeedEnqueue.QUEUE_FULL -> AppLog.warn(
                                LogCategory.SYNC,
                                "Seed stopped: the outbox is full (tutor record not queued)",
                            )
                            SyncSeeder.SeedEnqueue.GATE_CLOSED -> {
                                AppLog.info(LogCategory.SYNC, "Seed abandoned: signed out")
                                return
                            }
                        }
                    }
                }
            }

            val accountFields = runCatchingSettings { remote.readSettings()?.fields?.keys.orEmpty() }
            val recorder = recorders[ConversationMode.ASSISTANT]
            if (recorder != null && accountFields != null) {
                val stamp = recorder.stamp()
                val settingsCursor = positions.get(null, SyncCollection.SETTINGS)
                val toQueue = SyncSeed.settingsToQueue(
                    localSnapshot = SettingsSync.snapshot(settings.current()),
                    stamps = state.snapshot().settingsStamps,
                    accountFields = accountFields,
                    cursor = settingsCursor.updatedAt,
                )
                var queuedFields = 0
                var settingsFull = false
                for ((wire, value) in toQueue) {
                    when (recorder.seedSetting(wire, value, stamp)) {
                        SyncSeeder.SeedEnqueue.QUEUED -> queuedFields++
                        SyncSeeder.SeedEnqueue.QUEUE_FULL -> {
                            settingsFull = true
                            break
                        }
                        SyncSeeder.SeedEnqueue.GATE_CLOSED -> {
                            AppLog.info(LogCategory.SYNC, "Seed abandoned: signed out")
                            return
                        }
                    }
                }
                if (queuedFields > 0) {
                    // The position is the stamp those fields were written with, so
                    // they are not queued again next cycle. A field the account still
                    // lacks is re-queued by SyncSeed.settingsToQueue until the server
                    // has it — harmless, and it keeps the values in step.
                    positions = positions.with(
                        null,
                        SyncCollection.SETTINGS,
                        SeedCursor(stamp.updatedAt, ""),
                    )
                    queued += queuedFields
                }
                if (settingsFull) {
                    AppLog.warn(LogCategory.SYNC, "Seed stopped: the outbox is full (settings)")
                }
            }
        }

        // Each collection carries its own cursor; a row the queue refused stays in
        // front of the collection's cursor.
        state.markSeeded(uid, positions)
        if (queued > 0) {
            AppLog.info(
                LogCategory.SYNC,
                "Seeded $queued local change(s) for this account",
                "positions=${positions.positions.size}",
            )
        }
    }

    private fun recordWatermark(watermarks: MutableMap<String, Long>, report: PullReport) {
        val next = report.nextWatermark ?: return
        val key = CloudStateCodec.watermarkKey(report.collection, report.mode)
        val current = watermarks[key] ?: 0L
        if (next > current) watermarks[key] = next
    }

    /**
     * Only purges when the account's device list was actually read: an empty list
     * is a single-device account, but an unreadable list may be hiding a device
     * that would re-upload a deleted row. The 90-day backstop in
     * [com.voicechat.assistant.sync.TombstonePolicy] still applies.
     */
    private suspend fun purgeTombstones(engine: SyncEngine, remote: FirestoreSyncRemote) {
        val devices: List<DevicePresence>? = try {
            remote.devices()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncRemoteException) {
            AppLog.warn(LogCategory.SYNC, "Device list unreadable; skipping the tombstone purge", error.message)
            null
        }
        if (devices == null) {
            AppLog.debug(LogCategory.SYNC, "Tombstone purge skipped", "no device list")
            return
        }
        SyncPlan.recordCollections.forEach { collection ->
            ConversationMode.entries.forEach { mode ->
                try {
                    engine.purgeTombstones(collection, mode, devices, TOMBSTONE_PURGE_BATCH)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: SyncRemoteException) {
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
            _pendingAccount.value = null
            updateRecorderGate()
            _status.value = availability.status()
            return
        }
        val account = SignedInAccount(user.uid, user.email, user.displayName)
        val changed = _account.value?.uid != account.uid
        _account.value = account
        updateRecorderGate()
        val lastUid = state.lastUid()
        if (lastUid.isBlank()) {
            // The first account this device ever uses: nothing to leak, seed it.
            state.setLastUid(account.uid)
        }
        if (AccountSwitch.needsConfirmation(lastUid, account.uid)) {
            // Uploading this device's library into a different account must be the
            // user's decision, not a side effect of signing in.
            //
            // Anything still queued belongs to the previous account (a sign-out that
            // was killed between rewinding the cursors and draining the queue leaves
            // it behind). It must never be uploaded into this one, and clearing it
            // must rewind the previous account's cursors first: the killed drain
            // never got to do that, so without this rewind those rows are lost with
            // nothing pointing at them. The rewound cursors bring them back if the
            // previous account signs in again.
            SignOut.discardPreviousResidue(
                previousUid = lastUid,
                cursors = if (lastUid.isBlank()) SeedCursors.EMPTY else state.seedCursors(lastUid),
                snapshot = { outbox.snapshot() },
                persist = { cursors -> state.applySignOut(lastUid, cursors) },
                clear = { outbox.clear() },
            )
            _pendingAccount.value = account
            _status.value = CloudSyncStatus(
                state = CloudSyncState.AWAITING_CONFIRMATION,
                message = CloudSyncMessages.confirmSeedMessage(account.email, account.displayName),
                accountEmail = account.email,
                deviceName = _deviceName.value,
            )
            AppLog.info(LogCategory.SYNC, "Waiting for confirmation before seeding", account.uid)
            return
        }
        _pendingAccount.value = null
        _status.value = readyStatus()
        // Sign-out cancels the periodic worker, so a later sign-in in the same
        // process has to put it back; `start()` only runs once per process.
        SyncWorker.schedulePeriodic(context)
        if (changed) {
            startListeners(account.uid)
        }
        syncNow(SyncTrigger.START)
    }

    /**
     * The user accepted that this device's chats and memory go to the account that
     * is signed in. It is remembered per account: a later sign-in to the same one
     * asks nothing.
     */
    suspend fun confirmAccountSeed() = withContext(Dispatchers.IO) {
        val account = _pendingAccount.value ?: _account.value ?: return@withContext
        state.setLastUid(account.uid)
        _pendingAccount.value = null
        _status.value = readyStatus()
        // Sign-out cancelled the periodic worker; a confirmed second account needs
        // it back in this same process.
        SyncWorker.schedulePeriodic(context)
        startListeners(account.uid)
        syncNow(SyncTrigger.MANUAL)
    }

    /** The queue is only open while a configured account is signed in. */
    private fun updateRecorderGate() {
        val open = SyncGate.shouldQueue(isSignInReady, isSignedIn)
        recorders.values.forEach { it.enabled = open }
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
        listeners.forEach { registration ->
            try {
                registration.remove()
            } catch (error: Exception) {
                // A listener on a closed client is already gone; removing it cannot
                // fail in a way that matters. Cancellation is not involved here.
                AppLog.debug(LogCategory.SYNC, "Listener removal failed", error.message)
            }
        }
        listeners = mutableListOf()
    }

    // ---- Firebase handles --------------------------------------------------

    private fun authOrNull(): FirebaseAuth? =
        if (!availability.isSignInReady()) null else runCatching { FirebaseAuth.getInstance() }.getOrNull()

    private fun remoteOrNull(uid: String): FirestoreSyncRemote? {
        if (!availability.isSignInReady()) return null
        return runCatching { FirestoreSyncRemote(FirebaseFirestore.getInstance(), uid) }.getOrNull()
    }

    /** A read used by the seed; a failure means "the account has no settings yet". */
    private suspend inline fun <T> runCatchingSettings(crossinline block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: SyncRemoteException) {
        AppLog.warn(LogCategory.SYNC, "Could not read the account settings for the seed", error.message)
        null
    }
}

/** Why a cycle started; only used for logging and the scheduling policy. */
enum class SyncTrigger { START, FOREGROUND, NETWORK, MANUAL, WORKER }
