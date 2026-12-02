# Cloud sync and backup

Status: **phase 1 of 3** (schema, design, build wiring and the pure engine).
Phase 2 adds sign-in, the Firestore adapter, live listeners and two-device
verification; phase 3 adds the account/device UI and the conflict report.

This document is the contract for the feature. It describes the account model,
the server layout, the merge rule, what is deliberately left on the device, and
exactly what exists in the repository today. A reader who has never seen the
branch should be able to implement phase 2 from it.

---

## 1. Decisions (fixed by the product owner)

| Decision | Value |
| --- | --- |
| Backend | Firebase Authentication with **Google Sign-In** + **Cloud Firestore** |
| Sync scope | Memory facts (both conversation modes), preferences, custom prompts and the applied prompt preset, tutor learning progress, chat history with messages |
| Not synced | Attachments and images, API keys and every other secret |
| Accounts | **One Firebase UID per person.** Modes are not accounts. Devices are named, not separate accounts |
| Conflict policy | Last write wins on a device-provided timestamp, with tombstones for deletes |
| Project | `voicechat-13da5` (created by the user, not by the app or a script) |

The app stays usable with no Firebase project, with a project that has no
registered OAuth client, and offline. None of those three states may crash or
fail the build (see §9).

---

## 2. Account and device model

One person signs in once. The Firebase UID is the root of everything:

```
users/{uid}                       profile + device registry
users/{uid}/settings/state        preferences (one document, per-field clocks)
users/{uid}/modes/{mode}/...      mode-scoped data
```

`{mode}` is `assistant` or `spanish_tutor` — the two `ConversationMode` values.
The mode segment is what keeps the assistant database and the tutor database
logically separate on the server, exactly as `voicechat.db` and
`spanish-tutor.db` are separate locally: an assistant query can never return a
tutor chat, and the tutor's memory tools never see assistant facts. It also means
a person can have two conversations with independent memory without a second
account.

**Devices** are records inside the account, not accounts:

```jsonc
// users/{uid}
{
  "displayName": "…",
  "email": "…",
  "createdAt": 1730000000000,
  "lastSeenAt": 1730000000000,
  "devices": {
    "<deviceId>": {
      "name": "Pixel 10",
      "platform": "android",
      "registeredAt": 1730000000000,
      "lastSeenAt": 1730000000000
    }
  }
}
```

`deviceId` is a UUID generated on the device the first time it signs in and kept
in DataStore (`sync.device_id`). `name` is editable in Settings (default: the
device model). `lastSeenAt` is refreshed by every sync cycle and is what
tombstone retention uses (§6).

The device list is written in a transaction (read, add/refresh the map entry,
write) so two devices signing in at once cannot clobber each other's entry.

**No Firebase identifier lives in `BuildConfig`.** The google-services plugin
turns `secrets/google-services.json` into generated resources
(`google_app_id`, `project_id`, `google_api_key`, …) at build time, and phase 2
reads them through the Firebase SDK only. `BuildConfig` carries just two
booleans that describe the build (§9).

---

## 3. Server layout

Ids are the existing local primary keys: 24-character-ish UUID strings produced
by `UUID.randomUUID()`. They are already stable and unique per record, so they
become Firestore document ids and nothing is re-keyed during the first sync.

```
users/{uid}/settings/state                                   (1 document)
users/{uid}/modes/{mode}/chats/{chatId}
users/{uid}/modes/{mode}/messages/{messageId}
users/{uid}/modes/{mode}/memory/{factId}
users/{uid}/modes/{mode}/tutor_progress                      (1 document)
```

Messages are a **flat collection inside the mode**, not a subcollection under
the chat: the message id is a UUID, the document carries `chatId`, and a
per-chat query is `messages.whereEqualTo("chatId", chatId)`. This keeps the
engine generic (every record is addressed by one key, no parent id to thread
through the outbox) and avoids a second path shape. A reader never sees a
message before its chat because uploads are ordered parents-first (§7).

### 3.1 Chat document

```jsonc
// users/{uid}/modes/assistant/chats/{chatId}
{
  "id": "0b7c…",            // String, == document id
  "title": "Groceries",
  "createdAt": 1730000000000,   // client millis
  "updatedAt": 1730000005000,   // client millis, the LWW clock
  "updatedBy": "device-uuid",   // who wrote this version
  "deleted": false,             // tombstone flag
  "preview": "milk, eggs",
  "schemaVersion": 1,
  "serverUpdatedAt": <serverTimestamp>   // written by the adapter, see §3.9
}
```

