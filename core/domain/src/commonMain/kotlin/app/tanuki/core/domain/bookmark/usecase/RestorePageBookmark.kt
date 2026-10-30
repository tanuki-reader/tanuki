package app.tanuki.core.domain.bookmark.usecase

import app.tanuki.core.domain.bookmark.model.PageBookmark
import app.tanuki.core.domain.bookmark.repository.PageBookmarkRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject

/**
 * Use case: put back a bookmark [DeletePageBookmark] removed (the Bookmarks list's Undo). Writes the same
 * bookmark — id, page, creation time and thumbnail — so it returns to its place in the newest-first order.
 */
interface RestorePageBookmark {
    suspend operator fun invoke(bookmark: PageBookmark)

    @Inject
    @ContributesBinding(AppScope::class)
    class Default(
        private val repository: PageBookmarkRepository
    ) : RestorePageBookmark {
        override suspend fun invoke(bookmark: PageBookmark) = repository.add(bookmark)
    }
}
