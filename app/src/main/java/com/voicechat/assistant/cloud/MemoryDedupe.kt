package com.voicechat.assistant.cloud

import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.sync.MergeWinner
import com.voicechat.assistant.sync.MergeResolver
import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.sync.VersionStamp
import com.voicechat.assistant.tutor.ConversationMode

/**
 * `memory_facts` has a unique index on `(kind, subject)`, because saying "I live
 * in Berlin" twice must stay one fact. Two devices can still create that fact
 * independently under two UUIDs, and a pull would then try to insert a second row
 * with the same `(kind, subject)` and fail the unique index.
 *
 * So a pulled fact is first compared with the local row that already owns that
 * `(kind, subject)` and the loser is deleted — locally and, by queueing a
 * `DELETE`, on the server too. The survivor is chosen by the same rule as every
 * other conflict ([MergeResolver]: newer `updatedAt`, then the device id), which
 * keeps both devices on the same winner.
 *
 * A tombstoned local twin still occupies the unique index, so the winner is
 * written only after the loser row is removed.
 */
object MemoryDedupe {

    data class Decision(
        /** False when the local twin won and the incoming document must not be stored. */
        val writeIncoming: Boolean,
        /** A local row to remove before writing, because it holds the unique key. */
        val deleteLocalId: String? = null,
        /** The record whose remote document should be deleted, so the server converges. */
        val deleteRemoteId: String? = null,
    ) {
        val queuesRemoteDelete: Boolean get() = deleteRemoteId != null
    }

    fun decide(incoming: SyncRecord, twin: MemoryFactEntity?): Decision {
        require(incoming.key.collection == SyncCollection.MEMORY) { "not a memory record" }
        if (twin == null || twin.id == incoming.key.recordId) {
            return Decision(writeIncoming = true)
        }

        // A tombstoned twin is not a competing value, but it still holds the
        // unique key, so it has to go before the incoming row can be inserted.
        if (twin.deleted) {
            return Decision(
                writeIncoming = true,
                deleteLocalId = twin.id,
                deleteRemoteId = if (twin.updatedBy.isBlank()) null else twin.id,
            )
        }

        val localStamp = VersionStamp(twin.updatedAt, twin.updatedBy, deleted = false)
        val incomingWins = when {
            incoming.updatedAt != localStamp.updatedAt -> incoming.updatedAt > localStamp.updatedAt
            else -> incoming.updatedBy > localStamp.updatedBy
        }
        return if (incomingWins) {
            Decision(
                writeIncoming = true,
                deleteLocalId = twin.id,
                // A twin that never reached the server has no document to delete.
                deleteRemoteId = twin.id.takeIf { twin.updatedBy.isNotBlank() },
            )
        } else {
            Decision(writeIncoming = false, deleteRemoteId = incoming.key.recordId)
        }
    }

    /** Reuses the record-level rule for callers that already have a [SyncRecord]. */
    fun decide(local: SyncRecord?, remote: SyncRecord, localPending: Boolean = false): MergeWinner =
        MergeResolver.decide(local, remote, localPending).winner
}
