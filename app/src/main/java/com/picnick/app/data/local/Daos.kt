package com.picnick.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class CategoryCount(
    val categoryKey: String,
    val count: Int,
    val coverUri: String
)

data class BucketCount(
    val bucketName: String,
    val count: Int,
    val coverUri: String
)

data class SourceCount(
    val sourceType: String,
    val count: Int,
    val coverUri: String
)

data class SourceAppPhotoRow(
    val mediaId: Long,
    val contentUri: String,
    val displayName: String,
    val bucketName: String,
    val dateTakenMillis: Long,
    val sourceType: String,
    val sourceApp: String? = null
)

data class CityCount(
    val cityName: String,
    val count: Int,
    val coverUri: String = ""
)

data class FavoriteAlbumStats(
    val count: Int,
    val coverUri: String?
)

data class IndexProgressStats(
    val totalCount: Int,
    val indexedCount: Int,
    val embeddedCount: Int = 0
)

data class TimelinePhotoRow(
    val mediaId: Long,
    val contentUri: String,
    val displayName: String,
    val dateTakenMillis: Long,
    val isFavorite: Boolean,
    val width: Int,
    val height: Int,
    val sourceType: String = PhotoSourceType.CAMERA.key,
    val isScreenshot: Boolean = false,
    val mediaInstanceId: Long = 1L,
    val contentVersion: Long = 1L
)

data class MediaModifiedRow(
    val mediaId: Long,
    val dateModifiedSeconds: Long
)

data class MediaSyncRow(
    val mediaId: Long,
    val displayName: String,
    val bucketName: String,
    val dateTakenMillis: Long,
    val dateModifiedSeconds: Long,
    val sourceType: String,
    val sourceApp: String? = null,
    val isScreenshot: Boolean,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long = 0L,
    val isVisible: Boolean = true,
    val contentVersion: Long = 1L,
    val mediaInstanceId: Long = 1L
)

data class PhotoVisibilityStamp(
    val mediaId: Long,
    val isVisible: Boolean,
    val mediaInstanceId: Long,
    val contentVersion: Long
)

data class EmbeddingFingerprint(
    val count: Int,
    val idSum: Long,
    val maxIndexedAt: Long,
    val instanceIdSum: Long = 0L,
    val versionSum: Long = 0L
)

data class VisibleIndexFingerprint(
    val count: Int = 0,
    val idSum: Long = 0L,
    val instanceIdSum: Long = 0L,
    val versionSum: Long = 0L,
    val maxIndexedAt: Long = 0L,
    val favoriteCount: Int = 0,
    val categorizedCount: Int = 0,
    val ocrLengthSum: Long = 0L,
    val cityCount: Int = 0,
    val embeddingVersionSum: Long = 0L
)

data class EventCandidateRow(
    val mediaId: Long,
    val contentUri: String,
    val dateTakenMillis: Long,
    val cityName: String?,
    val latitude: Double?,
    val longitude: Double?,
    val isScreenshot: Boolean
)

data class PhotoEmbeddingRow(
    val mediaId: Long,
    val embedding: ByteArray
)

data class PhotoGpsRow(
    val mediaId: Long,
    val latitude: Double,
    val longitude: Double,
    val cityName: String?,
    val countryName: String?,
    val dateModifiedSeconds: Long = 0L,
    val contentVersion: Long = 1L,
    val mediaInstanceId: Long = 1L
)

data class PhotoSearchRow(
    val mediaId: Long,
    val contentUri: String,
    val displayName: String,
    val bucketName: String,
    val dateTakenMillis: Long,
    val dateModifiedSeconds: Long,
    val width: Int,
    val height: Int,
    val isScreenshot: Boolean,
    val isFavorite: Boolean,
    val latitude: Double?,
    val longitude: Double?,
    val cityName: String?,
    val countryName: String?,
    val ocrText: String,
    val categoryKey: String?,
    val categoryScore: Float,
    val embeddingVersion: Int,
    val indexedAtMillis: Long,
    val indexErrorCount: Int,
    val sourceType: String,
    val sourceApp: String? = null,
    val fileSizeBytes: Long,
    val manualCategoryKey: String?,
    val faceCount: Int,
    val qualityScore: Float,
    val blurScore: Float,
    val isVisible: Boolean = true,
    val contentVersion: Long = 1L,
    val mediaInstanceId: Long = 1L
) {
    fun toLightPhotoEntity(): PhotoEntity = PhotoEntity(
        mediaId = mediaId,
        contentUri = contentUri,
        displayName = displayName,
        bucketName = bucketName,
        dateTakenMillis = dateTakenMillis,
        dateModifiedSeconds = dateModifiedSeconds,
        width = width,
        height = height,
        isScreenshot = isScreenshot,
        isFavorite = isFavorite,
        latitude = latitude,
        longitude = longitude,
        cityName = cityName,
        countryName = countryName,
        ocrText = ocrText,
        ocrSearchTokens = "",
        ocrBoxesJson = "",
        categoryKey = categoryKey,
        categoryScore = categoryScore,
        embedding = null,
        embeddingVersion = embeddingVersion,
        indexedAtMillis = indexedAtMillis,
        indexErrorCount = indexErrorCount,
        sourceType = sourceType,
        sourceApp = sourceApp,
        fileSizeBytes = fileSizeBytes,
        manualCategoryKey = manualCategoryKey,
        faceCount = faceCount,
        qualityScore = qualityScore,
        blurScore = blurScore,
        isVisible = isVisible,
        contentVersion = contentVersion,
        mediaInstanceId = mediaInstanceId
    )
}

