package com.picnick.app.domain

import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.SourceCount
import java.util.Calendar

sealed interface SuggestedTag {
    val key: String
    val label: String
    val matchedTerm: String

    data class Source(
        val sourceType: PhotoSourceType,
        override val matchedTerm: String,
        val count: Int
    ) : SuggestedTag {
        override val key: String = "src_${sourceType.key}"
        override val label: String = if (count > 0) "直接找${sourceType.label} ($count)" else "直接找${sourceType.label}"
    }

    data class WithText(
        override val matchedTerm: String
    ) : SuggestedTag {
        override val key: String = "with_text"
        override val label: String = "篩選：含文字"
    }

    data class Location(
        val placeName: String,
        override val matchedTerm: String,
        val count: Int
    ) : SuggestedTag {
        override val key: String = "loc_$placeName"
        override val label: String = if (count > 0) "地點：$placeName ($count)" else "地點：$placeName"
    }

    data class Bucket(
        val bucketName: String,
        override val matchedTerm: String,
        val count: Int
    ) : SuggestedTag {
        override val key: String = "bucket_$bucketName"
        override val label: String = if (count > 0) "資料夾：$bucketName ($count)" else "資料夾：$bucketName"
    }

    data class TimePreset(
        val range: TimeRangeFilter,
        val displayLabel: String,
        override val matchedTerm: String
    ) : SuggestedTag {
        override val key: String = "time_${range.name}"
        override val label: String = "時間：$displayLabel"
    }

    data class TimeYear(
        val year: Int,
        val startMillis: Long,
        val endMillis: Long,
        override val matchedTerm: String
    ) : SuggestedTag {
        override val key: String = "year_$year"
        override val label: String = "時間：${year}年"
    }
}

/**
 * 離線查詢意圖偵測與標籤推薦器（純 Kotlin）：
 * 偵測使用者輸入的關鍵字是否對應「來源類型（截圖／相機實拍／下載）」、「地點（台灣縣市／越南城市／場館）」、「資料夾」或「年份／時間」，
 * 在搜尋框下方推薦一鍵套用標籤，同時提供 `HybridSearchEngine` 的 `< 5 ms` 精準快速通道。
 */
object QueryIntentDetector {

    private val SCREENSHOT_TERMS = listOf("螢幕截圖", "手機截圖", "畫面截圖", "screenshots", "screenshot", "截圖")
    private val CAMERA_TERMS = listOf("相機實拍", "camera", "實拍", "相機", "原圖")
    private val DOWNLOAD_TERMS = listOf("網路存圖", "下載圖片", "downloaded", "download", "下載", "存圖")
    private val WITH_TEXT_TERMS = listOf("含文字", "有文字", "有字")

    private val KNOWN_PLACE_NAMES: List<String> = listOf(
        // 國家
        "台灣", "臺灣", "越南", "日本", "韓國",
        // 台灣 22 縣市（不含單字）
        "台北市", "臺北市", "台北", "臺北",
        "新北市", "新北",
        "桃園市", "桃園",
        "台中市", "臺中市", "台中", "臺中",
        "台南市", "臺南市", "台南", "臺南",
        "高雄市", "高雄",
        "基隆市", "基隆",
        "新竹市", "新竹縣", "新竹",
        "嘉義市", "嘉義縣", "嘉義",
        "苗栗縣", "苗栗",
        "彰化縣", "彰化",
        "南投縣", "南投",
        "雲林縣", "雲林",
        "屏東縣", "屏東",
        "宜蘭縣", "宜蘭",
        "花蓮縣", "花蓮",
        "台東縣", "臺東縣", "台東", "臺東",
        "澎湖縣", "澎湖",
        "金門縣", "金門",
        "連江縣", "馬祖",
        // 越南常見城市
        "胡志明市", "胡志明", "河內市", "河內", "峴港市", "峴港",
        "富國島", "會安", "芽莊", "大叻", "順化", "下龍灣", "沙壩", "寧平", "頭頓", "芹苴", "海防", "美奈"
    )

    private val YEAR_TOKEN_REGEX = Regex("""(?<!\d)(20[1-3]\d)年?(?!\d)""")
    private val PREFIX_TOKEN_REGEX = Regex("""^(地點|loc|city|資料夾|folder|bucket|時間|time|date|範圍|scope|類型|type)[:：]""", RegexOption.IGNORE_CASE)

