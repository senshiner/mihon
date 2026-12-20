package eu.kanade.tachiyomi.ui.reader.translate

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * Translates chapters right after their download finishes, so a downloaded
 * chapter is already translated when opened from the local source. Watches
 * the stock download instead of replacing it: the original download stays
 * untouched, and the translated copy lands in the local source as a CBZ.
 */
@Inject
@SingleIn(AppScope::class)
class ChapterTranslateManager(
    private val context: Context,
    private val readerPreferences: ReaderPreferences,
    private val storageManager: StorageManager,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<Long, Job>()

    private val _progress = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** Translation progress by chapter id, for example "12/73". */
    val progress = _progress.asStateFlow()

    /**
     * Queues translation for [chapter] once [download] reaches DOWNLOADED.
     * A chapter that is already downloaded translates straight away.
     * [chapterFile] resolves the downloaded folder or CBZ at that point.
     */
    fun translateAfterDownload(
        manga: Manga,
        chapter: Chapter,
        download: Download?,
        chapterFile: suspend () -> UniFile?,
    ) {
        synchronized(jobs) {
            if (jobs[chapter.id]?.isActive == true) return
            jobs[chapter.id] = scope.launch {
                try {
                    if (download != null) {
                        val state = download.statusFlow.first {
                            it == Download.State.DOWNLOADED || it == Download.State.ERROR
                        }
                        if (state == Download.State.ERROR) {
                            notify(chapter, "Download failed, translation skipped", ongoing = false)
                            return@launch
                        }
                    }
                    val file = chapterFile()
                    if (file == null) {
                        notify(chapter, "Downloaded chapter not found, translation skipped", ongoing = false)
                        return@launch
                    }
                    translate(manga, chapter, file)
                } catch (e: CancellationException) {
                    notify(chapter, "Chapter translation cancelled", ongoing = false)
                    throw e
                } catch (e: Exception) {
                    notify(chapter, "Chapter translation failed: ${e.message}", ongoing = false)
                } finally {
                    _progress.update { it - chapter.id }
                    synchronized(jobs) { jobs.remove(chapter.id) }
                }
            }
        }
    }

    fun cancel(chapterId: Long) {
        synchronized(jobs) { jobs[chapterId]?.cancel() }
    }

    private suspend fun translate(manga: Manga, chapter: Chapter, chapterFile: UniFile) {
        val outputDir = File(
            context.getExternalFilesDir(null),
            "MihonTranslated/" +
                ChapterTranslator.sanitize(manga.title) + "/" +
                ChapterTranslator.sanitize(chapter.name),
        )
        notify(chapter, "Translating chapter...", ongoing = true)
        val savedTo = ChapterTranslator().translateDownloadedChapter(
            chapterFile = chapterFile,
            outputDir = outputDir,
            mangaTitle = manga.title,
            chapterName = chapter.name,
            localSourceDir = runCatching { storageManager.getLocalSourceDirectory() }.getOrNull(),
            sourceLanguage = readerPreferences.autoTranslateSourceLanguage.get(),
            targetLanguage = readerPreferences.autoTranslateTargetLanguage.get(),
            userGlossary = TranslationGlossary.parse(
                readerPreferences.autoTranslateGlossary.get(),
            ),
            glossaryFile = File(
                context.filesDir,
                "translate-glossaries/" + ChapterTranslator.sanitize(manga.title) + ".txt",
            ),
        ) { done, total ->
            _progress.update { it + (chapter.id to "$done/$total") }
            notify(chapter, "Translating chapter $done/$total", ongoing = true, done, total)
        }
        notify(chapter, "Translated chapter saved to $savedTo", ongoing = false)
    }

    private fun notify(
        chapter: Chapter,
        text: String,
        ongoing: Boolean,
        done: Int = 0,
        total: Int = 0,
    ) {
        val notification = NotificationCompat.Builder(context, Notifications.CHANNEL_DOWNLOADER_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(chapter.name)
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .apply {
                if (ongoing && total > 0) setProgress(total, done, false)
            }
            .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID + (chapter.id % 1000).toInt(), notification)
    }

    companion object {
        private const val NOTIFICATION_ID = 9100
    }
}