@Dao
interface PhotoDao {
    @Query(
        """
        SELECT mediaId, contentUri, displayName, dateTakenMillis, isFavorite, width, height, sourceType, isScreenshot, mediaInstanceId, contentVersion
        FROM photos
        WHERE isVisible = 1
        ORDER BY dateTakenMillis DESC
        """
    )
    fun observeTimelinePhotos(): Flow<List<TimelinePhotoRow>>

    @Query("SELECT * FROM photos WHERE isVisible = 1 ORDER BY dateTakenMillis DESC")
    fun observeAllPhotos(): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photos WHERE mediaId = :mediaId AND isVisible = 1 LIMIT 1")
    fun observePhoto(mediaId: Long): Flow<PhotoEntity?>

    @Query("SELECT * FROM photos WHERE mediaId = :mediaId AND isVisible = 1 LIMIT 1")
    suspend fun getPhoto(mediaId: Long): PhotoEntity?

    @Query("SELECT * FROM photos WHERE mediaId = :mediaId LIMIT 1")
    suspend fun getPhotoAnyVisibility(mediaId: Long): PhotoEntity?

    @Query("SELECT COUNT(*) > 0 FROM photos WHERE mediaId = :mediaId AND isVisible = 1")
    suspend fun isPhotoVisible(mediaId: Long): Boolean

    @Query("SELECT mediaId, isVisible, mediaInstanceId, contentVersion FROM photos WHERE mediaId = :mediaId LIMIT 1")
    suspend fun getPhotoVisibilityStamp(mediaId: Long): PhotoVisibilityStamp?

    @Query("SELECT mediaId FROM photos WHERE isVisible = 1 AND mediaId IN (:ids)")
    suspend fun getVisibleIds(ids: List<Long>): List<Long>

    @Query("SELECT mediaId, isVisible, mediaInstanceId, contentVersion FROM photos WHERE isVisible = 1 AND mediaId IN (:ids)")
    suspend fun getVisibleStamps(ids: List<Long>): List<PhotoVisibilityStamp>

    @Query("SELECT lastConfirmedAccessLevel FROM sync_metadata WHERE id = 1 LIMIT 1")
    suspend fun getLastConfirmedAccessLevel(): String?

    @Query("SELECT * FROM sync_metadata WHERE id = 1 LIMIT 1")
    suspend fun getSyncMetadata(): SyncMetadataEntity?

