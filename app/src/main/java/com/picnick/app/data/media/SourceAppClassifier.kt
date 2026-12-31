package com.picnick.app.data.media

import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.SourceAppPhotoRow

/** 虛擬來源 App 相簿中「單一來源 App」分組統計。 */
data class SourceAppGroup(
    val appName: String,
    val count: Int,
    val coverUri: String
)

/** 單一來源類型（螢幕截圖／下載存圖）下的虛擬來源 App 相簿總覽。 */
data class SourceAppAlbumSummary(
    val sourceType: PhotoSourceType,
    val totalCount: Int = 0,
    val allCoverUri: String = "",
    val appGroups: List<SourceAppGroup> = emptyList(),
    val unknownCount: Int = 0,
    val unknownCoverUri: String = ""
)

/** 使用者在虛擬來源 App 相簿中點選的檢視目標。 */
sealed interface SourceAppSelection {
    data object All : SourceAppSelection
    data class App(val appName: String) : SourceAppSelection
    data object Unknown : SourceAppSelection
}

/**
 * F-078：僅依本機已授權且可靠的訊號（明確目錄、明確檔名樣式、下載圖的 MediaStore 寫入套件）
 * 辨識「螢幕截圖」與「下載／存圖」的來源 App；絕不建立實體資料夾、不動檔、不要求額外權限。
 *
 * 規則重點：
 * - 螢幕截圖絕不以系統截圖程式（如 SystemUI、SmartCapture、MIUI Screenshot）當成被截 App。
 * - 下載／存圖絕不以通用目錄（Download、Downloads、下載、Pictures、Saved Pictures 等）當成 App。
 * - 無法可靠辨識時一律回傳 null（歸為「來源不明」），絕不猜測。
 */
object SourceAppClassifier {
    const val UNKNOWN_APP_FILTER = "__unknown__"
    const val UNKNOWN_LABEL = "來源不明"

    private val GENERIC_FOLDER_NAMES = setOf(
        "download",
        "downloads",
        "下載",
        "picture",
        "pictures",
        "image",
        "images",
        "dcim",
        "media",
        "movies",
        "document",
        "documents",
        "saved",
        "saved pictures",
        "saved_pictures",
        "screenshot",
        "screenshots",
        "screen_shot",
        "screen_shots",
        "screenrecorder",
        "截圖",
        "螢幕截圖",
        "螢幕擷取",
        "restored",
        "camera",
        "相機",
        "other",
        "others",
        "其他",
        "android",
        "storage",
        "emulated",
        "0",
        "external",
        "files",
        "browser"
    )

