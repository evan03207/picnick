package com.picnick.app.data.geo

import java.text.Normalizer

/**
 * 離線地名正規化與中文化轉換器（純 Kotlin，不依賴 Android Context，可於 JVM 單元測試）：
 * 1. 將越南文變音符號（đ/Đ 與 NFD combining marks）正規化後，對應越南城市/省/郡與英文譯名至繁體中文。
 * 2. 過濾台灣行政區雜訊（臺灣省、台灣省、福建省）並去除重複區段。
 * 3. 提供反向別名查詢（aliasesForQuery），確保搜尋中文地名也能命中資料庫中舊版越南文/英文地名。
 */
object PlaceNameLocalizer {

    private data class PlaceEntry(
        val chinese: String,
        val aliases: List<String>
    )

    private val COMBINING_MARKS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val MULTISPACE_REGEX = Regex("\\s+")
    private val NUMBERED_DISTRICT_REGEX = Regex("^(?:quan|district|q\\.?)\\s*([1-9]|1[0-2])$")
    private val CHINESE_NUMBERED_DISTRICT_REGEX = Regex("^第([1-9]|1[0-2])郡$")

    private val ADMIN_PREFIXES = listOf(
        "thanh pho ",
        "tp. ",
        "tp ",
        "thu do ",
        "tinh ",
        "huyen ",
        "thi xa ",
        "phuong ",
        "xa ",
        "thi tran ",
        "quan ",
        "city of ",
        "province of ",
        "district of ",
        "district "
    )

    private val ADMIN_SUFFIXES = listOf(
        " city",
        " province",
        " district",
        " ward",
        " commune",
        " town"
    )

