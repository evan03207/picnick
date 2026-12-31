package com.picnick.app.domain

import com.picnick.app.data.knowledge.KnowledgeSnapshot

data class ResolvedSemanticPrompt(
    val prompt: String,
    val cacheNamespace: String,
    val matchedConceptId: String? = null,
    val usedLexicon: Boolean = false
)

data class WhitelistPromptEntry(
    val lexiconNamespace: String,
    val finalPromptNormalized: String,
    val rawPrompt: String
)

/**
 * 離線視覺概念詞表解析器：
 * - 僅針對「單一且無歧義」的完整精準別名進行查詢提示詞對齊（絕不改寫「火車站」「台北跨年」等複合詞）。
 * - 保留既有表現優秀的提示詞（貓／狗／人物／美食／腳踏車／風景／夜景／旅遊／cosplay）。
 * - 具否定詞防護、場館／活動／節日同名碰撞防護，並提供可回退開關與版本化快取命名空間。
 */
object VisualConceptResolver {
    const val PROMPT_VERSION = 2
    const val MAX_WHITELIST_PROMPTS = 100

    private val BUILT_IN_CANONICAL_QUERIES = listOf(
        "人物", "美食", "cosplay", "風景", "貓", "狗", "夜景", "旅遊", "腳踏車"
    )

    private val BUILT_IN_HIGH_FREQ_ALIASES = listOf(
        "貓咪", "狗狗", "自拍", "合照", "人像", "人",
        "食物", "聚餐", "海邊", "日落", "單車",
        "cat", "dog", "food", "people", "travel", "night"
    )

    private val BUILT_IN_EXTRA_ALIASES = listOf(
        "朋友", "person", "portrait", "吃飯", "餐點", "料理", "飲料", "meal",
        "cos", "coser", "動漫", "角色", "山", "海", "天空", "landscape", "nature",
        "夜晚", "街景", "建築", "自行車"
    )

    private val NEGATION_MARKERS_ZH = listOf("不是", "不要", "沒有", "不含", "別")
    private val NEGATION_PREFIXES_ZH = listOf("無", "非")
    private val NEGATION_REGEX_EN = Regex("""\b(not|no|without)\b""", RegexOption.IGNORE_CASE)

    fun cacheNamespace(snapshot: KnowledgeSnapshot, lexiconEnabled: Boolean): String =
        "v${PROMPT_VERSION}_lex${if (lexiconEnabled) snapshot.visualConceptsVersion else 0}"

    fun buildBuiltInWhitelist(lexiconEnabled: Boolean = true): List<WhitelistPromptEntry> =
        buildWhitelist(KnowledgeSnapshot(), lexiconEnabled)

    fun buildWhitelist(
        snapshot: KnowledgeSnapshot,
        lexiconEnabled: Boolean
    ): List<WhitelistPromptEntry> {
        val result = ArrayList<WhitelistPromptEntry>(MAX_WHITELIST_PROMPTS)
        val seen = HashSet<Pair<String, String>>(MAX_WHITELIST_PROMPTS * 2)

        fun appendQuery(query: String) {
            if (result.size >= MAX_WHITELIST_PROMPTS) return
            val resolved = resolve(query, snapshot, lexiconEnabled)
            val norm = resolved.prompt.trim().lowercase()
            if (norm.isEmpty()) return
            val dedupKey = resolved.cacheNamespace to norm
            if (seen.add(dedupKey)) {
                result.add(
                    WhitelistPromptEntry(
                        lexiconNamespace = resolved.cacheNamespace,
                        finalPromptNormalized = norm,
                        rawPrompt = resolved.prompt
                    )
                )
            }
        }

        // 1. Built-in canonical prompts first, followed by high-frequency built-in aliases in fixed order
        BUILT_IN_CANONICAL_QUERIES.forEach(::appendQuery)
        BUILT_IN_HIGH_FREQ_ALIASES.forEach(::appendQuery)

        // 2. Validated non-ambiguous visualConcepts primary/canonical aliases in snapshot order
        if (lexiconEnabled) {
            for (entry in snapshot.visualConcepts) {
                if (result.size >= MAX_WHITELIST_PROMPTS) break
                if (entry.ambiguous || entry.enCanonical.isBlank()) continue
                val primaryAlias = entry.zhAliases.firstOrNull { it.isNotBlank() } ?: continue
                if (collidesWithKnowledgeEntity(primaryAlias, snapshot)) continue
                appendQuery(primaryAlias)
            }
        }

        // 3. Fill remaining capacity (e.g. when lexicon is disabled) with extra built-in aliases
        if (result.size < MAX_WHITELIST_PROMPTS) {
            BUILT_IN_EXTRA_ALIASES.forEach(::appendQuery)
        }

        return result.take(MAX_WHITELIST_PROMPTS)
    }

