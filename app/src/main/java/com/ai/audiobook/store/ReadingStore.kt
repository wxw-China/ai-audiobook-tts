package com.ai.audiobook.store

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.nio.charset.Charset

/**
 * 阅读历史与书签：
 * 导入的书会复制到应用私有目录（filesDir/books/），
 * 因此历史记录可以随时重新打开，进度自动保存。
 */
object ReadingStore {

    data class BookRecord(
        val name: String,       // 展示名
        val path: String,       // 私有目录内的文件名
        val chapterIndex: Int,  // 上次读到章
        val totalChapters: Int,
        val time: Long,         // 最后打开时间戳
    )

    data class Bookmark(
        val book: String,
        val chapterIndex: Int,
        val chapterTitle: String,
        val time: Long,
    )

    private val gson = Gson()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ai_tts", Context.MODE_PRIVATE)

    // ---------- 书籍文件 ----------
    fun booksDir(ctx: Context): File = File(ctx.filesDir, "books").apply { mkdirs() }

    fun saveBookFile(ctx: Context, displayName: String, bytes: ByteArray): File {
        val safe = displayName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val f = File(booksDir(ctx), safe)
        f.writeBytes(bytes)
        return f
    }

    fun loadChapters(ctx: Context, record: BookRecord): List<String> {
        val f = File(booksDir(ctx), record.path)
        if (!f.exists()) return emptyList()
        return parseChapters(f)
    }

    private val CHAPTER_HEAD = Regex("^(第\\d{1,4}章|序章|楔子).*")

    fun parseChapters(f: File): List<String> {
        return if (f.extension.equals("epub", ignoreCase = true)) {
            com.ai.audiobook.epub.EpubParser.parse(f.inputStream())
        } else {
            val text = decodeSmart(f.readBytes())
                .replace(Regex("(?m)^=+\\s*$"), "")          // 清除 ==== 分隔线
            val parts = Regex("(?=第\\d{1,4}章|序章|楔子)")
                .split(text).filter { it.isNotBlank() }
            if (parts.size >= 2) {
                // 只保留以"第N章/序章/楔子"开头的分片，滤掉文件头部简介与目录条目
                val headed = parts.filter {
                    (it.split("\n").firstOrNull { l -> l.isNotBlank() } ?: "")
                        .trimStart('\u3000').trim().matches(CHAPTER_HEAD)
                }
                if (headed.size >= 2) headed
                else parts.filter { it.length >= 100 }.ifEmpty { parts }
            } else listOf(text)
        }
    }

    /**
     * 智能编码检测：UTF-8 严格解码，乱码（U+FFFD）比例超阈值则按 GB18030 重解。
     * 网文 TXT 大量是 GBK/GB18030 编码，直接按 UTF-8 读会导致章节正则失效。
     */
    fun decodeSmart(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)   // 解码失败处填充 U+FFFD，不会抛异常
        if (utf8.none { it == '\uFFFD' }) return utf8
        val badRatio = utf8.count { it == '\uFFFD' }.toDouble() / utf8.length.coerceAtLeast(1)
        return if (badRatio < 0.001) utf8
        else String(bytes, Charset.forName("GB18030"))
    }

    // ---------- 历史 ----------
    fun saveProgress(ctx: Context, record: BookRecord) {
        val list = history(ctx).filter { it.path != record.path || it.name != record.name }
            .toMutableList()
        list.removeAll { it.path == record.path }
        list.add(0, record)
        prefs(ctx).edit().putString("history", gson.toJson(list.take(20))).apply()
    }

    fun history(ctx: Context): MutableList<BookRecord> = try {
        gson.fromJson(prefs(ctx).getString("history", "[]"),
            object : TypeToken<MutableList<BookRecord>>() {}.type)
            ?: mutableListOf()
    } catch (e: Exception) { mutableListOf() }

    fun currentBook(ctx: Context): BookRecord? = history(ctx).firstOrNull()

    // ---------- 书签 ----------
    fun addBookmark(ctx: Context, bm: Bookmark) {
        val list = bookmarks(ctx)
        list.removeAll { it.book == bm.book && it.chapterIndex == bm.chapterIndex }
        list.add(0, bm)
        prefs(ctx).edit().putString("bookmarks", gson.toJson(list.take(100))).apply()
    }

    fun bookmarks(ctx: Context): MutableList<Bookmark> = try {
        gson.fromJson(prefs(ctx).getString("bookmarks", "[]"),
            object : TypeToken<MutableList<Bookmark>>() {}.type)
            ?: mutableListOf()
    } catch (e: Exception) { mutableListOf() }

    fun removeBookmark(ctx: Context, index: Int) {
        val list = bookmarks(ctx)
        if (index in list.indices) {
            list.removeAt(index)
            prefs(ctx).edit().putString("bookmarks", gson.toJson(list)).apply()
        }
    }
}
