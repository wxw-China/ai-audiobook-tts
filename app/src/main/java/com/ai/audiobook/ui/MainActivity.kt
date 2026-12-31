package com.ai.audiobook.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ai.audiobook.R
import com.ai.audiobook.analyzer.Segment
import com.ai.audiobook.analyzer.SpeakerMemory
import com.ai.audiobook.analyzer.TextAnalyzer
import com.ai.audiobook.service.SynthesisService
import com.ai.audiobook.store.ReadingStore
import com.ai.audiobook.tts.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 主界面：导入书籍(TXT/EPUB) → 章节切换 → App 内朗读；历史/书签；模型与 API 配置在设置中心 */
class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var tvBook: TextView
    private lateinit var bar: ProgressBar
    private lateinit var spinChapters: Spinner

    private var chapters: List<String> = emptyList()
    private var chapterTitles: List<String> = emptyList()
    private var chapterIndex = 0
    private var record: ReadingStore.BookRecord? = null
    private var suppressSpinner = false

    private var service: SynthesisService? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as SynthesisService.Binder1).service
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    private val pickBook = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { importBook(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        tvBook = findViewById(R.id.tvBook)
        bar = findViewById(R.id.bar)
        spinChapters = findViewById(R.id.spinChapters)
        supportActionBar?.title = "AI 多人朗读引擎"

        findViewById<Button>(R.id.btnImport).setOnClickListener { pickBook.launch("*/*") }
        findViewById<Button>(R.id.btnModel).setOnClickListener { prepareModel() }
        findViewById<Button>(R.id.btnPlay).setOnClickListener { startReading() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { jumpChapter(chapterIndex - 1) }
        findViewById<Button>(R.id.btnNext).setOnClickListener { jumpChapter(chapterIndex + 1) }
        findViewById<Button>(R.id.btnCatalog).setOnClickListener { showCatalog() }
        findViewById<Button>(R.id.btnBookmark).setOnClickListener { addBookmark() }
        findViewById<Button>(R.id.btnHistory).setOnClickListener { showHistory() }
        findViewById<Button>(R.id.btnBookmarkList).setOnClickListener { showBookmarks() }

        spinChapters.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (suppressSpinner) return
                chapterIndex = pos
                saveProgress()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        if (TtsEngine.get(this).modelExists) {
            status.text = "本地模型已就绪（完全离线可用）"
            bar.progress = 100
        } else {
            prepareModel()   // APK 内置模型，首次启动自动解包
        }

        // 恢复上次阅读
        ReadingStore.currentBook(this)?.let { loadBook(it, showToast = false) }
        // 启动时静默检查更新（已填更新地址才检查；失败不打扰）
        silentCheckUpdate()
    }

    private val prefs by lazy { getSharedPreferences("ai_tts", MODE_PRIVATE) }

    /** 启动静默检查更新：有新版本时提示，失败完全静默 */
    private fun silentCheckUpdate() {
        val url = prefs.getString("update_url", "") ?: ""
        if (url.isBlank()) return
        val mirror = prefs.getString("update_mirror", "") ?: ""
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val info = com.ai.audiobook.update.Updater.check(url, com.ai.audiobook.BuildConfig.VERSION_NAME, mirror)
                withContext(Dispatchers.Main) {
                    toast("发现新版本 v${info.versionName}，到设置中心⑥可一键升级")
                    status.text = "有新版本 v${info.versionName} 可更新（设置中心 → ⑥ 检查更新）"
                }
            }  // 失败静默（限流/无网等不影响使用）
        }
    }

    private fun prepareModel() {
        status.text = "正在解包内置模型…"
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = TtsEngine.get(this@MainActivity).ensureBundledModel()
            withContext(Dispatchers.Main) {
                status.text = if (ok) "本地模型已就绪（完全离线可用）" else "模型缺失，请到设置中心下载"
                if (ok) bar.progress = 100
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, SynthesisService::class.java), conn, Context.BIND_AUTO_CREATE)
    }
    override fun onStop() { unbindService(conn); service = null; super.onStop() }

    // ---------- 导入 ----------
    private fun importBook(uri: Uri) {
        status.text = "正在导入…"
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val displayName = queryDisplayName(uri) ?: "book_${System.currentTimeMillis()}"
                val bytes = contentResolver.openInputStream(uri)!!.readBytes()
                val file = ReadingStore.saveBookFile(this@MainActivity, displayName, bytes)
                val list = ReadingStore.parseChapters(file)
                val rec = ReadingStore.BookRecord(
                    name = displayName.removeSuffix(".txt").removeSuffix(".epub"),
                    path = file.name, chapterIndex = 0,
                    totalChapters = list.size, time = System.currentTimeMillis(),
                )
                ReadingStore.saveProgress(this@MainActivity, rec)
                withContext(Dispatchers.Main) { applyBook(rec, list) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    status.text = "导入失败：${e.message?.take(80)}"
                    toast("导入失败：${e.message}")
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()

    private fun applyBook(rec: ReadingStore.BookRecord, list: List<String>) {
        record = rec
        chapters = list
        // 章节标题 = 分片第一行（parseChapters 已保证首行即标题）
        chapterTitles = list.map {
            it.lineSequence().firstOrNull { l -> l.isNotBlank() }
                ?.trimStart('\u3000')?.trim()?.take(24) ?: "未命名"
        }
        chapterIndex = rec.chapterIndex.coerceIn(0, list.lastIndex.coerceAtLeast(0))
        tvBook.text = "${rec.name}（共${list.size}章）"
        refreshSpinner()
        status.text = "已加载 ${list.size} 章，当前第 ${chapterIndex + 1} 章"
    }

    private fun refreshSpinner() {
        suppressSpinner = true
        spinChapters.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, chapterTitles)
        if (chapterIndex < chapterTitles.size) spinChapters.setSelection(chapterIndex)
        suppressSpinner = false
    }

    private fun jumpChapter(target: Int) {
        if (chapters.isEmpty()) { toast("请先导入书籍"); return }
        if (target !in chapters.indices) { toast(if (target < 0) "已是第一章" else "已是最后一章"); return }
        chapterIndex = target
        suppressSpinner = true
        spinChapters.setSelection(target)
        suppressSpinner = false
        saveProgress()
        status.text = "已跳到第 ${target + 1} 章：${chapterTitles.getOrElse(target) { "" }}"
    }

    /**
     * 章节目录弹窗：搜索标题过滤 / 纯数字输入直达章节号 / 点按跳转。
     * 千章级列表用 ListView 虚拟化，不卡顿。
     */
    private fun showCatalog() {
        if (chapterTitles.isEmpty()) { toast("请先导入书籍"); return }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        val etSearch = android.widget.EditText(this).apply {
            hint = "搜索标题，或输入章节号（如 500）回车直达"
            setSingleLine()
        }
        val lv = ListView(this)
        // 显示中的 (实际章节索引, 标题)
        var shown: List<Pair<Int, String>> = chapterTitles.withIndex().toList().map { it.index to it.value }
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1,
            shown.map { "第${it.first + 1}章  ${it.second}" })
        lv.adapter = adapter

        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim() ?: ""
                shown = when {
                    q.isEmpty() -> chapterTitles.withIndex().toList().map { it.index to it.value }
                    // 纯数字 → 优先显示"直达第N章" + 标题含该数字的章节
                    q.toIntOrNull() != null -> {
                        val n = q.toInt()
                        buildList {
                            if (n in 1..chapterTitles.size) add((n - 1) to "▶ 直达第 $n 章")
                            chapterTitles.withIndex()
                                .filter { it.value.contains(q) }
                                .forEach { add(it.index to it.value) }
                        }
                    }
                    else -> chapterTitles.withIndex().filter { it.value.contains(q, true) }
                        .map { it.index to it.value }
                }
                lv.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1,
                    shown.map { "第${it.first + 1}章  ${it.second}" })
            }
        })

        container.addView(etSearch)
        container.addView(lv)
        val dlg = AlertDialog.Builder(this)
            .setTitle("章节目录（共 ${chapterTitles.size} 章）")
            .setView(container)
            .setNegativeButton("关闭", null)
            .show()
        lv.setOnItemClickListener { _, _, which, _ ->
            dlg.dismiss()
            val (idx, _) = shown.getOrElse(which) { return@setOnItemClickListener }
            jumpChapter(idx)
            // 目录跳转后自动开始朗读本章
            startReading()
        }
    }

    // ---------- 历史 ----------
    private fun loadBook(rec: ReadingStore.BookRecord, showToast: Boolean = true) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val list = ReadingStore.loadChapters(this@MainActivity, rec)
                withContext(Dispatchers.Main) {
                    if (list.isEmpty()) toast("书籍文件已丢失，请重新导入")
                    else {
                        applyBook(rec, list)
                        if (showToast) toast("已打开：${rec.name}")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("打开失败：${e.message}") }
            }
        }
    }

    private fun showHistory() {
        val list = ReadingStore.history(this)
        if (list.isEmpty()) { toast("暂无阅读历史"); return }
        val items = list.map {
            "${it.name} · 第${it.chapterIndex + 1}/${it.totalChapters}章 · " +
                java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(it.time))
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("阅读历史（点击继续）")
            .setItems(items) { _, which -> loadBook(list[which]) }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------- 书签 ----------
    private fun addBookmark() {
        val rec = record ?: run { toast("请先导入书籍"); return }
        ReadingStore.addBookmark(this, ReadingStore.Bookmark(
            book = rec.name, chapterIndex = chapterIndex,
            chapterTitle = chapterTitles.getOrElse(chapterIndex) { "" },
            time = System.currentTimeMillis(),
        ))
        toast("已收藏第 ${chapterIndex + 1} 章书签")
    }

    private fun showBookmarks() {
        val list = ReadingStore.bookmarks(this)
        if (list.isEmpty()) { toast("暂无书签"); return }
        val items = list.map {
            "${it.book} · 第${it.chapterIndex + 1}章 · ${it.chapterTitle}"
        }.toTypedArray()
        val lv = ListView(this)
        lv.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, items)
        val dlg = AlertDialog.Builder(this)
            .setTitle("书签（点按跳转，长按删除）")
            .setView(lv)
            .setNegativeButton("关闭", null)
            .show()
        lv.setOnItemClickListener { _, _, which, _ ->
            dlg.dismiss()
            val bm = list[which]
            val rec = ReadingStore.history(this).firstOrNull { it.name == bm.book }
            if (rec == null) {
                toast("书籍「${bm.book}」不在历史中，请先重新导入")
            } else {
                lifecycleScope.launch(Dispatchers.IO) {
                    val chaptersList = ReadingStore.loadChapters(this@MainActivity, rec)
                    val target = bm.chapterIndex
                    val rec2 = rec.copy(chapterIndex = target)
                    withContext(Dispatchers.Main) {
                        applyBook(rec2, chaptersList)
                        toast("跳到第 ${target + 1} 章")
                    }
                }
            }
        }
        lv.setOnItemLongClickListener { _, _, which, _ ->
            ReadingStore.removeBookmark(this, which)
            dlg.dismiss()
            toast("书签已删除")
            showBookmarks()
            true
        }
    }

    // ---------- 朗读 ----------
    private fun startReading() {
        if (chapters.isEmpty()) { toast("请先导入书籍"); return }
        if (!TtsEngine.get(this).modelExists) { toast("请先到设置中心下载本地模型"); return }
        if (service == null) { toast("服务未连接，请重试"); return }
        saveProgress()
        status.text = "正在分析第 ${chapterIndex + 1} 章…"
        val chapter = chapters[chapterIndex]
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                // 章节异常大（编码/切分异常导致整本书被当作一章）时拒绝播放，防 OOM
                if (chapter.length > 200_000) {
                    withContext(Dispatchers.Main) {
                        toast("本章文本异常（${chapter.length}字），请确认导入的是正确文件")
                    }
                    return@launch
                }
                val segments = TextAnalyzer.splitLong(TextAnalyzer.analyze(chapter.split("\n")))
                withContext(Dispatchers.Main) {
                    service?.startPlay(segments)
                    status.text = "正在朗读第 ${chapterIndex + 1} 章（${segments.size}段）…"
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    status.text = "朗读失败：${e.message?.take(60)}"
                    toast("朗读失败：${e.message}")
                }
            }
        }
    }

    private fun saveProgress() {
        record?.let {
            val updated = it.copy(chapterIndex = chapterIndex, time = System.currentTimeMillis())
            record = updated
            ReadingStore.saveProgress(this, updated)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
