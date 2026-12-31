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

    /** 内置更新地址：设置页不再让用户填，检查更新开箱即用 */
    const val DEFAULT_UPDATE_URL =
        "https://api.github.com/repos/wxw-China/ai-audiobook-tts/releases/latest"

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
                    check(resp.isSuccessful) { friendlyHttpError(resp.code, c) }
                    resp.body!!.string()
                }
            } catch (e: Exception) { last = e }
        }
        throw IllegalStateException(err(last?.message ?: "全部失败"))
    }

    /** HTTP 错误的人话提示（含 GitHub API 限流） */
    internal fun friendlyHttpError(code: Int, url: String): String {
        if (code == 403 && url.contains("api.github.com"))
            return "GitHub API 限流(403)：匿名每小时 60 次，请稍后再试"
        if (code == 404) return "地址不存在(404)，请检查更新地址"
        return "HTTP $code"
    }

    /** 用户点"取消"时抛出；.part 文件保留，下次下载自动从断点续传 */
    class DownloadCancelled : IllegalStateException("已取消下载")

    /**
     * 下载 APK 到 cache/apk/，支持断点续传与中途取消。
     * 修复：断点文件按目标 URL 区分（旧版固定 update.apk.part，跨版本续传会拼出坏包）；
     * 下载完成后校验 ZIP 结构与包信息，无效文件自动删除并换下一个地址重下。
     */
    suspend fun download(
        context: Context,
        apkUrl: String,
        onProgress: (Float) -> Unit,
        mirror: String = "",
        isCancelled: () -> Boolean = { false },
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "apk").apply { mkdirs() }
        val part = File(dir, "update-" + urlHash(apkUrl) + ".apk.part")
        val out = File(dir, "update-" + urlHash(apkUrl) + ".apk")
        var last: Exception? = null
        for (c in candidates(apkUrl, mirror)) {
            try {
                // 上一轮候选下载完但校验失败留下的坏文件 → 清掉从头来
                if (out.exists() && !isValidApkFile(out)) out.delete()
                var start = if (part.exists()) part.length() else 0L
                val req = Request.Builder().url(c.trim())
                    .header("Range", "bytes=$start-").build()
                http.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 206 -> { /* 续传，start 保持 */ }
                        resp.code == 200 -> { start = 0; part.delete() }  // 不支持 Range，从头来
                        else -> error(friendlyHttpError(resp.code, c))
                    }
                    val total = if (resp.code == 206) {
                        resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                            ?: (start + (resp.body?.contentLength() ?: 0L))
                    } else resp.body!!.contentLength()
                    // 已完整 → 校验后直接完成
                    if (total > 0 && start >= total) {
                        check(part.renameTo(out)) { "文件已存在" }
                        verifyApk(context, out)   // 无效会抛异常 → 删除后尝试下一候选
                        return@withContext out
                    }
                    resp.body!!.byteStream().use { input ->
                        java.io.FileOutputStream(part, true).use { o ->
                            val buf = ByteArray(1 shl 16)
                            var acc = start
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                if (isCancelled()) throw DownloadCancelled()
                                o.write(buf, 0, read); acc += read
                                if (total > 0) onProgress(acc.toFloat() / total)
                            }
                            o.flush()
                            if (total > 0 && acc < total)
                                error("连接中断（$acc/$total 字节），重试将从断点继续")
                        }
                    }
                }
                if (out.exists() || part.renameTo(out)) {
                    verifyApk(context, out)   // 校验失败抛异常 → 删除坏文件换下一候选
                    return@withContext out
                }
                error("下载文件缺失")
            } catch (e: DownloadCancelled) {
                throw e   // 取消：不再尝试其他地址，.part 保留供续传
            } catch (e: Exception) {
                // 校验失败/下载失败 → 清理本次产物，尝试下一候选
                if (out.exists() && !isValidApkFile(out)) out.delete()
                last = e
            }
        }
        throw IllegalStateException("APK 下载失败（可重试，将自动续传）：${last?.message}")
    }

    /** 短哈希：断点文件按目标 URL 区分，避免跨版本续传污染 */
    internal fun urlHash(url: String): String =
        java.security.MessageDigest.getInstance("MD5")
            .digest(url.toByteArray()).joinToString("") { "%02x".format(it) }.take(10)

    /** 轻量校验：文件足够大且是 ZIP 结构（APK 即 ZIP，文件头 "PK"） */
    internal fun isValidApkFile(f: File): Boolean {
        if (!f.exists() || f.length() < 1_000_000L) return false
        java.io.DataInputStream(java.io.FileInputStream(f)).use { s ->
            val head = ByteArray(2)
            if (s.read(head) != 2) return false
            return head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        }
    }

    /** 完整校验：让系统解析一次包信息（解析不出 = 坏包，抛异常） */
    internal fun verifyApk(context: Context, f: File) {
        if (!isValidApkFile(f)) throw IllegalStateException("下载的文件无效（损坏或被劫持），已自动清理，请重试")
        val pi = context.packageManager.getPackageArchiveInfo(f.absolutePath, 0)
        if (pi == null) {
            f.delete()
            throw IllegalStateException("APK 解析失败（文件不完整），已删除坏包，请重试下载")
        }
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

    /** 拉起系统安装器（拉起前先校验包完整性，坏包直接报错而不弹系统的"解析失败"） */
    fun install(context: Context, apk: File) {
        verifyApk(context, apk)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
