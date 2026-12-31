package com.ai.audiobook

import com.ai.audiobook.analyzer.SpeakerRegistry
import com.ai.audiobook.analyzer.TextAnalyzer
import com.ai.audiobook.analyzer.VoiceRegistry
import com.ai.audiobook.store.ReadingStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 核心逻辑真数据测试：用真实《完美世界》GBK 全本验证编码检测/章节切分/角色分析 */
class CoreLogicTest {

    private fun bookFile(): File {
        val dir = File("/root/uploads")
        val f = dir.listFiles()?.firstOrNull { it.name.contains("完美世界") }
        return f ?: error("测试书籍不存在")
    }

    /** ① GBK 编码自动检测 */
    @Test
    fun testEncodingDetect() {
        val bytes = bookFile().readBytes()
        val text = ReadingStore.decodeSmart(bytes)
        assertTrue("应正确解码出正文", text.contains("石村，位于苍莽山脉中"))
        assertTrue("不应含乱码占位符", !text.contains("\uFFFD"))
    }

    /** ② 章节切分：应得到 2000+ 章，首章为序章且标题干净 */
    @Test
    fun testChaptersSplit() {
        val chs = ReadingStore.parseChapters(bookFile())
        assertTrue("应有 2000~2100 章，实际 ${chs.size}", chs.size in 2000..2100)
        assertTrue("首项应为序章", chs[0].startsWith("序章"))
        assertTrue("第2项应为第0001章", chs[1].startsWith("第0001章"))
        assertTrue("标题行不应是分隔线", chs[1].lineSequence().first().contains("朝气蓬勃"))
        assertTrue("所有章均不应包含 ==== 分隔线", chs.none { it.contains("==========") })
    }

    /** ③ 角色分析：第一章应拆出多段，对话有归属，sid 合法 */
    @Test
    fun testAnalyzeChapter() {
        val chs = ReadingStore.parseChapters(bookFile())
        val segs = TextAnalyzer.splitLong(TextAnalyzer.analyze(chs[1].split("\n")))
        assertTrue("第一章应拆出 >10 段，实际 ${segs.size}", segs.size > 10)
        assertTrue("应识别出对话", segs.any { it.kind == "dialogue" })
        assertTrue("应识别出旁白", segs.any { it.kind == "narration" })
        VoiceRegistry.assign(segs)
        assertTrue("所有 sid 应合法", segs.all { it.sid in 0..102 })
        assertTrue("所有段文本非空", segs.all { it.text.isNotBlank() })
    }

    /** ④ 跨段落说话人记忆：同名角色音色稳定，女性名映射女声区 */
    @Test
    fun testSpeakerMemory() {
        assertEquals(
            "同名角色两次映射应一致",
            SpeakerRegistry.sidFor("石昊"), SpeakerRegistry.sidFor("石昊"),
        )
        val female = SpeakerRegistry.sidFor("云曦")
        assertTrue("女性角色名应落在中文女声区(3~57)，实际 $female", female in 3..57)
        val male = SpeakerRegistry.sidFor("石中天")
        assertTrue("男性角色名应落在中文男声区(58~102)，实际 $male", male in 58..102)
        assertEquals("旁白固定 85", 85, SpeakerRegistry.sidFor("旁白"))
    }

    /** ⑤ 长段切分：超 180 字的段应被再切且不丢字 */
    @Test
    fun testSplitLongKeepsText() {
        val longText = "这是一个测试句子。".repeat(30)   // 270 字
        val segs = TextAnalyzer.splitLong(listOf(
            com.ai.audiobook.analyzer.Segment("narration", "narrator", text = longText)))
        assertTrue("长段应被切分", segs.size >= 2)
        val joined = segs.joinToString("") { it.text }
        assertEquals("切分不应丢字", longText.length, joined.length)
    }

