package com.picnick.app.domain

import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.local.EventCandidateRow
import com.picnick.app.data.local.EventLabelEntity
import java.util.Calendar

data class EventCapsule(
    val eventKey: String,
    val title: String,
    val isCustomNamed: Boolean,
    val startMillis: Long,
    val endMillis: Long,
    val dateLabel: String,
    val locationLabel: String?,
    val photoCount: Int,
    val coverUri: String,
    val coverUris: List<String> = listOf(coverUri)
)

/**
 * 純離線自動「事件膠囊」聚類引擎：
 * 依時間順序把間隔 <= 4 小時、且至少拍了 4 張的連續密集拍攝打包成一場活動，
 * 優先套用使用者自訂名稱 → 知識包公開活動／場館名稱 → 自動日期＋地點標題。
 */
object EventClusterEngine {
    private const val MAX_GAP_MILLIS = 4L * 60L * 60L * 1000L
    private const val MIN_PHOTOS_PER_EVENT = 4
    private const val MAX_CAPSULES = 30

    fun buildCapsules(
        rows: List<EventCandidateRow>,
        customLabels: List<EventLabelEntity>,
        knowledge: KnowledgeSnapshot
    ): List<EventCapsule> {
        if (rows.isEmpty()) return emptyList()
        val labelMap = customLabels.associateBy { it.eventKey }
        val cal = Calendar.getInstance()

        val clusters = mutableListOf<MutableList<EventCandidateRow>>()
        var current = mutableListOf<EventCandidateRow>()
        var lastTime = -1L

        for (row in rows) {
            if (current.isEmpty() || row.dateTakenMillis - lastTime <= MAX_GAP_MILLIS) {
                current.add(row)
            } else {
                if (current.size >= MIN_PHOTOS_PER_EVENT) clusters.add(current)
                current = mutableListOf(row)
            }
            lastTime = row.dateTakenMillis
        }
        if (current.size >= MIN_PHOTOS_PER_EVENT) clusters.add(current)

        return clusters
            .sortedByDescending { it.first().dateTakenMillis }
            .take(MAX_CAPSULES)
            .map { group ->
                val start = group.first().dateTakenMillis
                val end = group.last().dateTakenMillis
                cal.timeInMillis = start
                val year = cal.get(Calendar.YEAR)
                val month = cal.get(Calendar.MONTH) + 1
                val day = cal.get(Calendar.DAY_OF_MONTH)
                val hourBucket = cal.get(Calendar.HOUR_OF_DAY) / 6
                val eventKey = "evt_${year}_${month}_${day}_$hourBucket"

                val topCity = group.mapNotNull { it.cityName }
                    .groupingBy { it }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key

                // 取群組 GPS 中位數座標（lat/lon 各自排序取中位數）避免單張飄移
                val medianLat = group.mapNotNull { it.latitude }.sorted().medianOrNull()
                val medianLon = group.mapNotNull { it.longitude }.sorted().medianOrNull()
                val matchedVenue = if (medianLat != null && medianLon != null) {
                    knowledge.venues.firstOrNull { venue ->
                        OfflineQueryParser.distanceMeters(
                            medianLat,
                            medianLon,
                            venue.lat,
                            venue.lon
                        ) <= venue.radiusMeters
                    }
                } else null

                val knowledgeEventName = if (matchedVenue != null) {
                    knowledge.events.firstOrNull { evt ->
                        evt.venueId == matchedVenue.id && (evt.typicalMonths.isEmpty() || month in evt.typicalMonths)
                    }?.name
                } else null

                val locLabel = matchedVenue?.name ?: topCity
                val customTitle = labelMap[eventKey]?.customTitle?.takeIf { it.isNotBlank() }
                val autoTitle = when {
                    knowledgeEventName != null -> "${month}月${day}日 $knowledgeEventName"
                    locLabel != null -> "${month}月${day}日 $locLabel"
                    else -> "${year}/${month}/${day} 拍攝活動"
                }

                val coverUris = pickCoverUris(group, maxCount = 3)
                EventCapsule(
                    eventKey = eventKey,
                    title = customTitle ?: autoTitle,
                    isCustomNamed = customTitle != null,
                    startMillis = start,
                    endMillis = end,
                    dateLabel = "$year/$month/$day",
                    locationLabel = locLabel,
                    photoCount = group.size,
                    coverUri = coverUris.first(),
                    coverUris = coverUris
                )
            }
    }

    private fun pickCoverUris(group: List<EventCandidateRow>, maxCount: Int = 3): List<String> {
        if (group.size <= maxCount) {
            return group.map { it.contentUri }.distinct()
        }
        val mid = group.size / 2
        val firstQuarter = group.size / 4
        val thirdQuarter = (group.size * 3) / 4
        return listOf(
            group[mid].contentUri,
            group[firstQuarter].contentUri,
            group[thirdQuarter].contentUri
        ).distinct()
    }

    private fun List<Double>.medianOrNull(): Double? {
        if (isEmpty()) return null
        val mid = size / 2
        return if (size % 2 == 1) this[mid] else (this[mid - 1] + this[mid]) / 2.0
    }
}
