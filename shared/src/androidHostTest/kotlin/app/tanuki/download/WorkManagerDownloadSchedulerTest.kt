package app.tanuki.download

import android.content.ContextWrapper
import app.tanuki.core.domain.common.service.Logger
import app.tanuki.core.domain.download.model.ChapterDownload
import app.tanuki.core.domain.download.repository.DownloadRepository
import app.tanuki.core.domain.settings.repository.SettingsRepository
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import kotlin.test.Test

class WorkManagerDownloadSchedulerTest {
    /**
     * F1 (docs/audit-2026-10-30.md): every launch used to start a foreground download run for an empty
     * queue. Nothing past the queue check is faked — the settings proxy and WorkManager (unavailable on
     * the host) both throw — so the test fails the moment an empty queue gets further than the check.
     */
    @Test
    fun `an empty queue starts no run`() =
        runTest {
            val downloads = proxy<DownloadRepository> { if (it == "observeQueue") flowOf(emptyList<ChapterDownload>()) else null }
            WorkManagerDownloadScheduler(
                context = ContextWrapper(null),
                applicationScope = this,
                settingsRepository = proxy<SettingsRepository> { null },
                downloadRepository = downloads,
                logger = proxy<Logger> { null },
            ).ensureRunning()
        }

    /** A stand-in answering only the methods [answer] returns non-null for, and throwing on the rest. */
    private inline fun <reified T : Any> proxy(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            answer(method.name) ?: error("${T::class.simpleName}.${method.name} was not expected")
        } as T
}
