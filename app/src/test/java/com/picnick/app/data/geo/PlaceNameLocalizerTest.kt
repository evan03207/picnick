package com.picnick.app.data.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceNameLocalizerTest {

    @Test
    fun stripDiacritics_normalizesVietnameseDAndCombiningMarks() {
        assertEquals("Da Nang", PlaceNameLocalizer.stripDiacritics("Đà Nẵng"))
        assertEquals("Ho Chi Minh", PlaceNameLocalizer.stripDiacritics("Hồ Chí Minh"))
        assertEquals("Thu Duc", PlaceNameLocalizer.stripDiacritics("Thủ Đức"))
        assertEquals("Ha Noi", PlaceNameLocalizer.stripDiacritics("Hà Nội"))
        assertEquals("Mui Ne", PlaceNameLocalizer.stripDiacritics("Mũi Né"))
        assertEquals("Ba Ria - Vung Tau", PlaceNameLocalizer.stripDiacritics("Bà Rịa - Vũng Tàu"))
        assertEquals("dD", PlaceNameLocalizer.stripDiacritics("đĐ"))
    }

    @Test
    fun toChineseLabel_mapsVietnameseAndEnglishCitiesAndProvinces() {
        val cases = listOf(
            "Thành phố Hồ Chí Minh" to "胡志明市",
            "Ho Chi Minh City" to "胡志明市",
            "Sài Gòn" to "胡志明市",
            "Đà Nẵng" to "峴港",
            "Da Nang" to "峴港",
            "Thành phố Đà Nẵng" to "峴港",
            "Hà Nội" to "河內",
            "Hanoi" to "河內",
            "Thủ đô Hà Nội" to "河內",
            "Phú Quốc" to "富國島",
            "Phu Quoc" to "富國島",
            "Hội An" to "會安",
            "Hoi An" to "會安",
            "Huế" to "順化",
            "Thừa Thiên Huế" to "順化",
            "Nha Trang" to "芽莊",
            "Tỉnh Khánh Hòa" to "慶和",
            "Đà Lạt" to "大叻",
            "TP. Đà Lạt" to "大叻",
            "Hạ Long" to "下龍灣",
            "Sa Pa" to "沙壩",
            "Ninh Bình" to "寧平",
            "Vũng Tàu" to "頭頓",
            "Cần Thơ" to "芹苴",
            "Hải Phòng" to "海防",
            "Việt Nam" to "越南",
            "Vietnam" to "越南"
        )
        for ((input, expected) in cases) {
            assertEquals("Failed for input: $input", expected, PlaceNameLocalizer.toChineseLabel(input))
        }
    }

    @Test
    fun toChineseLabel_mapsNumberedDistrictsAndStripsAdminPrefixes() {
        assertEquals("第1郡", PlaceNameLocalizer.toChineseLabel("Quận 1"))
        assertEquals("第1郡", PlaceNameLocalizer.toChineseLabel("District 1"))
        assertEquals("第10郡", PlaceNameLocalizer.toChineseLabel("Quận 10"))
        assertEquals("第12郡", PlaceNameLocalizer.toChineseLabel("Q. 12"))

        // Known ward/district inside multi-segment Geocoder string
        assertEquals("胡志明市·第1郡·濱藝", PlaceNameLocalizer.toChineseLabel("Thành phố Hồ Chí Minh·Quận 1·Phường Bến Nghé"))

        // Unknown ward/commune/town/province strips verbose Vietnamese administrative prefixes cleanly
        assertEquals("Thảo Điền", PlaceNameLocalizer.toChineseLabel("Phường Thảo Điền"))
        assertEquals("Mỹ An", PlaceNameLocalizer.toChineseLabel("Xã Mỹ An"))
        assertEquals("Dương Đông", PlaceNameLocalizer.toChineseLabel("Thị trấn Dương Đông"))
        assertEquals("Ninh Thuận", PlaceNameLocalizer.toChineseLabel("Tỉnh Ninh Thuận"))
        assertEquals("Củ Chi", PlaceNameLocalizer.toChineseLabel("Huyện Củ Chi"))
        assertEquals("Sơn Tây", PlaceNameLocalizer.toChineseLabel("Thị xã Sơn Tây"))
    }

    @Test
    fun toChineseLabel_stripsTaiwanProvinceNoiseAndDedupesSegments() {
        assertEquals("台北市·中山區", PlaceNameLocalizer.toChineseLabel("臺灣省·台北市·中山區"))
        assertEquals("台中市", PlaceNameLocalizer.toChineseLabel("台灣省·台中市"))
        assertEquals("金門縣", PlaceNameLocalizer.toChineseLabel("福建省·金門縣"))
        assertEquals("桃園市", PlaceNameLocalizer.toChineseLabel("Taiwan Province·桃園市"))
        assertEquals("", PlaceNameLocalizer.toChineseLabel("臺灣省"))
        assertEquals("胡志明市", PlaceNameLocalizer.toChineseLabel("胡志明市·Thành phố Hồ Chí Minh"))
    }

    @Test
    fun aliasesForQuery_returnsReverseMatchingAliasesForLegacyDbRows() {
        val hcmcAliases = PlaceNameLocalizer.aliasesForQuery("胡志明市")
        assertTrue(hcmcAliases.contains("胡志明市"))
        assertTrue(hcmcAliases.contains("Thành phố Hồ Chí Minh"))
        assertTrue(hcmcAliases.contains("Ho Chi Minh City"))
        assertTrue(hcmcAliases.contains("Thanh pho Ho Chi Minh"))
        assertTrue(hcmcAliases.contains("Sài Gòn"))

        val danangAliases = PlaceNameLocalizer.aliasesForQuery("峴港")
        assertTrue(danangAliases.contains("Đà Nẵng"))
        assertTrue(danangAliases.contains("Da Nang"))

        val d1Aliases = PlaceNameLocalizer.aliasesForQuery("第1郡")
        assertTrue(d1Aliases.contains("Quận 1"))
        assertTrue(d1Aliases.contains("Quan 1"))
        assertTrue(d1Aliases.contains("District 1"))

        assertFalse(PlaceNameLocalizer.aliasesForQuery("").isNotEmpty())
    }

    @Test
    fun toChineseLabel_mapsHoChiMinhAbbreviationsWithOrWithoutPeriod() {
        assertEquals("胡志明市", PlaceNameLocalizer.toChineseLabel("TP. HCM"))
        assertEquals("胡志明市", PlaceNameLocalizer.toChineseLabel("TP HCM"))
        assertEquals("胡志明市", PlaceNameLocalizer.toChineseLabel("TP.HCM"))
        assertEquals("胡志明市", PlaceNameLocalizer.toChineseLabel("HCM"))
    }

    @Test
    fun matchesLocation_supportsCompoundSegmentsAndNumberedDistrictBoundaries() {
        assertTrue(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·Quận 1", "胡志明市·第1郡")
        )
        assertTrue(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·Quận Bình Thạnh", "胡志明市·平盛郡")
        )

        // Numbered district boundary protection: District 1 must NOT match Quận 10/11/12 or District 10
        assertFalse(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·Quận 10", "第1郡")
        )
        assertFalse(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·Quận 11", "第1郡")
        )
        assertFalse(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·Quận 12", "第1郡")
        )
        assertFalse(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·District 10", "第1郡")
        )
        assertFalse(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·Quận 10", "Quận 1")
        )
        assertFalse(
            PlaceNameLocalizer.matchesLocation("Thành phố Hồ Chí Minh·District 10", "Quận 1")
        )

        // CJK prefix matching remains preserved
        assertTrue(PlaceNameLocalizer.matchesLocation("台北市·中山區", "台北"))
    }
}
