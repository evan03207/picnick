package com.picnick.app.domain

import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.VenueEntry
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class InferredDateRange(
    val key: String,
    val label: String,
    val startMillis: Long,
    val endMillis: Long
)

data class InferredLocation(
    val key: String,
    val label: String,
    val lat: Double,
    val lon: Double,
    val radiusMeters: Double
)

data class InferredMonthRule(
    val key: String,
    val label: String,
    val months: Set<Int>
)

data class InferredChip(
    val key: String,
    val label: String
)

data class ParsedQuery(
    val rawQuery: String,
    val residualQuery: String,
    val dateRanges: List<InferredDateRange> = emptyList(),
    val monthRules: List<InferredMonthRule> = emptyList(),
    val locations: List<InferredLocation> = emptyList(),
    val chips: List<InferredChip> = emptyList()
) {
    val hasInferences: Boolean
        get() = dateRanges.isNotEmpty() || monthRules.isNotEmpty() || locations.isNotEmpty()
}

/**
 * 離線查詢意圖解析器：
 * 根據本機已下載的公開活動／場館／節日知識包，將自然語言查詢拆解為
 * 「推斷時間區間／常駐月份」＋「推斷地點座標半徑」＋「剩餘語意／OCR 關鍵字」。
 * 所有推斷皆產生可由使用者一鍵關閉的晶片，避免過度過濾。
 */
object OfflineQueryParser {
    private val yearRegex = Regex("""(20\d{2})""")
    private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L

    /**
     * 節日包把這些食物列為節日別名，但搜尋時通常是在找照片內容。
     * 規則放在程式而非只改內建資料，裝置上已下載的舊節日包才會有相同結果。
     */
    private val FOOD_HOLIDAY_ALIASES = setOf("烤肉", "燒烤")

    internal fun isFoodHolidayAlias(alias: String): Boolean = alias.trim() in FOOD_HOLIDAY_ALIASES

