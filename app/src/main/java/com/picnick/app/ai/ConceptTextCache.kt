package com.picnick.app.ai

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.CRC32

/**
 * 固定白名單常用概念文字向量的版本化本機持久快取（`concept_text_cache_v1.bin`）：
 * - 僅快取白名單提示詞，嚴禁持久化任意使用者查詢、地點、OCR 或搜尋紀錄。
 * - 以 magic / formatVersion / modelVersion / tokenizerStamp / promptVersion / expectedDim / CRC32 嚴格校驗。
 * - 採用 `*.tmp` + atomic rename 寫入，並以 `lifecycleGen` 防止刪除／清空／切換版本後被舊背景預熱回填。
 */
class ConceptTextCache(
    private val cacheFile: File
) {
    data class CacheHeaderKey(
        val modelVersion: Int,
        val tokenizerStamp: String,
        val promptVersion: Int,
        val expectedDim: Int
    )

    private val lock = Any()
    private var loadedHeader: CacheHeaderKey? = null
    private var diskAttemptedForHeader: CacheHeaderKey? = null
    private val entries = LinkedHashMap<Pair<String, String>, FloatArray>(MAX_ENTRIES, 0.75f, true)
    private var lifecycleGen: Long = 0L

    fun currentGen(): Long = synchronized(lock) { lifecycleGen }

    fun incrementGen(): Long = synchronized(lock) { ++lifecycleGen }

    fun fileSizeBytes(): Long = synchronized(lock) {
        if (cacheFile.exists()) cacheFile.length() else 0L
    }

    fun entryCount(): Int = synchronized(lock) { entries.size }

    fun loadIntoMemoryIfValid(header: CacheHeaderKey): Boolean = synchronized(lock) {
        loadIntoMemoryIfValidLocked(header)
    }

    fun get(
        header: CacheHeaderKey,
        lexiconNamespace: String,
        promptNormalized: String
    ): FloatArray? = synchronized(lock) {
        if (loadedHeader != header && diskAttemptedForHeader != header) {
            loadIntoMemoryIfValidLocked(header)
        }
        if (loadedHeader != header) return@synchronized null
        entries[lexiconNamespace to promptNormalized]?.copyOf()
    }

    fun putAndPersistIfWhitelisted(
        header: CacheHeaderKey,
        lexiconNamespace: String,
        promptNormalized: String,
        vector: FloatArray,
        whitelistKeys: Set<Pair<String, String>>,
        expectedGen: Long
    ): Boolean = synchronized(lock) {
        if (expectedGen != lifecycleGen) return@synchronized false
        val key = lexiconNamespace to promptNormalized
        if (key !in whitelistKeys) return@synchronized false
        if (!isValidVector(vector, header.expectedDim)) return@synchronized false

        prepareForHeaderLocked(header)
        insertBoundedLocked(key, vector.copyOf())
        diskAttemptedForHeader = header
        persistLocked(header)
    }

    fun putBatchAndPersist(
        header: CacheHeaderKey,
        batch: List<Triple<String, String, FloatArray>>,
        whitelistKeys: Set<Pair<String, String>>,
        expectedGen: Long
    ): Int = synchronized(lock) {
        if (expectedGen != lifecycleGen) return@synchronized 0
        prepareForHeaderLocked(header)
        var added = 0
        for ((ns, promptNorm, vec) in batch) {
            val key = ns to promptNorm
            if (key !in whitelistKeys) continue
            if (!isValidVector(vec, header.expectedDim)) continue
            insertBoundedLocked(key, vec.copyOf())
            added++
        }
        if (added > 0) {
            diskAttemptedForHeader = header
            if (!persistLocked(header)) {
                return@synchronized 0
            }
        }
        added
    }

    fun clearAll(incrementGen: Boolean = true) {
        synchronized(lock) {
            if (incrementGen) {
                lifecycleGen++
            }
            entries.clear()
            loadedHeader = null
            diskAttemptedForHeader = null
            runCatching { cacheFile.delete() }
            cacheFile.parentFile?.let { dir ->
                runCatching { File(dir, "${cacheFile.name}.tmp").delete() }
            }
        }
    }

    private fun prepareForHeaderLocked(header: CacheHeaderKey) {
        if (loadedHeader == header) return
        if (diskAttemptedForHeader != header) {
            loadIntoMemoryIfValidLocked(header)
        }
        if (loadedHeader != header) {
            entries.clear()
            loadedHeader = header
        }
    }

    private fun insertBoundedLocked(key: Pair<String, String>, vec: FloatArray) {
        if (key in entries) {
            entries[key] = vec
            return
        }
        while (entries.size >= MAX_ENTRIES) {
            val eldestKey = entries.entries.firstOrNull()?.key ?: break
            entries.remove(eldestKey)
        }
        entries[key] = vec
    }

    private fun loadIntoMemoryIfValidLocked(header: CacheHeaderKey): Boolean {
        if (loadedHeader == header) return entries.isNotEmpty()
        if (diskAttemptedForHeader == header) return false
        diskAttemptedForHeader = header

        if (!cacheFile.exists() || cacheFile.length() <= 0L || cacheFile.length() > MAX_FILE_BYTES) {
            if (cacheFile.exists()) runCatching { cacheFile.delete() }
            entries.clear()
            loadedHeader = null
            return false
        }

        val parsed = readAndValidateFile(header)
        if (parsed == null) {
            runCatching { cacheFile.delete() }
            entries.clear()
            loadedHeader = null
            return false
        }

        entries.clear()
        entries.putAll(parsed)
        loadedHeader = header
        return entries.isNotEmpty()
    }

    private fun readAndValidateFile(expectedHeader: CacheHeaderKey): Map<Pair<String, String>, FloatArray>? {
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(cacheFile))).use { dis ->
                val magic = dis.readInt()
                if (magic != MAGIC) return null
                val formatVersion = dis.readInt()
                if (formatVersion != FORMAT_VERSION) return null
                val payloadLen = dis.readInt()
                if (payloadLen <= 0 || payloadLen > MAX_FILE_BYTES) return null

                val payload = ByteArray(payloadLen)
                dis.readFully(payload)
                val storedCrc = dis.readLong()
                if (dis.read() != -1) return null

                val crc = CRC32().apply { update(payload) }.value
                if (crc != storedCrc) return null

                DataInputStream(ByteArrayInputStream(payload)).use { pdis ->
                    val modelVersion = pdis.readInt()
                    val tokenizerStamp = pdis.readUTF()
                    val promptVersion = pdis.readInt()
                    val expectedDim = pdis.readInt()
                    if (modelVersion != expectedHeader.modelVersion ||
                        tokenizerStamp != expectedHeader.tokenizerStamp ||
                        promptVersion != expectedHeader.promptVersion ||
                        expectedDim != expectedHeader.expectedDim ||
                        expectedDim <= 0 ||
                        expectedDim > 4096
                    ) {
                        return null
                    }

                    val count = pdis.readInt()
                    if (count < 0 || count > MAX_ENTRIES) return null

                    val result = LinkedHashMap<Pair<String, String>, FloatArray>(count.coerceAtLeast(1), 0.75f, true)
                    for (i in 0 until count) {
                        val ns = pdis.readUTF()
                        val promptNorm = pdis.readUTF()
                        val dim = pdis.readInt()
                        if (ns.isBlank() || promptNorm.isBlank() || dim != expectedDim) return null
                        val vec = FloatArray(dim) { pdis.readFloat() }
                        if (!isValidVector(vec, expectedDim)) return null
                        result[ns to promptNorm] = vec
                    }
                    if (pdis.available() != 0) return null
                    result
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun persistLocked(header: CacheHeaderKey): Boolean {
        val parent = cacheFile.parentFile ?: return false
        if (!parent.exists()) parent.mkdirs()
        val tempFile = File(parent, "${cacheFile.name}.tmp")
        return try {
            val payloadStream = ByteArrayOutputStream()
            DataOutputStream(payloadStream).use { pdos ->
                pdos.writeInt(header.modelVersion)
                pdos.writeUTF(header.tokenizerStamp)
                pdos.writeInt(header.promptVersion)
                pdos.writeInt(header.expectedDim)
                pdos.writeInt(entries.size)
                for ((key, vec) in entries) {
                    pdos.writeUTF(key.first)
                    pdos.writeUTF(key.second)
                    pdos.writeInt(vec.size)
                    for (v in vec) {
                        pdos.writeFloat(v)
                    }
                }
            }
            val payload = payloadStream.toByteArray()
            val crc = CRC32().apply { update(payload) }.value

            DataOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { dos ->
                dos.writeInt(MAGIC)
                dos.writeInt(FORMAT_VERSION)
                dos.writeInt(payload.size)
                dos.write(payload)
                dos.writeLong(crc)
            }
            if (cacheFile.exists()) cacheFile.delete()
            if (!tempFile.renameTo(cacheFile)) {
                tempFile.copyTo(cacheFile, overwrite = true)
                tempFile.delete()
            }
            true
        } catch (_: Throwable) {
            runCatching { tempFile.delete() }
            false
        }
    }

    private fun isValidVector(vec: FloatArray, expectedDim: Int): Boolean {
        if (vec.size != expectedDim || expectedDim <= 0) return false
        var normSq = 0.0
        for (v in vec) {
            if (!v.isFinite()) return false
            normSq += (v * v).toDouble()
        }
        return normSq > 1e-6
    }

    companion object {
        const val MAGIC = 0x504E5443 // "PNTC"
        const val FORMAT_VERSION = 1
        const val MAX_ENTRIES = 100
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024
    }
}