    /** ⑥ 更新解析：GitHub Releases 模式自动读版本、挑精简版-arm64 包 */
    @Test
    fun testUpdateGithubParse() {
        val json = """
            {"tag_name":"v0.6.0","body":"修复若干问题",
             "assets":[
               {"name":"AI多人朗读TTS引擎-v0.6.0-完整版-arm64.apk","browser_download_url":"https://x/full.apk"},
               {"name":"AI多人朗读TTS引擎-v0.6.0-精简版-arm64.apk","browser_download_url":"https://x/lite64.apk"},
               {"name":"AI多人朗读TTS引擎-v0.6.0-精简版-通用.apk","browser_download_url":"https://x/lite.apk"}]}
        """.trimIndent()
        val url = "https://api.github.com/repos/foo/bar/releases/latest"
        val info = com.ai.audiobook.update.Updater.parseUpdateResponse(url, json, "0.5.2")
        assertEquals("0.6.0", info.versionName)
        assertEquals("应优先精简版-arm64", "https://x/lite64.apk", info.apkUrl)
        // 同版本应判定无更新
        try {
            com.ai.audiobook.update.Updater.parseUpdateResponse(url, json, "0.6.0")
            error("同版本不应报更新")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("已是最新版本"))
        }
    }

    /** ⑦ 更新解析：清单 JSON 模式 + 版本号比较 */
    @Test
    fun testUpdateManifestParse() {
        val json = """{"versionCode":7,"versionName":"0.7.0","apkUrl":"https://s/a.apk","notes":"n"}"""
        val url = "https://example.com/update.json"
        val info = com.ai.audiobook.update.Updater.parseUpdateResponse(url, json, "0.5.2")
        assertEquals("https://s/a.apk", info.apkUrl)
        assertTrue(com.ai.audiobook.update.Updater.isNewer("0.5.10", "0.5.9"))
        assertTrue(com.ai.audiobook.update.Updater.isNewer("v1.0.0", "0.9.9"))
        assertTrue(!com.ai.audiobook.update.Updater.isNewer("0.5.2", "0.5.2"))
    }

    /** ⑧ GitHub 附件名为 ASCII（中文被 GitHub 转点号）时也应挑中 lite-arm64 */
    @Test
    fun testUpdateGithubAsciiAssetNames() {
        val json = """
            {"tag_name":"v0.6.0","body":"n",
             "assets":[
               {"name":"AI-TTS-v0.6.0-standard-full-arm64.apk","browser_download_url":"https://x/full.apk"},
               {"name":"AI-TTS-v0.6.0-lite-arm64.apk","browser_download_url":"https://x/lite64.apk"},
               {"name":"AI-TTS-v0.6.0-lite-universal.apk","browser_download_url":"https://x/lite.apk"}]}
        """.trimIndent()
        val info = com.ai.audiobook.update.Updater.parseGithubRelease(json)
        assertEquals("乱序 ASCII 名也应选中 lite-arm64", "https://x/lite64.apk", info.apkUrl)
        assertEquals("0.6.0", info.versionName)
    }

    /** ⑨ 镜像前缀：GitHub 地址正确套前缀，非 GitHub 地址不动，候选顺序正确 */
    @Test
    fun testMirrorPrefix() {
        val u = com.ai.audiobook.update.Updater
        assertEquals("https://gh-proxy.com/https://github.com/a/b.apk",
            u.withMirror("https://github.com/a/b.apk", "https://gh-proxy.com/"))
        assertEquals("https://gh-proxy.com/https://api.github.com/repos/x/y/releases/latest",
            u.withMirror("https://api.github.com/repos/x/y/releases/latest", "https://gh-proxy.com"))
        assertEquals("非 GitHub 地址不套前缀", "https://example.com/a.json",
            u.withMirror("https://example.com/a.json", "https://gh-proxy.com/"))
        assertEquals("空镜像 = 直连", "https://github.com/a.apk",
            u.withMirror("https://github.com/a.apk", ""))
        // 候选顺序：用户镜像 > 内置镜像 > 直连，且去重
        val cands = u.candidatesForTest("https://github.com/a.apk", "https://gh-proxy.com/")
        assertEquals("https://gh-proxy.com/https://github.com/a.apk", cands.first())
        assertTrue("直连应排最后", cands.last() == "https://github.com/a.apk")
        assertTrue("候选不应重复", cands.size == cands.distinct().size)
    }

    /** ⑩ LLM 分析缓存：同文本命中缓存、不同文本不串、LRU 容量淘汰 */
    @Test
    fun testAnalysisCache() {
        val a = listOf(com.ai.audiobook.analyzer.Segment("dialogue", "石昊", text = "我要变强"))
        val b = listOf(com.ai.audiobook.analyzer.Segment("narration", "narrator", text = "山中岁月长"))
        com.ai.audiobook.analyzer.AnalysisCache.clear()
        com.ai.audiobook.analyzer.AnalysisCache.put("textA", a)
        com.ai.audiobook.analyzer.AnalysisCache.put("textB", b)
        assertEquals("同文本应命中缓存", a, com.ai.audiobook.analyzer.AnalysisCache.get("textA"))
        assertEquals("不同文本不串缓存", b, com.ai.audiobook.analyzer.AnalysisCache.get("textB"))
        assertEquals("未存文本返回 null", null, com.ai.audiobook.analyzer.AnalysisCache.get("textC"))
        // 超容量（8）后最旧的被淘汰
        for (i in 0..8) com.ai.audiobook.analyzer.AnalysisCache.put("k$i", b)
        assertEquals(null, com.ai.audiobook.analyzer.AnalysisCache.get("textA"))
        assertEquals("新缓存仍可命中", b, com.ai.audiobook.analyzer.AnalysisCache.get("k8"))
    }

    /** ⑪ 前文上下文回写：AI 分析结果并入 SpeakerMemory，供后续 LLM 参考 */
    @Test
    fun testSpeakerMemoryRememberSegments() {
        val mem = com.ai.audiobook.analyzer.SpeakerMemory
        mem.reset()
        val segs = listOf(
            com.ai.audiobook.analyzer.Segment("dialogue", "云曦", text = "小不点，你要去哪里？"),
            com.ai.audiobook.analyzer.Segment("narration", "narrator", text = "石昊头也不回地跑远了。"),
        )
        mem.remember(segs)
        assertEquals("最后对话说话人应更新", "云曦", mem.lastDialogueSpeaker)
        assertTrue("上下文应包含最新文本", mem.recentContext.contains("跑远了"))
        assertTrue("上下文应包含对话文本", mem.recentContext.contains("小不点"))
    }

    /** ⑫ 断点文件按 URL 区分（修复跨版本续传拼出坏包） */
    @Test
    fun testUrlHashStableAndDistinct() {
        val u = com.ai.audiobook.update.Updater
        val h1 = u.urlHash("https://github.com/a/v0.6.4.apk")
        val h2 = u.urlHash("https://github.com/a/v0.6.5.apk")
        val h3 = u.urlHash("https://github.com/a/v0.6.4.apk")
        assertEquals("同 URL 哈希应一致", h1, h3)
        assertTrue("不同 URL 哈希应不同", h1 != h2)
        assertEquals("哈希长度应为10", 10, h1.length)
    }

    /** ⑬ APK 文件有效性校验（防把 HTML 错误页/截断文件当安装包） */
    @Test
    fun testIsValidApkFile() {
        val u = com.ai.audiobook.update.Updater
        val tmp = java.io.File.createTempFile("apktest", ".apk")
        // 坏文件 1：太小
        tmp.writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0, 0))
        assertTrue("小于1MB应判无效", !u.isValidApkFile(tmp))
        // 坏文件 2：够大但头不是 PK
        val junk = ByteArray(1_100_000)
        tmp.writeBytes(junk)
        assertTrue("非ZIP头应判无效", !u.isValidApkFile(tmp))
        // 好文件：够大且 ZIP 头
        junk[0] = 'P'.code.toByte(); junk[1] = 'K'.code.toByte()
        tmp.writeBytes(junk)
        assertTrue("PK头+足够大应判有效", u.isValidApkFile(tmp))
        // 不存在的文件
        assertTrue("不存在应判无效", !u.isValidApkFile(java.io.File(tmp.path + ".no")))
        tmp.delete()
    }
}