### 3.2 Message document

```jsonc
// users/{uid}/modes/assistant/messages/{messageId}
{
  "id": "…", "chatId": "…",
  "role": "USER|ASSISTANT|TOOL|SYSTEM",
  "kind": "TEXT|VOICE|TOOL|SYSTEM|HANDOFF",
  "text": "…",
  "createdAt": 1730000000000,
  "updatedAt": 1730000009000,
  "updatedBy": "device-uuid",
  "deleted": false,
  "inputTokens": 0, "outputTokens": 0, "ttftMs": -1, "costUsd": 0.0,
  "schemaVersion": 1,
  "serverUpdatedAt": <serverTimestamp>
}
```

`attachmentsJson` is **not** a field. A photo lives in one phone's private
storage; another phone cannot open that path, so the message syncs its text and
the other device shows it without images. When a remote message is imported, the
local row keeps whatever `attachmentsJson` it already had
(`SyncMapper.messageEntity(record, local)`), so a device never loses its own
pictures because another device edited the text.

`streaming` is not a field either: a message is only enqueued once it is final
(`streaming = false`), and an imported message is never streaming. Streaming
deltas stay local; otherwise a long answer would enqueue a write per token.

### 3.3 Memory fact document

```jsonc
// users/{uid}/modes/assistant/memory/{factId}
{
  "id": "…", "kind": "LOCATION", "subject": "home",
  "text": "lives in Berlin", "keywords": "berlin",
  "confidence": 0.9, "pinned": true,
  "createdAt": 1730000000000, "updatedAt": 1730000000000,
  "updatedBy": "device-uuid", "sourceChatId": "…",
  "deleted": false,
  "schemaVersion": 1,
  "serverUpdatedAt": <serverTimestamp>
}
```

`lastUsedAt` and `useCount` are **not** synced: they are local ranking hints
that `MemoryStore.recall` bumps on every lookup, so syncing them would enqueue a
write for a read and make two devices fight over a counter. A device keeps its
own numbers.

### 3.4 Tutor learning record

```jsonc
// users/{uid}/modes/spanish_tutor/tutor_progress
{
  "progressJson": "{…TutorProgress…}",   // the serialized record
  "updatedAt": 1730000000000,
  "updatedBy": "device-uuid",
  "deleted": false,
  "schemaVersion": 1,
  "serverUpdatedAt": <serverTimestamp>
}
```

One document, whole-record last-write-wins. `TutorProgress` is already a merged
summary that the device updates incrementally (`TutorProgress.updated`), so
splitting it per topic would need a list merge for very little gain. Losing the
losing device's `summary` rewrite is the accepted trade-off; the raw dialogue it
was derived from stays in the chat history, which syncs.

### 3.5 Settings document

```jsonc
// users/{uid}/settings/state
{
  "fields": {
    "voice":        {"v": "qwen-omni-vc-…", "t": 1730000000000, "d": "device-uuid"},
    "instructions": {"v": "You are …",      "t": 1729999999000, "d": "device-uuid"},
    "vad_threshold":{"v": "0.35",           "t": 1710000000000, "d": "device-uuid"}
  },
  "updatedAt": 1730000000000,      // newest field, for logging only
  "updatedBy": "device-uuid",
  "schemaVersion": 1,
  "serverUpdatedAt": <serverTimestamp>
}
```

Every preference is its own last-write-wins entry, so changing the voice on the
phone does not overwrite the prompt written on the tablet. Values are strings on
the wire (`"0.35"`, `"true"`, an enum name) and each one is parsed and range
checked when applied; a value this build cannot read leaves the current setting
alone. The outbox key is `(settings, field)`, so two changed preferences are two
queue entries that coalesce independently.

The synced field list is `SyncedPreference` in `sync/SettingsSync.kt` — 31
fields: model, voices (assistant and tutor), instructions, workspace id, host,
turn detection, VAD threshold/silence/on-device gate/sensitivity, transcription,
client tools, native search, search sources and provider, language hint, memory
on/per-turn, cost prices, the six handoff settings and their prices, and the
metrics toggle.

### 3.6 Chat deletion

`deleted: true` is a tombstone, not a removal. `deletedAt` is `updatedAt`.
Deleting a chat also tombstones its messages: the adapter reads the chat's
message ids locally and enqueues one `DELETE` per message after the chat's own
`DELETE` (batched; a chat with 2 000 messages is 2 000 small writes, done once).
A pull of a chat tombstone also purges the local messages of that chat. Without
this, a new device would download messages whose chat no longer exists and keep
them forever.

