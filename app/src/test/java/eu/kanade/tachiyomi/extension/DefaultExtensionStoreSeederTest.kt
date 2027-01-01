package eu.kanade.tachiyomi.extension

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class DefaultExtensionStoreSeederTest {

    private val preferences = SourcePreferences(InMemoryPreferenceStore())
    private val repository = FakeExtensionStoreRepository()
    private val seeder = DefaultExtensionStoreSeeder(preferences, repository)

    @Test
    fun `seeds the default store once`() = runBlocking {
        seeder.seedIfNeeded()
        seeder.seedIfNeeded()

        assertEquals(listOf(DefaultExtensionStoreSeeder.KEIYOUSHI_INDEX_URL), repository.inserted)
        assertTrue(preferences.defaultExtensionStoreSeeded.get())
    }

    @Test
    fun `failed seeding is retried on a later launch`() = runBlocking {
        repository.insertResult = Result.failure(RuntimeException("offline"))
        seeder.seedIfNeeded()
        assertFalse(preferences.defaultExtensionStoreSeeded.get())

        repository.insertResult = Result.success(Unit)
        seeder.seedIfNeeded()
        assertTrue(preferences.defaultExtensionStoreSeeded.get())
        assertEquals(2, repository.inserted.size)
    }

    @Test
    fun `store added by hand is not seeded again`() = runBlocking {
        repository.stores += store(DefaultExtensionStoreSeeder.KEIYOUSHI_INDEX_URL)

        seeder.seedIfNeeded()

        assertTrue(repository.inserted.isEmpty())
        assertTrue(preferences.defaultExtensionStoreSeeded.get())
    }

    private fun store(indexUrl: String) = ExtensionStore(
        indexUrl = indexUrl,
        name = "Keiyoushi",
        badgeLabel = "Keiyoushi",
        signingKey = "key",
        contact = ExtensionStore.Contact(website = indexUrl, discord = null),
        isLegacy = false,
        extensionListUrl = null,
        iconUrl = null,
    )

    private class FakeExtensionStoreRepository : ExtensionStoreRepository {
        val inserted = mutableListOf<String>()
        val stores = mutableListOf<ExtensionStore>()
        var insertResult: Result<Unit> = Result.success(Unit)

        override suspend fun insert(indexUrl: String): Result<Unit> {
            inserted += indexUrl
            return insertResult
        }

        override suspend fun insertFromPreference(indexUrl: String, name: String) = Unit

        override suspend fun upsert(store: ExtensionStore) = Unit

        override suspend fun refreshAll() = Unit

        override suspend fun fetchExtensions(): List<Extension.Available> = emptyList()

        override suspend fun getAll(): List<ExtensionStore> = stores

        override fun getAllAsFlow(): Flow<List<ExtensionStore>> = flowOf(stores)

        override fun getCountAsFlow(): Flow<Long> = flowOf(stores.size.toLong())

        override suspend fun remove(indexUrl: String) = Unit
    }
}
