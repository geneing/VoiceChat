# Cloud sync and backup

Status: **phase 2 shipped** (sign-in, real Firestore, listeners, worker, Settings
UI). Phase 3 is the remaining account polish: a conflict report for superseded
edits, a two-device "what changed" summary, and a per-collection pause switch.

This document is the contract for the feature. It describes the account model, the
server layout, the merge rule, what is deliberately left on the device, and
exactly what exists in the repository today.

---

## 1. Decisions (fixed by the product owner)

| Decision | Value |
| --- | --- |
| Backend | Firebase Authentication with **Google Sign-In** + **Cloud Firestore** |
| Sync scope | Memory facts (both conversation modes), preferences, custom prompts, tutor learning progress, chat history with messages |
| Not synced | Attachments and images, API keys and every other secret |
| Accounts | **One Firebase UID per person.** Modes are not accounts. Devices are named, not separate accounts |
| Conflict policy | Last write wins on a device-provided timestamp, with tombstones for deletes |
| Project | `voicechat-13da5` (created by the user; the app never creates or deletes it) |

The app stays usable with no Firebase project, with a project that has no
registered OAuth client, and offline. None of those states crashes or fails the
build (see §9).

---

## 2. Account and device model

One person signs in once. The Firebase UID is the root of everything:

```
users/{uid}                       profile + device registry
users/{uid}/settings/state        preferences (one document, per-field clocks)
users/{uid}/modes/{mode}/...      mode-scoped data
```

`{mode}` is `assistant` or `spanish_tutor`. The mode segment keeps the assistant
database and the tutor database logically separate on the server, exactly as
`voicechat.db` and `spanish-tutor.db` are separate locally.

Every path must have an **even** number of segments, because that is what makes it
a Firestore document reference. The tutor record is `…/tutor_progress/state` for
that reason: `…/tutor_progress` (five segments) throws at runtime.

**Devices** are records inside the account:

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

`deviceId` is a UUID generated on first use and kept in DataStore
(`cloud_sync_state`). The name defaults to `Build.MODEL` and is editable in
Settings → Back up & sync. Every cycle refreshes `lastSeenAt`, which tombstone
retention uses, and writes `email`/`displayName` from the signed-in user — a
profile create rule may not require a field the client never writes. The device
map is written in a transaction so two devices cannot clobber each other's entry.

No Firebase identifier lives in `BuildConfig`: the google-services plugin
generates `google_app_id`, `project_id`, the API key and
`default_web_client_id` from `secrets/google-services.json` at build time. The
web client id is read from resources by the sign-in code.

---

## 3. Server layout

```
users/{uid}/settings/state                                   (1 document)
users/{uid}/modes/{mode}/chats/{chatId}
users/{uid}/modes/{mode}/messages/{messageId}
users/{uid}/modes/{mode}/memory/{factId}
users/{uid}/modes/{mode}/tutor_progress/state                (1 document)
```

Ids are the existing local UUID primary keys. Messages are a flat collection per
mode carrying `chatId`; uploads are ordered parents-first, so a reader never sees
a message before its chat, and a message whose parent is not local yet is skipped
rather than failing the foreign key.

### 3.1 Chat document

```jsonc
{
  "id": "0b7c…", "title": "Groceries",
  "createdAt": 1730000000000, "updatedAt": 1730000005000,
  "updatedBy": "device-uuid", "deleted": false, "preview": "milk, eggs",
  "schemaVersion": 1, "serverUpdatedAt": <serverTimestamp>
}
```

Chats also carry `deleted`, which is a tombstone (see §6).

### 3.2 Message document

```jsonc
{
  "id": "…", "chatId": "…", "role": "USER", "kind": "TEXT", "text": "…",
  "createdAt": …, "updatedAt": …, "updatedBy": "device-uuid", "deleted": false,
  "inputTokens": 0, "outputTokens": 0, "ttftMs": -1, "costUsd": 0.0,
  "schemaVersion": 1, "serverUpdatedAt": <serverTimestamp>
}
```

