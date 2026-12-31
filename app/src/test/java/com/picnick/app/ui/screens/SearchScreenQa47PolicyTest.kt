package com.picnick.app.ui.screens

import androidx.compose.ui.unit.dp
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CityCount
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.SourceCount
import com.picnick.app.domain.InferredChip
import com.picnick.app.domain.QueryIntentDetector
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchScope
import com.picnick.app.domain.SearchStage
import com.picnick.app.domain.SuggestedTag
import com.picnick.app.domain.TimeRangeFilter
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.SearchResultSnapshot
import com.picnick.app.ui.SearchUiState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchScreenQa47PolicyTest {

    @Test
    fun `screenshot search hides duplicate screenshot recommendation once inferred chip applied`() {
        val filter = SearchFilter(query = "截圖")
        val rawTags = QueryIntentDetector.detect(rawQuery = "截圖", currentFilter = filter)
        assertTrue(rawTags.any { it is SuggestedTag.Source && it.sourceType == PhotoSourceType.SCREENSHOT })

        val inferredChips = listOf(InferredChip("auto_source_screenshot", "已直接篩選：螢幕截圖"))
        val filtered = filterDuplicateSuggestedTags(
            tags = rawTags,
            filter = filter,
            inferredChips = inferredChips
        )

        assertTrue(filtered.isEmpty())
    }

    @Test
    fun `screenshot search keeps recommendation before apply when no filter or inference active`() {
        val filter = SearchFilter()
        val rawTags = QueryIntentDetector.detect(rawQuery = "截圖", currentFilter = filter)
        val filtered = filterDuplicateSuggestedTags(
            tags = rawTags,
            filter = filter,
            inferredChips = emptyList()
        )

        assertEquals(1, filtered.size)
        val tag = filtered.first() as SuggestedTag.Source
        assertEquals(PhotoSourceType.SCREENSHOT, tag.sourceType)
        assertTrue(
            shouldShowSuggestedTagsRow(
                filteredTags = filtered,
                showingResults = false,
                isSearchFocused = true,
                draftQuery = "截圖",
                submittedQuery = ""
            )
        )
    }

    @Test
    fun `explicit screenshot filter hides duplicate screenshot recommendation`() {
        val tags = listOf(
            SuggestedTag.Source(PhotoSourceType.SCREENSHOT, matchedTerm = "截圖", count = 12),
            SuggestedTag.WithText(matchedTerm = "含文字")
        )
        val filtered = filterDuplicateSuggestedTags(
            tags = tags,
            filter = SearchFilter(
                query = "截圖 含文字",
                sourceType = PhotoSourceType.SCREENSHOT,
                onlyScreenshots = true
            ),
            inferredChips = emptyList()
        )

        assertEquals(1, filtered.size)
        assertTrue(filtered.first() is SuggestedTag.WithText)
    }

    @Test
    fun `location and holiday inferences hide matching duplicate recommendations`() {
        val tags = listOf(
            SuggestedTag.Location(placeName = "台北市", matchedTerm = "台北", count = 8),
            SuggestedTag.TimeYear(year = 2025, startMillis = 0L, endMillis = 1L, matchedTerm = "2025"),
            SuggestedTag.Bucket(bucketName = "LINE", matchedTerm = "LINE", count = 5)
        )
        val inferred = listOf(
            InferredChip("auto_loc_台北", "📍 地點：台北"),
            InferredChip("holiday_cny_2025", "農曆新年（2025）")
        )

        val filtered = filterDuplicateSuggestedTags(
            tags = tags,
            filter = SearchFilter(query = "台北 2025 LINE"),
            inferredChips = inferred
        )

        assertEquals(1, filtered.size)
        assertTrue(filtered.first() is SuggestedTag.Bucket)
    }

    @Test
    fun `suggested tags row hides in settled results view and reappears when user edits draft`() {
        val remainingTags = listOf(SuggestedTag.Location("台北", "台北", 3))

        assertFalse(
            shouldShowSuggestedTagsRow(
                filteredTags = remainingTags,
                showingResults = true,
                isSearchFocused = false,
                draftQuery = "台北 美食",
                submittedQuery = "台北 美食"
            )
        )
        assertTrue(
            shouldShowSuggestedTagsRow(
                filteredTags = remainingTags,
                showingResults = true,
                isSearchFocused = true,
                draftQuery = "台北 美食",
                submittedQuery = "台北 美食"
            )
        )
        assertTrue(
            shouldShowSuggestedTagsRow(
                filteredTags = remainingTags,
                showingResults = true,
                isSearchFocused = false,
                draftQuery = "台北 拉麵",
                submittedQuery = "台北 美食"
            )
        )
        assertFalse(
            shouldShowSuggestedTagsRow(
                filteredTags = emptyList(),
                showingResults = true,
                isSearchFocused = true,
                draftQuery = "截圖",
                submittedQuery = "截圖"
            )
        )
    }

    @Test
    fun `secondary filter bar collapses in results mode unless autocomplete is open`() {
        assertTrue(shouldCollapseSecondaryFilterBar(showingResults = true, showAutocompleteDrawer = false))
        assertFalse(shouldCollapseSecondaryFilterBar(showingResults = false, showAutocompleteDrawer = false))
        assertFalse(shouldCollapseSecondaryFilterBar(showingResults = true, showAutocompleteDrawer = true))
    }

    @Test
    fun `merged results control bar uses single-line scroll at default font and wraps at large font`() {
        assertTrue(shouldUseSingleLineResultsControlBar(1.0f))
        assertTrue(shouldUseSingleLineResultsControlBar(1.15f))
        assertFalse(shouldUseSingleLineResultsControlBar(1.25f))
        assertFalse(shouldUseSingleLineResultsControlBar(1.6f))
    }

    @Test
    fun `results control bar uses 5dp vertical padding`() {
        assertEquals(5.dp, ResultsControlBarVerticalPadding)
    }

    @Test
    fun `suggestion detection runs off the calling thread`() = runBlocking {
        val caller = Thread.currentThread()
        var detectThread: Thread? = null
        val input = SuggestionInput(rawQuery = "cosplay", filter = SearchFilter())
        computeSuggestionSnapshot(input) {
            detectThread = Thread.currentThread()
            emptyList()
        }
        assertNotNull(detectThread)
        assertNotSame(caller, detectThread)
    }

    @Test
    fun `suggestions computed for an earlier input are never exposed`() = runBlocking {
        val older = SuggestionInput(rawQuery = "截圖", filter = SearchFilter())
        val newer = SuggestionInput(rawQuery = "截圖 貓", filter = SearchFilter())
        val snapshot = computeSuggestionSnapshot(older)

        assertEquals(1, snapshot.tagsFor(older).size)
        assertTrue(snapshot.tagsFor(newer).isEmpty())
    }

    private fun indexed(
        rawQuery: String,
        filter: SearchFilter = SearchFilter(),
        screenshots: Int = 0,
        cities: List<CityCount> = emptyList(),
        venues: List<String> = emptyList(),
        buckets: List<BucketCount> = emptyList()
    ) = SuggestionInput(
        rawQuery = rawQuery,
        filter = filter,
        cityCounts = cities,
        venues = venues,
        buckets = buckets,
        sourceCounts = if (screenshots > 0) listOf(SourceCount("screenshot", screenshots, "")) else emptyList()
    )

    @Test
    fun `count updates for the same query and filter keep the suggestion until re-detection`() = runBlocking {
        val snapshot = computeSuggestionSnapshot(indexed("截圖", screenshots = 12))
        val updated = indexed("截圖", screenshots = 13)

        assertFalse(snapshot.isFor(updated))
        assertEquals(snapshot.tags, snapshot.tagsFor(updated))
        assertEquals(1, snapshot.tagsFor(updated).size)

        val refreshed = computeSuggestionSnapshot(updated).tagsFor(updated).single() as SuggestedTag.Source
        assertEquals(13, refreshed.count)
    }

    @Test
    fun `suggestions are withheld as soon as the query or filter differs`() = runBlocking {
        val snapshot = computeSuggestionSnapshot(indexed("截圖", screenshots = 12))

        assertTrue(snapshot.tagsFor(indexed("", screenshots = 12)).isEmpty())
        assertTrue(snapshot.tagsFor(indexed("截圖 貓", screenshots = 12)).isEmpty())
        assertTrue(
            snapshot.tagsFor(indexed("截圖", filter = SearchFilter(onlyWithText = true), screenshots = 12)).isEmpty()
        )
    }

    @Test
    fun `suggestions whose source disappeared are withheld before re-detection`() = runBlocking {
        val line = BucketCount("LINE", 3, "")
        val screenshots = computeSuggestionSnapshot(indexed("截圖", screenshots = 12))
        assertTrue(screenshots.tagsFor(indexed("截圖")).isEmpty())

        val bucket = computeSuggestionSnapshot(indexed("LINE", buckets = listOf(line)))
        assertEquals(1, bucket.tagsFor(indexed("LINE", buckets = listOf(line.copy(count = 4)))).size)
        assertTrue(bucket.tagsFor(indexed("LINE", buckets = listOf(BucketCount("Camera", 9, "")))).isEmpty())

        val city = computeSuggestionSnapshot(indexed("台北", cities = listOf(CityCount("台北", 5))))
        assertEquals(5, (city.tags.single() as SuggestedTag.Location).count)
        assertEquals(1, city.tagsFor(indexed("台北", cities = listOf(CityCount("台北", 6)))).size)
        assertTrue(city.tagsFor(indexed("台北", cities = listOf(CityCount("高雄", 6)))).isEmpty())

        val venue = computeSuggestionSnapshot(indexed("測試場館", venues = listOf("測試場館")))
        assertEquals(1, venue.tagsFor(indexed("測試場館", venues = listOf("測試場館"))).size)
        assertTrue(venue.tagsFor(indexed("測試場館")).isEmpty())

        // Dropping count to 0 also withdraws source/city/bucket suggestions immediately
        assertTrue(
            city.tagsFor(indexed("台北", cities = listOf(CityCount("台北", 0)))).isEmpty()
        )
        assertTrue(
            bucket.tagsFor(indexed("LINE", buckets = listOf(BucketCount("LINE", 0, "")))).isEmpty()
        )
    }

    @Test
    fun `all suggestion types stay stable on count updates and clear on query or filter change`() = runBlocking {
        val base = SuggestionInput(
            rawQuery = "相機 台北 LINE 含文字 2025",
            filter = SearchFilter(),
            cityCounts = listOf(CityCount("台北市·大安區", 4)),
            buckets = listOf(BucketCount("LINE", 2, "")),
            sourceCounts = listOf(SourceCount(PhotoSourceType.CAMERA.key, 9, ""))
        )
        val snapshot = computeSuggestionSnapshot(base)
        assertEquals(5, snapshot.tags.size)

        val refreshedCounts = SuggestionInput(
            rawQuery = base.rawQuery,
            filter = base.filter,
            cityCounts = listOf(CityCount("台北市·大安區", 7)),
            buckets = listOf(BucketCount("LINE", 5, "")),
            sourceCounts = listOf(SourceCount(PhotoSourceType.CAMERA.key, 12, ""))
        )
        assertEquals(snapshot.tags, snapshot.tagsFor(refreshedCounts))

        // Downloaded source + TimePreset also remain stable while source exists
        val downloadBase = SuggestionInput(
            rawQuery = "下載 今年",
            filter = SearchFilter(),
            sourceCounts = listOf(SourceCount(PhotoSourceType.DOWNLOADED.key, 3, ""))
        )
        val downloadSnap = computeSuggestionSnapshot(downloadBase)
        assertEquals(2, downloadSnap.tags.size)
        assertEquals(
            downloadSnap.tags,
            downloadSnap.tagsFor(
                SuggestionInput(
                    rawQuery = "下載 今年",
                    filter = SearchFilter(),
                    sourceCounts = listOf(SourceCount(PhotoSourceType.DOWNLOADED.key, 8, ""))
                )
            )
        )
        // Only the disappeared download source is withheld; TimePreset stays
        val downloadGone = downloadSnap.tagsFor(
            SuggestionInput(rawQuery = "下載 今年", filter = SearchFilter())
        )
        assertEquals(1, downloadGone.size)
        assertTrue(downloadGone.single() is SuggestedTag.TimePreset)

        // Query or filter change clears every suggestion immediately
        assertTrue(snapshot.tagsFor(SuggestionInput(rawQuery = "相機 台北", filter = SearchFilter())).isEmpty())
        assertTrue(
            snapshot.tagsFor(
                SuggestionInput(
                    rawQuery = base.rawQuery,
                    filter = SearchFilter(cityName = "台北"),
                    cityCounts = refreshedCounts.cityCounts,
                    buckets = refreshedCounts.buckets,
                    sourceCounts = refreshedCounts.sourceCounts
                )
            ).isEmpty()
        )
    }

    @Test
    fun `active search spinner shows immediately on search phases and clears on terminal or idle states`() {
        assertTrue(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.SEARCHING_LIGHT)))
        assertTrue(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.SEARCHING_HINT)))
        assertTrue(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.PRELIMINARY_MATCHED)))
        assertTrue(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.SEARCHING_SLOW)))

        assertFalse(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.IDLE)))
        assertFalse(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.DEBOUNCING)))
        assertFalse(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.COMPLETED)))
        assertFalse(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.CANCELLED)))
        assertFalse(shouldShowActiveSearchSpinner(SearchUiState(phase = SearchPhase.FAILED)))
    }

    @Test
    fun `immediate preliminary feedback requires positive count and active early search phase`() {
        assertNull(resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.SEARCHING_LIGHT, preliminaryCount = null)))
        assertNull(resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.SEARCHING_LIGHT, preliminaryCount = 0)))
        assertEquals(
            "已找到 6 張相關照片，仍在搜尋…",
            resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.SEARCHING_LIGHT, preliminaryCount = 6))
        )
        assertEquals(
            "已找到 2 張相關照片，仍在搜尋…",
            resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.SEARCHING_HINT, preliminaryCount = 2))
        )
        assertNull(resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.IDLE, preliminaryCount = 6)))
        assertNull(resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.COMPLETED, preliminaryCount = 6)))
        assertNull(resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.CANCELLED, preliminaryCount = 6)))
        assertNull(resolveImmediatePreliminaryFeedbackText(SearchUiState(phase = SearchPhase.FAILED, preliminaryCount = 6)))
    }

    @Test
    fun `wait text names the real stage and always puts a reliable count first`() {
        val hint = SearchUiState(phase = SearchPhase.SEARCHING_HINT, isAiInferencePath = true)
        val expected = mapOf(
            SearchStage.PREPARING to "正在整理條件…",
            SearchStage.MATCHING_TEXT_AND_PLACE to "正在比對文字與地點…",
            SearchStage.UNDERSTANDING_QUERY to "正在理解搜尋詞…",
            SearchStage.COMPARING_PHOTOS to "正在比對照片…",
            SearchStage.VERIFYING to "正在核對結果…"
        )
        assertEquals(SearchStage.entries.toSet(), expected.keys)
        expected.forEach { (stage, text) ->
            assertEquals(text, resolveSearchWaitText(hint.copy(searchStage = stage)))
        }

        // Without a reported stage the general wording stays
        assertEquals("正在比對相關畫面…", resolveSearchWaitText(hint))
        assertEquals("正在尋找照片…", resolveSearchWaitText(hint.copy(isAiInferencePath = false)))

        val counted = hint.copy(preliminaryCount = 4, searchStage = SearchStage.VERIFYING)
        assertEquals("已找到 4 張相關照片，仍在搜尋…", resolveSearchWaitText(counted))
        for (phase in listOf(SearchPhase.PRELIMINARY_MATCHED, SearchPhase.SEARCHING_SLOW)) {
            assertEquals("已找到 4 張照片，正在核對結果…", resolveSearchWaitText(counted.copy(phase = phase)))
        }
    }

    @Test
    fun `retained results label names the submitted search and shortens long queries`() {
        fun label(filter: SearchFilter, header: String? = null) = formatRetainedResultsLabel(
            SearchResultSnapshot(
                filter = filter,
                activeHeaderTitle = header,
                results = emptyList(),
                highlightTerms = emptyList(),
                querySeq = 1L
            )
        )
        assertEquals("仍顯示「貓」的 0 張結果，按搜尋才更新", label(SearchFilter(query = "貓")))
        assertEquals("仍顯示「活動：聚餐」的 0 張結果，按搜尋才更新", label(SearchFilter(), header = "活動：聚餐"))
        assertEquals("仍顯示「上次篩選」的 0 張結果，按搜尋才更新", label(SearchFilter(cityName = "台北")))
        assertEquals(
            "仍顯示「abcdefghijkl…」的 0 張結果，按搜尋才更新",
            label(SearchFilter(query = "abcdefghijklmnop"))
        )
    }

    @Test
    fun `active filter count and toggle label reflect explicit and inferred filters accurately`() {
        assertEquals(0, countActiveSearchFilters(SearchFilter(), emptyList()))
        assertEquals("篩選 ▾", formatFilterToggleLabel(activeFilterCount = 0, expanded = false))
        assertEquals("收起篩選 ▴", formatFilterToggleLabel(activeFilterCount = 0, expanded = true))

        val screenshotInferred = listOf(InferredChip("auto_source_screenshot", "已直接篩選：螢幕截圖"))
        assertEquals(1, countActiveSearchFilters(SearchFilter(query = "截圖"), screenshotInferred))
        assertEquals("篩選 (1) ▾", formatFilterToggleLabel(activeFilterCount = 1, expanded = false))
        assertEquals("收起篩選 (1) ▴", formatFilterToggleLabel(activeFilterCount = 1, expanded = true))

        val combinedFilter = SearchFilter(
            query = "美食",
            scope = SearchScope.CONTENT,
            onlyScreenshots = true,
            sourceType = PhotoSourceType.SCREENSHOT,
            onlyWithText = true,
            cityName = "台北",
            bucketName = "Camera",
            categoryKey = "food",
            timeRange = TimeRangeFilter.LAST_30_DAYS
        )
        // 7 explicit filters (onlyScreenshots + sourceType counted once) + 1 inferred chip = 8
        assertEquals(8, countActiveSearchFilters(combinedFilter, screenshotInferred))
        assertEquals("篩選 (8) ▾", formatFilterToggleLabel(activeFilterCount = 8, expanded = false))
    }
}
