package com.picnick.app.ui.screens

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexSettingsSheetLayoutTest {

    @Test
    fun `settings sheet skips partially expanded state so full scrollable height is reachable`() {
        assertTrue(IndexSettingsSheetLayout.SKIP_PARTIALLY_EXPANDED)
    }

    @Test
    fun `settings sheet preserves bottom clearance and accessible replay button height`() {
        assertTrue(IndexSettingsSheetLayout.BOTTOM_CONTENT_PADDING >= 24.dp)
        assertTrue(IndexSettingsSheetLayout.MIN_REPLAY_BUTTON_HEIGHT >= 48.dp)
    }
}