Values are **capped only as a guard**: the rules (and `SyncLimits`) allow a
500 000-character message and an 800 000-character tutor record, far above a real
answer and still inside Firestore's 1 MiB document. Truncating is never silent:
the recorder logs the record id when a cap fires, and a tutor record over its cap
is not queued at all — a cut JSON could not be parsed on any device, and a cut
message would look like a different version under the same `updatedAt`.

`attachmentsJson` is not a field: a photo lives in one phone's private storage.
When a remote message is imported, the local row keeps the attachments it already
had, so a device never loses its own pictures because another device edited the
text. `streaming` is not a field either: a message is queued only once it is
final, and an imported message is never streaming.

### 3.3 Memory fact document

```jsonc
{
  "id": "…", "kind": "LOCATION", "subject": "home", "text": "lives in Berlin",
  "keywords": "berlin", "confidence": 0.9, "pinned": true,
  "createdAt": …, "updatedAt": …, "updatedBy": "device-uuid",
  "sourceChatId": "…", "deleted": false,
  "schemaVersion": 1, "serverUpdatedAt": <serverTimestamp>
}
```

`lastUsedAt` and `useCount` are not synced: they are local ranking hints bumped on
every recall, so syncing them would enqueue a write for a read.

### 3.4 Tutor learning record

```jsonc
{ "progressJson": "{…TutorProgress…}", "updatedAt": …, "updatedBy": "…",
  "deleted": false, "schemaVersion": 1, "serverUpdatedAt": <ts> }
```

One document, whole-record last-write-wins. `TutorProgress` is already a merged
summary, so splitting it per topic would need a list merge for little gain.

### 3.5 Settings document

```jsonc
{
  "fields": {
    "voice":         {"v": "qwen-omni-vc-…", "t": 1730000000000, "d": "device-uuid"},
    "instructions":  {"v": "You are …",       "t": 1729999999000, "d": "device-uuid"},
    "vad_threshold": {"v": "0.35",            "t": 1710000000000, "d": "device-uuid"}
  },
  "updatedAt": …, "updatedBy": …, "schemaVersion": 1, "serverUpdatedAt": <ts>
}
```

Every preference is its own last-write-wins entry, so changing the voice on the
phone does not overwrite the prompt written on the tablet. Values are strings on
the wire and are parsed and range checked when applied; a value this build cannot
read leaves the current setting alone. The synced allowlist is `SyncedPreference`
in `sync/SettingsSync.kt` (31 fields).

Per-field clocks are stored locally too (`settingsStamps` in `cloud_sync_state`),
which is what stops a remote value from overwriting an offline local edit.

### 3.6 Deletion

`deleted: true` is a tombstone, and `updatedAt` is when it happened. Deleting a
chat tombstones the chat and every message of it, queues one `DELETE` per record,
and drops the local message rows when the tombstone is applied on a device. A
pull of a chat tombstone purges that chat's messages locally.

A tombstone body is **metadata only** (`id`, `updatedAt`, `updatedBy`,
`deleted`, `schemaVersion`, `serverUpdatedAt`), and the rules accept exactly that
shape: the document validators short-circuit on `deleted == true`, and the delete
rule lets the retention purge remove a tombstone (`resource.data.deleted == true`)
while a live document can never be hard-deleted from a client.

### 3.7 Why these fields

- `schemaVersion` lets a later build read an old document (unknown keys ignored,
  missing keys defaulted).
- `serverUpdatedAt` is written with `FieldValue.serverTimestamp()`; Firestore
  cannot filter on `updateTime`, so the incremental pull queries this field with
  `whereGreaterThan` + `orderBy`. It is used for the cursor and as a tie-break,
  never as a clock for local edits.
- `updatedAt` is the device clock at the moment of the edit and decides the merge.

### 3.8 Indexes