### 3.7 Why these fields and not others

- `schemaVersion` lets a later build read an old document (unknown keys ignored,
  missing keys defaulted) and lets a future migration recognise documents
  written before a field existed.
- `serverUpdatedAt` is the server's own write time. Firestore cannot query on
  `updateTime` metadata, so the adapter writes it with
  `FieldValue.serverTimestamp()` and the incremental pull queries
  `whereGreaterThan("serverUpdatedAt", watermark)` ordered by it. It is used for
  the pull cursor and as a tie-break, never as a clock for local edits.
- `updatedAt` is the device clock at the moment of the edit and decides the
  merge. It can be wrong, and §5 says what happens then.

### 3.8 Draft indexes

Create these in the console (or `firebase deploy --only firestore:indexes`):

| Collection | Fields | Purpose |
| --- | --- | --- |
| `messages` | `chatId` ASC, `createdAt` ASC | open one chat |
| `messages` | `serverUpdatedAt` ASC | incremental pull |
| `chats` | `serverUpdatedAt` ASC | incremental pull |
| `chats` | `updatedAt` DESC | history list for a new device |
| `memory` | `serverUpdatedAt` ASC | incremental pull |
| `memory` | `kind` ASC, `subject` ASC | duplicate check after a pull (§10, risk 3) |

Single-field indexes on `serverUpdatedAt` are created automatically by Firestore;
the composite ones are not.

### 3.9 Write shape

Every upload is one document write inside a transaction:

1. Read the document.
2. Build a `SyncRecord` from it (`serverUpdatedAt` → `stamp.serverTime`).
3. Run `MergeResolver.decide(local = queuedEntry, remote = current, pending = true)`.
4. Write only when the queued entry wins (or the document is missing).
5. Write `payload` fields + `serverUpdatedAt = serverTimestamp()`.

The transaction is why a stale offline change cannot overwrite a newer remote
one: the rule that decides the winner locally also decides it on the server,
against the document as it is at write time. A blind `set()` would let a phone
that had been offline for a week clobber a newer edit.

A delete writes only the metadata (`id`, `updatedAt`, `updatedBy`,
`deleted: true`, `serverUpdatedAt`); the other fields are dropped so a tombstone
is tiny. Reading a tombstone with no body is supported: `SyncMapper` keeps the
local row and applies the stamp.

---

## 4. Per-record metadata

Every synced row carries the same three columns (Room v3, `MIGRATION_2_3`):

| Column | Type | Meaning | Why |
| --- | --- | --- | --- |
| `updatedAt` | `INTEGER NOT NULL` | device wall clock of the last local change | the LWW key |
| `deleted` | `INTEGER NOT NULL DEFAULT 0` | tombstone | a delete must be a value, not an absence, or the other device re-uploads the row |
| `updatedBy` | `TEXT NOT NULL DEFAULT ''` | install id that wrote this version | two edits in the same millisecond must still converge; the device id is the final tie-break |

`chats` and `memory_facts` already had a stable UUID id and `updatedAt`.
`messages` had neither `updatedAt` (it was treated as immutable after creation)
nor a tombstone, so both were added and the old rows were backfilled with
`updatedAt = createdAt`.

The sync state itself is **not** a column. A pending change lives in the outbox
(§7), which is the single source of truth for "not uploaded yet". Two places
recording the same thing is how a queue loses an entry.

---

## 5. The merge rule and clock skew

`MergeResolver.decide(local, remote, localPending)` is the whole rule, applied
identically on the device (pull) and on the server (write transaction):

1. Exists on one side only → that side is kept. **A missing remote document is
   never a delete**; only a tombstone is.
2. Remote tombstone and a live local row:
   - remote `updatedAt` **greater than or equal to** local → remote wins, the
     local row becomes a tombstone. The equal case is deliberate: a delete must
     not lose to an edit made in the same millisecond, or the record is deleted
     on one device and alive on the other forever.
   - remote strictly older → the local edit wins (only possible with clock skew)
     and is uploaded.
3. Local tombstone and a live remote row: local wins when its `updatedAt` is at
   least the remote one, otherwise the remote edit wins.
4. Both alive → the greater `updatedAt` wins.
5. Equal `updatedAt`, in this order:
   - the greater server write time, when both records came from the server;
   - a local change that has not been uploaded yet (it cannot have lost a race it
     never entered);
   - the lexicographically greater `updatedBy`, so both devices pick the same
     winner;
   - otherwise nothing to do (identical).

