package com.newoether.agora.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Tor / Darknet settings, kept out of `SettingsManager` and `SettingsRepository` because both
 * are already at the repo's 800-line handwritten-Kotlin limit.
 *
 * `SettingsManager` owns this store and `SettingsRepository` publishes its values as ordinary
 * member StateFlows, keeping the repository easy to mock in generation-request tests.
 */
internal class OnionSettingsStore(private val context: Context) {
    val searchEnabled: Flow<Boolean> = context.dataStore.data.map { it[ONION_SEARCH_ENABLED] ?: false }
    val fetchEnabled: Flow<Boolean> = context.dataStore.data.map { it[ONION_FETCH_ENABLED] ?: false }
    val proxy: Flow<String> = context.dataStore.data.map { it[ONION_PROXY] ?: "localhost:9050" }

    suspend fun saveSearch(enabled: Boolean) { context.dataStore.edit { it[ONION_SEARCH_ENABLED] = enabled } }
    suspend fun saveFetch(enabled: Boolean) { context.dataStore.edit { it[ONION_FETCH_ENABLED] = enabled } }
    suspend fun saveProxy(proxy: String) { context.dataStore.edit { it[ONION_PROXY] = proxy } }
}
