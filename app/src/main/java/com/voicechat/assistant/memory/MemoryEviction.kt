package com.voicechat.assistant.memory

import com.voicechat.assistant.data.db.MemoryFactEntity

/**
 * Which facts to drop when the 400-fact cap is exceeded.
 *
 * Pinned facts are never chosen, and neither are tombstones: a tombstone is
 * already invisible, so evicting one neither frees a useful slot nor reduces the
 * live count, and queueing its delete again would be pure noise. The oldest and
 * least used live fact goes first.
 */
object MemoryEviction {

    fun choose(rows: List<MemoryFactEntity>, excess: Int): List<MemoryFactEntity> {
        if (excess <= 0) return emptyList()
        return rows.asSequence()
            .filter { !it.deleted && !it.pinned }
            .sortedWith(compareBy({ it.lastUsedAt }, { it.useCount }, { it.updatedAt }))
            .take(excess)
            .toList()
    }
}
