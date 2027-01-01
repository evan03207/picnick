package com.picnick.app.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "picnick_settings")

data class IndexingPreferences(
    val isIndexingPaused: Boolean = false,
    val backgroundOnlyWhenChargingAndIdle: Boolean = true,
    val quickStartCompleted: Boolean = false,
    /** F-066：預設離線，使用者明確開啟後才會自動連網檢查。 */
    val autoUpdateKnowledgePacks: Boolean = false,
    val onboardingCompletedVersion: Int = 0,
    val enableVisualConceptLexicon: Boolean = true,
    val onboardingInProgress: Boolean = false,
    val searchDebounceMs: Long = AppPreferences.DEFAULT_SEARCH_DEBOUNCE_MS,
    val enableSearchResultCache: Boolean = true
)

class AppPreferences(private val context: Context) {
    private object Keys {
        val INDEXING_PAUSED = booleanPreferencesKey("indexing_paused")
        val BG_CHARGING_IDLE = booleanPreferencesKey("bg_charging_idle")
        val QUICK_START_DONE = booleanPreferencesKey("quick_start_done")
        val AUTO_UPDATE_KNOWLEDGE = booleanPreferencesKey("auto_update_knowledge")
        val ONBOARDING_COMPLETED_VERSION = intPreferencesKey("onboarding_completed_version")
        val ENABLE_VISUAL_CONCEPT_LEXICON = booleanPreferencesKey("enable_visual_concept_lexicon")
        val ONBOARDING_IN_PROGRESS = booleanPreferencesKey("onboarding_in_progress")
        val SEARCH_DEBOUNCE_MS = longPreferencesKey("search_debounce_ms")
        val ENABLE_SEARCH_RESULT_CACHE = booleanPreferencesKey("enable_search_result_cache")
        val DEFERRED_INDEXING = intPreferencesKey("deferred_indexing")
    }

    val preferences: Flow<IndexingPreferences> = context.dataStore.data.map { prefs ->
        IndexingPreferences(
            isIndexingPaused = prefs[Keys.INDEXING_PAUSED] ?: false,
            backgroundOnlyWhenChargingAndIdle = prefs[Keys.BG_CHARGING_IDLE] ?: true,
            quickStartCompleted = prefs[Keys.QUICK_START_DONE] ?: false,
            autoUpdateKnowledgePacks = prefs[Keys.AUTO_UPDATE_KNOWLEDGE] ?: false,
            onboardingCompletedVersion = prefs[Keys.ONBOARDING_COMPLETED_VERSION] ?: 0,
            enableVisualConceptLexicon = prefs[Keys.ENABLE_VISUAL_CONCEPT_LEXICON] ?: true,
            onboardingInProgress = prefs[Keys.ONBOARDING_IN_PROGRESS] ?: false,
            searchDebounceMs = (prefs[Keys.SEARCH_DEBOUNCE_MS] ?: DEFAULT_SEARCH_DEBOUNCE_MS).coerceIn(0L, 2_000L),
            enableSearchResultCache = prefs[Keys.ENABLE_SEARCH_RESULT_CACHE] ?: true
        )
    }

    suspend fun setIndexingPaused(paused: Boolean) {
        context.dataStore.edit {
            it[Keys.INDEXING_PAUSED] = paused
            // 手動暫停優先：解鎖後不可自動接續先前讓出的索引
            if (paused) it.remove(Keys.DEFERRED_INDEXING)
        }
    }

    /**
     * 記下因鎖屏而讓出、待解鎖或接電後接續的自動索引。
     * [limit] 為即時索引剩餘的張數上限，或 [DEFERRED_BACKGROUND]；後者不會蓋掉前者。
     * 使用者已暫停時不記錄並回傳 false。
     */
    suspend fun deferIndexing(limit: Int): Boolean {
        var accepted = false
        context.dataStore.edit {
            accepted = it[Keys.INDEXING_PAUSED] != true
            if (accepted) it[Keys.DEFERRED_INDEXING] = maxOf(limit, it[Keys.DEFERRED_INDEXING] ?: limit)
        }
        return accepted
    }

    /** 取出並清除待接續的索引，同一筆只會被取得一次；沒有時為 null。 */
    suspend fun takeDeferredIndexing(): Int? {
        if (context.dataStore.data.first()[Keys.DEFERRED_INDEXING] == null) return null
        var taken: Int? = null
        context.dataStore.edit {
            taken = it[Keys.DEFERRED_INDEXING]
            it.remove(Keys.DEFERRED_INDEXING)
        }
        return taken
    }

    suspend fun setBackgroundChargingIdleOnly(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BG_CHARGING_IDLE] = enabled }
    }

    suspend fun markQuickStartCompleted() {
        context.dataStore.edit { it[Keys.QUICK_START_DONE] = true }
    }

    suspend fun setAutoUpdateKnowledgePacks(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_UPDATE_KNOWLEDGE] = enabled }
    }

    suspend fun setOnboardingCompletedVersion(version: Int) {
        context.dataStore.edit { it[Keys.ONBOARDING_COMPLETED_VERSION] = version }
    }

    suspend fun setEnableVisualConceptLexicon(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ENABLE_VISUAL_CONCEPT_LEXICON] = enabled }
    }

    suspend fun setOnboardingInProgress(inProgress: Boolean) {
        context.dataStore.edit { it[Keys.ONBOARDING_IN_PROGRESS] = inProgress }
    }

    suspend fun setSearchDebounceMs(ms: Long) {
        context.dataStore.edit { it[Keys.SEARCH_DEBOUNCE_MS] = ms.coerceIn(0L, 2_000L) }
    }

    suspend fun setEnableSearchResultCache(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ENABLE_SEARCH_RESULT_CACHE] = enabled }
    }

    companion object {
        const val CURRENT_ONBOARDING_VERSION = 1
        const val DEFAULT_SEARCH_DEBOUNCE_MS = 380L

        /** 讓出的是一般背景索引，沒有張數上限。 */
        const val DEFERRED_BACKGROUND = 0
    }
}
