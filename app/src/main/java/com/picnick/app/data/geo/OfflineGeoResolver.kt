package com.picnick.app.data.geo

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class OfflinePlace(
    val cityName: String,
    val countryName: String,
    val lat: Double,
    val lon: Double
)

/**
 * 單一批次內剛查詢失敗的網格。只存在於該批次的記憶體，不代表已解析，也不影響下一批重試。
 */
class RecentPlaceFailures(private val nowMillis: () -> Long) {
    private val failedAtMillis = ConcurrentHashMap<String, Long>()

    internal fun isBackingOff(gridKey: String): Boolean =
        failedAtMillis[gridKey]?.let { nowMillis() - it < BACKOFF_MILLIS } ?: false

    internal fun record(gridKey: String) {
        failedAtMillis[gridKey] = nowMillis()
    }

    companion object {
        /** 較長的批次在網路恢復後，同一地點仍有機會成功。 */
        const val BACKOFF_MILLIS = 30_000L
    }
}

/**
 * 雙層地理編碼解析器：
 * 1. 優先透過 Android 系統內建 Geocoder（搭配 ~110m 網格記憶體快取，同場數十張只查一次，照片零上傳）
 *    取得如「台北市 中山區」「新北市 淡水區」「雲林縣 斗六市」等級的精準地點。
 * 2. 若離線或 Geocoder 失敗，自動回退至內建城市座標表（可透過 allowOfflineFallback = false 關閉）。
 */
object OfflineGeoResolver {
    private const val MAX_DISTANCE_KM = 60.0
    private const val GEOCODER_TIMEOUT_MS = 4000L

    // 約 110 公尺網格快取，避免同地點批次查詢重複呼叫系統 Geocoder
    private val gridCache = ConcurrentHashMap<String, OfflinePlace>()

    /**
     * [recentFailures] 由同一批次的查詢共用：剛失敗過的網格短暫不再送出，直接視為這次沒有結果。
     */
    suspend fun resolvePrecise(
        context: Context,
        lat: Double,
        lon: Double,
        forceRefresh: Boolean = false,
        allowOfflineFallback: Boolean = true,
        recentFailures: RecentPlaceFailures? = null
    ): OfflinePlace? {
        val gridKey = "${(lat * 1000).roundToInt()},${(lon * 1000).roundToInt()}"
        if (!forceRefresh) {
            gridCache[gridKey]?.let { return it }
        }

        val fromGeocoder = if (recentFailures?.isBackingOff(gridKey) == true) {
            null
        } else {
            withContext(Dispatchers.IO) {
                try {
                    querySystemGeocoder(context, lat, lon)
                } catch (e: CancellationException) {
                    // 取消不是查詢失敗
                    throw e
                } catch (_: Exception) {
                    null
                }
            }.also { if (it == null) recentFailures?.record(gridKey) }
        }
        if (fromGeocoder != null) {
            gridCache[gridKey] = fromGeocoder
            return fromGeocoder
        }
        return if (allowOfflineFallback) resolve(lat, lon) else null
    }

    fun clearCache() {
        gridCache.clear()
    }

    private suspend fun querySystemGeocoder(context: Context, lat: Double, lon: Double): OfflinePlace? =
        withTimeoutOrNull(GEOCODER_TIMEOUT_MS) {
            if (!Geocoder.isPresent()) return@withTimeoutOrNull null
            val geocoder = Geocoder(context, Locale.TRADITIONAL_CHINESE)

            val address: Address? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { cont ->
                    geocoder.getFromLocation(
                        lat,
                        lon,
                        1,
                        object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) cont.resume(addresses.firstOrNull())
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }
            } else {
                runInterruptible {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
                }
            }

            if (address == null) return@withTimeoutOrNull null
            val countryRaw = address.countryName?.trim().orEmpty()
            val adminRaw = address.adminArea?.trim().orEmpty()
            // 台灣非六都（雲林縣、彰化縣、嘉義縣等）adminArea 會回傳「臺灣省」，必須過濾以免誤判
            val admin = if (isProvinceNoise(adminRaw)) "" else adminRaw
            val subAdmin = address.subAdminArea?.trim().orEmpty()
            val locality = address.locality?.trim().orEmpty()
            val subLocality = address.subLocality?.trim().orEmpty()

            val countyOrCityRaw = when {
                admin.isNotBlank() -> admin
                subAdmin.isNotBlank() -> subAdmin
                locality.isNotBlank() -> locality
                else -> return@withTimeoutOrNull null
            }
            val districtRaw = when {
                subLocality.isNotBlank() && subLocality != countyOrCityRaw -> subLocality
                locality.isNotBlank() && locality != countyOrCityRaw -> locality
                subAdmin.isNotBlank() && subAdmin != countyOrCityRaw -> subAdmin
                else -> ""
            }
            val countyOrCity = PlaceNameLocalizer.toChineseLabel(countyOrCityRaw)
            val district = PlaceNameLocalizer.toChineseLabel(districtRaw)
            val country = PlaceNameLocalizer.toChineseLabel(countryRaw).ifBlank { countryRaw }
            if (countyOrCity.isBlank()) return@withTimeoutOrNull null