    private val IGNORED_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.shell",
        "com.android.providers.media",
        "com.android.providers.media.module",
        "com.google.android.providers.media.module",
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.miui.screenshot",
        "com.miui.home",
        "com.samsung.android.app.smartcapture",
        "com.sec.android.app.smartcapture",
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.oplus.screenshot",
        "com.coloros.screenshot",
        "com.oneplus.screenshot",
        "com.huawei.screenrecorder",
        "com.asus.screenshot",
        "com.vivo.smartshot",
        "com.sonyericsson.screenshot",
        "com.google.android.markup",
        "com.android.gallery3d",
        "com.google.android.apps.photos",
        "com.sec.android.gallery3d",
        "com.miui.gallery"
    )

    private val IGNORED_SCREENSHOT_LABELS = setOf(
        "systemui",
        "system ui",
        "one ui home",
        "launcher",
        "pixel launcher",
        "miui home",
        "screenshot",
        "screenshots",
        "smartcapture",
        "screenrecorder",
        "downloads",
        "download",
        "下載",
        "gallery",
        "photos",
        "相簿",
        "設定",
        "settings"
    )

    private val PACKAGE_TO_APP_NAME = mapOf(
        "com.android.chrome" to "Chrome",
        "com.chrome.beta" to "Chrome",
        "com.chrome.dev" to "Chrome",
        "org.mozilla.firefox" to "Firefox",
        "com.microsoft.emmx" to "Edge",
        "com.sec.android.app.sbrowser" to "Samsung Internet",
        "com.brave.browser" to "Brave",
        "com.opera.browser" to "Opera",
        "jp.naver.line.android" to "LINE",
        "com.instagram.android" to "Instagram",
        "com.instagram.barcelona" to "Threads",
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.messenger.web" to "Telegram",
        "org.thunderdog.challegram" to "Telegram",
        "com.facebook.orca" to "Messenger",
        "com.facebook.mlite" to "Messenger",
        "com.facebook.katana" to "Facebook",
        "com.facebook.lite" to "Facebook",
        "com.tencent.mm" to "WeChat",
        "com.twitter.android" to "X",
        "com.reddit.frontpage" to "Reddit",
        "jp.pxv.android" to "Pixiv",
        "com.discord" to "Discord",
        "com.pinterest" to "Pinterest",
        "com.google.android.youtube" to "YouTube",
        "com.shopee.tw" to "Shopee",
        "com.shopee.app" to "Shopee",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.ss.android.ugc.trill" to "TikTok",
        "com.xingin.xhs" to "小紅書",
        "com.sparkslab.dcardreader" to "Dcard",
        "com.plurk.android" to "Plurk",
        "tv.danmaku.bili" to "bilibili",
        "com.bilibili.app.in" to "bilibili",
        "com.google.android.apps.maps" to "Google 地圖",
        "com.google.android.gm" to "Gmail",
        "com.slack" to "Slack",
        "com.microsoft.teams" to "Teams",
        "com.spotify.music" to "Spotify",
        "com.netflix.mediaclient" to "Netflix",
        "tw.com.gamer.android.activecenter" to "巴哈姆特"
    )

    private val ALIAS_TO_APP_NAME = mapOf(
        "chrome" to "Chrome",
        "google chrome" to "Chrome",
        "firefox" to "Firefox",
        "edge" to "Edge",
        "samsung internet" to "Samsung Internet",
        "brave" to "Brave",
        "opera" to "Opera",
        "line" to "LINE",
        "line images" to "LINE",
        "instagram" to "Instagram",
        "threads" to "Threads",
        "whatsapp" to "WhatsApp",
        "whatsapp images" to "WhatsApp",
        "telegram" to "Telegram",
        "telegram images" to "Telegram",
        "messenger" to "Messenger",
        "facebook" to "Facebook",
        "wechat" to "WeChat",
        "weixin" to "WeChat",
        "twitter" to "X",
        "x" to "X",
        "reddit" to "Reddit",
        "pixiv" to "Pixiv",
        "discord" to "Discord",
        "pinterest" to "Pinterest",
        "youtube" to "YouTube",
        "shopee" to "Shopee",
        "蝦皮" to "Shopee",
        "蝦皮購物" to "Shopee",
        "tiktok" to "TikTok",
        "xiaohongshu" to "小紅書",
        "rednote" to "小紅書",
        "小紅書" to "小紅書",
        "dcard" to "Dcard",
        "plurk" to "Plurk",
        "bilibili" to "bilibili",
        "google maps" to "Google 地圖",
        "maps" to "Google 地圖",
        "gmail" to "Gmail",
        "slack" to "Slack",
        "teams" to "Teams",
        "spotify" to "Spotify",
        "netflix" to "Netflix",
        "bahamut" to "巴哈姆特",
        "巴哈姆特" to "巴哈姆特",
        "ptt" to "PTT"
    )

    /** 支援 Samsung / OneUI / MIUI / HyperOS / OPPO / AOSP 帶來源後綴的截圖檔名。 */
    private val SCREENSHOT_TIMESTAMP_SUFFIX_REGEX = Regex(
        pattern = "^(?:screenshot|screen_shot|截圖)[_\\-\\s]+\\d{4}[_\\-]?\\d{2}[_\\-]?\\d{2}[_\\-\\sT]+\\d{2}[_\\-]?\\d{2}[_\\-]?\\d{2}(?:[_\\-]\\d{1,4})?[_\\-\\s]+(.+)$",
        option = RegexOption.IGNORE_CASE
    )
    private val WHATSAPP_FILE_REGEX = Regex("^IMG[_-]\\d{8}[_-]WA\\d+.*", RegexOption.IGNORE_CASE)
    private val PURE_NUMBER_OR_DATE_REGEX = Regex("^[\\d_\\-\\s().]+$")
    private val PACKAGE_NAME_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){1,}$")

    fun classify(
        sourceType: PhotoSourceType,
        relativePath: String,
        bucketName: String,
        displayName: String,
        ownerPackageName: String? = null
    ): String? {
        return when (sourceType) {
            PhotoSourceType.CAMERA -> null
            PhotoSourceType.SCREENSHOT -> classifyScreenshot(
                relativePath = relativePath,
                bucketName = bucketName,
                displayName = displayName
            )
            PhotoSourceType.DOWNLOADED -> classifyDownloaded(
                relativePath = relativePath,
                bucketName = bucketName,
                displayName = displayName,
                ownerPackageName = ownerPackageName
            )
        }
    }

    /** 優先採用同步階段以完整本機訊號計算並儲存的 sourceApp；若尚未同步則只以現有可靠欄位補推。 */
    fun resolveStoredOrFallback(
        sourceType: PhotoSourceType,
        storedSourceApp: String?,
        bucketName: String,
        displayName: String
    ): String? {
        val stored = storedSourceApp?.trim()?.takeIf { it.isNotEmpty() }
        if (stored != null) return stored
        return classify(
            sourceType = sourceType,
            relativePath = "",
            bucketName = bucketName,
            displayName = displayName,
            ownerPackageName = null
        )
    }

    fun buildSummary(
        sourceType: PhotoSourceType,
        rows: List<SourceAppPhotoRow>
    ): SourceAppAlbumSummary {
        if (rows.isEmpty()) {
            return SourceAppAlbumSummary(sourceType = sourceType)
        }
        val countsByApp = LinkedHashMap<String, MutableList<SourceAppPhotoRow>>()
        var unknownCount = 0
        var unknownCoverUri = ""
        for (row in rows) {
            val resolved = resolveStoredOrFallback(
                sourceType = sourceType,
                storedSourceApp = row.sourceApp,
                bucketName = row.bucketName,
                displayName = row.displayName
            )
            if (resolved == null) {
                if (unknownCount == 0) unknownCoverUri = row.contentUri
                unknownCount++
            } else {
                countsByApp.getOrPut(resolved) { mutableListOf() }.add(row)
            }
        }
        val appGroups = countsByApp.entries
            .map { (appName, items) ->
                SourceAppGroup(
                    appName = appName,
                    count = items.size,
                    coverUri = items.first().contentUri
                )
            }
            .sortedWith(compareByDescending<SourceAppGroup> { it.count }.thenBy { it.appName.lowercase() })

        return SourceAppAlbumSummary(
            sourceType = sourceType,
            totalCount = rows.size,
            allCoverUri = rows.first().contentUri,
            appGroups = appGroups,
            unknownCount = unknownCount,
            unknownCoverUri = unknownCoverUri
        )
    }

    private fun classifyScreenshot(
        relativePath: String,
        bucketName: String,
        displayName: String
    ): String? {
        // 1. 截圖檔名明確後綴（例如 Screenshot_20250101_120000_Instagram.jpg 或 ..._jp.naver.line.android.jpg）
        val baseName = stripExtension(displayName)
        val match = SCREENSHOT_TIMESTAMP_SUFFIX_REGEX.matchEntire(baseName)
        if (match != null) {
            val rawSuffix = match.groupValues[1].trim().trim('_', '-', ' ')
            val mapped = mapScreenshotSuffix(rawSuffix)
            if (mapped != null) return mapped
        }

        // 2. 明確的 Screenshots 子目錄（例如 Pictures/Screenshots/Chrome/）
        val subFolder = extractScreenshotSubfolder(relativePath)
        if (subFolder != null) {
            val mapped = mapKnownAppToken(subFolder)
            if (mapped != null) return mapped
        }

        // 3. 若 bucketName 本身是明確 App 名稱且非通用截圖／下載資料夾（例如自建 Screenshots/LINE 子夾）
        val bucketMapped = mapKnownAppToken(bucketName)
        if (bucketMapped != null) return bucketMapped

        // 絕不使用 OWNER_PACKAGE_NAME（系統截圖程式不等於被截的 App）
        return null
    }

    private fun classifyDownloaded(
        relativePath: String,
        bucketName: String,
        displayName: String,
        ownerPackageName: String?
    ): String? {
        // 1. 明確路徑目錄（含 Android/media/<package>/... 與 Pictures/<App>/、Download/<App>/）
        val fromPath = extractAppFromRelativePath(relativePath)
        if (fromPath != null) return fromPath

        // 2. 明確資料夾名稱（排除 Download / Downloads / 下載 / Pictures 等通用目錄）
        val fromBucket = mapKnownAppToken(bucketName)
        if (fromBucket != null) return fromBucket

        // 3. 明確且無歧義的 App 存圖檔名前綴
        val fromFilename = extractAppFromDownloadedFilename(displayName)
        if (fromFilename != null) return fromFilename

        // 4. MediaStore OWNER_PACKAGE_NAME（僅接受已確認的來源套件，排除系統／下載管理器）
        val fromOwner = mapOwnerPackage(ownerPackageName)
        if (fromOwner != null) return fromOwner

        return null
    }

    private fun mapScreenshotSuffix(rawSuffix: String): String? {
        if (rawSuffix.isBlank() || PURE_NUMBER_OR_DATE_REGEX.matches(rawSuffix)) return null
        val lower = rawSuffix.lowercase()
        if (lower in IGNORED_PACKAGES || lower in IGNORED_SCREENSHOT_LABELS || lower in GENERIC_FOLDER_NAMES) {
            return null
        }
        if (PACKAGE_NAME_REGEX.matches(lower)) {
            return PACKAGE_TO_APP_NAME[lower]
        }
        return ALIAS_TO_APP_NAME[lower]
    }

    private fun extractScreenshotSubfolder(relativePath: String): String? {
        val segments = relativePath.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val idx = segments.indexOfFirst { seg ->
            val lower = seg.lowercase()
            lower == "screenshots" || lower == "screenshot" || lower == "截圖" || lower == "螢幕截圖"
        }
        if (idx < 0 || idx + 1 >= segments.size) return null
        val next = segments[idx + 1]
        if (next.lowercase() in GENERIC_FOLDER_NAMES) return null
        return next
    }

    private fun extractAppFromRelativePath(relativePath: String): String? {
        val segments = relativePath.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null

        // Android/media/<package>/...
        for (i in 0 until segments.size - 1) {
            if (segments[i].equals("media", ignoreCase = true) &&
                i > 0 && segments[i - 1].equals("android", ignoreCase = true)
            ) {
                val pkg = segments[i + 1].lowercase()
                val mapped = mapOwnerPackage(pkg)
                if (mapped != null) return mapped
            }
        }

        // 其他明確子目錄（從最內層往外找第一個已知 App 目錄）
        for (seg in segments.asReversed()) {
            val lower = seg.lowercase()
            if (lower in GENERIC_FOLDER_NAMES) continue
            val mapped = mapKnownAppToken(seg)
            if (mapped != null) return mapped
        }
        return null
    }

    private fun extractAppFromDownloadedFilename(displayName: String): String? {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("fb_img_") -> "Facebook"
            WHATSAPP_FILE_REGEX.matches(trimmed) -> "WhatsApp"
            lower.startsWith("mmexport") || lower.startsWith("wx_camera_") -> "WeChat"
            lower.startsWith("line_album_") || lower.startsWith("line_oa_chat_") -> "LINE"
            else -> null
        }
    }

    private fun mapKnownAppToken(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        if (lower in GENERIC_FOLDER_NAMES || lower in IGNORED_PACKAGES || lower in IGNORED_SCREENSHOT_LABELS) {
            return null
        }
        PACKAGE_TO_APP_NAME[lower]?.let { return it }
        ALIAS_TO_APP_NAME[lower]?.let { return it }
        return null
    }

    private fun mapOwnerPackage(rawPackage: String?): String? {
        val pkg = rawPackage?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty() || pkg in IGNORED_PACKAGES) return null
        return PACKAGE_TO_APP_NAME[pkg]
    }

    private fun stripExtension(displayName: String): String {
        val trimmed = displayName.trim()
        val dot = trimmed.lastIndexOf('.')
        return if (dot > 0) trimmed.substring(0, dot) else trimmed
    }
}