    /** [foodAliasesAsHolidays] 用於使用者手動指定「活動／地點」範圍，此時食物別名仍代表節日。 */
    fun parse(
        rawQuery: String,
        snapshot: KnowledgeSnapshot,
        dismissedKeys: Set<String> = emptySet(),
        nowMillis: Long = System.currentTimeMillis(),
        foodAliasesAsHolidays: Boolean = false
    ): ParsedQuery {
        val trimmed = rawQuery.trim()
        if (trimmed.isBlank() || snapshot.totalEntries == 0) {
            return ParsedQuery(rawQuery = trimmed, residualQuery = trimmed)
        }

        val currentYear = Calendar.getInstance().apply { timeInMillis = nowMillis }.get(Calendar.YEAR)
        val explicitYear = extractTargetYear(trimmed, currentYear)

        var residual = trimmed
        val dateRanges = mutableListOf<InferredDateRange>()
        val monthRules = mutableListOf<InferredMonthRule>()
        val locations = mutableListOf<InferredLocation>()
        val chips = mutableListOf<InferredChip>()

        fun addVenue(venue: VenueEntry, keyPrefix: String) {
            val key = "${keyPrefix}_venue_${venue.id}"
            if (key in dismissedKeys) return
            if (locations.any { it.key == key }) return
            val label = "地點：${venue.name}"
            locations += InferredLocation(
                key = key,
                label = label,
                lat = venue.lat,
                lon = venue.lon,
                radiusMeters = venue.radiusMeters
            )
            chips += InferredChip(key = key, label = label)
        }

        // 1. 匹配公開活動（依別名長度由長到短，優先精準屆次）
        for (event in snapshot.events) {
            val terms = (listOf(event.name) + event.aliases + listOfNotNull(event.series))
                .filter { it.isNotBlank() }
                .sortedByDescending { it.length }

            val matched = terms.firstOrNull { trimmed.contains(it, ignoreCase = true) } ?: continue
            residual = residual.replace(matched, " ", ignoreCase = true)

            if (event.startDate != null && event.endDate != null) {
                val startMs = parseIsoDateStart(event.startDate)
                val endMs = parseIsoDateEnd(event.endDate)
                if (startMs != null && endMs != null) {
                    val key = "event_date_${event.id}"
                    if (key !in dismissedKeys) {
                        val label = "時間：${event.startDate} ~ ${event.endDate}"
                        dateRanges += InferredDateRange(
                            key = key,
                            label = label,
                            startMillis = startMs - ONE_DAY_MS, // 前後放寬 ±1 天容錯
                            endMillis = endMs + ONE_DAY_MS
                        )
                        chips += InferredChip(key = key, label = label)
                    }
                }
            } else if (event.typicalMonths.isNotEmpty()) {
                val key = "event_months_${event.id}"
                if (key !in dismissedKeys) {
                    val monthStr = event.typicalMonths.sorted().joinToString("/") { "${it}月" }
                    val label = "常見月份：$monthStr"
                    monthRules += InferredMonthRule(
                        key = key,
                        label = label,
                        months = event.typicalMonths.toSet()
                    )
                    chips += InferredChip(key = key, label = label)
                }
            }

            event.venueId?.let { vid ->
                snapshot.venuesById[vid]?.let { venue -> addVenue(venue, "event_${event.id}") }
            }
        }

        // 2. 匹配節日
        for (holiday in snapshot.holidays) {
            val aliases = holiday.aliases.filter { foodAliasesAsHolidays || !isFoodHolidayAlias(it) }
            val terms = (listOf(holiday.name) + aliases)
                .filter { it.isNotBlank() }
                .sortedByDescending { it.length }
            val matched = terms.firstOrNull { trimmed.contains(it, ignoreCase = true) } ?: continue
            residual = residual.replace(matched, " ", ignoreCase = true)

            val targetOccurrences = if (explicitYear != null) {
                holiday.occurrences.filter { it.year == explicitYear }
            } else {
                holiday.occurrences.sortedByDescending { it.year }.take(3)
            }

            targetOccurrences.forEach { occ ->
                val startMs = parseIsoDateStart(occ.startDate) ?: return@forEach
                val endMs = parseIsoDateEnd(occ.endDate) ?: return@forEach
                val key = "holiday_${holiday.id}_${occ.year}"
                if (key !in dismissedKeys) {
                    val label = "${holiday.name}（${occ.year}）"
                    dateRanges += InferredDateRange(
                        key = key,
                        label = label,
                        startMillis = startMs - ONE_DAY_MS,
                        endMillis = endMs + ONE_DAY_MS
                    )
                    chips += InferredChip(key = key, label = label)
                }
            }
        }

        // 3. 匹配地標與場館
        for (venue in snapshot.venues) {
            val terms = (listOf(venue.name) + venue.aliases)
                .filter { it.isNotBlank() }
                .sortedByDescending { it.length }
            val matched = terms.firstOrNull { trimmed.contains(it, ignoreCase = true) } ?: continue
            residual = residual.replace(matched, " ", ignoreCase = true)
            addVenue(venue, "direct")
        }

        return ParsedQuery(
            rawQuery = trimmed,
            residualQuery = residual.replace(Regex("\\s+"), " ").trim(),
            dateRanges = dateRanges,
            monthRules = monthRules,
            locations = locations,
            chips = chips
        )
    }

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return r * c
    }

    private fun extractTargetYear(query: String, currentYear: Int): Int? {
        yearRegex.find(query)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return when {
            query.contains("今年") -> currentYear
            query.contains("去年") -> currentYear - 1
            query.contains("前年") -> currentYear - 2
            else -> null
        }
    }

    private fun parseIsoDateStart(iso: String): Long? = runCatching {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getDefault() }
        fmt.parse(iso)?.time
    }.getOrNull()

    private fun parseIsoDateEnd(iso: String): Long? =
        parseIsoDateStart(iso)?.let { it + ONE_DAY_MS - 1L }
}
