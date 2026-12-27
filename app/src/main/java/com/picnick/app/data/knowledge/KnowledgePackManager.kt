package com.picnick.app.data.knowledge

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 單向只讀知識包管理器：
 * 僅向靜態 manifest URL 發送 GET 請求比對版本號並下載有更新的地區知識包，
 * 全程不上傳任何用戶照片、GPS 或搜尋紀錄。
 */
class KnowledgePackManager(
    private val context: Context,
    private val manifestUrl: String = DEFAULT_MANIFEST_URL,
    private val onSnapshotUpdated: (() -> Unit)? = null
) {
    private val packDir = File(context.filesDir, "knowledge_packs").apply { mkdirs() }
    private val versionFile = File(packDir, "installed_versions.json")

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val _syncState = MutableStateFlow<KnowledgeSyncState>(KnowledgeSyncState.Idle)
    val syncState: StateFlow<KnowledgeSyncState> = _syncState.asStateFlow()

    private val _snapshot = MutableStateFlow(loadSnapshotFromDisk())
    val snapshot: StateFlow<KnowledgeSnapshot> = _snapshot.asStateFlow()

    suspend fun checkAndUpdate(subscribedRegions: Set<String> = setOf("TW", "GLOBAL")): Result<Int> =
        withContext(Dispatchers.IO) {
            _syncState.value = KnowledgeSyncState.Checking
            try {
                val manifestText = fetchString(manifestUrl)
                val remotePacks = parseManifest(manifestText)
                    .filter { it.region.uppercase() in subscribedRegions || it.region.equals("GLOBAL", ignoreCase = true) }

                val installed = readInstalledVersions().toMutableMap()
                var updated = 0

                for (pack in remotePacks) {
                    val currentVer = installed[pack.packId] ?: 0
                    val targetFile = File(packDir, "${pack.packId}.json")
                    if (currentVer >= pack.version && targetFile.exists()) continue

                    val bodyBytes = fetchBytes(pack.downloadUrl)
                    pack.sha256?.let { expected ->
                        val actual = sha256Hex(bodyBytes)
                        if (!actual.equals(expected, ignoreCase = true)) {
                            error("知識包 ${pack.packId} 校驗碼不相符")
                        }
                    }
                    targetFile.writeBytes(bodyBytes)
                    installed[pack.packId] = pack.version
                    updated++
                }

                writeInstalledVersions(installed)
                _snapshot.value = loadSnapshotFromDisk()
                onSnapshotUpdated?.invoke()
                _syncState.value = KnowledgeSyncState.Updated(updated)
                Result.success(updated)
            } catch (e: HttpStatusException) {
                val msg = if (e.code == 401 || e.code == 403 || e.code == 404) {
                    "遠端知識包目前尚未公開，已使用內建離線種子包"
                } else {
                    "檢查知識包失敗（HTTP ${e.code}）"
                }
                _syncState.value = KnowledgeSyncState.Error(msg, isPermanentHttpError = e.code in listOf(401, 403, 404))
                Result.failure(e)
            } catch (e: Exception) {
                val msg = e.message ?: "檢查知識包更新失敗"
                _syncState.value = KnowledgeSyncState.Error(msg, isPermanentHttpError = false)
                Result.failure(e)
            }
        }

    fun reloadFromDisk() {
        _snapshot.value = loadSnapshotFromDisk()
        onSnapshotUpdated?.invoke()
    }

    private fun loadSnapshotFromDisk(): KnowledgeSnapshot {
        val versions = readInstalledVersions()
        val venuesById = LinkedHashMap<String, VenueEntry>()
        val eventsById = LinkedHashMap<String, PublicEventEntry>()
        val holidaysById = LinkedHashMap<String, HolidayEntry>()
        val visualConceptsById = LinkedHashMap<String, VisualConceptEntry>()
        var visualConceptsVersion = 1

        fun ingestJson(rawText: String, fromRemotePack: Boolean) {
            runCatching {
                val root = JSONObject(rawText)
                when (KnowledgePackType.fromWire(root.optString("type"))) {
                    KnowledgePackType.VENUES -> parseVenues(root.optJSONArray("items")).forEach { venuesById[it.id] = it }
                    KnowledgePackType.EVENTS -> parseEvents(root.optJSONArray("items")).forEach { eventsById[it.id] = it }
                    KnowledgePackType.HOLIDAYS -> parseHolidays(root.optJSONArray("items")).forEach { holidaysById[it.id] = it }
                    KnowledgePackType.VISUAL_CONCEPTS -> {
                        val parsed = parseVisualConcepts(root.optJSONArray("items"))
                        if (parsed.isNotEmpty()) {
                            parsed.forEach { visualConceptsById[it.id] = it }
                            val ver = root.optInt("version", 1)
                            if (ver > 0) {
                                visualConceptsVersion = if (fromRemotePack) maxOf(visualConceptsVersion, ver) else ver
                            }
                        }
                    }
                    null -> Unit
                }
            }
        }

        // 1. 先載入 APK 內建的出廠種子包（離線冷啟動即有基本節日／地標／視覺概念推斷能力）
        runCatching {
            context.assets.list("knowledge_seed")?.forEach { name ->
                if (name.endsWith(".json")) {
                    runCatching {
                        context.assets.open("knowledge_seed/$name").bufferedReader().use { reader ->
                            ingestJson(reader.readText(), fromRemotePack = false)
                        }
                    }
                }
            }
        }

        // 2. 再載入已下載的遠端新版知識包，同 ID 自動覆蓋升級；損壞檔案自動略過以保留內建種子包
        packDir.listFiles()
            ?.filter { it.isFile && it.extension == "json" && it.name != versionFile.name }
            ?.forEach { file ->
                runCatching { ingestJson(file.readText(), fromRemotePack = true) }
            }

        return KnowledgeSnapshot(
            venuesById = venuesById,
            venues = venuesById.values.toList(),
            events = eventsById.values.toList(),
            holidays = holidaysById.values.toList(),
            visualConcepts = visualConceptsById.values.toList(),
            visualConceptsVersion = visualConceptsVersion,
            installedPackVersions = versions
        )
    }

    private fun parseManifest(raw: String): List<KnowledgePackDescriptor> {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("packs") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val type = KnowledgePackType.fromWire(obj.optString("type")) ?: continue
                add(
                    KnowledgePackDescriptor(
                        packId = obj.getString("packId"),
                        type = type,
                        region = obj.optString("region", "GLOBAL"),
                        version = obj.optInt("version", 1),
                        downloadUrl = obj.getString("downloadUrl"),
                        sha256 = obj.optString("sha256").takeIf { it.isNotBlank() },
                        approxSizeKb = obj.optInt("approxSizeKb", 0)
                    )
                )
            }
        }
    }

    private fun parseVenues(arr: JSONArray?): List<VenueEntry> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                add(
                    VenueEntry(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        aliases = obj.optJSONArray("aliases").toStringList(),
                        city = obj.optString("city"),
                        lat = obj.getDouble("lat"),
                        lon = obj.getDouble("lon"),
                        radiusMeters = obj.optDouble("radiusMeters", 1200.0)
                    )
                )
            }
        }
    }

    private fun parseEvents(arr: JSONArray?): List<PublicEventEntry> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                add(
                    PublicEventEntry(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        series = obj.optString("series").takeIf { it.isNotBlank() },
                        aliases = obj.optJSONArray("aliases").toStringList(),
                        startDate = obj.optString("startDate").takeIf { it.isNotBlank() },
                        endDate = obj.optString("endDate").takeIf { it.isNotBlank() },
                        venueId = obj.optString("venueId").takeIf { it.isNotBlank() },
                        typicalMonths = obj.optJSONArray("typicalMonths").toIntList()
                    )
                )
            }
        }
    }

    private fun parseHolidays(arr: JSONArray?): List<HolidayEntry> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val occArr = obj.optJSONArray("occurrences")
                val occurrences = buildList {
                    if (occArr != null) {
                        for (j in 0 until occArr.length()) {
                            val o = occArr.getJSONObject(j)
                            add(
                                HolidayOccurrence(
                                    year = o.getInt("year"),
                                    startDate = o.getString("startDate"),
                                    endDate = o.getString("endDate")
                                )
                            )
                        }
                    }
                }
                add(
                    HolidayEntry(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        aliases = obj.optJSONArray("aliases").toStringList(),
                        occurrences = occurrences
                    )
                )
            }
        }
    }

    private fun parseVisualConcepts(arr: JSONArray?): List<VisualConceptEntry> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val enCanonical = obj.optString("enCanonical").trim()
                val zhAliases = obj.optJSONArray("zhAliases").toStringList()
                if (id.isEmpty() || enCanonical.isEmpty() || zhAliases.isEmpty()) continue
                add(
                    VisualConceptEntry(
                        id = id,
                        zhAliases = zhAliases,
                        enCanonical = enCanonical,
                        promptMode = obj.optString("promptMode", "en").ifBlank { "en" },
                        ambiguous = obj.optBoolean("ambiguous", false)
                    )
                )
            }
        }
    }

    private fun readInstalledVersions(): Map<String, Int> {
        if (!versionFile.exists()) return emptyMap()
        return runCatching {
            val obj = JSONObject(versionFile.readText())
            buildMap {
                obj.keys().forEach { key -> put(key, obj.optInt(key, 0)) }
            }
        }.getOrDefault(emptyMap())
    }

    private fun writeInstalledVersions(versions: Map<String, Int>) {
        val obj = JSONObject()
        versions.forEach { (k, v) -> obj.put(k, v) }
        versionFile.writeText(obj.toString())
    }

    private fun fetchString(url: String): String = String(fetchBytes(url), Charsets.UTF_8)

    class HttpStatusException(val code: Int, message: String) : RuntimeException(message)

    private fun fetchBytes(url: String): ByteArray {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw HttpStatusException(res.code, "HTTP ${res.code}")
            return res.body?.bytes() ?: error("伺服器回傳空白內容")
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { idx -> optString(idx) }.filter { it.isNotBlank() }
    }

    private fun JSONArray?.toIntList(): List<Int> {
        if (this == null) return emptyList()
        return List(length()) { idx -> optInt(idx) }.filter { it in 1..12 }
    }

    companion object {
        const val DEFAULT_MANIFEST_URL =
            "https://raw.githubusercontent.com/evan03207/picnick/main/knowledge_packs/manifest.json"
    }
}
