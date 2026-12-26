package com.picnick.app.data.geo

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class OfflinePlace(
    val cityName: String,
    val countryName: String,
    val lat: Double,
    val lon: Double
)

/**
 * 完全離線的城市級反向地理編碼器。
 * MVP 內建台灣與亞太/歐美常見旅遊城市，未來可直接擴充載入精簡版 GeoNames CSV。
 */
object OfflineGeoResolver {
    private const val MAX_DISTANCE_KM = 60.0

    private val cities = listOf(
        // 台灣主要城市
        OfflinePlace("台北", "台灣", 25.0330, 121.5654),
        OfflinePlace("新北", "台灣", 25.0120, 121.4657),
        OfflinePlace("基隆", "台灣", 25.1276, 121.7392),
        OfflinePlace("桃園", "台灣", 24.9936, 121.3010),
        OfflinePlace("新竹", "台灣", 24.8138, 120.9675),
        OfflinePlace("苗栗", "台灣", 24.5602, 120.8214),
        OfflinePlace("台中", "台灣", 24.1477, 120.6736),
        OfflinePlace("彰化", "台灣", 24.0518, 120.5161),
        OfflinePlace("南投", "台灣", 23.9609, 120.9718),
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
