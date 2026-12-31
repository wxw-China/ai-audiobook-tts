package com.ai.audiobook.analyzer

/**
 * 跨段落说话人记忆：
 * 阅读软件通常按"一句/一段"调用系统 TTS，每次调用是独立的 onSynthesizeText。
 * 本对象在进程内保存"上一个说话人 / 交替计数 / 最近上下文"，
 * 使连续多段对话的音色归属保持连贯，而不是每段重新随机分配。
 */
object SpeakerMemory {

    /** 上一句对话的说话人标签（规则模式用） */
    @Volatile var lastDialogueSpeaker: String? = null

    /** 无归属对话的轮替计数（跨调用持续，避免每句都从 male2 开始） */
    @Volatile var altCounter: Int = 0

    /** 最近上下文（供 LLM 分析时参考前文，长度受限） */
    @Volatile var recentContext: String = ""

    private const val CONTEXT_LIMIT = 1500

    fun nextAlternative(candidates: List<String>): String {
        val s = candidates[altCounter % candidates.size]
        altCounter++
        return s
    }

    fun remember(speaker: String, text: String) {
        lastDialogueSpeaker = speaker
        recentContext = (recentContext + "\n" + text).take(CONTEXT_LIMIT)
    }

    fun rememberNarration(text: String) {
        recentContext = (recentContext + "\n" + text).take(CONTEXT_LIMIT)
    }

    /** AI 分析结果回写记忆：把本次分片的说话人与文本并入上下文，供下一段 LLM 参考 */
    fun remember(segments: List<Segment>) {
        for (s in segments.takeLast(20)) {
            if (s.kind == "dialogue") lastDialogueSpeaker = s.speaker
            recentContext = (recentContext + "\n" + s.text).take(CONTEXT_LIMIT)
        }
    }

    /** 整章批量分析前重置（App 内朗读新章节时），系统 TTS 跨调用则保留 */
    fun reset() {
        lastDialogueSpeaker = null
        altCounter = 0
        recentContext = ""
    }
}

/**
 * 说话人名 → 音色 sid 的稳定映射。
 * LLM 模式允许输出任意角色名（如"石昊""族长"），同一名字永远映射到同一音色，
 * 实现跨段落、跨章节的角色音色一致性。
 */
object SpeakerRegistry {

    /** 名字 → sid 缓存（进程内稳定） */
    private val cache = mutableMapOf<String, Int>()

    // Kokoro v1.1：3-57 中文女声(zf_001~055)，58-102 中文男声(zm_001~045)
    private const val FEMALE_BASE = 3
    private const val FEMALE_COUNT = 55
    private const val MALE_BASE = 58
    private const val MALE_COUNT = 45
    private const val CHILD_SID = 102

    private val FEMALE_HINT = listOf(
        "女", "姐", "妹", "母", "娘", "妈", "姨", "婆", "嫂", "婶", "姑", "奶", "媳", "婢", "妃", "姬",
        // 常见女性名用字
        "曦", "瑶", "雪", "薇", "蓉", "燕", "婷", "菲", "琳", "霞", "烟", "婉", "雅", "蝶", "仙",
        "兰", "梅", "玉", "玲", "红", "静", "丽", "芳", "慧", "倩", "娜", "云", "月", "灵", "凝",
        "清", "韵", "瑟", "璃", "嫣", "妍", "姝", "黛", "裳", "绫", "绣", "簪",
    )
    private val CHILD_HINT = listOf("小不点", "童", "娃", "孩", "小家伙", "少年", "幼")

    /** 稳定哈希（避免 Kotlin String.hashCode 负数取模问题） */
    private fun stableHash(name: String): Int {
        var h = 2166136261L
        for (c in name) { h = (h xor c.code.toLong()) * 16777619L }
        return (h and 0x7FFFFFFF).toInt()
    }

    fun sidFor(name: String): Int = cache.getOrPut(name) {
        val n = name.trim()
        when {
            n.isEmpty() || n == "narrator" || n == "旁白" -> 85
            CHILD_HINT.any { n.contains(it) } -> CHILD_SID
            FEMALE_HINT.any { n.contains(it) } ->
                FEMALE_BASE + stableHash(n) % FEMALE_COUNT
            else -> MALE_BASE + stableHash(n) % MALE_COUNT
        }
    }
}