| Collection | Fields | Purpose |
| --- | --- | --- |
| `messages` | `chatId` ASC, `createdAt` ASC | open one chat (app-side query is local only; kept for console tooling) |
| `messages` | `serverUpdatedAt` ASC | incremental pull |
| `chats` | `serverUpdatedAt` ASC | incremental pull |
| `chats` | `updatedAt` DESC | history list for a new device |
| `memory` | `serverUpdatedAt` ASC | incremental pull |
| `memory` | `kind` ASC, `subject` ASC | duplicate check after a pull |

### 3.9 Write shape

Every upload is one document write inside a transaction:

1. Read the document.
2. Build a `SyncRecord` from it.
3. `MergeResolver.decide(local = queued entry, remote = current, pending = true)`.
4. Write only when the queued entry wins (`LOCAL`) or the document is missing.
5. Write the payload + `serverUpdatedAt = serverTimestamp()`.

Settings use the same transaction but compare **per field** with
`SettingsSync.fieldWins`, and a tie there is broken by the device id only: on the
server both phones must pick the same winner, while "a pending change wins a tie"
belongs to the pull (where the losing queue entry is reported).

A delete writes metadata only.

---

## 4. Per-record metadata

Every synced row carries (`MIGRATION_2_3`, Room v3):

| Column | Meaning | Why |
| --- | --- | --- |
| `updatedAt` | device wall clock of the last local change | the LWW key |
| `deleted` | tombstone | a delete must be a value, not an absence |
| `updatedBy` | install id that wrote this version | two edits in the same millisecond must converge |

`messages` gained `updatedAt` (backfilled from `createdAt`) and a tombstone;
`chats` and `memory_facts` already had a stable id and `updatedAt`.

Pending state is not a column: it lives in the outbox table (§7), the single
source of truth for "not uploaded yet".

---

## 5. The merge rule and clock skew

`MergeResolver.decide(local, remote, localPending)`:

1. Exists on one side only → that side is kept. **A missing remote document is
   never a delete.**
2. Remote tombstone and a live local row: remote wins when its `updatedAt` is
   **greater or equal** (a delete must not lose to an edit in the same
   millisecond, or the record is deleted on one device and alive on the other).
   A strictly older tombstone loses to the edit.
3. Local tombstone and a live remote row: the newer one wins, the tombstone on a
   tie.
4. Both alive → the greater `updatedAt`.
5. Equal `updatedAt`: the greater server write time when both came from the
   server, then a pending local change (it cannot have lost a race it never
   entered), then the greater `updatedBy`, then nothing to do.

### Clock skew

`SkewClock` learns from what it pulls: `offset = max(offset, remoteUpdatedAt -
deviceNow)`, the offset only grows, a suggestion over 24 hours is ignored as
poisoned data, and local edits are stamped `deviceNow + offset`. A device running
ahead is not corrected; rules 5 make both phones converge anyway.

### A pending change is never dropped silently

When a pending local change loses, the engine removes its outbox entry **and
reports it** (`MergeDecision.dropPendingLocal` → `PullReport.supersededLocal`
plus a `SYNC` log line). There is no conflict UI yet; phase 3 turns the count into
a screen.

---

## 6. Deletes, tombstones, retention

- A user delete sets `deleted = 1`, bumps `updatedAt` and queues a `DELETE`.
- Every user-facing query filters `deleted = 0`
  (`ChatQueries`/`MessageQueries`/`MemoryQueries`, asserted by `DaoSqlTest`).
  A tombstone is invisible in the drawer, history, memory list, rename and
  counts.
- A pulled tombstone turns the local row into a tombstone and purges a deleted
  chat's messages.
- `SyncEngine.purgeTombstones` + `TombstonePolicy`: purge when every device that
  was registered before the delete has synced since, or after **90 days**. The
  deleting device does not witness its own tombstone; a device registered after
  the delete does not need to see it.