            // 使用「·」連接避免空白切斷搜尋語法 token（例：地點:雲林縣·斗六市）
            val label = if (district.isNotBlank() && district != countyOrCity) {
                "$countyOrCity·$district"
            } else {
                countyOrCity
            }
            OfflinePlace(
                cityName = label,
                countryName = country,
                lat = lat,
                lon = lon
            )
        }

    private fun isProvinceNoise(value: String): Boolean = PlaceNameLocalizer.isProvinceNoise(value)

    private val cities = listOf(
        // 台灣主要城市（離線回退）
        OfflinePlace("台北", "台灣", 25.0330, 121.5654),
        OfflinePlace("新北", "台灣", 25.0120, 121.4657),
        OfflinePlace("基隆", "台灣", 25.1276, 121.7392),
        OfflinePlace("桃園", "台灣", 24.9936, 121.3010),
        OfflinePlace("新竹", "台灣", 24.8138, 120.9675),
        OfflinePlace("苗栗", "台灣", 24.5602, 120.8214),
        OfflinePlace("台中", "台灣", 24.1477, 120.6736),
        OfflinePlace("彰化", "台灣", 24.0518, 120.5161),
        OfflinePlace("南投", "台灣", 23.9609, 120.9718),
        OfflinePlace("雲林", "台灣", 23.7092, 120.4313),
        OfflinePlace("嘉義", "台灣", 23.4801, 120.4491),
        OfflinePlace("台南", "台灣", 22.9997, 120.2270),
        OfflinePlace("高雄", "台灣", 22.6273, 120.3014),
        OfflinePlace("屏東", "台灣", 22.6719, 120.4879),
        OfflinePlace("宜蘭", "台灣", 24.7570, 121.7530),
        OfflinePlace("花蓮", "台灣", 23.9872, 121.6015),
        OfflinePlace("台東", "台灣", 22.7583, 121.1444),
        OfflinePlace("澎湖", "台灣", 23.5711, 119.5793),
        // 常見國際旅遊城市
        OfflinePlace("東京", "日本", 35.6762, 139.6503),
        OfflinePlace("大阪", "日本", 34.6937, 135.5023),
        OfflinePlace("京都", "日本", 35.0116, 135.7681),
        OfflinePlace("札幌", "日本", 43.0618, 141.3545),
        OfflinePlace("福岡", "日本", 33.5902, 130.4017),
        OfflinePlace("沖繩", "日本", 26.2124, 127.6809),
        OfflinePlace("首爾", "韓國", 37.5665, 126.9780),
        OfflinePlace("釜山", "韓國", 35.1796, 129.0756),
        OfflinePlace("香港", "香港", 22.3193, 114.1694),
        OfflinePlace("澳門", "澳門", 22.1987, 113.5439),
        OfflinePlace("新加坡", "新加坡", 1.3521, 103.8198),
        OfflinePlace("曼谷", "泰國", 13.7563, 100.5018),
        OfflinePlace("胡志明市", "越南", 10.8231, 106.6297),
        OfflinePlace("河內", "越南", 21.0285, 105.8542),
        OfflinePlace("峴港", "越南", 16.0544, 108.2022),
        OfflinePlace("會安", "越南", 15.8801, 108.3380),
        OfflinePlace("順化", "越南", 16.4637, 107.5909),
        OfflinePlace("芽莊", "越南", 12.2388, 109.1967),
        OfflinePlace("大叻", "越南", 11.9404, 108.4583),
        OfflinePlace("富國島", "越南", 10.2899, 103.9840),
        OfflinePlace("下龍灣", "越南", 20.9101, 107.1839),
        OfflinePlace("沙壩", "越南", 22.3364, 103.8438),
        OfflinePlace("頭頓", "越南", 10.4114, 107.1362),
        OfflinePlace("芹苴", "越南", 10.0452, 105.7469),
        OfflinePlace("海防", "越南", 20.8449, 106.6881),
        OfflinePlace("寧平", "越南", 20.2506, 105.9745),
        OfflinePlace("美奈", "越南", 10.9332, 108.2872),
        OfflinePlace("倫敦", "英國", 51.5072, -0.1276),
        OfflinePlace("巴黎", "法國", 48.8566, 2.3522),
        OfflinePlace("紐約", "美國", 40.7128, -74.0060),
        OfflinePlace("舊金山", "美國", 37.7749, -122.4194),
        OfflinePlace("洛杉磯", "美國", 34.0522, -118.2437)
    )

    fun resolve(lat: Double, lon: Double): OfflinePlace? {
        var best: OfflinePlace? = null
        var bestDist = Double.MAX_VALUE
        for (city in cities) {
            val dist = haversineKm(lat, lon, city.lat, city.lon)
            if (dist < bestDist) {
                bestDist = dist
                best = city
            }
        }
        return if (bestDist <= MAX_DISTANCE_KM) best else null
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return r * c
    }
}