    private val ENTRIES: List<PlaceEntry> = listOf(
        // 國家
        PlaceEntry("越南", listOf("Việt Nam", "Vietnam")),
        // 主要城市與省級行政區
        PlaceEntry("胡志明市", listOf("Hồ Chí Minh", "Ho Chi Minh City", "Ho Chi Minh", "Thành phố Hồ Chí Minh", "Sài Gòn", "Saigon", "TP.HCM", "TPHCM", "TP. HCM", "TP HCM", "HCM")),
        PlaceEntry("河內", listOf("Hà Nội", "Hanoi", "Ha Noi", "Thủ đô Hà Nội")),
        PlaceEntry("峴港", listOf("Đà Nẵng", "Da Nang", "Danang", "Thành phố Đà Nẵng")),
        PlaceEntry("會安", listOf("Hội An", "Hoi An")),
        PlaceEntry("順化", listOf("Huế", "Hue", "Thừa Thiên Huế", "Thua Thien Hue", "Thừa Thiên-Huế")),
        PlaceEntry("芽莊", listOf("Nha Trang")),
        PlaceEntry("慶和", listOf("Khánh Hòa", "Khanh Hoa")),
        PlaceEntry("大叻", listOf("Đà Lạt", "Da Lat", "Dalat")),
        PlaceEntry("林同", listOf("Lâm Đồng", "Lam Dong")),
        PlaceEntry("富國島", listOf("Phú Quốc", "Phu Quoc")),
        PlaceEntry("堅江", listOf("Kiên Giang", "Kien Giang")),
        PlaceEntry("下龍灣", listOf("Hạ Long", "Ha Long", "Halong")),
        PlaceEntry("廣寧", listOf("Quảng Ninh", "Quang Ninh")),
        PlaceEntry("沙壩", listOf("Sa Pa", "Sapa")),
        PlaceEntry("老街", listOf("Lào Cai", "Lao Cai")),
        PlaceEntry("寧平", listOf("Ninh Bình", "Ninh Binh")),
        PlaceEntry("頭頓", listOf("Vũng Tàu", "Vung Tau")),
        PlaceEntry("巴地頭頓", listOf("Bà Rịa - Vũng Tàu", "Ba Ria - Vung Tau", "Bà Rịa Vũng Tàu", "Ba Ria Vung Tau")),
        PlaceEntry("芹苴", listOf("Cần Thơ", "Can Tho")),
        PlaceEntry("海防", listOf("Hải Phòng", "Hai Phong", "Haiphong")),
        PlaceEntry("藩切", listOf("Phan Thiết", "Phan Thiet")),
        PlaceEntry("美奈", listOf("Mũi Né", "Mui Ne")),
        PlaceEntry("平順", listOf("Bình Thuận", "Binh Thuan")),
        PlaceEntry("邊和", listOf("Biên Hòa", "Bien Hoa")),
        PlaceEntry("同奈", listOf("Đồng Nai", "Dong Nai")),
        PlaceEntry("平陽", listOf("Bình Dương", "Binh Duong")),
        PlaceEntry("土龍木", listOf("Thủ Dầu Một", "Thu Dau Mot")),
        PlaceEntry("北寧", listOf("Bắc Ninh", "Bac Ninh")),
        PlaceEntry("榮市", listOf("Vinh")),
        PlaceEntry("乂安", listOf("Nghệ An", "Nghe An")),
        PlaceEntry("清化", listOf("Thanh Hóa", "Thanh Hoa")),
        PlaceEntry("歸仁", listOf("Quy Nhơn", "Quy Nhon")),
        PlaceEntry("平定", listOf("Bình Định", "Binh Dinh")),
        PlaceEntry("邦美蜀", listOf("Buôn Ma Thuột", "Buon Ma Thuot")),
        PlaceEntry("多樂", listOf("Đắk Lắk", "Dak Lak")),
        PlaceEntry("金甌", listOf("Cà Mau", "Ca Mau")),
        PlaceEntry("西寧", listOf("Tây Ninh", "Tay Ninh")),
        PlaceEntry("廣南", listOf("Quảng Nam", "Quang Nam")),
        PlaceEntry("廣平", listOf("Quảng Bình", "Quang Binh")),
        PlaceEntry("峰牙", listOf("Phong Nha")),
        PlaceEntry("守德", listOf("Thủ Đức", "Thu Duc")),
        // 主要郡／區
        PlaceEntry("還劍郡", listOf("Hoàn Kiếm", "Hoan Kiem")),
        PlaceEntry("巴亭郡", listOf("Ba Đình", "Ba Dinh")),
        PlaceEntry("西湖郡", listOf("Tây Hồ", "Tay Ho")),
        PlaceEntry("紙橋郡", listOf("Cầu Giấy", "Cau Giay")),
        PlaceEntry("棟多郡", listOf("Đống Đa", "Dong Da")),
        PlaceEntry("二徵夫人郡", listOf("Hai Bà Trưng", "Hai Ba Trung")),
        PlaceEntry("龍編郡", listOf("Long Biên", "Long Bien")),
        PlaceEntry("黃梅郡", listOf("Hoàng Mai", "Hoang Mai")),
        PlaceEntry("青春郡", listOf("Thanh Xuân", "Thanh Xuan")),
        PlaceEntry("南慈廉郡", listOf("Nam Từ Liêm", "Nam Tu Liem")),
        PlaceEntry("北慈廉郡", listOf("Bắc Từ Liêm", "Bac Tu Liem")),
        PlaceEntry("平盛郡", listOf("Bình Thạnh", "Binh Thanh")),
        PlaceEntry("新平郡", listOf("Tân Bình", "Tan Binh")),
        PlaceEntry("新富郡", listOf("Tân Phú", "Tan Phu")),
        PlaceEntry("平新郡", listOf("Bình Tân", "Binh Tan")),
        PlaceEntry("富潤郡", listOf("Phú Nhuận", "Phu Nhuan")),
        PlaceEntry("舊邑郡", listOf("Gò Vấp", "Go Vap")),
        PlaceEntry("山茶郡", listOf("Sơn Trà", "Son Tra")),
        PlaceEntry("海洲郡", listOf("Hải Châu", "Hai Chau")),
        PlaceEntry("五行山郡", listOf("Ngũ Hành Sơn", "Ngu Hanh Son")),
        PlaceEntry("清溪郡", listOf("Thanh Khê", "Thanh Khe")),
        PlaceEntry("寧橋郡", listOf("Ninh Kiều", "Ninh Kieu")),
        PlaceEntry("濱藝", listOf("Bến Nghé", "Ben Nghe")),
        PlaceEntry("濱城", listOf("Bến Thành", "Ben Thanh"))
    )

    private val KEY_TO_CHINESE: Map<String, String> = buildMap {
        for (entry in ENTRIES) {
            put(normalizeKey(entry.chinese), entry.chinese)
            for (alias in entry.aliases) {
                put(normalizeKey(alias), entry.chinese)
            }
        }
    }

    /** 將越南文變音符號正規化為基本拉丁字母（含 đ/Đ -> d/D） */
    fun stripDiacritics(raw: String): String {
        val replacedD = raw.replace('đ', 'd').replace('Đ', 'D')
        val decomposed = Normalizer.normalize(replacedD, Normalizer.Form.NFD)
        return COMBINING_MARKS_REGEX.replace(decomposed, "")
    }