    fun detect(
        rawQuery: String,
        currentFilter: SearchFilter,
        cityCounts: List<CityCount> = emptyList(),
        venues: List<String> = emptyList(),
        buckets: List<BucketCount> = emptyList(),
        sourceCounts: List<SourceCount> = emptyList(),
        nowMillis: Long = System.currentTimeMillis()
    ): List<SuggestedTag> {
        val cleaned = stripPrefixTokens(rawQuery).trim()
        if (cleaned.isEmpty()) return emptyList()

        val lowered = cleaned.lowercase()
        val tokens = cleaned.split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val results = mutableListOf<SuggestedTag>()
        val seenKeys = HashSet<String>()

        fun addTag(tag: SuggestedTag) {
            if (seenKeys.add(tag.key)) results.add(tag)
        }

        val sourceCountMap = sourceCounts.associate { it.sourceType to it.count }

        // 1. 來源類型推薦（截圖／相機實拍／下載）
        val activeSource = currentFilter.sourceType
            ?: if (currentFilter.onlyScreenshots) PhotoSourceType.SCREENSHOT else null

        if (activeSource != PhotoSourceType.SCREENSHOT) {
            findMatchingTerm(lowered, cleaned, SCREENSHOT_TERMS)?.let { term ->
                addTag(
                    SuggestedTag.Source(
                        sourceType = PhotoSourceType.SCREENSHOT,
                        matchedTerm = term,
                        count = sourceCountMap[PhotoSourceType.SCREENSHOT.key] ?: 0
                    )
                )
            }
        }
        if (activeSource != PhotoSourceType.CAMERA) {
            findMatchingTerm(lowered, cleaned, CAMERA_TERMS)?.let { term ->
                addTag(
                    SuggestedTag.Source(
                        sourceType = PhotoSourceType.CAMERA,
                        matchedTerm = term,
                        count = sourceCountMap[PhotoSourceType.CAMERA.key] ?: 0
                    )
                )
            }
        }
        if (activeSource != PhotoSourceType.DOWNLOADED) {
            findMatchingTerm(lowered, cleaned, DOWNLOAD_TERMS)?.let { term ->
                addTag(
                    SuggestedTag.Source(
                        sourceType = PhotoSourceType.DOWNLOADED,
                        matchedTerm = term,
                        count = sourceCountMap[PhotoSourceType.DOWNLOADED.key] ?: 0
                    )
                )
            }
        }
        if (!currentFilter.onlyWithText) {
            findMatchingTerm(lowered, cleaned, WITH_TEXT_TERMS)?.let { term ->
                addTag(SuggestedTag.WithText(matchedTerm = term))
            }
        }

        // 2. 地點推薦（優先使用者相簿內實際出現的城市與統計數量，再比對內建地名與場館）
        if (currentFilter.cityName == null) {
            val cityAgg = LinkedHashMap<String, Int>()
            for (c in cityCounts) {
                val localized = PlaceNameLocalizer.toChineseLabel(c.cityName).ifBlank { c.cityName.trim() }
                if (localized.isBlank()) continue
                val topCity = localized.substringBefore('·').trim()
                if (topCity.isNotBlank()) {
                    cityAgg[topCity] = (cityAgg[topCity] ?: 0) + c.count
                }
            }

            // 依詞彙比對使用者實際擁有的城市
            val sortedUserCities = cityAgg.entries.sortedByDescending { it.value }
            for ((city, cnt) in sortedUserCities) {
                if (results.count { it is SuggestedTag.Location } >= 2) break
                val matched = tokens.firstOrNull { tok ->
                    tok.length >= 2 && locationTokenMatches(tok, city)
                } ?: if (cleaned.length >= 2 && locationTokenMatches(cleaned, city)) {
                    extractPlaceSubstring(cleaned, city) ?: cleaned
                } else {
                    null
                }
                if (matched != null) {
                    addTag(SuggestedTag.Location(placeName = city, matchedTerm = matched, count = cnt))
                }
            }

            // 內建台灣縣市 / 越南常見城市
            if (results.count { it is SuggestedTag.Location } < 2) {
                for (place in KNOWN_PLACE_NAMES) {
                    if (results.count { it is SuggestedTag.Location } >= 2) break
                    val idx = cleaned.indexOf(place, ignoreCase = true)
                    if (idx >= 0) {
                        val matched = cleaned.substring(idx, idx + place.length)
                        val mappedCity = cityAgg.entries.firstOrNull { (k, _) ->
                            locationTokenMatches(place, k)
                        }
                        val targetName = mappedCity?.key ?: place
                        val count = mappedCity?.value ?: 0
                        addTag(SuggestedTag.Location(placeName = targetName, matchedTerm = matched, count = count))
                    }
                }
            }

            // 知識包場館名稱
            if (results.count { it is SuggestedTag.Location } < 2) {
                for (venue in venues) {
                    if (venue.length < 2) continue
                    val matched = tokens.firstOrNull { tok ->
                        tok.length >= 2 && (venue.equals(tok, ignoreCase = true) || venue.contains(tok, ignoreCase = true) || tok.contains(venue, ignoreCase = true))
                    } ?: if (cleaned.contains(venue, ignoreCase = true)) venue else null
                    if (matched != null) {
                        addTag(SuggestedTag.Location(placeName = venue, matchedTerm = matched, count = 0))
                        break
                    }
                }
            }
        }

        // 3. 資料夾推薦（LINE / Instagram / Telegram / Camera…）
        if (currentFilter.bucketName == null) {
            for (bucket in buckets) {
                val bName = bucket.bucketName
                if (bName.length < 2) continue
                val matched = tokens.firstOrNull { tok ->
                    tok.equals(bName, ignoreCase = true) ||
                        (tok.length >= 3 && bName.startsWith(tok, ignoreCase = true))
                }
                if (matched != null) {
                    addTag(SuggestedTag.Bucket(bucketName = bName, matchedTerm = matched, count = bucket.count))
                    if (results.count { it is SuggestedTag.Bucket } >= 2) break
                }
            }
        }

        // 4. 時間與年份推薦
        if (currentFilter.timeRange == TimeRangeFilter.ALL) {
            val currentYear = Calendar.getInstance().apply { timeInMillis = nowMillis }.get(Calendar.YEAR)
            when {
                cleaned.contains("近7天") || cleaned.contains("近 7 天") || cleaned.contains("本週") || cleaned.contains("這週") -> {
                    val term = listOf("近7天", "近 7 天", "本週", "這週").first { cleaned.contains(it) }
                    addTag(SuggestedTag.TimePreset(TimeRangeFilter.LAST_7_DAYS, "近 7 天", term))
                }
                cleaned.contains("近30天") || cleaned.contains("近 30 天") || cleaned.contains("這個月") || cleaned.contains("本月") -> {
                    val term = listOf("近30天", "近 30 天", "這個月", "本月").first { cleaned.contains(it) }
                    addTag(SuggestedTag.TimePreset(TimeRangeFilter.LAST_30_DAYS, "近 30 天", term))
                }
                cleaned.contains("今年") -> {
                    addTag(SuggestedTag.TimePreset(TimeRangeFilter.THIS_YEAR, "今年", "今年"))
                }
                cleaned.contains("去年") -> {
                    addTag(SuggestedTag.TimePreset(TimeRangeFilter.LAST_YEAR, "去年", "去年"))
                }
                else -> {
                    YEAR_TOKEN_REGEX.find(cleaned)?.let { match ->
                        val year = match.groupValues[1].toIntOrNull()
                        if (year != null && year in 2015..currentYear) {
                            val (s, e) = yearBounds(year)
                            addTag(SuggestedTag.TimeYear(year, s, e, match.value))
                        }
                    }
                }
            }
        }

        return results.take(5)
    }

