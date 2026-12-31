package com.ai.audiobook.analyzer

import java.security.MessageDigest

/**
 * LLM 分析结果缓存（LRU）：
 * 同一章节文本重复朗读时直接复用上次的角色/情感标注结果，
 * 不再重复调用 LLM —— 省流量、省费用、秒级出首音。
 *
 * Key = 文本内容 SHA-256（前 16 字节 hex），Value = 分析出的分片列表。
 * 最多缓存 8 章（约几 MB），超限淘汰最久未用。
 */
object AnalysisCache {

    private val map = LinkedHashMap<String, List<Segment>>(16, 0.75f, true)
    private const val MAX = 8

    @Synchronized
    fun get(text: String): List<Segment>? = map.get(key(text))

    @Synchronized
    fun put(text: String, segments: List<Segment>) {
        map[key(text)] = segments
        while (map.size > MAX) map.remove(map.keys.first())
    }

    @Synchronized
    fun clear() = map.clear()

    fun key(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
}