- **The witness rule mixes two clocks, on purpose.** Each device's `lastSeenAt`
  and `registeredAt` are **server** timestamps, but a tombstone's own time is the
  deleting device's wall clock, because no local row carries a server write time
  (there is deliberately no column for it). The rule therefore compares a client
  clock against server-stamped last-seen times: a deleting device whose clock runs
  ahead can purge a tombstone a device has not seen yet. The 90-day backstop is the
  real bound, and a device that comes back later re-uploads only what it still
  holds *and* the merge prefers (it does not resurrect a record the server already
  deleted). If a server write time ever becomes available on the local row, the
  comparison already uses it (`serverTime ?: updatedAt`); today it does not.

---

## 7. The offline outbox

`sync_outbox` (Room v4, `MIGRATION_3_4`) is the queue:

```sql
CREATE TABLE sync_outbox (
  collection TEXT NOT NULL, mode TEXT NOT NULL, recordId TEXT NOT NULL,
  field TEXT NOT NULL, op TEXT NOT NULL, updatedAt INTEGER NOT NULL,
  updatedBy TEXT NOT NULL, payloadJson TEXT, enqueuedAt INTEGER NOT NULL,
  attempts INTEGER NOT NULL, lastError TEXT,
  PRIMARY KEY(collection, mode, recordId, field)
)
```

`OutboxStore` loads the table into the pure `SyncOutbox` rules and writes it back
under one mutex; the engine talks to it through `OutboxGateway`. The rules:

- **Coalescing.** One row per key, always the newest version. `DELETE` is
  terminal (ids are UUIDs); an `UPSERT` after a `DELETE` keeps the tombstone.
- **Cap.** 5 000 rows; a full queue refuses the write instead of dropping data.
- **Order.** chats → messages → memory → tutor progress → settings, then mode,
  then `updatedAt` ascending.
- **Acknowledgement.** Removes a row only if it is still the version that was
  sent; a message that changed during the upload stays queued.
- **Failure.** `attempts` counts, the entry stays, `SyncWorker` retries with
  backoff.
- **Persistence** is what makes an offline write survive process death: the row
  is already in Room and the queue entry is in the table, so the next start
  uploads it.
- **Sign-out clears the queue**: it belongs to the account, and uploading one
  person's changes into another account would be a data leak. Local rows stay.
- **Seeding.** With the queue closed while signed out, a queue entry alone cannot
  describe the library. `SyncSeeder` closes the gap: it pages **forward** with a
  `(updatedAt, id)` keyset, so a library larger than one batch is walked completely
  and a run of rows that share one millisecond (a deleted 600-message chat) is not
  cut in half.
  - **One cursor per collection and mode** (`SeedCursors` in `cloud_sync_state`,
    keyed by uid): chats, messages and memory of each mode, the tutor record and
    the settings document. A single position cannot describe a library — chats and
    their messages are written together, so carrying the chat position into the
    messages walk started it past its own rows and skipped everything after chats.
  - Settings the account has never seen are queued too. The cursors are kept per
    account across sign-out, so switching back resumes instead of re-uploading
    everything. A build that stored the retired single position
    (`seeded_uid`/`seeded_until`) starts every collection from it instead of
    walking from zero again.
  - If the queue gate is closed (a worker that wins the race against the auth
    listener) the seed queues nothing and the cursor is **not** moved.
  - If the outbox is full (5 000 entries) the walk **stops** and the cursor moves
    only to the last row the queue accepted, so the next cycle resumes exactly
    there. A library over the cap therefore finishes across cycles; it is not
    "completely uploaded" in one run.
- **Sign-out discards the queue and rewinds only what it discarded.** The queue
  belongs to the account, so sign-out drains it (never upload one person's changes
  into another account). But a cursor records what was *handed to the queue*, not
  what was uploaded: a first seed is flushed 200 rows per cycle, so a sign-out in
  that window would otherwise drop the tail while every cursor sat past it. The
  cursors are therefore rewound to just in front of the earliest discarded row of
  each collection; rows that were already uploaded keep their progress, and the
  next sign-in re-walks only the tail (idempotent). The pull watermarks and the
  last-sync time are forgotten; the device id/name, the per-field settings stamps
  and the per-account seed cursors are kept. No cycle runs concurrently with it.
  **The order is cursors first, queue second** (`SignOut.discardQueue`): a process
  killed between the two leaves the queue intact with the cursors in front of it
  (re-walked next time), never an empty queue with the cursors at the end.
