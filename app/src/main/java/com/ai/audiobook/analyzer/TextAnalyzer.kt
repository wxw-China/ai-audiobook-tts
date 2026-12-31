package com.ai.audiobook.analyzer

import com.google.gson.Gson

/**
 * 一次合成的最小单元：一句话/一段话
 * @param kind    narration=旁白, dialogue=对话, title=章节标题
 * @param speaker 说话人标签（LLM 或规则产生）
 * @param emotion 情感标签（neutral / calm / excited / angry / sad ...）
 * @param text    待合成文本
 */
data class Segment(
    val kind: String,
    val speaker: String,
    val emotion: String = "neutral",
    val text: String,
    var sid: Int = 0,
    var speed: Float = 1.0f,
)

/**
 * 音色注册表：角色标签 -> Kokoro v1.1 speaker id
 * 103 个音色：0-2 英女声，3-57 中文女声(zf_001~055)，58-102 中文男声(zm_001~045)
 * 用户可在设置里替换任意角色的音色 sid。
 */
object VoiceRegistry {
    val DEFAULT = mapOf(
        "narrator" to 85,        // 旁白·沉稳男声 zm_028
        "elder_male" to 70,      // 中年男声
        "old_male" to 95,        // 年长男声
        "male2" to 60,           // 年轻男声
        "child" to 102,          // 童声（近似）
        "female" to 20,          // 女声
        "female2" to 33,         // 女声2
    )

    /** 按情感微调语速：激动→稍快，悲伤→稍慢 */
    val EMOTION_SPEED = mapOf(
        "excited" to 1.08f, "angry" to 1.06f,
        "sad" to 0.92f, "calm" to 0.98f, "neutral" to 1.0f,
    )

    fun assign(segments: List<Segment>, overrides: Map<String, Int> = emptyMap()) {
        val table = DEFAULT + overrides
        for (s in segments) {
            s.sid = table[s.speaker] ?: SpeakerRegistry.sidFor(s.speaker)
            s.speed = EMOTION_SPEED[s.emotion] ?: 1.0f
        }
    }
}

/**
 * 规则版文本分析（离线兜底）：
 * 1. 按中文引号把段落拆成 旁白头 / 对话 / 旁白尾；
 * 2. 对无归属的连续对话轮次做交替分配；
 * 3. 长文本按句号切段（模型单段建议 < 200 字）。
 */
object TextAnalyzer {

    private val QUOTE = Regex("“[^”]+”")
    private val SENTENCE_END = Regex("(?<=[。！？；……])")

    fun analyze(paragraphs: List<String>, keepMemory: Boolean = false): List<Segment> {
        val out = mutableListOf<Segment>()
        if (!keepMemory) SpeakerMemory.reset()
        val mem = SpeakerMemory
        for (p in paragraphs) {
            val trimmed = p.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("序章") || trimmed.matches(Regex("第\\d+章.*"))) {
                out += Segment("title", "narrator", text = trimmed); continue
            }
            val quotes = QUOTE.findAll(trimmed).toList()
            if (quotes.isEmpty()) {
                out += Segment("narration", "narrator", text = trimmed)
                mem.rememberNarration(trimmed); continue
            }
            var pos = 0
            for (q in quotes) {
                val head = trimmed.substring(pos, q.range.first).trim()
                if (head.isNotEmpty()) {
                    out += Segment("narration", "narrator", text = head)
                    mem.rememberNarration(head)
                }
                val inner = q.value.trim('“', '”').trim()
                val spk = when {
                    inner.contains("族长") || inner.contains("爷爷") -> "old_male"
                    inner.startsWith("明白") -> "child"
                    else -> mem.nextAlternative(listOf("elder_male", "male2", "female"))
                }
                mem.remember(spk, inner)
                out += Segment("dialogue", spk, text = inner)
                pos = q.range.last + 1
            }
            val tail = trimmed.substring(pos).trim()
            if (tail.isNotEmpty()) {
                out += Segment("narration", "narrator", text = tail)
                mem.rememberNarration(tail)
            }
        }
        return out
    }

    /** 长段切句 */
    fun splitLong(segments: List<Segment>, limit: Int = 180): List<Segment> =
        segments.flatMap { s ->
            if (s.text.length <= limit) listOf(s)
            else s.text.split(SENTENCE_END)
                .filter { it.isNotBlank() }
                .fold(mutableListOf<MutableList<String>>() to StringBuilder()) { (chunks, cur), piece ->
                    if (cur.length + piece.length > limit && cur.isNotEmpty()) {
                        chunks.add(mutableListOf(cur.toString())); cur.clear(); cur.append(piece)
                    } else cur.append(piece)
                    chunks to cur
                }.let { (chunks, cur) ->
                    val list = chunks.map { Segment(s.kind, s.speaker, s.emotion, it.joinToString("")) }
                    list + Segment(s.kind, s.speaker, s.emotion, cur.toString())
                }
        }

    /**
     * AI 增强分析：调用 OpenAI 兼容接口，让 LLM 输出更准的说话人/情感标注。
     * 支持自由角色名（如"石昊""族长"），由 SpeakerRegistry 稳定映射音色，
     * 并携带跨段落上下文，使连续对话归属连贯。失败时自动回落到规则版结果。
     */
    suspend fun analyzeWithAi(
        paragraphs: List<String>,
        client: com.ai.audiobook.ai.LlmClient,
        fallback: List<Segment>,
    ): List<Segment> = try {
        val context = SpeakerMemory.recentContext
        val body = paragraphs.joinToString("\n").take(6000)
        val prompt = buildString {
            append("你是有声书导播。把小说文本拆分为旁白和对话片段。\n")
            if (context.isNotBlank()) append("\n【前文参考（用于确定说话人，勿输出）】\n$context\n")
            append("\n【要求】\n")
            append("1. kind 取 narration（旁白）或 dialogue（对话）或 title（章节标题）。\n")
            append("2. 对话的 speaker 用具体角色名（如 石昊、族长、二愣子），保持与上下文一致；")
            append("无法判断时用 speaker1/speaker2 等代号并保持同一人同名。\n")
            append("3. emotion 取 neutral/calm/excited/angry/sad 之一。\n")
            append("4. 只输出 JSON 数组：[{\"kind\":\"dialogue\",\"speaker\":\"石昊\",\"emotion\":\"excited\",\"text\":\"...\"}, ...]\n")
            append("\n【文本】\n$body")
        }
        val json = client.chat(prompt)
        Gson().fromJson(json, Array<Segment>::class.java).toList()
    } catch (e: Exception) {
        fallback
    }
}
