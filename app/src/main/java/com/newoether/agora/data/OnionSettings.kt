package com.newoether.agora.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import com.newoether.agora.data.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Tor / Darknet settings, kept out of `SettingsManager` and `SettingsRepository` because both
 * are already at the repo's 800-line handwritten-Kotlin limit.
 *
 * The store owns the preferences; the extensions expose them under the names the UI and
 * `GenerationRequestBuilder` expect (`settingsManager.onionSearchEnabled`,
 * `settings.onionSearchEnabled`, `settings.setOnionProxy`).
 */
internal class OnionSettingsStore(private val context: Context) {
    val searchEnabled: Flow<Boolean> = context.dataStore.data.map { it[ONION_SEARCH_ENABLED] ?: false }
    val fetchEnabled: Flow<Boolean> = context.dataStore.data.map { it[ONION_FETCH_ENABLED] ?: false }
    val proxy: Flow<String> = context.dataStore.data.map { it[ONION_PROXY] ?: "localhost:9050" }

    suspend fun saveSearch(enabled: Boolean) { context.dataStore.edit { it[ONION_SEARCH_ENABLED] = enabled } }
    suspend fun saveFetch(enabled: Boolean) { context.dataStore.edit { it[ONION_FETCH_ENABLED] = enabled } }
    suspend fun saveProxy(proxy: String) { context.dataStore.edit { it[ONION_PROXY] = proxy } }
}

val SettingsManager.onionSearchEnabled: Flow<Boolean>
    get() = onionStore.searchEnabled

val SettingsManager.onionFetchEnabled: Flow<Boolean>
    get() = onionStore.fetchEnabled

val SettingsManager.onionProxy: Flow<String>
    get() = onionStore.proxy

suspend fun SettingsManager.saveOnionSearchEnabled(enabled: Boolean) = onionStore.saveSearch(enabled)

suspend fun SettingsManager.saveOnionFetchEnabled(enabled: Boolean) = onionStore.saveFetch(enabled)

suspend fun SettingsManager.saveOnionProxy(proxy: String) = onionStore.saveProxy(proxy)

val SettingsRepository.onionSearchEnabled: StateFlow<Boolean>
    get() = publication.hot(settingsManager.onionSearchEnabled, false)

val SettingsRepository.onionFetchEnabled: StateFlow<Boolean>
    get() = publication.hot(settingsManager.onionFetchEnabled, false)

val SettingsRepository.onionProxy: StateFlow<String>
    get() = publication.hot(settingsManager.onionProxy, "localhost:9050")

fun SettingsRepository.setOnionSearchEnabled(enabled: Boolean) =
    scope.launch { settingsManager.saveOnionSearchEnabled(enabled) }

fun SettingsRepository.setOnionFetchEnabled(enabled: Boolean) =
    scope.launch { settingsManager.saveOnionFetchEnabled(enabled) }

fun SettingsRepository.setOnionProxy(proxy: String) =
    scope.launch { settingsManager.saveOnionProxy(proxy) }