    @Query("SELECT MAX(mediaInstanceId) FROM photos")
    suspend fun getMaxMediaInstanceId(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveSyncMetadata(meta: SyncMetadataEntity)

    @Query("SELECT * FROM photos WHERE mediaId IN (:ids) AND isVisible = 1")
    suspend fun getPhotosByIds(ids: List<Long>): List<PhotoEntity>

    @Query(
        """
        SELECT mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
               width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
               ocrText, categoryKey, categoryScore, embeddingVersion, indexedAtMillis, indexErrorCount,
               sourceType, sourceApp, fileSizeBytes, manualCategoryKey, faceCount, qualityScore, blurScore,
               isVisible, contentVersion, mediaInstanceId
        FROM photos
        WHERE mediaId IN (:ids) AND isVisible = 1
        """
    )
    suspend fun getPhotoSearchRowsByIds(ids: List<Long>): List<PhotoSearchRow>

    @Query(
        """
        SELECT COUNT(*) AS count,
               COALESCE(SUM(mediaId), 0) AS idSum,
               COALESCE(SUM(mediaInstanceId), 0) AS instanceIdSum,
               COALESCE(SUM(contentVersion), 0) AS versionSum,
               COALESCE(MAX(indexedAtMillis), 0) AS maxIndexedAt,
               COALESCE(SUM(CASE WHEN isFavorite = 1 THEN 1 ELSE 0 END), 0) AS favoriteCount,
               COALESCE(SUM(CASE WHEN COALESCE(manualCategoryKey, categoryKey) IS NOT NULL THEN 1 ELSE 0 END), 0) AS categorizedCount,
               COALESCE(SUM(LENGTH(ocrText)), 0) AS ocrLengthSum,
               COALESCE(SUM(CASE WHEN cityName IS NOT NULL AND cityName != '' THEN 1 ELSE 0 END), 0) AS cityCount,
               COALESCE(SUM(CASE WHEN embedding IS NOT NULL THEN embeddingVersion ELSE 0 END), 0) AS embeddingVersionSum
        FROM photos
        WHERE isVisible = 1
        """
    )
    suspend fun getVisibleIndexFingerprint(): VisibleIndexFingerprint

    @Query("SELECT mediaId FROM photos WHERE isVisible = 1")
    suspend fun getAllMediaIds(): List<Long>

    @Query("SELECT mediaId, dateModifiedSeconds FROM photos WHERE isVisible = 1")
    suspend fun getMediaModifiedRows(): List<MediaModifiedRow>

    @Query("SELECT mediaId, displayName, bucketName, dateTakenMillis, dateModifiedSeconds, sourceType, sourceApp, isScreenshot, width, height, fileSizeBytes, isVisible, contentVersion, mediaInstanceId FROM photos")
    suspend fun getMediaSyncRows(): List<MediaSyncRow>

    @Query("UPDATE photos SET isVisible = 0 WHERE isVisible = 1")
    suspend fun hideAllPhotos()

    @Query("UPDATE photos SET isVisible = :visible WHERE mediaId IN (:ids)")
    suspend fun setVisibilityByIds(ids: List<Long>, visible: Boolean)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReplace(photos: List<PhotoEntity>)

    @Query("UPDATE photos SET displayName = :displayName, bucketName = :bucketName WHERE mediaId = :mediaId")
    suspend fun updateNames(mediaId: Long, displayName: String, bucketName: String)

    @Query("UPDATE photos SET sourceType = :sourceType, isScreenshot = :isScreenshot WHERE mediaId = :mediaId")
    suspend fun updateSourceType(mediaId: Long, sourceType: String, isScreenshot: Boolean)

    @Query("UPDATE photos SET sourceApp = :sourceApp WHERE mediaId = :mediaId")
    suspend fun updateSourceApp(mediaId: Long, sourceApp: String?)

    @Query("UPDATE photos SET width = :width, height = :height WHERE mediaId = :mediaId")
    suspend fun updateDimensions(mediaId: Long, width: Int, height: Int)

    @Query("UPDATE photos SET dateTakenMillis = :dateTakenMillis WHERE mediaId = :mediaId")
    suspend fun updateDateTaken(mediaId: Long, dateTakenMillis: Long)

    @Query("UPDATE photos SET fileSizeBytes = :fileSizeBytes WHERE mediaId = :mediaId")
    suspend fun updateFileSize(mediaId: Long, fileSizeBytes: Long)

    @Query("SELECT * FROM photos WHERE isVisible = 1 AND dateTakenMillis BETWEEN :startMillis AND :endMillis ORDER BY dateTakenMillis ASC")
    suspend fun getPhotosInTimeWindow(startMillis: Long, endMillis: Long): List<PhotoEntity>

    @Query(
        """
        SELECT * FROM photos
        WHERE isVisible = 1
          AND dateTakenMillis BETWEEN :startMillis AND :endMillis
          AND isScreenshot = 0
        ORDER BY dateTakenMillis ASC
        """
    )
    suspend fun getPhotosInTimeWindowNoScreenshots(startMillis: Long, endMillis: Long): List<PhotoEntity>

    @Query(
        """
        SELECT * FROM photos
        WHERE isVisible = 1
          AND dateTakenMillis BETWEEN :startMillis AND :endMillis
          AND isScreenshot = 0
        ORDER BY dateTakenMillis ASC
        """
    )
    fun observePhotosInTimeWindowNoScreenshots(startMillis: Long, endMillis: Long): Flow<List<PhotoEntity>>

    @Query("SELECT MIN(dateTakenMillis) FROM photos WHERE isVisible = 1 AND isScreenshot = 0")
    suspend fun getEarliestNonScreenshotMillis(): Long?

    @Query("SELECT * FROM photos WHERE isVisible = 1 ORDER BY dateTakenMillis DESC LIMIT :limit OFFSET :offset")
    suspend fun getPhotosPaged(limit: Int, offset: Int): List<PhotoEntity>

    @Query("SELECT * FROM photos WHERE isVisible = 1 AND latitude IS NOT NULL AND longitude IS NOT NULL")
    suspend fun getPhotosWithGps(): List<PhotoEntity>

    @Query(
        """
        SELECT mediaId, latitude, longitude, cityName, countryName, dateModifiedSeconds, contentVersion, mediaInstanceId
        FROM photos
        WHERE isVisible = 1 AND latitude IS NOT NULL AND longitude IS NOT NULL
        """
    )
    suspend fun getPhotosWithGpsLite(): List<PhotoGpsRow>

    @Query(
        """
        UPDATE photos
        SET cityName = :cityName, countryName = :countryName
        WHERE mediaId = :mediaId
          AND isVisible = 1
          AND dateModifiedSeconds = :expectedDateModifiedSeconds
          AND contentVersion = :expectedContentVersion
          AND mediaInstanceId = :expectedMediaInstanceId
          AND latitude = :expectedLatitude
          AND longitude = :expectedLongitude
        """
    )
    suspend fun updatePlaceGuarded(
        mediaId: Long,
        expectedDateModifiedSeconds: Long,
        expectedContentVersion: Long,
        expectedLatitude: Double,
        expectedLongitude: Double,
        cityName: String?,
        countryName: String?,
        expectedMediaInstanceId: Long = 1L
    ): Int

    @Query("UPDATE photos SET cityName = :cityName, countryName = :countryName WHERE mediaId = :mediaId AND isVisible = 1")
    suspend fun updatePlace(mediaId: Long, cityName: String?, countryName: String?)

    @Query(
        """
        SELECT mediaId, contentUri, dateTakenMillis, cityName, latitude, longitude, isScreenshot
        FROM photos
        WHERE isVisible = 1 AND isScreenshot = 0
        ORDER BY dateTakenMillis ASC
        """
    )
    fun observePhotosForEvents(): Flow<List<EventCandidateRow>>

    @Query(
        """
        UPDATE photos
        SET dateModifiedSeconds = :dateModifiedSeconds,
            contentVersion = contentVersion + 1,
            ocrText = '',
            ocrSearchTokens = '',
            ocrBoxesJson = '',
            categoryKey = NULL,
            categoryScore = 0.0,
            embedding = NULL,
            embeddingVersion = 0,
            latitude = NULL,
            longitude = NULL,
            cityName = NULL,
            countryName = NULL,
            faceCount = -1,
            qualityScore = 0.0,
            blurScore = -1.0,
            indexedAtMillis = 0,
            indexErrorCount = 0
        WHERE mediaId = :mediaId
        """
    )
    suspend fun resetForReindex(mediaId: Long, dateModifiedSeconds: Long)

    @Query("SELECT COUNT(*) FROM photos WHERE isVisible = 1 AND indexedAtMillis = 0 AND indexErrorCount < 3")
    suspend fun countUnindexed(): Int

    @Query("SELECT COUNT(*) FROM photos WHERE isVisible = 1 AND indexErrorCount >= 3")
    suspend fun countFailedIndex(): Int

    @Query("UPDATE photos SET indexErrorCount = 0 WHERE isVisible = 1 AND indexErrorCount >= 3")
    suspend fun resetFailedIndex()

    @Query(
        """
        SELECT * FROM photos
        WHERE isVisible = 1 AND indexedAtMillis = 0 AND indexErrorCount < 3
        ORDER BY dateTakenMillis DESC
        LIMIT :limit
        """
    )
    suspend fun getUnindexedRecent(limit: Int): List<PhotoEntity>

    @Query(
        """
        SELECT * FROM photos
        WHERE isVisible = 1
          AND indexedAtMillis > 0
          AND (embedding IS NULL OR embeddingVersion < :targetVersion)
          AND indexErrorCount < 3
        ORDER BY dateTakenMillis DESC
        LIMIT :limit
        """
    )
    suspend fun getPhotosNeedingEmbedding(targetVersion: Int, limit: Int): List<PhotoEntity>

    @Query(
        """
        SELECT COUNT(*) AS totalCount,
               COALESCE(SUM(CASE WHEN indexedAtMillis > 0 THEN 1 ELSE 0 END), 0) AS indexedCount,
               COALESCE(SUM(CASE WHEN indexedAtMillis > 0 AND embedding IS NOT NULL AND embeddingVersion > 0 THEN 1 ELSE 0 END), 0) AS embeddedCount
        FROM photos
        WHERE isVisible = 1
        """
    )
    fun observeIndexStats(): Flow<IndexProgressStats>

    @Query("SELECT mediaId, embedding FROM photos WHERE isVisible = 1 AND embedding IS NOT NULL AND embeddingVersion > 0")
    suspend fun getAllEmbeddings(): List<PhotoEmbeddingRow>

    @Query("SELECT mediaId, embedding FROM photos WHERE isVisible = 1 AND embedding IS NOT NULL AND embeddingVersion = :version")
    suspend fun getEmbeddingsByVersion(version: Int): List<PhotoEmbeddingRow>

    @Query("SELECT COUNT(*) FROM photos WHERE isVisible = 1 AND indexedAtMillis > 0 AND (embedding IS NULL OR embeddingVersion < :targetVersion) AND indexErrorCount < 3")
    suspend fun countNeedingEmbedding(targetVersion: Int): Int

    @Query("SELECT COUNT(*) FROM photos WHERE isVisible = 1 AND embedding IS NOT NULL AND embeddingVersion = :version")
    suspend fun countEmbeddedByVersion(version: Int): Int

    @Query(
        """
        SELECT COUNT(*) AS count,
               COALESCE(SUM(mediaId), 0) AS idSum,
               COALESCE(MAX(indexedAtMillis), 0) AS maxIndexedAt,
               COALESCE(SUM(mediaInstanceId), 0) AS instanceIdSum,
               COALESCE(SUM(contentVersion), 0) AS versionSum
        FROM photos
        WHERE isVisible = 1 AND embedding IS NOT NULL AND embeddingVersion = :version
        """
    )
    suspend fun getEmbeddingFingerprint(version: Int): EmbeddingFingerprint

    @Query(
        """
        SELECT mediaId, contentUri, displayName, bucketName, dateTakenMillis, dateModifiedSeconds,
               width, height, isScreenshot, isFavorite, latitude, longitude, cityName, countryName,
               ocrText, categoryKey, categoryScore, embeddingVersion, indexedAtMillis, indexErrorCount,
               sourceType, sourceApp, fileSizeBytes, manualCategoryKey, faceCount, qualityScore, blurScore, isVisible, contentVersion, mediaInstanceId
        FROM photos
        WHERE isVisible = 1
          AND (:onlyScreenshots = 0 OR isScreenshot = 1)
          AND (:onlyWithText = 0 OR length(trim(ocrText)) > 0)
          AND (:cityName IS NULL OR cityName LIKE '%' || :cityName || '%' OR countryName LIKE '%' || :cityName || '%')
          AND (:bucketName IS NULL OR bucketName = :bucketName)
          AND (:categoryKey IS NULL OR COALESCE(manualCategoryKey, categoryKey) = :categoryKey)
          AND (:fromMillis IS NULL OR dateTakenMillis >= :fromMillis)
          AND (:toMillis IS NULL OR dateTakenMillis <= :toMillis)
          AND (:sourceType IS NULL OR sourceType = :sourceType)
        ORDER BY dateTakenMillis DESC
        """
    )
    suspend fun filterPhotosLite(
        onlyScreenshots: Boolean = false,
        onlyWithText: Boolean = false,
        cityName: String? = null,
        bucketName: String? = null,
        categoryKey: String? = null,
        fromMillis: Long? = null,
        toMillis: Long? = null,
        sourceType: String? = null
    ): List<PhotoSearchRow>

    @Query(
        """
        SELECT * FROM photos
        WHERE isVisible = 1
          AND (:onlyScreenshots = 0 OR isScreenshot = 1)
          AND (:onlyWithText = 0 OR length(trim(ocrText)) > 0)
          AND (:onlyFavorites = 0 OR isFavorite = 1)
          AND (:cityName IS NULL OR cityName LIKE '%' || :cityName || '%' OR countryName LIKE '%' || :cityName || '%')
          AND (:bucketName IS NULL OR bucketName = :bucketName)
          AND (:categoryKey IS NULL OR COALESCE(manualCategoryKey, categoryKey) = :categoryKey)
          AND (:fromMillis IS NULL OR dateTakenMillis >= :fromMillis)
          AND (:toMillis IS NULL OR dateTakenMillis <= :toMillis)
          AND (:sourceType IS NULL OR sourceType = :sourceType)
          AND (:faceMode IS NULL
               OR (:faceMode = 'solo' AND faceCount = 1)
               OR (:faceMode = 'group' AND faceCount >= 2))
        ORDER BY dateTakenMillis DESC
        """
    )
    suspend fun filterPhotos(
        onlyScreenshots: Boolean = false,
        onlyWithText: Boolean = false,
        cityName: String? = null,
        bucketName: String? = null,
        categoryKey: String? = null,
        fromMillis: Long? = null,
        toMillis: Long? = null,
        sourceType: String? = null,
        onlyFavorites: Boolean = false,
        faceMode: String? = null
    ): List<PhotoEntity>

    @Query(
        """
        SELECT COUNT(*) AS count,
               (SELECT contentUri FROM photos WHERE isVisible = 1 AND isFavorite = 1 ORDER BY dateTakenMillis DESC LIMIT 1) AS coverUri
        FROM photos
        WHERE isVisible = 1 AND isFavorite = 1
        """
    )
    fun observeFavoriteStats(): Flow<FavoriteAlbumStats>

    @Query(
        """
        SELECT COALESCE(manualCategoryKey, categoryKey) AS categoryKey,
               COUNT(*) AS count,
               (SELECT contentUri FROM photos p2
                WHERE p2.isVisible = 1
                  AND COALESCE(p2.manualCategoryKey, p2.categoryKey) = COALESCE(p1.manualCategoryKey, p1.categoryKey)
                ORDER BY dateTakenMillis DESC LIMIT 1) AS coverUri
        FROM photos p1
        WHERE isVisible = 1 AND COALESCE(manualCategoryKey, categoryKey) IS NOT NULL
        GROUP BY COALESCE(manualCategoryKey, categoryKey)
        ORDER BY count DESC
        """
    )
    fun observeCategoryCounts(): Flow<List<CategoryCount>>

    @Query(
        """
        SELECT bucketName, COUNT(*) AS count,
               (SELECT contentUri FROM photos p2 WHERE p2.isVisible = 1 AND p2.bucketName = p1.bucketName ORDER BY dateTakenMillis DESC LIMIT 1) AS coverUri
        FROM photos p1
        WHERE isVisible = 1
        GROUP BY bucketName
        ORDER BY count DESC
        """
    )
    fun observeBucketCounts(): Flow<List<BucketCount>>

    @Query("SELECT DISTINCT cityName FROM photos WHERE isVisible = 1 AND cityName IS NOT NULL ORDER BY cityName ASC")
    fun observeCities(): Flow<List<String>>

    @Query(
        """
        SELECT sourceType, COUNT(*) AS count,
               (SELECT contentUri FROM photos p2 WHERE p2.isVisible = 1 AND p2.sourceType = p1.sourceType ORDER BY dateTakenMillis DESC LIMIT 1) AS coverUri
        FROM photos p1
        WHERE isVisible = 1
        GROUP BY sourceType
        ORDER BY count DESC
        """
    )
    fun observeSourceCounts(): Flow<List<SourceCount>>

    @Query(
        """
        SELECT mediaId, contentUri, displayName, bucketName, dateTakenMillis, sourceType, sourceApp
        FROM photos
        WHERE isVisible = 1 AND sourceType = :sourceType
        ORDER BY dateTakenMillis DESC
        """
    )
    fun observeVisiblePhotosBySourceType(sourceType: String): Flow<List<SourceAppPhotoRow>>

    @Query(
        """
        SELECT cityName, COUNT(*) AS count,
               (SELECT contentUri FROM photos p2 WHERE p2.isVisible = 1 AND p2.cityName = p1.cityName ORDER BY dateTakenMillis DESC LIMIT 1) AS coverUri
        FROM photos p1
        WHERE isVisible = 1 AND cityName IS NOT NULL
        GROUP BY cityName
        ORDER BY count DESC, cityName ASC
        """
    )
    fun observeCityCounts(): Flow<List<CityCount>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(photos: List<PhotoEntity>)

    @Query(
        """
        UPDATE photos
        SET ocrText = :ocrText,
            ocrSearchTokens = :ocrSearchTokens,
            ocrBoxesJson = :ocrBoxesJson,
            categoryKey = :categoryKey,
            categoryScore = :categoryScore,
            embedding = :embedding,
            embeddingVersion = :embeddingVersion,
            latitude = :latitude,
            longitude = :longitude,
            cityName = :cityName,
            countryName = :countryName,
            indexedAtMillis = :indexedAtMillis,
            faceCount = :faceCount,
            blurScore = :blurScore,
            qualityScore = :qualityScore,
            indexErrorCount = 0
        WHERE mediaId = :mediaId
          AND isVisible = 1
          AND dateModifiedSeconds = :expectedDateModifiedSeconds
          AND contentVersion = :expectedContentVersion
          AND mediaInstanceId = :expectedMediaInstanceId
        """
    )
    suspend fun updateIndexResultGuarded(
        mediaId: Long,
        expectedDateModifiedSeconds: Long,
        ocrText: String,
        ocrSearchTokens: String,
        ocrBoxesJson: String,
        categoryKey: String?,
        categoryScore: Float,
        embedding: ByteArray?,
        embeddingVersion: Int,
        latitude: Double?,
        longitude: Double?,
        cityName: String?,
        countryName: String?,
        indexedAtMillis: Long,
        faceCount: Int = -1,
        blurScore: Float = -1f,
        qualityScore: Float = 0f,
        expectedContentVersion: Long = 1L,
        expectedMediaInstanceId: Long = 1L
    ): Int

    @Query(
        """
        UPDATE photos
        SET ocrText = :ocrText,
            ocrSearchTokens = :ocrSearchTokens,
            ocrBoxesJson = :ocrBoxesJson,
            categoryKey = :categoryKey,
            categoryScore = :categoryScore,
            embedding = :embedding,
            embeddingVersion = :embeddingVersion,
            latitude = :latitude,
            longitude = :longitude,
            cityName = :cityName,
            countryName = :countryName,
            indexedAtMillis = :indexedAtMillis,
            faceCount = :faceCount,
            blurScore = :blurScore,
            qualityScore = :qualityScore,
            indexErrorCount = 0
        WHERE mediaId = :mediaId
        """
    )
    suspend fun updateIndexResult(
        mediaId: Long,
        ocrText: String,
        ocrSearchTokens: String,
        ocrBoxesJson: String,
        categoryKey: String?,
        categoryScore: Float,
        embedding: ByteArray?,
        embeddingVersion: Int,
        latitude: Double?,
        longitude: Double?,
        cityName: String?,
        countryName: String?,
        indexedAtMillis: Long,
        faceCount: Int = -1,
        blurScore: Float = -1f,
        qualityScore: Float = 0f
    )

    @Query(
        """
        UPDATE photos
        SET embedding = :embedding,
            embeddingVersion = :embeddingVersion,
            categoryKey = COALESCE(:categoryKey, categoryKey),
            categoryScore = CASE WHEN :categoryKey IS NOT NULL THEN :categoryScore ELSE categoryScore END,
            indexErrorCount = 0
        WHERE mediaId = :mediaId
          AND isVisible = 1
          AND dateModifiedSeconds = :expectedDateModifiedSeconds
          AND contentVersion = :expectedContentVersion
          AND mediaInstanceId = :expectedMediaInstanceId
        """
    )
    suspend fun updateEmbeddingBackfillGuarded(
        mediaId: Long,
        expectedDateModifiedSeconds: Long,
        embedding: ByteArray,
        embeddingVersion: Int,
        categoryKey: String?,
        categoryScore: Float,
        expectedContentVersion: Long = 1L,
        expectedMediaInstanceId: Long = 1L
    ): Int

    @Query(
        """
        UPDATE photos
        SET embedding = :embedding,
            embeddingVersion = :embeddingVersion,
            categoryKey = COALESCE(:categoryKey, categoryKey),
            categoryScore = CASE WHEN :categoryKey IS NOT NULL THEN :categoryScore ELSE categoryScore END,
            indexErrorCount = 0
        WHERE mediaId = :mediaId
        """
    )
    suspend fun updateEmbeddingBackfill(
        mediaId: Long,
        embedding: ByteArray,
        embeddingVersion: Int,
        categoryKey: String?,
        categoryScore: Float
    )

    @Query("SELECT COUNT(*) FROM photos WHERE isVisible = 1 AND indexedAtMillis > 0 AND indexErrorCount < 3 AND (blurScore < 0 OR (isScreenshot = 0 AND faceCount = -1))")
    suspend fun countPhotosNeedingQualityOrFace(): Int

    @Query(
        """
        SELECT * FROM photos
        WHERE isVisible = 1
          AND indexedAtMillis > 0
          AND indexErrorCount < 3
          AND (blurScore < 0 OR (isScreenshot = 0 AND faceCount = -1))
        ORDER BY dateTakenMillis DESC
        LIMIT :limit
        """
    )
    suspend fun getPhotosNeedingQualityOrFace(limit: Int): List<PhotoEntity>

    @Query(
        """
        UPDATE photos
        SET faceCount = :faceCount, blurScore = :blurScore, qualityScore = :qualityScore
        WHERE mediaId = :mediaId
          AND isVisible = 1
          AND dateModifiedSeconds = :expectedDateModifiedSeconds
          AND contentVersion = :expectedContentVersion
          AND mediaInstanceId = :expectedMediaInstanceId
        """
    )
    suspend fun updateQualityAndFaceGuarded(
        mediaId: Long,
        expectedDateModifiedSeconds: Long,
        faceCount: Int,
        blurScore: Float,
        qualityScore: Float,
        expectedContentVersion: Long = 1L,
        expectedMediaInstanceId: Long = 1L
    ): Int

    @Query("UPDATE photos SET faceCount = :faceCount, blurScore = :blurScore, qualityScore = :qualityScore WHERE mediaId = :mediaId")
    suspend fun updateQualityAndFace(mediaId: Long, faceCount: Int, blurScore: Float, qualityScore: Float)

    @Query(
        """
        UPDATE photos
        SET indexErrorCount = indexErrorCount + 1
        WHERE mediaId = :mediaId
          AND isVisible = 1
          AND dateModifiedSeconds = :expectedDateModifiedSeconds
          AND contentVersion = :expectedContentVersion
          AND mediaInstanceId = :expectedMediaInstanceId
        """
    )
    suspend fun incrementIndexErrorGuarded(
        mediaId: Long,
        expectedDateModifiedSeconds: Long,
        expectedContentVersion: Long = 1L,
        expectedMediaInstanceId: Long = 1L
    ): Int

    @Query("UPDATE photos SET indexErrorCount = indexErrorCount + 1 WHERE mediaId = :mediaId")
    suspend fun incrementIndexError(mediaId: Long)

    @Query("UPDATE photos SET isFavorite = :isFavorite WHERE mediaId = :mediaId")
    suspend fun setFavorite(mediaId: Long, isFavorite: Boolean)

    @Query("UPDATE photos SET isFavorite = :isFavorite WHERE mediaId IN (:ids)")
    suspend fun setFavoriteBatch(ids: List<Long>, isFavorite: Boolean)

    @Query("UPDATE photos SET manualCategoryKey = :manualCategoryKey WHERE mediaId = :mediaId")
    suspend fun setManualCategory(mediaId: Long, manualCategoryKey: String?)

    @Query("UPDATE photos SET manualCategoryKey = :manualCategoryKey WHERE mediaId IN (:ids)")
    suspend fun setManualCategoryBatch(ids: List<Long>, manualCategoryKey: String?)

    @Query("DELETE FROM photos WHERE mediaId IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM photos WHERE mediaId = :mediaId")
    suspend fun deleteById(mediaId: Long)
}

@Dao
interface SmartAlbumDao {
    @Query("SELECT * FROM smart_albums ORDER BY createdAtMillis DESC")
    fun observeAll(): Flow<List<SmartAlbumEntity>>