- **A closed gate stops the seed without advancing.** If the account goes away
  mid-walk (Sign out, an auth change), the recorder reports "gate closed" and the
  walk returns with no progress recorded; rows it queued before that are handled by
  the sign-out rewind. The Sign out button is disabled while a cycle is running.
- **A different account asks first.** The seed is per account, so a different
  Google account on the same device would receive this device's chats and memory.
  That is right for a backup but never silent: when the UID differs from the last
  one this device used, Settings shows "This will upload this device's chats and
  memory to <email>" and nothing is seeded or uploaded until the user confirms (or
  signs out). The first account a device ever uses asks nothing, and a
  confirmation is remembered per account.

---

## 8. When sync runs

| Trigger | Behaviour |
| --- | --- |
| App start | one cycle when configured + signed in |
| Foreground (`ON_START`) | one cycle if the last one is older than 5 minutes and none is running |
| Network available | one cycle unless one is already in flight |
| Local change | the outbox collector enqueues a unique one-shot `SyncWorker` (network constraint, `ExistingWorkPolicy.KEEP`, so a change never cancels a running upload) |
| WorkManager periodic | every 6 hours, network connected, exponential backoff from 30 s |
| Sign-out | cancels both workers, clears the queue and the cursors |

One cycle at a time (`Mutex`) and always on `Dispatchers.IO`; listener deliveries
take a second mutex so a live update is not blocked behind a slow pull. Per cycle:
pull settings, pull tutor progress, pull chats → messages → memory for both modes
(watermarked by `serverUpdatedAt`), log the per-collection counts
(`applied`/`kept`/`superseded`/`tombstones`), seed the local library, flush the
outbox, then purge witnessed tombstones.

After the cycle, anything still queued (a change made during the run, or a
rejected document) is picked up by the **worker**: it asks WorkManager for another
attempt (`Result.retry()`) when the outbox is not empty. Enqueueing a second
unique work request from inside the running one would be a no-op with
`ExistingWorkPolicy.KEEP`, which is why the retry is expressed that way.

Firestore listeners are registered on sign-in for every collection of both modes,
the settings document and the tutor record; they apply through the same
`SyncEngine.apply` path as a pull, so a live change cannot behave differently
from a catch-up.

---

## 9. States, errors and what is deliberately not synced

### Build-time availability (shown in Settings)

| `BuildConfig` | State | UI |
| --- | --- | --- |
| `FIREBASE_CONFIGURED = false` | `NOT_CONFIGURED` | "Cloud sync is not configured in this build." — no button |
| configured, `FIREBASE_SIGN_IN_READY = false` | `SIGN_IN_NOT_REGISTERED` | "…register the package and SHA-1…" — no button |
| configured + sign-in ready | `SIGNED_OUT` → `READY`/`SYNCING`/`ERROR` | sign-in, account, device name, last sync, pending count, sync now, sign out |

`FIREBASE_SIGN_IN_READY` is computed at build time for the running package: it
requires **both** an Android OAuth client (`client_type` 1 with a certificate
hash) and a web client (`client_type` 3, which generates
`default_web_client_id`). A half-configured file therefore never looks ready.

### Runtime failures (never a raw exception)

| Failure | Message | Retried |
| --- | --- | --- |
| `PERMISSION_DENIED` (the account may not write) | "…Firestore refuses access. Publish the security rules (docs/firestore.rules)…" | no — the batch aborts and the message is shown |
| `UNAUTHENTICATED` (stale token) | "Your Google sign-in is no longer valid. Sign out and sign in again." | no — same abort |
| no Google account | "No Google account is available on this device…" | — |
| sign-in cancelled | "Sign-in cancelled." | — |
| `UNAVAILABLE`/timeouts | "Cloud sync could not reach the server…" | yes (worker backoff) |
| one document the server rejects (`INVALID_ARGUMENT`, `NOT_FOUND`, `FAILED_PRECONDITION`, an unreadable payload) | the entry is skipped and counted (`FlushReport.skipped`), the rest of the batch still uploads | no |