### Clock skew

Two phones do not agree on the time. A device five minutes behind loses
conflicts it should win, so `SkewClock` learns the difference from the records it
pulls:

- every observed remote `updatedAt` is folded in: `offset = max(offset,
  remoteUpdatedAt - deviceNow)`;
- the offset only grows, so jitter cannot walk it backwards;
- a suggestion greater than 24 hours is treated as a poisoned document and
  ignored, because adopting it would push every future edit years forward;
- local edits are stamped `deviceNow + offset`;
- a device whose clock runs *ahead* is not corrected: it wins ties it possibly
  should not, but rules 5.1 and 5.3 still make both devices converge.

The offset is not persisted; it is learned again from the first pull of each
process, which is cheap and self-correcting.

### A pending change is never dropped silently

When a pending local change loses (rule 2 or 4), the engine removes its outbox
entry **and reports it**: `MergeDecision.dropPendingLocal` → `PullReport
.supersededLocal` plus a `SYNC` log line naming the record. There is no conflict
UI in phase 1; the count and the log are what phase 3 turns into a screen.

---

## 6. Deletes, tombstones, retention

- A user delete sets `deleted = 1`, bumps `updatedAt` and enqueues a `DELETE`.
  The row stays in SQLite so the delete can be uploaded even if the app dies.
- Query rule: every user-facing query filters `deleted = 0`. A tombstone is
  invisible in the drawer, in history and in the memory list.
- A pulled tombstone turns the local row into a tombstone as well (and purges
  local messages when the parent chat is deleted).
- Tombstones are removed by `SyncEngine.purgeTombstones`, which asks
  `TombstonePolicy`:
  - purge when every device that was **registered before the delete** has
    `lastSeenAt >= deletedAt` (it has had a chance to see the tombstone);
  - purge anyway after **90 days** (a phone that never comes back must not pin
    tombstones forever);
  - a device registered after the delete does not need to see it;
  - the deleting device does not witness its own tombstone.
  Purging early is what resurrects records: an offline device still holds the row
  and re-uploads it into a document that no longer exists.
- The local row is purged in the same step as the remote document, so the two
  never disagree about whether the tombstone is still needed.

---

## 7. The offline outbox

`SyncOutbox` is a map keyed by the record it changes, not a log:

```kotlin
data class SyncKey(collection, mode, recordId, field)   // field only for settings
data class OutboxEntry(key, op, updatedAt, updatedBy, payload, enqueuedAt, attempts, lastError)
```

- **Coalescing.** One entry per key, always the newest version. A slow writer
  cannot roll the queue back (`IGNORED_STALE`). A `DELETE` is terminal, because
  ids are UUIDs and never reused; an `UPSERT` queued after a `DELETE` keeps the
  tombstone (`KEPT_TOMBSTONE`).
- **Cap.** 5 000 entries. A full queue refuses the write (`REJECTED_FULL`) instead
  of dropping the oldest unseen change; the caller must surface that.
- **Order.** `SyncCollection.flushOrder` (chats → messages → memory → tutor
  progress → settings), then mode, then `updatedAt` ascending. Parents land
  before children and the oldest version of a record lands before the newest.
- **Acknowledgement.** `acknowledge(sent)` removes an entry only if it is still
  the version that was sent. A message that kept changing during the upload
  stays queued (`KEPT_NEWER`).
- **Failure.** `markFailed` increments `attempts` and records the message, but
  only for the same generation; a newer version is untouched. `flush` stops at
  the first failure instead of hammering a dead network.
- **Persistence (phase 2).** A Room table in the same database:

  ```sql
  CREATE TABLE sync_outbox (
    collection TEXT NOT NULL, mode TEXT NOT NULL, recordId TEXT NOT NULL,
    field TEXT NOT NULL, op TEXT NOT NULL, updatedAt INTEGER NOT NULL,
    updatedBy TEXT NOT NULL, payloadJson TEXT, enqueuedAt INTEGER NOT NULL,
    attempts INTEGER NOT NULL, lastError TEXT,
    PRIMARY KEY(collection, mode, recordId, field)
  )
  ```

  `SyncOutbox(initial = rows)` restores it; `snapshot()` is what to save, after
  every mutation, in one transaction.

---

## 8. When sync runs

Everything below is phase 2; the engine is ready for it.