    @Query("SELECT * FROM smart_albums WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): SmartAlbumEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(album: SmartAlbumEntity): Long

    @Query("DELETE FROM smart_albums WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface RecentSearchDao {
    @Query("SELECT * FROM recent_searches ORDER BY updatedAtMillis DESC LIMIT 12")
    fun observeRecent(): Flow<List<RecentSearchEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: RecentSearchEntity)

    @Query("DELETE FROM recent_searches WHERE query = :query")
    suspend fun delete(query: String)

    @Query("DELETE FROM recent_searches")
    suspend fun clearAll()
}

@Dao
interface EventLabelDao {
    @Query("SELECT * FROM event_labels ORDER BY updatedAtMillis DESC")
    fun observeAll(): Flow<List<EventLabelEntity>>

    @Query("SELECT * FROM event_labels")
    suspend fun getAll(): List<EventLabelEntity>

    @Query("SELECT * FROM event_labels WHERE eventKey = :eventKey LIMIT 1")
    suspend fun getByKey(eventKey: String): EventLabelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(label: EventLabelEntity)

    @Query("DELETE FROM event_labels WHERE eventKey = :eventKey")
    suspend fun deleteByKey(eventKey: String)
}

@Dao
interface ClutterDismissalDao {
    @Query("SELECT mediaId FROM clutter_dismissals")
    fun observeDismissedIds(): Flow<List<Long>>

    @Query("SELECT mediaId FROM clutter_dismissals")
    suspend fun getAllDismissedIds(): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun dismissAll(items: List<ClutterDismissalEntity>)

    @Query("DELETE FROM clutter_dismissals WHERE mediaId IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM clutter_dismissals")
    suspend fun clearAll()
}
