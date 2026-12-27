package com.picnick.app.data.media

import com.picnick.app.data.local.PhotoSourceType
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaStoreSourceClassifierTest {

    @Test
    fun classifySourceType_detectsCameraFolders() {
        val cameraCases = listOf(
            Triple("DCIM/Camera/", "Camera", "IMG_20260401_101500.jpg"),
            Triple("DCIM/100ANDRO/", "100ANDRO", "DSC_0042.JPG"),
            Triple("DCIM/100MEDIA/", "100MEDIA", "IMAG0123.jpg"),
            Triple("DCIM/OpenCamera/", "OpenCamera", "IMG_20260401_120000.jpg"),
            Triple("DCIM/XiaomiCamera/", "XiaomiCamera", "IMG_001.jpg"),
            Triple("", "Camera", "IMG_002.jpg"),
            Triple("", "相機", "IMG_003.jpg")
        )
        for ((path, bucket, name) in cameraCases) {
            assertEquals(
                "Expected CAMERA for path=$path bucket=$bucket name=$name",
                PhotoSourceType.CAMERA,
                MediaStoreScanner.classifySourceType(path, bucket, name)
            )
        }
    }

    @Test
    fun classifySourceType_detectsDownloadedAndSocialFolders() {
        val downloadedCases = listOf(
            Triple("Download/", "Download", "image_123.jpg"),
            Triple("Downloads/Chrome/", "Chrome", "photo.webp"),
            Triple("Pictures/LINE/", "LINE", "1712345678901.jpg"),
            Triple("Pictures/Instagram/", "Instagram", "IMG_IG_01.jpg"),
            Triple("DCIM/Restored/", "Restored", "restored_01.jpg"),
            Triple("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/", "WhatsApp Images", "IMG-WA0001.jpg"),
            Triple("Pictures/Telegram/", "Telegram", "tg_photo.jpg"),
            Triple("Pictures/Saved Pictures/", "Saved Pictures", "meme.png"),
            Triple("Pictures/WeChat/", "WeChat", "mmexport123.jpg"),
            Triple("Pictures/OtherApp/", "OtherApp", "saved_card.jpg")
        )
        for ((path, bucket, name) in downloadedCases) {
            assertEquals(
                "Expected DOWNLOADED for path=$path bucket=$bucket name=$name",
                PhotoSourceType.DOWNLOADED,
                MediaStoreScanner.classifySourceType(path, bucket, name)
            )
        }
    }

    @Test
    fun classifySourceType_detectsScreenshotsBeforeCameraOrDownloadHints() {
        val screenshotCases = listOf(
            Triple("Pictures/Screenshots/", "Screenshots", "Screenshot_20260401-120000.png"),
            Triple("DCIM/Screenshots/", "Screenshots", "screen_01.png"),
            Triple("DCIM/Camera/", "Camera", "Screenshot_20260401.png"),
            Triple("Download/", "Download", "Screen_Shot_2026.png"),
            Triple("Pictures/螢幕截圖/", "螢幕截圖", "20260401.png"),
            Triple("Pictures/LINE/", "LINE", "截圖_20260401.png")
        )
        for ((path, bucket, name) in screenshotCases) {
            assertEquals(
                "Expected SCREENSHOT for path=$path bucket=$bucket name=$name",
                PhotoSourceType.SCREENSHOT,
                MediaStoreScanner.classifySourceType(path, bucket, name)
            )
        }
    }

    @Test
    fun applyOrientation_swapsOnlyOn90And270Degrees() {
        assertEquals(4000 to 3000, MediaStoreScanner.applyOrientation(4000, 3000, 0))
        assertEquals(4000 to 3000, MediaStoreScanner.applyOrientation(4000, 3000, 180))
        assertEquals(4000 to 3000, MediaStoreScanner.applyOrientation(4000, 3000, 360))

        assertEquals(3000 to 4000, MediaStoreScanner.applyOrientation(4000, 3000, 90))
        assertEquals(3000 to 4000, MediaStoreScanner.applyOrientation(4000, 3000, 270))
        assertEquals(3000 to 4000, MediaStoreScanner.applyOrientation(4000, 3000, -90))
        assertEquals(3000 to 4000, MediaStoreScanner.applyOrientation(4000, 3000, 450))

        // Non-positive dimensions are preserved safely
        assertEquals(0 to 3000, MediaStoreScanner.applyOrientation(0, 3000, 90))
        assertEquals(4000 to 0, MediaStoreScanner.applyOrientation(4000, 0, 270))
    }
}
