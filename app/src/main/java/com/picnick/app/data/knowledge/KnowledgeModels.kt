package com.picnick.app.data.knowledge

enum class KnowledgePackType(val wireName: String) {
    EVENTS("events"),
    VENUES("venues"),
    HOLIDAYS("holidays"),
    VISUAL_CONCEPTS("visual_concepts");

    companion object {
        fun fromWire(value: String): KnowledgePackType? =
            entries.firstOrNull { it.wireName.equals(value, ignoreCase = true) }
    }
}

data class KnowledgePackDescriptor(
    val packId: String,
    val type: KnowledgePackType,
    val region: String,
    val version: Int,
    val downloadUrl: String,
    val sha256: String? = null,
    val approxSizeKb: Int = 0
)

data class VenueEntry(
    val id: String,
    val name: String,
    val aliases: List<String>,
    val city: String,
    val lat: Double,
    val lon: Double,
    val radiusMeters: Double = 1200.0
)

data class PublicEventEntry(
    val id: String,
    val name: String,
    val series: String? = null,
    val aliases: List<String> = emptyList(),
    /** ISO 格式 YYYY-MM-DD */
    val startDate: String? = null,
    val endDate: String? = null,
    val venueId: String? = null,
    /** 系列常駐月份（1..12），供模糊或未收錄屆次推斷使用 */
    val typicalMonths: List<Int> = emptyList()
)

data class HolidayOccurrence(
    val year: Int,
    val startDate: String,
    val endDate: String
)

data class HolidayEntry(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val occurrences: List<HolidayOccurrence> = emptyList()
)

data class VisualConceptEntry(
    val id: String,
    val zhAliases: List<String>,
    val enCanonical: String,
    val promptMode: String = "en",
    val ambiguous: Boolean = false
)

data class KnowledgeSnapshot(
    val venuesById: Map<String, VenueEntry> = emptyMap(),
    val venues: List<VenueEntry> = emptyList(),
    val events: List<PublicEventEntry> = emptyList(),
    val holidays: List<HolidayEntry> = emptyList(),
    val visualConcepts: List<VisualConceptEntry> = emptyList(),
    val visualConceptsVersion: Int = 1,
    val installedPackVersions: Map<String, Int> = emptyMap()
) {
    val totalEntries: Int get() = venues.size + events.size + holidays.size + visualConcepts.size
}

sealed interface KnowledgeSyncState {
    data object Idle : KnowledgeSyncState
    data object Checking : KnowledgeSyncState
    data class Updated(val updatedCount: Int) : KnowledgeSyncState
    data class Error(val message: String, val isPermanentHttpError: Boolean = false) : KnowledgeSyncState
}
