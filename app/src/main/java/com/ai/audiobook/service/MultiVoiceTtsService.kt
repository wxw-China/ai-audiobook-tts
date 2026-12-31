package com.ai.audiobook.service

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import com.ai.audiobook.analyzer.Segment
import com.ai.audiobook.analyzer.SpeakerMemory
import com.ai.audiobook.analyzer.TextAnalyzer
import com.ai.audiobook.analyzer.VoiceRegistry
import com.ai.audiobook.ai.LlmClient
import com.ai.audiobook.tts.TtsEngine
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * 系统 TTS 引擎：任何阅读 App（阅读/Legado、静读天下等）在"朗读引擎"里选择本应用后，
 * 点朗读即把正文文本传入本服务。
 *
 * 管线：收到文本 → 规则拆分旁白/对话（可选 LLM 角色识别+情感标注）→
 *       Kokoro 多音色【流式】合成 → 块级回传给阅读 App 播放（首音延迟约 1 秒）。
 *
 * 稳定性：整个合成流程被 Throwable 级别捕获，任何异常只影响当前一句
 * （callback.error()），绝不带崩引擎进程。
 */
class MultiVoiceTtsService : TextToSpeechService() {

    private val engine by lazy { TtsEngine.get(this) }
    private val prefs by lazy { getSharedPreferences("ai_tts", MODE_PRIVATE) }
    private val llm by lazy { LlmClient() }

    @Volatile private var stopped = false

    override fun onGetLanguage(): Array<String> = arrayOf("zh-CN", "zh", "en-US")

    override fun onIsLanguageAvailable(language: String?, country: String?, variant: String?): Int =
        when {
            language == "zh" || language == "chi" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            language == "en" || language == "eng" -> TextToSpeech.LANG_AVAILABLE
            else -> TextToSpeech.LANG_NOT_SUPPORTED
        }

    override fun onLoadLanguage(language: String?, country: String?, variant: String?): Int =
        onIsLanguageAvailable(language, country, variant)

    override fun onGetVoices(): List<Voice> = listOf(
        Voice("zh_cn_multi", Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_HIGH,
            Voice.LATENCY_NORMAL, false, setOf("ai_multi_voice", "multi_speaker")),
    )

    override fun onGetDefaultVoiceNameFor(language: String?, country: String?, variant: String?): String =
        "zh_cn_multi"

    override fun onIsValidVoiceName(voiceName: String?): Int =
        if (voiceName == "zh_cn_multi") TextToSpeech.SUCCESS else TextToSpeech.ERROR

    /** 阅读软件停止朗读 */
    override fun onStop() {
        stopped = true
    }

