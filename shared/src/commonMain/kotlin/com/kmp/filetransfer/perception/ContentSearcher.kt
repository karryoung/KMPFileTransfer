package com.kmp.filetransfer.perception

/**
 * 本地内容检索（Tier 1，纯离线）。
 *
 * 匹配三类信号并打分：
 * - 标签命中（权重 3）：中文查询经 [LabelLexicon] 扩展为英文标签词后匹配 labels
 * - 文字命中（权重 2）：查询词为 ocrText / docText 的子串
 * - 文件名命中（权重 1）：查询词为文件名的子串
 *
 * 多 token 之间是 OR（任一 token 命中即入选），分数累加；同分按文件时间倒序。
 * 命中只返回文件路径与原因，不改变任何文件，后续发送仍需经过确认门。
 */
class ContentSearcher(
    private val index: ContentIndex,
    private val maxTopK: Int = 30,
) {

    suspend fun search(
        query: String,
        kind: String? = null,
        since: Long? = null,
        topK: Int = 10,
    ): List<SearchHit> {
        val tokens = buildTokens(query)
        if (tokens.isEmpty()) return emptyList()
        val limit = topK.coerceIn(1, maxTopK)
        return index.load().asSequence()
            .filter { kind == null || it.kind == kind }
            .filter { since == null || it.mtime >= since }
            .mapNotNull { scoreItem(it, tokens) }
            .sortedWith(compareByDescending<SearchHit> { it.score }.thenByDescending { it.item.mtime })
            .take(limit)
            .toList()
    }

    private data class QueryToken(
        val raw: String,
        val core: String,
        val labelTerms: List<String>,
        val textKeywords: List<String>,
    )

    private fun buildTokens(query: String): List<QueryToken> {
        val rawTokens = query.lowercase()
            .split(Regex("[\\s,，。.;；、!！?？:：\"“”()（）\\[\\]【】]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return rawTokens.map { raw ->
            val core = LabelLexicon.stripFillers(raw).ifEmpty { raw }
            val lexiconTerms = (LabelLexicon.expand(core) + LabelLexicon.expand(raw)).distinct()
            val asciiTerms = if (ASCII_WORD.containsMatchIn(core)) listOf(core) else emptyList()
            val textKeywords = buildList {
                add(core)
                if (raw != core) add(raw)
                addAll(LabelLexicon.matchedKeys(core))
            }.filter { it.isNotEmpty() }.distinct()
            QueryToken(
                raw = raw,
                core = core,
                labelTerms = (lexiconTerms + asciiTerms).distinct(),
                textKeywords = textKeywords,
            )
        }.filter { it.core.isNotEmpty() || it.labelTerms.isNotEmpty() }
    }

    private fun scoreItem(item: IndexedItem, tokens: List<QueryToken>): SearchHit? {
        var score = 0
        val reasons = mutableListOf<String>()
        val labelsLower = item.labels.map { it.lowercase() }
        val textLower = buildString {
            append(item.ocrText)
            append('\n')
            append(item.docText)
        }.lowercase()
        val nameLower = item.name.lowercase()

        for (tok in tokens) {
            if (tok.labelTerms.isNotEmpty() && labelsLower.isNotEmpty()) {
                val matchedLabel = labelsLower.firstOrNull { label ->
                    tok.labelTerms.any { term -> labelMatches(label, term) }
                }
                if (matchedLabel != null) {
                    score += 3
                    reasons += "标签[$matchedLabel]"
                }
            }

            val textHit = tok.textKeywords.firstOrNull { it.length >= 2 && textLower.contains(it) }
            if (textHit != null) {
                score += 2
                reasons += "文字命中“$textHit”"
            }

            val nameHit = tok.textKeywords.firstOrNull { it.length >= 2 && nameLower.contains(it) }
            if (nameHit != null) {
                score += 1
                reasons += "文件名命中“$nameHit”"
            }
        }

        if (score <= 0) return null
        return SearchHit(item = item, score = score, reasons = reasons.distinct().take(4))
    }

    /** 标签与扩展词互为包含即视为命中（beach ↔ beach，sea ↔ seaside；过短标签不做反向包含） */
    private fun labelMatches(label: String, term: String): Boolean {
        if (label.isEmpty() || term.isEmpty()) return false
        if (label == term || label.contains(term)) return true
        return label.length >= 3 && term.contains(label)
    }

    private companion object {
        val ASCII_WORD = Regex("[a-z][a-z0-9 _-]*")
    }
}
