package com.ai.audiobook.tts

import android.content.Context
import com.k2fsa.sherpa.onnx.*

/**
 * sherpa-onnx 本地 TTS 引擎封装（Kokoro v1.1 多音色，完全离线）。
 * APK 内置 assets/tts/ 下的 int8 模型，首次运行复制到外部存储后加载。
 */
class TtsEngine private constructor(context: Context) {

    private val context = context.applicationContext
    private val modelDir = context.getExternalFilesDir("tts") ?: context.filesDir.resolve("tts")
    private var tts: OfflineTts? = null

    val isReady: Boolean get() = tts != null

    /** 模型文件是否已就位（内置或已下载），优先 int8 量化版 */
    val modelFile: java.io.File
        get() = modelDir.resolve("model.int8.onnx").takeIf { it.exists() }
                ?: modelDir.resolve("model.onnx")

    val modelExists: Boolean
        get() = modelFile.exists() && modelDir.resolve("voices.bin").exists()

    /**
     * 把 APK 内置的 assets/tts 模型复制到应用外部存储（幂等，已存在则跳过）。
     * @return true = 复制完成或已存在
     */
    fun ensureBundledModel(onProgress: (Int) -> Unit = {}): Boolean {
        if (modelExists) return true
        val am = context.assets
        val entries = am.list("tts") ?: return false
        modelDir.mkdirs()
        for (name in entries) copyAssetRecursive(am, "tts/$name", modelDir.resolve(name), onProgress)
        return modelExists
    }

    private fun copyAssetRecursive(am: android.content.res.AssetManager, path: String, out: java.io.File, onProgress: (Int) -> Unit) {
        val children = am.list(path)
        if (!children.isNullOrEmpty()) {
            out.mkdirs()
            for (c in children) copyAssetRecursive(am, "$path/$c", out.resolve(c), onProgress)
        } else {
            am.open(path).use { input -> out.outputStream().use { input.copyTo(it) } }
            onProgress(0)
        }
    }

    fun init(numThreads: Int = 4): Boolean {
        if (tts != null) return true
        if (!modelExists) return false
        val cfg = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = modelFile.absolutePath,
                    voices = modelDir.resolve("voices.bin").absolutePath,
                    tokens = modelDir.resolve("tokens.txt").absolutePath,
                    lexicon = modelDir.resolve("lexicon-us-en.txt").absolutePath +
                            "," + modelDir.resolve("lexicon-zh.txt").absolutePath,
                    dataDir = modelDir.resolve("espeak-ng-data").absolutePath,
                ),
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
            ),
            ruleFsts = modelDir.resolve("date-zh.fst").absolutePath +
                    "," + modelDir.resolve("number-zh.fst").absolutePath,
            ruleFars = modelDir.resolve("phone-zh.fst").absolutePath,
        )
        tts = OfflineTts(assetManager = null, config = cfg)
        return tts != null
    }

    /** 合成一段文本（阻塞调用，后台线程执行） */
    fun synthesize(text: String, sid: Int, speed: Float = 1.0f): GeneratedAudio {
        val engine = tts ?: error("TTS 未初始化")
        return engine.generate(text = text, sid = sid, speed = speed)
    }

    /**
     * 流式合成：模型每生成一小块音频就回调一次 onChunk，首音延迟从"整段合成完"
     * 降到约 1 秒。shouldContinue() 返回 false 时立即中止生成（停止朗读）。
     * @return false = 未初始化或合成失败（调用方可回落阻塞式）
     */
    fun synthesizeStreaming(
        text: String, sid: Int, speed: Float = 1.0f,
        onChunk: (FloatArray) -> Unit,
        shouldContinue: () -> Boolean = { true },
    ): Boolean {
        val engine = tts ?: return false
        return try {
            engine.generateWithCallback(text, sid, speed) { chunk ->
                if (shouldContinue() && chunk.isNotEmpty()) {
                    onChunk(chunk)
                    chunk.size          // 返回非 0 = 继续生成
                } else 0                // 返回 0 = 中止
            }
            true
        } catch (e: Exception) { false }
    }

    fun release() { tts?.release(); tts = null }

    companion object {
        @Volatile private var instance: TtsEngine? = null
        fun get(context: Context): TtsEngine =
            instance ?: synchronized(this) {
                instance ?: TtsEngine(context.applicationContext).also { instance = it }
            }
    }
}
