package com.picnick.app.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "picnick_settings")

data class IndexingPreferences(
    val isIndexingPaused: Boolean = false,
    val backgroundOnlyWhenChargingAndIdle: Boolean = true,
    val quickStartCompleted: Boolean = false,
    val autoUpdateKnowledgePacks: Boolean = true,
    val onboardingCompletedVersion: Int = 0,
    val enableVisualConceptLexicon: Boolean = true,
    val onboardingInProgress: Boolean = false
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
    }

    val preferences: Flow<IndexingPreferences> = context.dataStore.data.map { prefs ->
        IndexingPreferences(
            isIndexingPaused = prefs[Keys.INDEXING_PAUSED] ?: false,
            backgroundOnlyWhenChargingAndIdle = prefs[Keys.BG_CHARGING_IDLE] ?: true,
            quickStartCompleted = prefs[Keys.QUICK_START_DONE] ?: false,
            autoUpdateKnowledgePacks = prefs[Keys.AUTO_UPDATE_KNOWLEDGE] ?: true,
            onboardingCompletedVersion = prefs[Keys.ONBOARDING_COMPLETED_VERSION] ?: 0,
            enableVisualConceptLexicon = prefs[Keys.ENABLE_VISUAL_CONCEPT_LEXICON] ?: true,
            onboardingInProgress = prefs[Keys.ONBOARDING_IN_PROGRESS] ?: false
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

    companion object {
        const val CURRENT_ONBOARDING_VERSION = 1
    }
}