    fun resolve(
        target: String,
        snapshot: KnowledgeSnapshot,
        lexiconEnabled: Boolean
    ): ResolvedSemanticPrompt {
        val trimmed = target.trim()
        val ns = cacheNamespace(snapshot, lexiconEnabled)
        if (trimmed.isEmpty()) {
            return ResolvedSemanticPrompt(prompt = "", cacheNamespace = ns)
        }

        val lower = trimmed.lowercase()
        val hasCjk = trimmed.any { it.code in 0x3400..0x9FFF }
        val fallbackPrompt = if (hasCjk) "一張${trimmed}的照片" else "a photo of $trimmed"

        // 1. 否定語意防護：含否定詞時一律保留原文，不進行概念替換
        if (containsNegation(trimmed)) {
            return ResolvedSemanticPrompt(prompt = fallbackPrompt, cacheNamespace = ns)
        }

        // 2. 既有已驗證的高準確提示詞（避免擴詞造成退步）
        val builtInPrompt = when {
            lower in setOf("人", "人物", "合照", "人像", "自拍", "朋友", "people", "person", "portrait") ->
                "一張${trimmed}的照片, people, person, portrait"
            lower in setOf("美食", "食物", "聚餐", "吃飯", "餐點", "料理", "飲料", "food", "meal") ->
                "一張${trimmed}的照片, delicious food, meal, dining"
            lower in setOf("cosplay", "cos", "coser", "動漫", "角色") ->
                "一張${trimmed}的照片, cosplay costume anime character portrait"
            lower in setOf("風景", "山", "海", "海邊", "日落", "天空", "landscape", "nature") ->
                "一張${trimmed}的照片, scenic landscape nature view"
            lower in setOf("貓", "貓咪", "cat") ->
                "一張${trimmed}的照片, cute cat"
            lower in setOf("狗", "狗狗", "dog") ->
                "一張${trimmed}的照片, cute dog"
            lower in setOf("夜景", "夜晚", "night") ->
                "一張${trimmed}的照片, night city lights view"
            lower in setOf("旅遊", "街景", "建築", "travel") ->
                "一張${trimmed}的照片, travel landmark street"
            lower in setOf("腳踏車", "單車", "自行車") ->
                "一張${trimmed}的照片"
            else -> null
        }
        if (builtInPrompt != null) {
            return ResolvedSemanticPrompt(prompt = builtInPrompt, cacheNamespace = ns)
        }

        // 3. 若關閉詞表開關，直接回退原流程
        if (!lexiconEnabled) {
            return ResolvedSemanticPrompt(prompt = fallbackPrompt, cacheNamespace = ns)
        }

        // 4. 場館／活動／節日精準同名碰撞防護
        if (collidesWithKnowledgeEntity(trimmed, snapshot)) {
            return ResolvedSemanticPrompt(prompt = fallbackPrompt, cacheNamespace = ns)
        }

        // 5. 僅精準匹配非歧義的視覺概念別名（複合詞如「火車站」「台北跨年」不會被部分改寫）
        val candidates = snapshot.visualConcepts.filter { entry ->
            !entry.ambiguous &&
                entry.enCanonical.isNotBlank() &&
                entry.zhAliases.any { alias -> alias.equals(trimmed, ignoreCase = true) }
        }
        // 多個概念共用別名時，以它作為主要名稱的優先；舊詞表包仍把「生魚片」列為壽司的次要別名
        val matched = candidates.firstOrNull { it.zhAliases.first().equals(trimmed, ignoreCase = true) }
            ?: candidates.firstOrNull()
            ?: return ResolvedSemanticPrompt(prompt = fallbackPrompt, cacheNamespace = ns)

        val rewritten = when (matched.promptMode.lowercase()) {
            "en" -> "a photo of ${matched.enCanonical}"
            "bilingual" -> "一張${trimmed}的照片, ${matched.enCanonical}"
            else -> fallbackPrompt
        }
        val usedLexicon = rewritten != fallbackPrompt
        return ResolvedSemanticPrompt(
            prompt = rewritten,
            cacheNamespace = ns,
            matchedConceptId = if (usedLexicon) matched.id else null,
            usedLexicon = usedLexicon
        )
    }

    private fun containsNegation(text: String): Boolean {
        if (NEGATION_MARKERS_ZH.any { text.contains(it) }) return true
        if (NEGATION_PREFIXES_ZH.any { text.startsWith(it) }) return true
        if (NEGATION_REGEX_EN.containsMatchIn(text)) return true
        return false
    }

    private fun collidesWithKnowledgeEntity(query: String, snapshot: KnowledgeSnapshot): Boolean {
        if (snapshot.venues.any { v ->
                v.name.equals(query, ignoreCase = true) || v.aliases.any { it.equals(query, ignoreCase = true) }
            }
        ) return true
        if (snapshot.events.any { e ->
                e.name.equals(query, ignoreCase = true) || e.aliases.any { it.equals(query, ignoreCase = true) }
            }
        ) return true
        if (snapshot.holidays.any { h ->
                h.name.equals(query, ignoreCase = true) || h.aliases.any {
                    it.equals(query, ignoreCase = true) && !OfflineQueryParser.isFoodHolidayAlias(it)
                }
            }
        ) return true
        return false
    }
}
