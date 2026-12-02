package com.voicechat.assistant.cloud

import com.voicechat.assistant.sync.SyncCollection
import com.voicechat.assistant.sync.SyncKey
import com.voicechat.assistant.sync.SyncLocalSource
import com.voicechat.assistant.sync.SyncRecord
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorStore

/**
 * The tutor learning record is not a Room table: it is one serialized value in
 * DataStore. It is still one synced document, so it implements the same local
 * seam and the engine treats it like everything else.
 */
class TutorProgressLocalSource(
    private val store: TutorStore,
    private val mode: ConversationMode = ConversationMode.SPANISH_TUTOR,
) : SyncLocalSource {

    private fun key(mode: ConversationMode?) = SyncKey.progress(mode ?: this.mode)

    override suspend fun read(key: SyncKey): SyncRecord? =
        store.syncRecord()?.copy(key = key(key.mode))

    override suspend fun write(record: SyncRecord) {
        store.applyRemote(record.copy(key = key(record.key.mode)))
    }

    override suspend fun list(
        collection: SyncCollection,
        mode: ConversationMode?,
        since: Long,
        limit: Int,
    ): List<SyncRecord> {
        if (collection != SyncCollection.TUTOR_PROGRESS) return emptyList()
        val record = store.syncRecord()?.copy(key = key(mode)) ?: return emptyList()
        return if (record.updatedAt > since) listOf(record) else emptyList()
    }

    override suspend fun tombstones(
        collection: SyncCollection,
        mode: ConversationMode?,
        limit: Int,
    ): List<SyncRecord> {
        if (collection != SyncCollection.TUTOR_PROGRESS) return emptyList()
        val record = store.syncRecord()?.copy(key = key(mode)) ?: return emptyList()
        return if (record.deleted) listOf(record) else emptyList()
    }

    override suspend fun tombstonesBefore(
        collection: SyncCollection,
        mode: ConversationMode?,
        cutoff: Long,
        limit: Int,
    ): List<SyncRecord> = tombstones(collection, mode, limit).filter { it.updatedAt < cutoff }

    override suspend fun purge(key: SyncKey) {
        store.dropRemoteCopy()
    }
}
