package com.picnick.app.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "picnick_settings")

data class IndexingPreferences(
    val isIndexingPaused: Boolean = false,
    val backgroundOnlyWhenChargingAndIdle: Boolean = true,
    val quickStartCompleted: Boolean = false
)

class AppPreferences(private val context: Context) {
    private object Keys {
        val INDEXING_PAUSED = booleanPreferencesKey("indexing_paused")
        val BG_CHARGING_IDLE = booleanPreferencesKey("bg_charging_idle")
        val QUICK_START_DONE = booleanPreferencesKey("quick_start_done")
    }

    val preferences: Flow<IndexingPreferences> = context.dataStore.data.map { prefs ->
        IndexingPreferences(
            isIndexingPaused = prefs[Keys.INDEXING_PAUSED] ?: false,
            backgroundOnlyWhenChargingAndIdle = prefs[Keys.BG_CHARGING_IDLE] ?: true,
            quickStartCompleted = prefs[Keys.QUICK_START_DONE] ?: false
        )
    }

    suspend fun setIndexingPaused(paused: Boolean) {
        context.dataStore.edit { it[Keys.INDEXING_PAUSED] = paused }
    }

    suspend fun setBackgroundChargingIdleOnly(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BG_CHARGING_IDLE] = enabled }
    }

    suspend fun markQuickStartCompleted() {
        context.dataStore.edit { it[Keys.QUICK_START_DONE] = true }
    }
}
