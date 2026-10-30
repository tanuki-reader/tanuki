package app.tanuki.core.domain.history.usecase

import app.tanuki.core.domain.history.model.ChapterHistory
import app.tanuki.core.domain.history.model.HistoryEntry
import app.tanuki.core.domain.history.repository.HistoryRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject

/**
 * Use case: put back a history entry [DeleteHistory] removed (the Activity list's Undo). Writes the same
 * row — id, chapter and read time — so the day it sits under doesn't change.
 */
interface RestoreHistory {
    suspend operator fun invoke(entry: HistoryEntry)

    @Inject
    @ContributesBinding(AppScope::class)
    class Default(
        private val historyRepository: HistoryRepository
    ) : RestoreHistory {
        override suspend fun invoke(entry: HistoryEntry) =
            historyRepository.upsertHistory(
                ChapterHistory(
                    id = entry.id,
                    chapterId = entry.chapterId,
                    mangaId = entry.manga.id,
                    readAt = entry.readAt
                )
            )
    }
}
