package com.ai.audiobook.epub

import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * EPUB 解析器（纯 JDK 实现，无需第三方库）：
 * container.xml → OPF → spine 顺序 → 逐个 XHTML 抽取正文。
 * 返回章节文本列表（每个 spine 文档为一章；超大文档再按"第N章"二次切分）。
 */
object EpubParser {

    fun parse(input: InputStream): List<String> {
        val bytes = input.readBytes()

        // 1) 找 OPF 路径
        val containerXml = readEntry(bytes, "META-INF/container.xml")
            ?: error("无效的 EPUB：找不到 container.xml")
        val opfPath = Regex("full-path\\s*=\\s*[\"']([^\"']+)[\"']")
            .find(containerXml)?.groupValues?.get(1)
            ?: error("无效的 EPUB：container.xml 中缺少 rootfile")

        // 2) 解析 OPF：manifest id->href + spine 顺序
        val opfXml = readEntry(bytes, opfPath) ?: error("无效的 EPUB：找不到 $opfPath")
        val opfDir = opfPath.substringBeforeLast('/', "")

        val manifest = mutableMapOf<String, String>()
        Regex("<item\\b[^>]*>").findAll(opfXml).forEach { m ->
            val tag = m.value
            val id = attr(tag, "id")
            val href = attr(tag, "href")
            val type = attr(tag, "media-type")
            if (id.isNotEmpty() && href.isNotEmpty() &&
                (type.contains("html") || href.endsWith(".xhtml") || href.endsWith(".html") || href.endsWith(".htm"))) {
                manifest[id] = href
            }
        }

        val spineOrder = Regex("<itemref\\b[^>]*>").findAll(opfXml).mapNotNull { m ->
            attr(m.value, "idref")
        }.filter { manifest.containsKey(it) }.toList()

        if (spineOrder.isEmpty()) error("无效的 EPUB：spine 为空")

        // 3) 逐个抽取正文
        val chapters = mutableListOf<String>()
        for (id in spineOrder) {
            val href = manifest[id]!!
            val entryPath = resolvePath(opfDir, href)
            val html = readEntry(bytes, entryPath) ?: continue
            val text = htmlToText(html)
            if (text.length < 30) continue   // 跳过封面/目录页等
            chapters += splitHuge(text)
        }
        if (chapters.isEmpty()) error("EPUB 中未抽取到正文")
        return chapters
    }

    /** 超大文档（合并卷）按 第N章/序章 再切 */
    private fun splitHuge(text: String): List<String> {
        if (text.length < 8000) return listOf(text)
        val parts = Regex("(?=第\\d{1,4}章|序章|楔子)").split(text).filter { it.isNotBlank() }
        return if (parts.size >= 3) parts else listOf(text)
    }

    private fun attr(tag: String, name: String): String =
        Regex("$name\\s*=\\s*[\"']([^\"']*)[\"']").find(tag)?.groupValues?.get(1)?.trim() ?: ""

    private fun resolvePath(dir: String, href: String): String {
        val clean = href.substringBefore('#')
        return if (dir.isEmpty()) clean else "$dir/$clean"
    }

    private fun readEntry(zipBytes: ByteArray, path: String): String? {
        val zin = ZipInputStream(zipBytes.inputStream())
        try {
            var e = zin.nextEntry
            while (e != null) {
                if (e.name.equals(path, ignoreCase = true)) {
                    return zin.readBytes().toString(Charsets.UTF_8)
                }
                e = zin.nextEntry
            }
            return null
        } finally {
            zin.close()
        }
    }

    /** XHTML → 纯文本 */
    fun htmlToText(html: String): String {
        var s = html
        s = s.replace(Regex("(?is)<(style|script)[^>]*>.*?</\\1>"), "")
        s = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
        s = s.replace(Regex("(?i)</(p|div|h[1-6]|li)>"), "\n")
        s = s.replace(Regex("(?s)<[^>]+>"), "")
        val entities = mapOf(
            "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
            "&apos;" to "'", "&nbsp;" to " ", "&mdash;" to "——", "&hellip;" to "……",
            "&ldquo;" to "“", "&rdquo;" to "”", "&lsquo;" to "‘", "&rsquo;" to "’",
        )
        entities.forEach { (k, v) -> s = s.replace(k, v) }
        s = s.replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        s = s.replace(Regex("&#(\\d+);")) { m ->
            m.groupValues[1].toInt().toChar().toString()
        }
        // 压缩连续空行与行首空白
        s = s.replace(Regex("[ \\t\\u00a0]+"), " ")
        s = s.replace(Regex("\\n\\s*\\n+"), "\n")
        return s.trim()
    }
}
