package com.picnick.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchTextNormalizerTest {

    @Test
    fun normalize_unifiesTaiVariantsTraditionalSimplifiedAndFullwidth() {
        assertEquals("台北", SearchTextNormalizer.normalize("臺北"))
        assertEquals("台北", SearchTextNormalizer.normalize("台北"))

        assertEquals("发票", SearchTextNormalizer.normalize("發票"))
        assertEquals("发票", SearchTextNormalizer.normalize("发票"))

        assertEquals("台湾", SearchTextNormalizer.normalize("臺灣"))
        assertEquals("台湾", SearchTextNormalizer.normalize("台灣"))
        assertEquals("台湾", SearchTextNormalizer.normalize("台湾"))

        assertEquals("0123abc", SearchTextNormalizer.normalize("０１２３ＡＢＣ"))
        assertEquals("电子发票 0123 abc", SearchTextNormalizer.normalize("  電子發票　０１２３   ＡＢＣ  "))
    }

    @Test
    fun normalize_returnsEmptyForBlankInput() {
        assertEquals("", SearchTextNormalizer.normalize(""))
        assertEquals("", SearchTextNormalizer.normalize("   \n\t  "))
    }
}