    /**
     * 快速通道用：若整句查詢精準為來源關鍵字（如「截圖」「螢幕截圖」），回傳對應 [PhotoSourceType]。
     */
    fun resolveExactSourceType(residualText: String): PhotoSourceType? {
        val norm = residualText.trim().lowercase()
        return when {
            norm in SCREENSHOT_TERMS -> PhotoSourceType.SCREENSHOT
            norm == "相機實拍" || norm == "實拍" -> PhotoSourceType.CAMERA
            norm == "下載圖片" || norm == "存圖" || norm == "網路存圖" -> PhotoSourceType.DOWNLOADED
            else -> null
        }
    }

    /**
     * 快速通道用：若查詢詞精準對應內建地名或相簿中已知地點（支援「雲林」->「雲林縣」、「胡志明」->「胡志明市」），回傳標準地點詞。
     */
    fun resolveExactPlace(token: String, knownPlaces: Collection<String> = emptyList()): String? {
        val trimmed = token.trim()
        if (trimmed.length < 2) return null

        // 1. 優先比對使用者相簿中的城市／國家
        for (raw in knownPlaces) {
            if (raw.isBlank()) continue
            val localized = PlaceNameLocalizer.toChineseLabel(raw).ifBlank { raw }
            val topCity = localized.substringBefore('·').trim()
            if (locationTokenMatches(trimmed, topCity) || PlaceNameLocalizer.matchesLocation(raw, trimmed)) {
                return trimmed
            }
        }

        // 2. 內建台灣 22 縣市／越南常見城市／國家
        for (place in KNOWN_PLACE_NAMES) {
            if (place.equals(trimmed, ignoreCase = true) ||
                (trimmed.length >= 2 && place.removeSuffix("市").removeSuffix("縣").equals(trimmed, ignoreCase = true))
            ) {
                return trimmed
            }
        }
        return null
    }

