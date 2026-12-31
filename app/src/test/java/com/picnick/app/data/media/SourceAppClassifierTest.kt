package com.picnick.app.data.media

import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.SourceAppPhotoRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** F-078：僅依本機可靠訊號分類來源 App，不把系統截圖程式或通用下載目錄當成來源 App，未知一律歸為來源不明。 */
class SourceAppClassifierTest {

    @Test
    fun screenshotClassifiesReliableFilenameSuffixAndSubdirectory_andIgnoresSystemTools() {
        assertEquals(
            "Instagram",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.SCREENSHOT,
                relativePath = "Pictures/Screenshots/",
                bucketName = "Screenshots",
                displayName = "Screenshot_20250101_120000_Instagram.jpg",
                ownerPackageName = "com.android.systemui"
            )
        )
        assertEquals(
            "LINE",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.SCREENSHOT,
                relativePath = "DCIM/Screenshots/",
                bucketName = "Screenshots",
                displayName = "Screenshot_2025-01-01-12-00-00-123_jp.naver.line.android.jpg",
                ownerPackageName = "com.miui.screenshot"
            )
        )
        assertEquals(
            "Chrome",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.SCREENSHOT,
                relativePath = "Pictures/Screenshots/Chrome/",
                bucketName = "Chrome",
                displayName = "Screenshot_20250101-120000.png",
                ownerPackageName = "com.android.systemui"
            )
        )

        // 系統截圖程式或無來源後綴的截圖不可亂猜，須歸為來源不明（null）
        assertNull(
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.SCREENSHOT,
                relativePath = "Pictures/Screenshots/",
                bucketName = "Screenshots",
                displayName = "Screenshot_20250101-120000.png",
                ownerPackageName = "com.android.systemui"
            )
        )
        assertNull(
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.SCREENSHOT,
                relativePath = "Pictures/Screenshots/",
                bucketName = "Screenshots",
                displayName = "Screenshot_20250101_120000_One UI Home.jpg",
                ownerPackageName = "com.samsung.android.app.smartcapture"
            )
        )
        assertNull(
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.SCREENSHOT,
                relativePath = "Pictures/Screenshots/",
                bucketName = "Screenshots",
                displayName = "Screenshot_20250101_120000_Downloads.jpg",
                ownerPackageName = "com.android.providers.downloads"
            )
        )
    }

    @Test
    fun downloadedClassifiesDirectoryFilenameAndOwnerPackage_andNeverTreatsDownloadsAsApp() {
        assertEquals(
            "WhatsApp",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.DOWNLOADED,
                relativePath = "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/",
                bucketName = "WhatsApp Images",
                displayName = "IMG-20250101-WA0001.jpg"
            )
        )
        assertEquals(
            "LINE",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.DOWNLOADED,
                relativePath = "Pictures/LINE/",
                bucketName = "LINE",
                displayName = "1700000000000.jpg"
            )
        )
        assertEquals(
            "Chrome",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.DOWNLOADED,
                relativePath = "Download/",
                bucketName = "Download",
                displayName = "cat.jpg",
                ownerPackageName = "com.android.chrome"
            )
        )
        assertEquals(
            "Facebook",
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.DOWNLOADED,
                relativePath = "Download/",
                bucketName = "Download",
                displayName = "FB_IMG_1700000000000.jpg"
            )
        )

        // 通用 Downloads / 下載目錄與系統下載管理器不可當成來源 App
        assertNull(
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.DOWNLOADED,
                relativePath = "Download/",
                bucketName = "Downloads",
                displayName = "random_image.jpg",
                ownerPackageName = "com.android.providers.downloads"
            )
        )
        assertNull(
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.DOWNLOADED,
                relativePath = "Download/",
                bucketName = "下載",
                displayName = "12345.jpg",
                ownerPackageName = null
            )
        )
    }

    @Test
    fun cameraAlwaysReturnsNull_andBuildSummaryGroupsAllAppsAndUnknown() {
        assertNull(
            SourceAppClassifier.classify(
                sourceType = PhotoSourceType.CAMERA,
                relativePath = "DCIM/Camera/",
                bucketName = "Camera",
                displayName = "IMG_20250101_120000.jpg",
                ownerPackageName = "com.google.android.GoogleCamera"
            )
        )

        val rows = listOf(
            SourceAppPhotoRow(1L, "content://media/external/images/media/1", "Screenshot_20250101_120000_LINE.jpg", "Screenshots", 500L, PhotoSourceType.SCREENSHOT.key, "LINE"),
            SourceAppPhotoRow(2L, "content://media/external/images/media/2", "Screenshot_20250101_120001_LINE.jpg", "Screenshots", 400L, PhotoSourceType.SCREENSHOT.key, "LINE"),
            SourceAppPhotoRow(3L, "content://media/external/images/media/3", "Screenshot_20250101_120002_Instagram.jpg", "Screenshots", 300L, PhotoSourceType.SCREENSHOT.key, null),
            SourceAppPhotoRow(4L, "content://media/external/images/media/4", "Screenshot_20250101-120003.png", "Screenshots", 200L, PhotoSourceType.SCREENSHOT.key, null)
        )
        val summary = SourceAppClassifier.buildSummary(PhotoSourceType.SCREENSHOT, rows)
        assertEquals(4, summary.totalCount)
        assertEquals(1, summary.unknownCount)
        assertEquals(listOf("LINE" to 2, "Instagram" to 1), summary.appGroups.map { it.appName to it.count })
    }
}