    /** 阅读软件每次朗读调用此方法（一段/一句正文） */
    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val rateScale = (request.speechRate / 100f).coerceIn(0.5f, 2.0f)
        try {
            doSynthesize(request, callback, rateScale)
        } catch (t: Throwable) {
            // 绝不让异常冒出 binder 线程带崩引擎进程
            runCatching { callback.error() }
        }
    }

    private fun doSynthesize(request: SynthesisRequest, callback: SynthesisCallback, rateScale: Float) {
        val raw = request.charSequenceText?.toString() ?: request.text ?: ""

        stopped = false
        if (raw.isBlank()) { callback.done(); return }
        callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1)

        val text = sanitize(raw)
        if (text.isBlank()) { callback.done(); return }

        val engineMode = prefs.getString("engine_mode", "auto") ?: "auto"
        val globalSpeed = prefs.getString("global_speed", "1.0")?.toFloatOrNull()?.coerceIn(0.5f, 2f) ?: 1f
        val localReady = engine.init()
        val useCloud = when (engineMode) {
            "cloud" -> true
            "local" -> false
            else -> !localReady     // 自动：本地优先，无本地模型时用云端
        }

        // 1) 文本分析（规则版即时完成；LLM 仅在开启且文本较短、含对话时才调用，避免卡首响应）
        //    keepMemory=true：跨调用保留说话人记忆，连续多段对话音色连贯
        //    AnalysisCache：同一段文本重复朗读时直接复用上次 LLM 结果，不再重复请求
        val paragraphs = text.split("\n")
        val cached = if (prefs.getBoolean("use_llm", false))
            com.ai.audiobook.analyzer.AnalysisCache.get(text) else null
        val segments: List<Segment> = cached ?: runCatching {
            runBlocking {
                val fallback = TextAnalyzer.splitLong(TextAnalyzer.analyze(paragraphs, keepMemory = true))
                if (prefs.getBoolean("use_llm", false) &&
                    text.length <= 1500 && text.contains("“")
                ) {
                    val aiResult = TextAnalyzer.analyzeWithAi(paragraphs, llm.apply {
                        configure(
                            prefs.getString("llm_base_url", "https://api.deepseek.com/v1")!!,
                            prefs.getString("llm_api_key", "")!!,
                            prefs.getString("llm_model", "deepseek-chat")!!,
                        )
                    }, fallback)
                    // LLM 成功返回（非回落）才入缓存，避免把规则版兜底当 AI 结果存住
                    if (aiResult !== fallback) {
                        com.ai.audiobook.analyzer.AnalysisCache.put(text, aiResult)
                        SpeakerMemory.remember(aiResult)
                    }
                    aiResult
                } else fallback
            }
        }.getOrDefault(TextAnalyzer.splitLong(TextAnalyzer.analyze(paragraphs, keepMemory = true)))

        VoiceRegistry.assign(segments, loadVoiceOverrides())

        val cloudTts = com.ai.audiobook.ai.CloudTtsClient()

        // 2) 逐段【流式】合成 → 块级回传（阅读 App 收到即播）
        for (seg in segments) {
            if (stopped) return
            val speed = (seg.speed * rateScale * globalSpeed).coerceIn(0.5f, 2.0f)
            var played = false
            if (!useCloud) {
                played = engine.synthesizeStreaming(
                    seg.text, seg.sid, speed,
                    onChunk = { chunk -> writeChunked(callback, floatToPcm(chunk)) },
                    shouldContinue = { !stopped },
                )
            }
            if (!played) {
                // 云端模式 / 流式失败 → 阻塞式合成（云端也自动回落本地）
                val samples: FloatArray? = runCatching {
                    if (useCloud) {
                        cloudTts.synthesize(
                            prefs.getString("tts_base_url", "https://api.openai.com/v1")!!,
                            prefs.getString("tts_api_key", "")!!,
                            prefs.getString("tts_model", "tts-1")!!,
                            prefs.getString("tts_voice", "alloy")!!,
                            seg.text, speed,
                        )
                    } else {
                        engine.synthesize(seg.text, seg.sid, speed).samples
                    }
                }.getOrNull()
                if (samples == null && useCloud && localReady) {
                    // 云端失败 → 回落本地（流式优先，失败再阻塞式）
                    played = engine.synthesizeStreaming(seg.text, seg.sid, speed,
                        onChunk = { c -> writeChunked(callback, floatToPcm(c)) },
                        shouldContinue = { !stopped })
                    if (!played) {
                        runCatching { engine.synthesize(seg.text, seg.sid, speed) }
                            .getOrNull()?.let { writeChunked(callback, floatToPcm(it.samples)); played = true }
                    }
                } else if (samples != null) {
                    writeChunked(callback, floatToPcm(samples))
                    played = true
                }
            }
            if (played && !stopped) writeChunked(callback, silence(300))
        }
        callback.done()
    }

    /**
     * 文本净化：去掉控制字符/孤立代理对等易触发底层崩溃的字符。
     * 超长文本按句子边界切成 ≤1200 字的块，防止单次合成占用内存过大。
     */
    private fun sanitize(raw: String): String {
        val cleaned = raw.filter { c ->
            !Character.isISOControl(c) || c == '\n'
        }.replace(Regex("[\\uD800-\\uDFFF](?![\\uDC00-\\uDFFF])"), "")
        if (cleaned.length <= 1200) return cleaned
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < cleaned.length) {
            var end = minOf(start + 1200, cleaned.length)
            if (end < cleaned.length) {
                // 在块尾附近找句子边界回退
                val win = cleaned.substring(maxOf(start, end - 120), end)
                val cut = listOfIndexOfLast(win, '。', '！', '？', '；', '\n')
                if (cut >= 0) end = maxOf(start, end - 120) + cut + 1
            }
            chunks += cleaned.substring(start, end)
            start = end
        }
        return chunks.joinToString("\n")
    }

    private fun listOfIndexOfLast(s: String, vararg chars: Char): Int {
        for (c in chars) s.lastIndexOf(c).takeIf { it >= 0 }?.let { return it }
        return -1
    }

    /** 加载设置中心里用户自定义的角色音色覆盖 */
    private fun loadVoiceOverrides(): Map<String, Int> = runCatching {
        com.google.gson.Gson().fromJson(
            prefs.getString("voice_overrides", "{}") ?: "{}",
            object : com.google.gson.reflect.TypeToken<Map<String, Int>>() {}.type
        ) as Map<String, Int>
    }.getOrDefault(emptyMap())

    /** 段间静音缓存（300ms 只生成一次，避免每段重复分配 144KB） */
    @Volatile private var silenceCache: ByteArray? = null

    private fun silence(ms: Int): ByteArray {
        if (ms == 300) return silenceCache
            ?: shortsToPcm(ShortArray(24000 * 300 / 1000)).also { silenceCache = it }
        return shortsToPcm(ShortArray(24000 * ms / 1000))
    }

    private fun writeChunked(callback: SynthesisCallback, pcm: ByteArray) {
        var off = 0
        val chunk = 8192
        while (off < pcm.size) {
            if (stopped) return
            val n = minOf(chunk, pcm.size - off)
            callback.audioAvailable(pcm, off, n)
            off += n
        }
    }

    private fun floatToPcm(samples: FloatArray): ByteArray {
        val shorts = ShortArray(samples.size)
        for (i in samples.indices) {
            shorts[i] = (samples[i].coerceIn(-1f, 1f) * 32767).toInt().toShort()
        }
        return shortsToPcm(shorts)
    }

    /** ShortArray -> little-endian PCM16 ByteArray */
    private fun shortsToPcm(shorts: ShortArray): ByteArray {
        val bytes = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            val v = shorts[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }
}
