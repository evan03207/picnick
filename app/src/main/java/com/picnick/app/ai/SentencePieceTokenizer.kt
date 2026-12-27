package com.picnick.app.ai

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * 輕量、記憶體友善的 SentencePiece 分詞器（專為 Android 端側載入 32MB+ `tokenizer.json` 設計）。
 *
 * - 使用 [JsonReader] 串流解析 `tokenizer.json`，絕不將整份檔案載入 `String` / `JSONObject`，避免 OOM。
 * - 原生支援 SigLIP 2（Gemma SentencePiece BPE，含 `▁` 空白置換與 `<0xXX>` UTF-8 byte fallback），
 *   同時相容 Unigram SentencePiece（Viterbi DP）。
 * - BPE 合併表採用原始陣列開放定址雜湊表（`LongArray` + `IntArray`），零裝箱配置，大幅降低記憶體與 GC 壓力。
 * - 完整支援繁體中文、簡體中文、英文、日文、Emoji 等多語系 UTF-8 字元。
 */
class SentencePieceTokenizer private constructor(
    private val modelType: ModelType,
    private val tokenToId: HashMap<String, Int>,
    private val byteTokenIds: IntArray,
    private val bpeMerges: MergeTable?,
    private val unigramScores: HashMap<String, Float>?,
    private val maxUnigramPieceLen: Int,
    val padId: Int,
    val eosId: Int,
    val bosId: Int,
    val unkId: Int,
    val addBosToken: Boolean,
    val addEosToken: Boolean,
    val byteFallback: Boolean,
    val doLowerCase: Boolean,
    val defaultMaxLength: Int
) {

    private enum class ModelType { BPE, UNIGRAM }

    /**
     * 將輸入文字編碼為固定長度 [maxLength] 的 `input_ids`（`LongArray`），
     * 尾端自動補上 `<eos>`（若啟用）並以 `<pad>` 向右補齊。
     */
    fun encode(text: String, maxLength: Int = defaultMaxLength): LongArray {
        val (ids, _) = encodeWithMask(text, maxLength)
        return ids
    }

    /**
     * 回傳 `(input_ids, attention_mask)`，其中有效 token（含 `<eos>`）之 mask 為 1，`<pad>` 為 0。
     */
    fun encodeWithMask(text: String, maxLength: Int = defaultMaxLength): Pair<LongArray, LongArray> {
        val ids = LongArray(maxLength) { padId.toLong() }
        val mask = LongArray(maxLength) { 0L }
        if (maxLength <= 0) return ids to mask

        val normalized = normalize(text)
        val pieceIds = if (normalized.isEmpty()) {
            IntArray(0)
        } else {
            when (modelType) {
                ModelType.BPE -> encodeBpe(normalized)
                ModelType.UNIGRAM -> encodeUnigram(normalized)
            }
        }

        var cursor = 0
        if (addBosToken && cursor < maxLength) {
            ids[cursor] = bosId.toLong()
            mask[cursor] = 1L
            cursor++
        }

        val maxContentTokens = (maxLength - cursor - if (addEosToken) 1 else 0).coerceAtLeast(0)
        val copyCount = minOf(pieceIds.size, maxContentTokens)
        for (i in 0 until copyCount) {
            ids[cursor] = pieceIds[i].toLong()
            mask[cursor] = 1L
            cursor++
        }

        if (addEosToken && cursor < maxLength) {
            ids[cursor] = eosId.toLong()
            mask[cursor] = 1L
        }

        return ids to mask
    }

    private fun normalize(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val cased = if (doLowerCase) trimmed.lowercase(Locale.ROOT) else trimmed
        val sb = StringBuilder(cased.length)
        var prevWasSpace = false
        for (i in cased.indices) {
            val ch = cased[i]
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                if (!prevWasSpace) {
                    sb.append(SPIECE_UNDERLINE)
                    prevWasSpace = true
                }
            } else {
                sb.append(ch)
                prevWasSpace = false
            }
        }
        return sb.toString()
    }

    /**
     * SentencePiece BPE 編碼：
     * 1. 以 Unicode code point 切分為初始 token IDs（未收錄字元走 UTF-8 `<0xXX>` byte fallback）。
     * 2. 反覆尋找優先序最高（rank 最小）的相鄰 pair 並合併，直到無可合併 pair。
     */
    private fun encodeBpe(normalized: String): IntArray {
        val initial = ArrayList<Int>(normalized.length)
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            val charCount = Character.charCount(cp)
            val chStr = normalized.substring(i, i + charCount)
            val directId = tokenToId[chStr]
            if (directId != null) {
                initial.add(directId)
            } else if (byteFallback) {
                val utf8 = chStr.toByteArray(Charsets.UTF_8)
                for (b in utf8) {
                    val byteId = byteTokenIds[b.toInt() and 0xFF]
                    initial.add(if (byteId >= 0) byteId else unkId)
                }
            } else {
                initial.add(unkId)
            }
            i += charCount
        }

        val merges = bpeMerges
        var len = initial.size
        if (merges == null || len <= 1) {
            return IntArray(len) { initial[it] }
        }

        val work = IntArray(len) { initial[it] }
        while (len > 1) {
            var bestRank = Int.MAX_VALUE
            var bestLeft = -1
            var bestRight = -1
            var bestMerged = -1

            for (idx in 0 until len - 1) {
                val left = work[idx]
                val right = work[idx + 1]
                val slot = merges.findSlot(left, right)
                if (slot >= 0) {
                    val rank = merges.rankAt(slot)
                    if (rank < bestRank) {
                        bestRank = rank
                        bestLeft = left
                        bestRight = right
                        bestMerged = merges.mergedIdAt(slot)
                    }
                }
            }

            if (bestRank == Int.MAX_VALUE) break

            var writeIdx = 0
            var readIdx = 0
            while (readIdx < len) {
                if (readIdx + 1 < len && work[readIdx] == bestLeft && work[readIdx + 1] == bestRight) {
                    work[writeIdx++] = bestMerged
                    readIdx += 2
                } else {
                    work[writeIdx++] = work[readIdx++]
                }
            }
            len = writeIdx
        }

        return work.copyOf(len)
    }

    /**
     * SentencePiece Unigram 編碼（Viterbi 動態規劃尋找最大 log-likelihood 切分）。
     */
    private fun encodeUnigram(normalized: String): IntArray {
        val scores = unigramScores ?: return IntArray(0)
        val n = normalized.length
        val bestScore = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val bestPrev = IntArray(n + 1) { -1 }
        val bestTokenId = IntArray(n + 1) { unkId }
        bestScore[0] = 0f

        for (start in 0 until n) {
            val base = bestScore[start]
            if (base == Float.NEGATIVE_INFINITY) continue

            val maxEnd = minOf(n, start + maxUnigramPieceLen)
            var matchedAny = false
            for (end in start + 1..maxEnd) {
                val piece = normalized.substring(start, end)
                val sc = scores[piece] ?: continue
                val id = tokenToId[piece] ?: continue
                matchedAny = true
                val candidate = base + sc
                if (candidate > bestScore[end]) {
                    bestScore[end] = candidate
                    bestPrev[end] = start
                    bestTokenId[end] = id
                }
            }

            if (!matchedAny) {
                val cp = normalized.codePointAt(start)
                val charCount = Character.charCount(cp)
                val end = start + charCount
                val candidate = base + UNK_PENALTY
                if (candidate > bestScore[end]) {
                    bestScore[end] = candidate
                    bestPrev[end] = start
                    bestTokenId[end] = -1 // 標記為需 byte fallback
                }
            }
        }

        val reversed = ArrayList<Int>(n)
        var pos = n
        while (pos > 0) {
            val prev = bestPrev[pos]
            if (prev < 0) break
            val id = bestTokenId[pos]
            if (id >= 0) {
                reversed.add(id)
            } else if (byteFallback) {
                val utf8 = normalized.substring(prev, pos).toByteArray(Charsets.UTF_8)
                for (j in utf8.lastIndex downTo 0) {
                    val byteId = byteTokenIds[utf8[j].toInt() and 0xFF]
                    reversed.add(if (byteId >= 0) byteId else unkId)
                }
            } else {
                reversed.add(unkId)
            }
            pos = prev
        }
        reversed.reverse()
        return IntArray(reversed.size) { reversed[it] }
    }

    /**
     * 零裝箱開放定址雜湊表：將 `(leftId, rightId)` 壓縮為 `Long` key，對應 `(rank, mergedId)`。
     * 50 萬筆 BPE merges 僅約佔 16 MB 連續陣列記憶體，無 GC 碎片。
     */
    private class MergeTable(initialCapacityPow2: Int = 1 shl 20) {
        private var keys = LongArray(initialCapacityPow2) { EMPTY_KEY }
        private var ranks = IntArray(initialCapacityPow2)
        private var mergedIds = IntArray(initialCapacityPow2)
        private var mask = initialCapacityPow2 - 1
        private var size = 0
        private var resizeThreshold = (initialCapacityPow2 * 0.65).toInt()

        fun put(leftId: Int, rightId: Int, rank: Int, mergedId: Int) {
            if (size >= resizeThreshold) {
                rehash(keys.size shl 1)
            }
            val key = pack(leftId, rightId)
            var slot = mix(key) and mask
            while (true) {
                val existing = keys[slot]
                if (existing == EMPTY_KEY) {
                    keys[slot] = key
                    ranks[slot] = rank
                    mergedIds[slot] = mergedId
                    size++
                    return
                }
                if (existing == key) {
                    if (rank < ranks[slot]) {
                        ranks[slot] = rank
                        mergedIds[slot] = mergedId
                    }
                    return
                }
                slot = (slot + 1) and mask
            }
        }

        fun findSlot(leftId: Int, rightId: Int): Int {
            val key = pack(leftId, rightId)
            var slot = mix(key) and mask
            while (true) {
                val existing = keys[slot]
                if (existing == EMPTY_KEY) return -1
                if (existing == key) return slot
                slot = (slot + 1) and mask
            }
        }

        fun rankAt(slot: Int): Int = ranks[slot]
        fun mergedIdAt(slot: Int): Int = mergedIds[slot]

        fun writeTo(dos: DataOutputStream) {
            dos.writeInt(keys.size)
            dos.writeInt(mask)
            dos.writeInt(size)
            dos.writeInt(resizeThreshold)
            writeLongArray(dos, keys)
            writeIntArray(dos, ranks)
            writeIntArray(dos, mergedIds)
        }

        private fun rehash(newCapacity: Int) {
            val oldKeys = keys
            val oldRanks = ranks
            val oldMerged = mergedIds
            keys = LongArray(newCapacity) { EMPTY_KEY }
            ranks = IntArray(newCapacity)
            mergedIds = IntArray(newCapacity)
            mask = newCapacity - 1
            resizeThreshold = (newCapacity * 0.65).toInt()
            size = 0
            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k == EMPTY_KEY) continue
                var slot = mix(k) and mask
                while (keys[slot] != EMPTY_KEY) {
                    slot = (slot + 1) and mask
                }
                keys[slot] = k
                ranks[slot] = oldRanks[i]
                mergedIds[slot] = oldMerged[i]
                size++
            }
        }

        companion object {
            private const val EMPTY_KEY = -1L
            private const val MAX_CAPACITY = 1 shl 24

            fun readFrom(dis: DataInputStream): MergeTable {
                val capacity = dis.readInt()
                val mask = dis.readInt()
                val size = dis.readInt()
                val resizeThreshold = dis.readInt()
                require(
                    capacity > 0 &&
                        capacity <= MAX_CAPACITY &&
                        (capacity and (capacity - 1)) == 0 &&
                        mask == capacity - 1 &&
                        size >= 0 &&
                        size <= capacity &&
                        resizeThreshold > 0
                ) { "Invalid MergeTable header" }
                val table = MergeTable(1)
                table.keys = readLongArray(dis, capacity)
                table.ranks = readIntArray(dis, capacity)
                table.mergedIds = readIntArray(dis, capacity)
                table.mask = mask
                table.size = size
                table.resizeThreshold = resizeThreshold
                return table
            }

            private fun pack(leftId: Int, rightId: Int): Long =
                (leftId.toLong() shl 32) or (rightId.toLong() and 0xFFFFFFFFL)

            private fun mix(key: Long): Int {
                var z = key
                z = (z xor (z ushr 33)) * -0xae502812aa7333L
                z = (z xor (z ushr 33)) * -0x3b314601e57a13adL
                return (z xor (z ushr 33)).toInt()
            }
        }
    }

    companion object {
        private const val SPIECE_UNDERLINE = '▁'
        private const val UNK_PENALTY = -100f
        private const val CACHE_MAGIC = 0x53505432 // "SPT2"
        private const val CACHE_VERSION = 1
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_VOCAB_SIZE = 2_000_000
        private const val MAX_TOKEN_BYTES = 65_536

        /**
         * 使用 [JsonReader] 串流讀取 HuggingFace `tokenizer.json`（支援 32MB+ Gemma/SigLIP 2 BPE 與 Unigram），
         * 若提供 [cacheFile] 則優先從二進位快取還原（~0.3s）並在初次解析後寫入原子快取檔。
         */
        fun load(
            file: File,
            doLowerCase: Boolean = true,
            cacheFile: File? = null
        ): SentencePieceTokenizer {
            require(file.exists() && file.length() > 0L) {
                "找不到 tokenizer 檔案：${file.absolutePath}"
            }

            val sourceSize = file.length()
            val sourceMtime = file.lastModified()
            if (cacheFile != null && cacheFile.exists() && cacheFile.length() > 0L) {
                val cached = readBinaryCache(cacheFile, sourceSize, sourceMtime, doLowerCase)
                if (cached != null) return cached
                runCatching { cacheFile.delete() }
            }

            var modelType = ModelType.BPE
            val tokenToId = HashMap<String, Int>(350_000)
            val byteTokenIds = IntArray(256) { -1 }
            var bpeMerges: MergeTable? = null
            var unigramScores: HashMap<String, Float>? = null
            var maxUnigramPieceLen = 1

            var padId = 0
            var eosId = 1
            var bosId = 2
            var unkId = 3
            var addBos = false
            var addEos = true
            var byteFallback = true
            var defaultMaxLength = 64
            var unkTokenName = "<unk>"

            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024).use { br ->
                JsonReader(br).use { reader ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "padding" -> {
                                if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                } else {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "pad_id" -> padId = reader.nextInt()
                                            "strategy" -> {
                                                if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                                    reader.beginObject()
                                                    while (reader.hasNext()) {
                                                        if (reader.nextName() == "Fixed" && reader.peek() == JsonToken.NUMBER) {
                                                            defaultMaxLength = reader.nextInt()
                                                        } else {
                                                            reader.skipValue()
                                                        }
                                                    }
                                                    reader.endObject()
                                                } else {
                                                    reader.skipValue()
                                                }
                                            }
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                            }

                            "post_processor" -> {
                                if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                } else {
                                    var sawBos = false
                                    var sawEos = false
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "single" -> {
                                                if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                                    reader.beginArray()
                                                    while (reader.hasNext()) {
                                                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                                            reader.beginObject()
                                                            while (reader.hasNext()) {
                                                                if (reader.nextName() == "SpecialToken" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                                                                    reader.beginObject()
                                                                    while (reader.hasNext()) {
                                                                        if (reader.nextName() == "id" && reader.peek() == JsonToken.STRING) {
                                                                            when (reader.nextString()) {
                                                                                "<bos>", "<s>" -> sawBos = true
                                                                                "<eos>", "</s>" -> sawEos = true
                                                                            }
                                                                        } else {
                                                                            reader.skipValue()
                                                                        }
                                                                    }
                                                                    reader.endObject()
                                                                } else {
                                                                    reader.skipValue()
                                                                }
                                                            }
                                                            reader.endObject()
                                                        } else {
                                                            reader.skipValue()
                                                        }
                                                    }
                                                    reader.endArray()
                                                    addBos = sawBos
                                                    addEos = sawEos
                                                } else {
                                                    reader.skipValue()
                                                }
                                            }
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                            }

                            "model" -> {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "type" -> {
                                            val typeStr = reader.nextString()
                                            modelType = if (typeStr.equals("Unigram", ignoreCase = true)) {
                                                ModelType.UNIGRAM
                                            } else {
                                                ModelType.BPE
                                            }
                                        }
                                        "unk_token" -> {
                                            if (reader.peek() == JsonToken.STRING) {
                                                unkTokenName = reader.nextString()
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        "unk_id" -> {
                                            if (reader.peek() == JsonToken.NUMBER) {
                                                unkId = reader.nextInt()
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        "byte_fallback" -> {
                                            if (reader.peek() == JsonToken.BOOLEAN) {
                                                byteFallback = reader.nextBoolean()
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        "vocab" -> {
                                            when (reader.peek()) {
                                                JsonToken.BEGIN_OBJECT -> {
                                                    // BPE 格式：{"token": id, ...}
                                                    reader.beginObject()
                                                    while (reader.hasNext()) {
                                                        val token = reader.nextName()
                                                        val id = reader.nextInt()
                                                        tokenToId[token] = id
                                                        maybeRegisterByteToken(token, id, byteTokenIds)
                                                    }
                                                    reader.endObject()
                                                }
                                                JsonToken.BEGIN_ARRAY -> {
                                                    // Unigram 格式：[["piece", score], ...]
                                                    val scores = HashMap<String, Float>(65_536)
                                                    var idx = 0
                                                    reader.beginArray()
                                                    while (reader.hasNext()) {
                                                        reader.beginArray()
                                                        val piece = reader.nextString()
                                                        val score = reader.nextDouble().toFloat()
                                                        while (reader.hasNext()) reader.skipValue()
                                                        reader.endArray()
                                                        tokenToId[piece] = idx
                                                        scores[piece] = score
                                                        if (piece.length > maxUnigramPieceLen) {
                                                            maxUnigramPieceLen = piece.length
                                                        }
                                                        maybeRegisterByteToken(piece, idx, byteTokenIds)
                                                        idx++
                                                    }
                                                    reader.endArray()
                                                    unigramScores = scores
                                                }
                                                else -> reader.skipValue()
                                            }
                                        }
                                        "merges" -> {
                                            if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                                val table = MergeTable(1 shl 20)
                                                var rank = 0
                                                reader.beginArray()
                                                while (reader.hasNext()) {
                                                    var left: String? = null
                                                    var right: String? = null
                                                    when (reader.peek()) {
                                                        JsonToken.BEGIN_ARRAY -> {
                                                            reader.beginArray()
                                                            if (reader.hasNext()) left = reader.nextString()
                                                            if (reader.hasNext()) right = reader.nextString()
                                                            while (reader.hasNext()) reader.skipValue()
                                                            reader.endArray()
                                                        }
                                                        JsonToken.STRING -> {
                                                            val line = reader.nextString()
                                                            val sep = line.indexOf(' ')
                                                            if (sep > 0 && sep + 1 < line.length) {
                                                                left = line.substring(0, sep)
                                                                right = line.substring(sep + 1)
                                                            }
                                                        }
                                                        else -> reader.skipValue()
                                                    }
                                                    if (left != null && right != null) {
                                                        val idL = tokenToId[left]
                                                        val idR = tokenToId[right]
                                                        if (idL != null && idR != null) {
                                                            val idMerged = tokenToId[left + right]
                                                            if (idMerged != null) {
                                                                table.put(idL, idR, rank, idMerged)
                                                            }
                                                        }
                                                    }
                                                    rank++
                                                }
                                                reader.endArray()
                                                bpeMerges = table
                                            } else {
                                                reader.skipValue()
                                            }
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            }

                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
            }

            // 以實際詞表中的特殊 token ID 校正預設值
            tokenToId["<pad>"]?.let { padId = it }
            (tokenToId["<eos>"] ?: tokenToId["</s>"])?.let { eosId = it }
            (tokenToId["<bos>"] ?: tokenToId["<s>"])?.let { bosId = it }
            (tokenToId[unkTokenName] ?: tokenToId["<unk>"])?.let { unkId = it }

            val tokenizer = SentencePieceTokenizer(
                modelType = modelType,
                tokenToId = tokenToId,
                byteTokenIds = byteTokenIds,
                bpeMerges = bpeMerges,
                unigramScores = unigramScores,
                maxUnigramPieceLen = maxUnigramPieceLen,
                padId = padId,
                eosId = eosId,
                bosId = bosId,
                unkId = unkId,
                addBosToken = addBos,
                addEosToken = addEos,
                byteFallback = byteFallback,
                doLowerCase = doLowerCase,
                defaultMaxLength = defaultMaxLength
            )
            if (cacheFile != null) {
                writeBinaryCache(cacheFile, tokenizer, sourceSize, sourceMtime)
            }
            return tokenizer
        }

        private fun readBinaryCache(
            cacheFile: File,
            expectedSize: Long,
            expectedMtime: Long,
            expectedDoLowerCase: Boolean
        ): SentencePieceTokenizer? {
            return runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(cacheFile), IO_BUFFER_BYTES)).use { dis ->
                    if (dis.readInt() != CACHE_MAGIC) return@runCatching null
                    if (dis.readInt() != CACHE_VERSION) return@runCatching null
                    if (dis.readLong() != expectedSize) return@runCatching null
                    if (dis.readLong() != expectedMtime) return@runCatching null
                    if (dis.readBoolean() != expectedDoLowerCase) return@runCatching null

                    val modelTypeOrd = dis.readInt()
                    val modelType = ModelType.entries.getOrNull(modelTypeOrd) ?: return@runCatching null
                    val padId = dis.readInt()
                    val eosId = dis.readInt()
                    val bosId = dis.readInt()
                    val unkId = dis.readInt()
                    val addBos = dis.readBoolean()
                    val addEos = dis.readBoolean()
                    val byteFallback = dis.readBoolean()
                    val defaultMaxLength = dis.readInt()
                    val maxUnigramPieceLen = dis.readInt()

                    val byteTokenIds = IntArray(256) { dis.readInt() }

                    val vocabSize = dis.readInt()
                    if (vocabSize < 0 || vocabSize > MAX_VOCAB_SIZE) return@runCatching null
                    val tokenToId = HashMap<String, Int>((vocabSize / 0.75f).toInt() + 16)
                    var scratch = ByteArray(256)
                    repeat(vocabSize) {
                        val len = dis.readInt()
                        if (len < 0 || len > MAX_TOKEN_BYTES) return@runCatching null
                        if (len > scratch.size) scratch = ByteArray(len)
                        dis.readFully(scratch, 0, len)
                        val token = String(scratch, 0, len, Charsets.UTF_8)
                        val id = dis.readInt()
                        tokenToId[token] = id
                    }

                    val hasBpeMerges = dis.readBoolean()
                    val bpeMerges = if (hasBpeMerges) MergeTable.readFrom(dis) else null

                    val hasUnigramScores = dis.readBoolean()
                    val unigramScores = if (hasUnigramScores) {
                        val scoreCount = dis.readInt()
                        if (scoreCount < 0 || scoreCount > MAX_VOCAB_SIZE) return@runCatching null
                        val map = HashMap<String, Float>((scoreCount / 0.75f).toInt() + 16)
                        repeat(scoreCount) {
                            val len = dis.readInt()
                            if (len < 0 || len > MAX_TOKEN_BYTES) return@runCatching null
                            if (len > scratch.size) scratch = ByteArray(len)
                            dis.readFully(scratch, 0, len)
                            val piece = String(scratch, 0, len, Charsets.UTF_8)
                            val score = dis.readFloat()
                            map[piece] = score
                        }
                        map
                    } else {
                        null
                    }

                    SentencePieceTokenizer(
                        modelType = modelType,
                        tokenToId = tokenToId,
                        byteTokenIds = byteTokenIds,
                        bpeMerges = bpeMerges,
                        unigramScores = unigramScores,
                        maxUnigramPieceLen = maxUnigramPieceLen,
                        padId = padId,
                        eosId = eosId,
                        bosId = bosId,
                        unkId = unkId,
                        addBosToken = addBos,
                        addEosToken = addEos,
                        byteFallback = byteFallback,
                        doLowerCase = expectedDoLowerCase,
                        defaultMaxLength = defaultMaxLength
                    )
                }
            }.getOrNull()
        }

        private fun writeBinaryCache(
            cacheFile: File,
            tokenizer: SentencePieceTokenizer,
            sourceSize: Long,
            sourceMtime: Long
        ) {
            val parent = cacheFile.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tempFile = File(parent, "${cacheFile.name}.tmp")
            runCatching {
                DataOutputStream(BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_BYTES)).use { dos ->
                    dos.writeInt(CACHE_MAGIC)
                    dos.writeInt(CACHE_VERSION)
                    dos.writeLong(sourceSize)
                    dos.writeLong(sourceMtime)
                    dos.writeBoolean(tokenizer.doLowerCase)

                    dos.writeInt(tokenizer.modelType.ordinal)
                    dos.writeInt(tokenizer.padId)
                    dos.writeInt(tokenizer.eosId)
                    dos.writeInt(tokenizer.bosId)
                    dos.writeInt(tokenizer.unkId)
                    dos.writeBoolean(tokenizer.addBosToken)
                    dos.writeBoolean(tokenizer.addEosToken)
                    dos.writeBoolean(tokenizer.byteFallback)
                    dos.writeInt(tokenizer.defaultMaxLength)
                    dos.writeInt(tokenizer.maxUnigramPieceLen)

                    for (id in tokenizer.byteTokenIds) {
                        dos.writeInt(id)
                    }

                    dos.writeInt(tokenizer.tokenToId.size)
                    for ((token, id) in tokenizer.tokenToId) {
                        val bytes = token.toByteArray(Charsets.UTF_8)
                        dos.writeInt(bytes.size)
                        dos.write(bytes)
                        dos.writeInt(id)
                    }

                    val merges = tokenizer.bpeMerges
                    dos.writeBoolean(merges != null)
                    merges?.writeTo(dos)

                    val scores = tokenizer.unigramScores
                    dos.writeBoolean(scores != null)
                    if (scores != null) {
                        dos.writeInt(scores.size)
                        for ((piece, score) in scores) {
                            val bytes = piece.toByteArray(Charsets.UTF_8)
                            dos.writeInt(bytes.size)
                            dos.write(bytes)
                            dos.writeFloat(score)
                        }
                    }
                }
                if (cacheFile.exists()) cacheFile.delete()
                if (!tempFile.renameTo(cacheFile)) {
                    tempFile.copyTo(cacheFile, overwrite = true)
                    tempFile.delete()
                }
            }.onFailure {
                runCatching { tempFile.delete() }
            }
        }

        private fun writeLongArray(dos: DataOutputStream, arr: LongArray) {
            val chunkLongs = 8192
            val byteBuf = ByteArray(chunkLongs * 8)
            val longBuf = ByteBuffer.wrap(byteBuf).order(ByteOrder.BIG_ENDIAN).asLongBuffer()
            var offset = 0
            while (offset < arr.size) {
                val count = minOf(chunkLongs, arr.size - offset)
                longBuf.clear()
                longBuf.put(arr, offset, count)
                dos.write(byteBuf, 0, count * 8)
                offset += count
            }
        }

        private fun readLongArray(dis: DataInputStream, size: Int): LongArray {
            val arr = LongArray(size)
            val chunkLongs = 8192
            val byteBuf = ByteArray(chunkLongs * 8)
            val longBuf = ByteBuffer.wrap(byteBuf).order(ByteOrder.BIG_ENDIAN).asLongBuffer()
            var offset = 0
            while (offset < size) {
                val count = minOf(chunkLongs, size - offset)
                dis.readFully(byteBuf, 0, count * 8)
                longBuf.clear()
                longBuf.get(arr, offset, count)
                offset += count
            }
            return arr
        }

        private fun writeIntArray(dos: DataOutputStream, arr: IntArray) {
            val chunkInts = 16384
            val byteBuf = ByteArray(chunkInts * 4)
            val intBuf = ByteBuffer.wrap(byteBuf).order(ByteOrder.BIG_ENDIAN).asIntBuffer()
            var offset = 0
            while (offset < arr.size) {
                val count = minOf(chunkInts, arr.size - offset)
                intBuf.clear()
                intBuf.put(arr, offset, count)
                dos.write(byteBuf, 0, count * 4)
                offset += count
            }
        }

        private fun readIntArray(dis: DataInputStream, size: Int): IntArray {
            val arr = IntArray(size)
            val chunkInts = 16384
            val byteBuf = ByteArray(chunkInts * 4)
            val intBuf = ByteBuffer.wrap(byteBuf).order(ByteOrder.BIG_ENDIAN).asIntBuffer()
            var offset = 0
            while (offset < size) {
                val count = minOf(chunkInts, size - offset)
                dis.readFully(byteBuf, 0, count * 4)
                intBuf.clear()
                intBuf.get(arr, offset, count)
                offset += count
            }
            return arr
        }

        private fun maybeRegisterByteToken(token: String, id: Int, table: IntArray) {
            // 匹配 SentencePiece 位元組 token："<0x00>" .. "<0xFF>"
            if (token.length == 6 &&
                token[0] == '<' && token[1] == '0' && token[2] == 'x' && token[5] == '>'
            ) {
                val hi = hexDigit(token[3])
                val lo = hexDigit(token[4])
                if (hi >= 0 && lo >= 0) {
                    table[(hi shl 4) or lo] = id
                }
            }
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'A'..'F' -> c - 'A' + 10
            in 'a'..'f' -> c - 'a' + 10
            else -> -1
        }
    }
}