    private fun normalizeKey(raw: String): String =
        stripDiacritics(raw)
            .lowercase()
            .replace('-', ' ')
            .replace(',', ' ')
            .replace(MULTISPACE_REGEX, " ")
            .trim()

    fun isProvinceNoise(value: String): Boolean {
        val norm = normalizeKey(value)
        return value.trim() == "臺灣省" ||
            value.trim() == "台灣省" ||
            value.trim() == "福建省" ||
            norm == "taiwan province"
    }

    /**
     * 將原始地理編碼字串（支援以「·」分隔的 `城市·行政區` 或單一地名）轉換為簡潔繁體中文標籤。
     */
    fun toChineseLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""

        val segments = trimmed.split('·')
            .mapNotNull { seg ->
                val cleanSeg = seg.trim()
                if (cleanSeg.isEmpty() || isProvinceNoise(cleanSeg)) {
                    null
                } else {
                    localizeSegment(cleanSeg)
                }
            }
            .filter { it.isNotBlank() }

        if (segments.isEmpty()) return ""
        val deduped = mutableListOf<String>()
        for (seg in segments) {
            if (deduped.lastOrNull() != seg) {
                deduped.add(seg)
            }
        }
        return deduped.joinToString("·")
    }

    private fun localizeSegment(segment: String): String {
        val key = normalizeKey(segment)
        if (key.isEmpty()) return ""

        // 1. 數字郡：Quận 1..12 / District 1..12 -> 第1郡..第12郡
        NUMBERED_DISTRICT_REGEX.matchEntire(key)?.let { match ->
            return "第${match.groupValues[1]}郡"
        }

        // 2. 完整比對已知越南/英文地名
        KEY_TO_CHINESE[key]?.let { return it }

        // 3. 剝除越南文/英文行政前綴與後綴後再比對
        val strippedKey = stripAdminAffixes(key)
        if (strippedKey.isNotEmpty()) {
            NUMBERED_DISTRICT_REGEX.matchEntire(strippedKey)?.let { match ->
                return "第${match.groupValues[1]}郡"
            }
            KEY_TO_CHINESE[strippedKey]?.let { return it }
        }

        // 4. 若原本帶有明確的越南文行政前綴但不在字典中，去除冗長前綴並保留乾淨地名
        val strippedOriginal = stripVietnamesePrefixPreservingCase(segment)
        return strippedOriginal.ifBlank { segment.trim() }
    }

    private fun stripAdminAffixes(normalizedKey: String): String {
        var current = normalizedKey
        var changed = true
        while (changed) {
            changed = false
            for (prefix in ADMIN_PREFIXES) {
                if (current.startsWith(prefix)) {
                    current = current.removePrefix(prefix).trim()
                    changed = true
                    break
                }
            }
        }
        changed = true
        while (changed) {
            changed = false
            for (suffix in ADMIN_SUFFIXES) {
                if (current.endsWith(suffix) && current.length > suffix.length) {
                    current = current.removeSuffix(suffix).trim()
                    changed = true
                    break
                }
            }
        }
        return current
    }

    private fun stripVietnamesePrefixPreservingCase(segment: String): String {
        val trimmed = segment.trim()
        val key = normalizeKey(trimmed)
        val vnPrefixes = listOf(
            "thanh pho ",
            "tp. ",
            "tp ",
            "thu do ",
            "tinh ",
            "huyen ",
            "thi xa ",
            "phuong ",
            "xa ",
            "thi tran ",
            "quan "
        )
        for (prefix in vnPrefixes) {
            if (key.startsWith(prefix)) {
                val wordsToDrop = prefix.trim().split(' ').size
                val originalWords = trimmed.split(MULTISPACE_REGEX)
                if (originalWords.size > wordsToDrop) {
                    return originalWords.drop(wordsToDrop).joinToString(" ")
                }
            }
        }
        return trimmed
    }

    /**
     * 針對搜尋字詞回傳包含中文與已知越南文/英文原名的別名清單，
     * 使搜尋「胡志明市」「峴港」等中文地名時可相容舊資料庫中尚未重解碼的越南文欄位。
     * 支援以「·」分隔的複合查詢（如 `胡志明市·第1郡`、`胡志明市·平盛郡`）。
     */
    fun aliasesForQuery(chineseOrRaw: String): List<String> {
        val trimmed = chineseOrRaw.trim()
        if (trimmed.isEmpty()) return emptyList()

        val result = LinkedHashSet<String>()
        result.add(trimmed)

        val localized = toChineseLabel(trimmed)
        if (localized.isNotBlank()) {
            result.add(localized)
        }

        val rawSegments = trimmed.split('·').map { it.trim() }.filter { it.isNotEmpty() }
        val segmentsToExpand = if (rawSegments.size > 1) rawSegments else listOf(trimmed)
        for (segment in segmentsToExpand) {
            result.addAll(aliasesForSingleSegment(segment))
        }

        return result.filter { it.isNotBlank() }.distinct()
    }

    /**
     * 判斷資料庫中的地點字串是否符合查詢條件（支援複合 `城市·行政區`、中越英別名與數字郡邊界防護）。
     */
    fun matchesLocation(rawDbLocation: String?, query: String): Boolean {
        val dbTrimmed = rawDbLocation?.trim().orEmpty()
        val queryTrimmed = query.trim()
        if (dbTrimmed.isEmpty() || queryTrimmed.isEmpty()) return false

        val localizedDb = toChineseLabel(dbTrimmed)
        val dbCandidates = buildList {
            add(dbTrimmed)
            if (localizedDb.isNotBlank() && localizedDb != dbTrimmed) {
                add(localizedDb)
            }
            dbTrimmed.split('·').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
            localizedDb.split('·').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
        }.distinct()

        val querySegments = queryTrimmed.split('·').map { it.trim() }.filter { it.isNotEmpty() }
        if (querySegments.size > 1) {
            return querySegments.all { qSeg -> matchesSingleSegment(dbCandidates, qSeg) }
        }

        return matchesSingleSegment(dbCandidates, queryTrimmed)
    }

    private fun matchesSingleSegment(dbCandidates: List<String>, querySegment: String): Boolean {
        val aliases = aliasesForSingleSegment(querySegment)
        return aliases.any { alias ->
            dbCandidates.any { candidate -> containsWithTokenBoundary(candidate, alias) }
        }
    }

    private fun aliasesForSingleSegment(segment: String): List<String> {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return emptyList()

        val result = LinkedHashSet<String>()
        result.add(trimmed)

        val localized = toChineseLabel(trimmed)
        if (localized.isNotBlank()) {
            result.add(localized)
        }

        val candidates = listOf(trimmed, localized).filter { it.isNotBlank() }
        for (candidate in candidates) {
            CHINESE_NUMBERED_DISTRICT_REGEX.matchEntire(candidate)?.let { match ->
                val num = match.groupValues[1]
                result.add("第${num}郡")
                result.add("Quận $num")
                result.add("Quan $num")
                result.add("District $num")
            }
            val normCand = normalizeKey(candidate)
            for (entry in ENTRIES) {
                val entryMatch = entry.chinese == candidate ||
                    (candidate.length >= 2 && !candidate.contains('·') && entry.chinese.contains(candidate)) ||
                    entry.aliases.any { alias ->
                        val normAlias = normalizeKey(alias)
                        normAlias == normCand || (normCand.length >= 3 && normAlias.contains(normCand))
                    }
                if (entryMatch) {
                    result.add(entry.chinese)
                    for (alias in entry.aliases) {
                        result.add(alias)
                        val ascii = stripDiacritics(alias)
                        if (ascii.isNotBlank()) result.add(ascii)
                    }
                }
            }
        }

        return result.filter { it.isNotBlank() }.distinct()
    }

    private fun containsWithTokenBoundary(haystack: String, needle: String): Boolean {
        val haystackNorm = stripDiacritics(haystack).lowercase()
        val needleNorm = stripDiacritics(needle).lowercase().trim()
        if (needleNorm.isEmpty() || haystackNorm.isEmpty()) return false

        val checkLeftBoundary = isAsciiAlphaNum(needleNorm.first())
        val checkRightBoundary = isAsciiAlphaNum(needleNorm.last())

        var searchFrom = 0
        while (searchFrom <= haystackNorm.length - needleNorm.length) {
            val idx = haystackNorm.indexOf(needleNorm, startIndex = searchFrom)
            if (idx < 0) return false
            val endIdx = idx + needleNorm.length
            val leftOk = !checkLeftBoundary || idx == 0 || !isAsciiAlphaNum(haystackNorm[idx - 1])
            val rightOk = !checkRightBoundary || endIdx == haystackNorm.length || !isAsciiAlphaNum(haystackNorm[endIdx])
            if (leftOk && rightOk) return true
            searchFrom = idx + 1
        }
        return false
    }

    private fun isAsciiAlphaNum(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
}
