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

    /** 内置公共镜像（直连失败自动逐个回落） */
    private val BUILTIN_MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
    )

    private fun candidates(url: String): List<String> {
        val list = mutableListOf<String>()
        if (mirrorPrefix.isNotBlank()) list += mirrorPrefix.trimEnd('/') + "/" + url
        BUILTIN_MIRRORS.forEach { list += it.trimEnd('/') + "/" + url }
        list += url
        return list.distinct()
    }

    /** 用户点"取消"时抛出；.part 文件保留，下次下载自动从断点续传 */
    class DownloadCancelled : IOException("已取消下载")

    /**
     * 下载并解压 tar.bz2，支持断点续传与中途取消：
     * 中断后重试从 <id>.tar.bz2.part 已有字节继续（Range 请求），不支持则从头下载。
     * isCancelled 返回 true 时立即中止（保留 .part 供续传）。
     */
    @Throws(IOException::class)
    fun download(
        info: ModelInfo,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean = { false },
    ): File {
        val part = File(context.cacheDir, info.id + ".tar.bz2.part")
        val tmp = File(context.cacheDir, info.id + ".tar.bz2")
        var last: Exception? = null
        for (url in candidates(info.url)) {
            try {
                var start = if (part.exists()) part.length() else 0L
                val req = Request.Builder().url(url)
                    .header("Range", "bytes=$start-").build()
                http.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 206 -> { /* 续传 */ }
                        resp.code == 200 -> { start = 0; part.delete() }
                        else -> error("下载失败 HTTP ${resp.code}")
                    }
                    val total = if (resp.code == 206) {
                        resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                            ?: (start + (resp.body?.contentLength() ?: 0L))
                    } else resp.body!!.contentLength()
                    if (total > 0 && start >= total) {
                        check(part.renameTo(tmp) || tmp.exists()) { "文件已存在" }
                        return@use
                    }
                    resp.body!!.byteStream().use { input ->
                        java.io.FileOutputStream(part, true).use { out ->
                            val buf = ByteArray(1 shl 16)
                            var read: Int; var acc = start
                            while (input.read(buf).also { read = it } != -1) {
                                if (isCancelled()) throw DownloadCancelled()
                                out.write(buf, 0, read); acc += read
                                if (total > 0) onProgress(acc / total.toFloat())
                            }
                            out.flush()
                            if (total > 0 && acc < total)
                                error("连接中断（$acc/$total 字节），重试将从断点继续")
                        }
                    }
                }
                check(part.renameTo(tmp)) { "下载文件缺失" }
                extractTarBz2(tmp, modelDir)
                flattenIfNeeded(modelDir)
                tmp.delete(); part.delete()
                return modelDir
            } catch (e: DownloadCancelled) {
                throw e   // 取消：不再尝试其他地址，.part 保留供续传
            } catch (e: Exception) { last = e }
        }
        throw IOException("模型下载失败（可重试，将自动续传）：${last?.message}")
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
