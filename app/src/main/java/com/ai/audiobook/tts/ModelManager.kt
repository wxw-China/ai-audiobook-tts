package com.ai.audiobook.tts

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * 本地模型管理器：下载 → 校验 → 解压 → 就绪。
 * 模型源：sherpa-onnx GitHub Releases（可配置国内镜像前缀）。
 */
class ModelManager(private val context: Context) {

    private val modelDir = context.getExternalFilesDir("tts")!!
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .build()

    var mirrorPrefix: String = ""   // 例: https://ghproxy.com/ 直连失败时启用

    /** 可下载的本地模型清单（体积为下载量） */
    data class ModelInfo(val id: String, val url: String, val sizeMb: Long, val desc: String)

    val catalog = listOf(
        ModelInfo(
            id = "kokoro-int8-v1.1",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                    "kokoro-int8-multi-lang-v1_1.tar.bz2",
            sizeMb = 200,
            desc = "Kokoro v1.1 中文+英文 103 音色（int8 量化，推荐手机）",
        ),
        ModelInfo(
            id = "kokoro-v1.1",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                    "kokoro-multi-lang-v1_1.tar.bz2",
            sizeMb = 348,
            desc = "Kokoro v1.1 全量版（音质更佳）",
        ),
    )

    fun isInstalled(info: ModelInfo): Boolean =
        File(modelDir, "model.int8.onnx").exists() || File(modelDir, "model.onnx").exists()

    /** 下载并解压 tar.bz2（用 okio/java 没有原生 bz2，APK 里建议依赖 commons-compress） */
    @Throws(IOException::class)
    fun download(info: ModelInfo, onProgress: (Float) -> Unit): File {
        val url = if (mirrorPrefix.isNotEmpty()) mirrorPrefix + info.url else info.url
        val tmp = File(context.cacheDir, info.id + ".tar.bz2")
        val req = Request.Builder().url(url).build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "下载失败 HTTP ${resp.code}" }
            val total = resp.body!!.contentLength()
            resp.body!!.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var read: Int; var acc = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        out.write(buf, 0, read); acc += read
                        if (total > 0) onProgress(acc / total.toFloat())
                    }
                }
            }
        }
        extractTarBz2(tmp, modelDir)
        flattenIfNeeded(modelDir)
        tmp.delete()
        return modelDir
    }

    /** tar.bz2 解压需引入 org.apache.commons:commons-compress:1.26.0 */
    private fun extractTarBz2(archive: File, dest: File) {
        org.apache.commons.compress.archivers.tar.TarArchiveInputStream(
            org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(archive.inputStream())
        ).use { tin ->
            while (true) {
                val entry = tin.nextTarEntry ?: break
                val out = File(dest, entry.name)
                if (entry.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                tin.copyTo(out.outputStream())
            }
        }
    }

    /** 压缩包内若带顶层目录（kokoro-int8-multi-lang-v1_1/...），摊平到模型根目录 */
    private fun flattenIfNeeded(dest: File) {
        val markers = listOf("model.int8.onnx", "model.onnx")
        if (markers.any { File(dest, it).exists() }) return
        for (d in dest.listFiles()?.filter { it.isDirectory } ?: emptyList()) {
            if (markers.any { File(d, it).exists() }) {
                d.listFiles()?.forEach { f -> f.renameTo(File(dest, f.name)) }
                d.deleteRecursively()
                return
            }
        }
    }

    fun deleteModel() {
        modelDir.listFiles()?.forEach { it.deleteRecursively() }
    }
}
