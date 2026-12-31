package com.ai.audiobook.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 应用内自更新，两种模式自动识别：
 *
 * ① GitHub Releases 模式（推荐，零配置维护）：
 *    地址填 https://api.github.com/repos/用户名/仓库名/releases/latest
 *    发版只需把 APK 附件传到 Release，tag 写 vX.Y.Z，
 *    应用自动读 tag 比较版本、自动挑 APK 附件（优先 精简版-arm64）。
 *
 * ② 自定义清单 JSON 模式（任意静态托管）：
 *    {"versionCode":6,"versionName":"0.6.0","apkUrl":"https://…/xxx.apk","notes":"更新说明"}
 */
object Updater {

    data class UpdateInfo(
        val versionCode: Int = 0,
        val versionName: String,
        val apkUrl: String,
        val notes: String? = null,
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 内置公共 GitHub 镜像（直连不通时自动逐个回落） */
    private val BUILTIN_MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
    )

    /** 对 GitHub 系地址套上镜像前缀，形如 https://gh-proxy.com/https://github.com/… */
    internal fun withMirror(url: String, mirror: String): String {
        if (mirror.isBlank()) return url
        val applies = listOf(
            "https://github.com/", "https://api.github.com/",
            "https://raw.githubusercontent.com/", "https://objects.githubusercontent.com/",
        )
        return if (applies.any { url.startsWith(it) })
            mirror.trimEnd('/') + "/" + url else url
    }

    /** 候选地址：用户自定义镜像 > 内置镜像 > 直连 */
    private fun candidates(url: String, mirror: String): List<String> {
        val list = mutableListOf<String>()
        if (mirror.isNotBlank()) list += withMirror(url, mirror)
        BUILTIN_MIRRORS.forEach { list += withMirror(url, it) }
        list += url
        return list.distinct()
    }

    /** 供单元测试 */
    internal fun candidatesForTest(url: String, mirror: String): List<String> = candidates(url, mirror)

    /** 检查更新（自动识别 GitHub Releases / 清单 JSON；直连失败自动走镜像） */
    suspend fun check(url: String, currentVersionName: String, mirror: String = ""): UpdateInfo =
        withContext(Dispatchers.IO) {
            val body = fetch(url, mirror) { "更新地址访问失败: $it" }
            parseUpdateResponse(url, body, currentVersionName)
        }

    /** 依次尝试 镜像/直连 取回响应体 */
    private inline fun fetch(url: String, mirror: String, err: (String) -> String): String {
        var last: Exception? = null
        for (c in candidates(url, mirror)) {
            try {
                val req = Request.Builder().url(c.trim()).build()
                return http.newCall(req).execute().use { resp ->
                    check(resp.isSuccessful) { "HTTP ${resp.code} ($c)" }
                    resp.body!!.string()
                }
            } catch (e: Exception) { last = e }
        }
        throw IllegalStateException(err(last?.message ?: "全部失败"))
    }

    /** 解析响应（独立出来便于单元测试） */
    fun parseUpdateResponse(url: String, body: String, current: String): UpdateInfo {
        val isGithub = url.contains("api.github.com/repos")
        val info = if (isGithub) parseGithubRelease(body) else parseManifest(body)
        check(isNewer(info.versionName, current)) {
            "已是最新版本（v${info.versionName.take(20)}）"
        }
        return info
    }

    /** GitHub Releases API 响应 → UpdateInfo */
    internal fun parseGithubRelease(body: String): UpdateInfo {
        val root = JsonParser.parseString(body).asJsonObject
        val tag = root.get("tag_name")?.asString ?: error("响应中没有 tag_name")
        val version = tag.removePrefix("v").removePrefix("V")

        // 挑 APK 附件（GitHub 会把中文文件名转为点号，故同时兼容中英文命名）：
        // 优先 精简版-arm64 / lite-arm64 > 精简版 / lite > 任意 apk（排除 full/standard 完整版）
        val apks = root.getAsJsonArray("assets")
            ?.mapNotNull { a ->
                val obj = a.asJsonObject
                val name = obj.get("name")?.asString ?: ""
                val url = obj.get("browser_download_url")?.asString
                if (url != null && name.endsWith(".apk")) name to url else null
            } ?: emptyList()
        check(apks.isNotEmpty()) { "Release 里没有 APK 附件" }
        val isFull = { n: String -> n.contains("full") || n.contains("standard") || n.contains("完整版") }
        val apk = apks.firstOrNull { it.first.contains("精简版") && it.first.contains("arm64") }
            ?: apks.firstOrNull { it.first.contains("lite") && it.first.contains("arm64") && !isFull(it.first) }
            ?: apks.firstOrNull { it.first.contains("精简版") && !isFull(it.first) }
            ?: apks.firstOrNull { it.first.contains("lite") && !isFull(it.first) }
            ?: apks.first()
        val notes = root.get("body")?.asString?.take(200)
        return UpdateInfo(versionCode = 0, versionName = version, apkUrl = apk.second, notes = notes)
    }

    /** 自定义清单 JSON → UpdateInfo */
    internal fun parseManifest(body: String): UpdateInfo =
        Gson().fromJson(body, UpdateInfo::class.java)

    /** 版本号比较 "0.5.2" > "0.5.1" */
    fun isNewer(candidate: String, current: String): Boolean {
        fun tuple(v: String) = v.removePrefix("v").removePrefix("V")
            .split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val a = tuple(candidate); val b = tuple(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** 下载 APK 到 cache/apk/update.apk（直连失败自动走镜像） */
    suspend fun download(
        context: Context,
        apkUrl: String,
        onProgress: (Float) -> Unit,
        mirror: String = "",
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "apk").apply { mkdirs() }
        val out = File(dir, "update.apk")
        var last: Exception? = null
        for (c in candidates(apkUrl, mirror)) {
            try {
                val req = Request.Builder().url(c.trim()).build()
                http.newCall(req).execute().use { resp ->
                    check(resp.isSuccessful) { "HTTP ${resp.code}" }
                    val total = resp.body!!.contentLength()
                    resp.body!!.byteStream().use { input ->
                        out.outputStream().use { o ->
                            val buf = ByteArray(1 shl 16)
                            var read: Int; var acc = 0L
                            while (input.read(buf).also { read = it } != -1) {
                                o.write(buf, 0, read); acc += read
                                if (total > 0) onProgress(acc / total.toFloat())
                            }
                        }
                    }
                }
                return@withContext out   // 成功
            } catch (e: Exception) { last = e }
        }
        throw IllegalStateException("APK 下载失败（镜像与直连均不可用）：${last?.message}")
    }

    /** 拉起系统安装器 */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