The three kinds are deliberately different, because treating them alike loses
messages: a permission denial skipped like a bad document would report success
while nothing uploads, and a single rejected document aborting the batch would
block every later change. `SyncRemoteFailure` carries the kind, `flush` acts on it,
and the text caps in `SyncLimits` (message 20 000, memory text 1 000, keywords
2 000, title 500, tutor JSON 200 000) stop an over-long value from being a rejected
document at all.

The worker maps these to `Result.success()`/`retry()`/`failure()` through
`SyncWorkerPolicy`, so a rules problem does not spin a retry loop.

### Not synced

| Not synced | Why |
| --- | --- |
| Attachments, images, documents | the file lives in one phone's private storage |
| `apiKeyOverride`, the build key, Exa/Brave keys, `aoqTokenUrl` | secrets stay on the device that typed them |
| `transport` | a device capability (AOQ has no x86_64 library) |
| debug toggles | device diagnostics |
| lifetime usage/cost totals | per-device measurements; summing would double count |
| logs, issue reports, in-flight streaming messages | not facts yet / diagnostics |

---

## 10. What phase 2 changed in the rest of the app

1. **Deletes are tombstones.** `ChatRepository.deleteChat/deleteMessage` soft
   delete, `deleteChat` also tombstones the messages; every DAO read filters
   `deleted = 0`; `find` has an unfiltered `findRow` for the sync adapter.
2. **Messages are stamped.** `addMessage`/`updateMessage` write `updatedAt` and
   `updatedBy`; a streaming message is queued only when it is final.
3. **Memory dedupe.** `MemoryDedupe` resolves `(kind, subject)` collisions on a
   pull, deleting the loser locally and on the server; a tombstoned twin is
   removed before the incoming row is inserted (the unique index).
4. **Settings stamps** are persisted per field (`cloud_sync_state`), so an offline
   edit is not overwritten by an older remote value.
5. **Memory eviction tombstones.** Pruning at the 400-fact cap queues deletes,
   otherwise the next pull would re-download the pruned facts.
6. **Prompt migration** only queues a change when the text actually changed.
7. **Sign-in is Credential Manager**, never the deprecated GoogleSignInClient;
   the web client id comes from the generated resource.
8. **A pulled chat is updated in place.** `ChatDao` no longer uses
   `@Insert(REPLACE)`: REPLACE deletes the row first and the messages cascade on
   that delete, so re-writing a chat erased its history (the message watermark had
   already passed it). The adapter updates and inserts only when the row is new.
9. **Seed on sign-in** (`SyncSeed`, §7), so the Settings promise "signing in backs
   up this device" is true for data that predates the account.
10. **The recorder gate** keeps a signed-out install identical to the old app:
    writes are stamped, nothing is queued, and the seed uploads them later.
11. **Purge is fail-closed**: it runs only when the account's device list was
    actually read (`devices == null` aborts it), and it asks for tombstones
    (`SyncLocalSource.tombstones`), not for the oldest page of rows.
12. **Every Firestore failure is a `SyncRemoteException` with a kind**
    (`TRANSIENT` / `DOCUMENT_REJECTED` / `ACCOUNT_DENIED` / `MISCONFIGURED`): a
    transient error stops the batch, a rejected document is skipped and counted,
    and a permission/auth failure aborts the batch and surfaces its message
    instead of reporting success. `SyncLimits` caps every uploaded string to what
    the rules accept, so an over-long value cannot be a rejected document.
13. **One shared `SkewClock`** for the recorders and the service, so the offset a
    pull learns reaches the next local edit.
14. **Remote settings are applied field by field inside the DataStore edit**
    (`applyRemoteFields`), so a concurrent change (the API key included) is never
    reverted by a snapshot taken outside it.
15. **Memory eviction ignores tombstones** (`MemoryEviction`), so the cap frees
    slots instead of re-queueing deletes of already-deleted rows.