| Trigger | What happens |
| --- | --- |
| App start, signed in | one cycle: `flush` then `pull` for every collection of the selected mode and both modes' memory |
| Coming to the foreground | one cycle if the last one is older than 5 minutes |
| Network becomes available | one cycle; reuses the existing `ConnectivityManager` callback in `AppViewModel` |
| A record changes | enqueue, then schedule a one-shot `OneTimeWorkRequest` (network constraint, 30 s debounce) |
| WorkManager periodic | every 6 hours, network connected, backoff exponential |
| Sign-out | stop the worker, clear the outbox and the watermarks, keep the local data |

Concurrency: one cycle at a time, guarded by a `Mutex` owned by the sync
coordinator (the engine itself is not thread-safe, deliberately, so it stays
testable). Order per cycle is **pull first, then flush**, so the server version
is known before a local change is pushed; a push always runs in a transaction
that re-applies the rule anyway (§3.9).

Battery and data: a cycle is a handful of small document writes plus one indexed
query per collection. Attachments never travel, so there is no large transfer.

Watermarks are stored per `(collection, mode)` in DataStore
(`sync.watermark.<collection>.<mode>`) and are the maximum `serverUpdatedAt`
seen. A missing watermark means "since the beginning" (a new device).

---

## 9. What is deliberately not synced

| Not synced | Why |
| --- | --- |
| Attachments, images, document copies | the file lives in one phone's private storage; a path is meaningless elsewhere |
| `apiKeyOverride`, the build-time Qwen key, Exa/Brave keys, `aoqTokenUrl` | secrets stay on the device that typed them |
| Transport choice (`transport`) | a capability, not a preference: AOQ has no x86_64 library |
| `debugCategories`, `protocolDump`, `fileLogging` | debug controls of the device being debugged |
| Lifetime usage and cost totals | per-device measurements; summing two devices would double count |
| Logs, issue reports | device diagnostics |
| Voice clones and the vendor account | account-level vendor configuration, re-created by re-enrolling |
| An in-flight (streaming) message | it is not a fact yet |
| The selected conversation mode and open screen | UI state, not data |

### Build-time availability states

`CloudSyncAvailability` reports exactly one of these, and none of them throws:

| `BuildConfig` | State | What the user sees |
| --- | --- | --- |
| `FIREBASE_CONFIGURED = false` | `NOT_CONFIGURED` | "Cloud sync is not configured in this build." |
| configured, `FIREBASE_SIGN_IN_READY = false` | `SIGN_IN_NOT_REGISTERED` | "Google Sign-In is not registered for this app yet. Register the debug app's package name and SHA-1 … Cloud sync stays off until then." |
| configured + sign-in ready | `SIGNED_OUT` | a Sign in button |

`FIREBASE_SIGN_IN_READY` is computed at build time from
`secrets/google-services.json`, for the package the variant installs as
(`com.voicechat.assistant.debug`): true only when that client entry has **both**
an Android OAuth client (`client_type` 1, with a certificate hash — the console
writes it only after an Android app with a SHA-1 is registered) **and** a web
client (`client_type` 3, which is what makes the generated
`default_web_client_id` resource exist). A file with only one of the two, or with
a client for some other package, reports `SIGN_IN_NOT_REGISTERED` with the reason,
so a half-configured project never looks ready. `CloudSyncMessages
.forSignInError(code)` maps the two ApiException codes that mean "misconfigured"
(`10 DEVELOPER_ERROR`, `12500 SIGN_IN_FAILED`) to the same actionable sentence, so
a raw exception string never reaches the UI.

The google-services plugin is applied only for the debug variant, from
`app/src/debug/google-services.json` (copied from the git-ignored
`secrets/google-services.json` at configuration time). Release builds have no
Firebase config and `FIREBASE_CONFIGURED = false`; the release variant's
`processReleaseGoogleServices` task is disabled so `assembleRelease`, which
worked before this feature, keeps working.

---

## 10. Risks found in the existing code (read before phase 2)

1. **Deletes are hard deletes.** `ChatRepository.deleteChat` calls
   `chatDao().delete`, and the message foreign key cascades. Phase 2 must change
   it to a soft delete (`deleted = 1`, `updatedAt = now`) and add `AND deleted = 0`
   to `ChatDao.observeAll/find/rename/touch`, `MessageDao.observeForChat/
   lastForChat` and `MemoryDao.observeAll/all/find/findBySubject/count`. Doing
   this after sync ships would resurrect every previously deleted chat.
