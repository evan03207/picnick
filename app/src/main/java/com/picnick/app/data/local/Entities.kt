package com.picnick.app.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class PhotoSourceType(val key: String, val label: String) {
    CAMERA("camera", "相機實拍"),
    DOWNLOADED("downloaded", "下載／存圖"),
    SCREENSHOT("screenshot", "螢幕截圖");

    companion object {
        fun fromKey(key: String?): PhotoSourceType? =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) }
    }
}

@Entity(
    tableName = "photos",
    indices = [
        Index(value = ["dateTakenMillis"]),
        Index(value = ["bucketName"]),
        Index(value = ["categoryKey"]),
        Index(value = ["indexedAtMillis"]),
        Index(value = ["embeddingVersion"]),
        Index(value = ["cityName"]),
        Index(value = ["sourceType"]),
        Index(value = ["sourceApp"]),
        Index(value = ["isFavorite"]),
        Index(value = ["manualCategoryKey"]),
        Index(value = ["isVisible"])
    ]
)
data class PhotoEntity(
    @PrimaryKey val mediaId: Long,
    val contentUri: String,
    val displayName: String,
    val bucketName: String,
    val dateTakenMillis: Long,
    val dateModifiedSeconds: Long,
    val width: Int,
    val height: Int,
    val isScreenshot: Boolean,
    val isFavorite: Boolean = false,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val cityName: String? = null,
    val countryName: String? = null,
    val ocrText: String = "",
    /** 針對中英文最佳化的斷詞欄位，搭配精準詞組與 LIKE 檢索 */
    val ocrSearchTokens: String = "",
    /** 正規化（0..1）OCR 行座標 JSON，供原圖螢光筆高亮動畫繪製 */
    val ocrBoxesJson: String = "",
    val categoryKey: String? = null,
    val categoryScore: Float = 0f,
    /** L2-normalized embedding 以 int16 量化儲存（512 維約 1 KB） */
    val embedding: ByteArray? = null,
    /** 目前向量對應的端側模型版本號；0 表示尚未產生向量 */
    val embeddingVersion: Int = 0,
    /** 0 表示尚未完成 OCR 與 EXIF 索引 */
    val indexedAtMillis: Long = 0L,
    val indexErrorCount: Int = 0,
    val sourceType: String = PhotoSourceType.CAMERA.key,
    /** F-078：可靠的本機來源 App（螢幕截圖／下載存圖虛擬相簿使用；無法可靠辨識時為 null） */
    val sourceApp: String? = null,
    val fileSizeBytes: Long = 0L,
    val manualCategoryKey: String? = null,
    /** -1 = 尚未分析；0 = 無人臉；1 = 單人；>= 2 = 合照 */
    val faceCount: Int = -1,
    /** 0f..1f 綜合品質分數（清晰度 + 張眼 + 微笑） */
    val qualityScore: Float = 0f,
    /** -1f = 尚未分析；0f..1f 正規化 256px Laplacian 清晰度 */
    val blurScore: Float = -1f,
    /** 是否在目前系統相片授權範圍內可見（縮小授權時改為 0，不刪除使用者標記） */
    val isVisible: Boolean = true,
    /** 單調遞增的內容版本號（偵測到同秒覆寫／大小或尺寸變化／時間異動時原子 +1） */
    val contentVersion: Long = 1L,
    /** 跨刪除重建絕不重用的單調遞增實例身分（防止同 mediaId + 同秒刪除再插入時舊工作寫回） */
    val mediaInstanceId: Long = 1L
) {
    val effectiveCategoryKey: String?
        get() = manualCategoryKey ?: categoryKey

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PhotoEntity) return false
        return mediaId == other.mediaId &&
            dateModifiedSeconds == other.dateModifiedSeconds &&
            width == other.width &&
            height == other.height &&
            fileSizeBytes == other.fileSizeBytes &&
            isScreenshot == other.isScreenshot &&
            sourceType == other.sourceType &&
            sourceApp == other.sourceApp &&
            isFavorite == other.isFavorite &&
            indexedAtMillis == other.indexedAtMillis &&
            embeddingVersion == other.embeddingVersion &&
            categoryKey == other.categoryKey &&
            manualCategoryKey == other.manualCategoryKey &&
            faceCount == other.faceCount &&
            qualityScore == other.qualityScore &&
            blurScore == other.blurScore &&
            isVisible == other.isVisible &&
            contentVersion == other.contentVersion &&
            mediaInstanceId == other.mediaInstanceId &&
            ocrText == other.ocrText &&
            ocrSearchTokens == other.ocrSearchTokens &&
            ocrBoxesJson == other.ocrBoxesJson
    }

    override fun hashCode(): Int = mediaId.hashCode()
}

@Entity(tableName = "smart_albums")
data class SmartAlbumEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val queryText: String,
    val onlyScreenshots: Boolean = false,
    val onlyWithText: Boolean = false,
    val cityFilter: String? = null,
    val scopeName: String = "ALL",
    val bucketFilter: String? = null,
    val minSimilarity: Float = 0.28f,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val sourceFilter: String? = null,
    val onlyFavorites: Boolean = false,
    val categoryFilter: String? = null
)

@Entity(tableName = "recent_searches")
data class RecentSearchEntity(
    @PrimaryKey val query: String,
    val updatedAtMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "event_labels")
data class EventLabelEntity(
    @PrimaryKey val eventKey: String,
    val customTitle: String,
    val startMillis: Long,
    val endMillis: Long,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val coverUri: String? = null
)

@Entity(tableName = "clutter_dismissals")
data class ClutterDismissalEntity(
    @PrimaryKey val mediaId: Long,
    val reasonKey: String,
    val dismissedAtMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "sync_metadata")
data class SyncMetadataEntity(
    @PrimaryKey val id: Int = 1,
    val lastConfirmedAccessLevel: String = "",
    val nextInstanceId: Long = 1L
)
