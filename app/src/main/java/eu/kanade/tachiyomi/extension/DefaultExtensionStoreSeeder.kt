package eu.kanade.tachiyomi.extension

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import logcat.LogPriority
import mihon.domain.extension.repository.ExtensionStoreRepository
import tachiyomi.core.common.util.system.logcat

@Inject
@SingleIn(AppScope::class)
class DefaultExtensionStoreSeeder(
    private val sourcePreferences: SourcePreferences,
    private val repository: ExtensionStoreRepository,
) {

    suspend fun seedIfNeeded() {
        if (sourcePreferences.defaultExtensionStoreSeeded.get()) return

        // The user may already have added the store by hand; that counts as seeded,
        // so deleting it later does not bring it back.
        val alreadyAdded = repository.getAll().any { it.indexUrl == KEIYOUSHI_INDEX_URL }
        if (alreadyAdded) {
            sourcePreferences.defaultExtensionStoreSeeded.set(true)
            return
        }

        repository.insert(KEIYOUSHI_INDEX_URL)
            .onSuccess {
                sourcePreferences.defaultExtensionStoreSeeded.set(true)
            }
            .onFailure {
                // Leave the flag unset so a later launch retries, e.g. after coming back online.
                logcat(LogPriority.ERROR, it) { "Failed to seed the default extension store" }
            }
    }

    companion object {
        const val KEIYOUSHI_INDEX_URL = "https://github.com/keiyoushi/extensions/raw/repo/index.pb"
    }
}