2. **Messages had no `updatedAt`.** `ChatRepository.updateMessage` copies a row
   and writes it back; phase 2 must stamp `updatedAt = now` (and `updatedBy`) on
   create, on update and on the final streaming update, or a streamed answer
   keeps the timestamp of its first token.
3. **Memory facts dedupe on `kind:subject`, not on id.** The two devices can each
   create "lives in Berlin" with different UUIDs, and `memory_facts` has a
   *unique* index on `(kind, subject)`. Pulling the second row would throw a
   constraint violation. Phase 2 must, on pull, look for a local row with the
   same `(kind, subject)` under a different id and keep the newer `updatedAt`,
   tombstoning the loser; the alternative (dropping the unique index) breaks
   `MemoryStore.store`'s "said twice stays one fact" guarantee.
4. **The tutor record is one JSON blob.** Whole-record LWW can lose a summary
   rewrite made concurrently on the other device. Accepted for now; the raw
   dialogue is in the chat history that syncs.
5. **Settings have no per-field timestamps.** They must be persisted separately
   (`sync.settings.stamp.<wire>` in DataStore). Without them every start assumes
   "this device never changed anything" and a remote value overwrites an offline
   local edit.
6. **`ChatRepository.addMessage` touches the chat on every message**, so one turn
   enqueues a message and a chat write (plus a rename when the title is set).
   Correct but chatty; keep the outbox coalescing and do not add a third write.
7. **`applyPromptMigration` runs on every start** and may rewrite the prompt when
   the shipped default changed. It writes DataStore directly, so it looks like a
   local edit. Phase 2 should only enqueue a settings change when the value
   actually changed, or a synced prompt can be overwritten by a build-time
   migration.
8. **`fallbackToDestructiveMigration(dropAllTables = false)` is still configured.**
   Every future version bump needs a real migration; the destructive fallback
   exists only for unhandled downgrades.
9. **Exported Room schemas are git-ignored** (`app/schemas/`), so a CI job cannot
   compare a migration against the JSON. The SQL itself is asserted by
   `SyncMigrationSqlTest` instead.
10. **Firebase BoM 35.2.0 ships Kotlin 2.4 metadata** while the project compiles
    with Kotlin 2.2.20. The module therefore sets
    `-Xskip-metadata-version-check`. It compiles today (Firebase classes were
    smoke-compiled), but the flag should be removed by bumping Kotlin, not kept
    forever.

---

## 11. Firestore security rules

`docs/firestore.rules` is a sketch to deploy by hand (`firebase deploy
--only firestore:rules`). It is not deployed by the app and not needed for the
build.

The shape: deny everything, require a signed-in user, allow read/write only
under `users/{ownUid}`, require the required fields and types on every write,
refuse documents whose `id` does not match the document id, and cap string
lengths so a sync bug cannot store megabytes.

---

## 12. What exists in this branch (phase 1)

| File | Content |
| --- | --- |
| `sync/SyncModel.kt` | `SyncCollection`, `SyncKey`, `VersionStamp`, `SyncRecord`, `SyncPaths` (the layout above) |
| `sync/MergeResolver.kt` | `MergeResolver.decide`, `MergeWinner`, `MergeReason`, `MergeDecision`, `DevicePresence`, `TombstonePolicy` |
| `sync/SkewClock.kt` | clock-offset estimator |
| `sync/SyncOutbox.kt` | coalescing queue, `EnqueueResult`, `AckResult` |
| `sync/SyncEngine.kt` | `SyncRemote` / `SyncLocalSource` interfaces, `flush`, `pull`, `purgeTombstones`, reports |
| `sync/SyncPayloads.kt` | payload classes and `SyncMapper` (row ↔ document, both directions, tolerant) |
| `sync/SettingsSync.kt` | `SyncedPreference` allowlist, per-field merge, change detection |
| `cloud/CloudSyncStatus.kt` | three-state availability, user-facing messages, no Firebase types |
| `data/db/Entities.kt`, `SyncMigrations.kt`, `AppDatabase.kt` | Room v3 columns, index, `MIGRATION_2_3` (same migration on both databases) |
| `app/src/test/.../sync/*`, `cloud/*`, `data/db/SyncMigrationSqlTest.kt` | the rules, the queue, the mapping, retention, and the SQL |

Phase 2 still needs: sign-in, the `SyncRemote`/`SyncLocalSource` Firestore and
Room adapters, outbox persistence, the watermarks, scheduling, the deletes and
stamping from §10, and the account/device UI.