    fun stripMatchedTerm(rawQuery: String, matchedTerm: String): String {
        if (matchedTerm.isBlank()) return rawQuery.trim()
        val idx = rawQuery.indexOf(matchedTerm, ignoreCase = true)
        if (idx < 0) return rawQuery.trim()
        val before = rawQuery.substring(0, idx).trimEnd()
        val after = rawQuery.substring(idx + matchedTerm.length).trimStart()
        return when {
            before.isEmpty() -> after
            after.isEmpty() -> before
            else -> "$before $after"
        }.trim()
    }

    private fun stripPrefixTokens(raw: String): String =
        raw.split(Regex("\\s+"))
            .filterNot { PREFIX_TOKEN_REGEX.containsMatchIn(it) }
            .joinToString(" ")

    private fun findMatchingTerm(lowered: String, original: String, terms: List<String>): String? {
        for (t in terms) {
            val idx = lowered.indexOf(t.lowercase())
            if (idx >= 0) {
                val origEnd = (idx + t.length).coerceAtMost(original.length)
                // 英文詞彙確認邊界避免誤判（如 "mycamera"）
                val isAscii = t.all { it.code < 128 }
                if (isAscii) {
                    val leftOk = idx == 0 || !lowered[idx - 1].isLetterOrDigit()
                    val rightOk = idx + t.length == lowered.length || !lowered[idx + t.length].isLetterOrDigit()
                    if (!leftOk || !rightOk) continue
                }
                return original.substring(idx, origEnd)
            }
        }
        return null
    }

    private fun locationTokenMatches(queryToken: String, cityName: String): Boolean {
        val q = queryToken.trim().replace('臺', '台')
        val c = cityName.trim().replace('臺', '台')
        if (q.length < 2 || c.length < 2) return false
        val cCore = c.removeSuffix("市").removeSuffix("縣").removeSuffix("區")
        val qCore = q.removeSuffix("市").removeSuffix("縣").removeSuffix("區")
        return c.equals(q, ignoreCase = true) ||
            (cCore.length >= 2 && cCore.equals(qCore, ignoreCase = true)) ||
            PlaceNameLocalizer.matchesLocation(cityName, queryToken)
    }

    private fun extractPlaceSubstring(cleaned: String, cityName: String): String? {
        val core = cityName.removeSuffix("市").removeSuffix("縣").trim()
        val candidates = listOf(cityName, core).filter { it.length >= 2 }
        for (cand in candidates) {
            val idx = cleaned.indexOf(cand, ignoreCase = true)
            if (idx >= 0) return cleaned.substring(idx, idx + cand.length)
        }
        return null
    }

    private fun yearBounds(year: Int): Pair<Long, Long> {
        val start = Calendar.getInstance().apply {
            set(year, Calendar.JANUARY, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val end = Calendar.getInstance().apply {
            set(year, Calendar.DECEMBER, 31, 23, 59, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis
        return start to end
    }
}