16. **The seed pages forward** (`SyncSeeder`) from the account cursor and refuses to
    advance it when the queue gate is closed, so a library larger than a batch is
    complete and a worker that beats the auth listener cannot skip it.
17. **The profile identity is changeable but bounded**, so a Google name or email
    change does not deny every write; `createdAt` stays immutable.
18. **A tombstone is bounded** (`deleted == true` and at most eight keys), so the
    tombstone short-circuit in the validators cannot be used to store an unbounded
    body.
19. **The tutor record's path is `…/tutor_progress/state`**: five segments was an
    invalid document reference and threw at runtime, so the tutor record could
    never sync.
20. **Signing into a different account asks first** (`AccountSwitch`), and the
    device's last account is remembered.
21. **The flush's retry is the worker's `Result.retry()`**, because enqueueing
    another unique work request while the worker runs is a no-op with `KEEP`.

Remaining risks: the tutor record is still one blob (concurrent lessons lose one
summary rewrite); `app/schemas/` is git-ignored so migrations are guarded by
`SyncMigrationSqlTest` rather than a schema diff; Firebase BoM 35.2.0 needs
`-Xskip-metadata-version-check` until Kotlin is bumped.

---

## 11. Firestore security rules

`docs/firestore.rules` is deployed by hand:
`firebase deploy --only firestore:rules` (or paste it in the console). It denies
everything outside the caller's subtree, requires the sync metadata, caps string
sizes, accepts a metadata-only tombstone and lets the retention purge delete one.
Until it is published the default production database denies every read, and the
app reports that as "publish the security rules".

The rules are **executed** by `tools/firestore-rules-test/rules.test.cjs` on the
Firestore emulator (`run.ps1` starts it): profile create/update, the Google
identity changing, a live chat, a tombstone, an over-long message, the retention
delete, another user's subtree and a signed-out client. `cloud/FirestoreRulesLintTest`
is a lint, not an evaluation: it compares the documents the adapter writes with
the fields the rules require, which keeps the two in step between emulator runs.

---

## 12. Code map

| File | Content |
| --- | --- |
| `sync/SyncModel.kt` | collections, keys, stamps, paths |
| `sync/MergeResolver.kt` | merge rule, tombstones, retention |
| `sync/SkewClock.kt` | clock correction |
| `sync/SyncOutbox.kt`, `sync/OutboxGateway.kt` | queue rules and the engine's seam |
| `sync/SyncEngine.kt` | flush/pull/apply/purge |
| `sync/SyncPayloads.kt`, `sync/SettingsSync.kt` | payloads, mapping, per-field merge |
| `cloud/CloudSyncService.kt` | accounts, cycle, listeners, status |
| `cloud/FirestoreSyncRemote.kt` | transactions, incremental queries, profile |
| `cloud/RoomSyncLocalSource.kt`, `cloud/TutorProgressLocalSource.kt` | local side, dedupe, tombstone writes |
| `cloud/OutboxStore.kt`, `cloud/CloudStateStore.kt` | durable queue, device/cursors/stamps |
| `cloud/GoogleSignIn.kt` | Credential Manager sign-in |
| `cloud/SyncWorker.kt`, `cloud/SyncPolicy.kt` | WorkManager, scheduling and worker decisions |
| `cloud/MemoryDedupe.kt`, `cloud/FirestoreDocuments.kt` | dedupe rule, JSON ↔ Firestore |
| `cloud/SyncSeeder.kt` | the paged seed walk and its gate |
| `sync/SyncLimits.kt` | the write caps the rules accept |
| `cloud/SyncPolicy.kt` | scheduling, worker outcome, `SyncGate`, `SyncSeed`, `SyncReport` |
| `memory/MemoryEviction.kt` | which facts the cap drops |
| `ui/settings/CloudSyncSection.kt` | the Settings area |
| `data/db/Queries.kt`, `Daos.kt`, `SyncMigrations.kt` | tombstone SQL, outbox table, migrations |
