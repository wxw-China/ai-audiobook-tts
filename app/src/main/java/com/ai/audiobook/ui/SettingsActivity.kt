package com.ai.audiobook.ui

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ai.audiobook.BuildConfig
import com.ai.audiobook.R
import com.ai.audiobook.ai.CloudTtsClient
import com.ai.audiobook.ai.LlmClient
import com.ai.audiobook.tts.ModelManager
import com.ai.audiobook.tts.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置中心（全中文）：
 * ① 本地模型管理：下载 / 删除 / 镜像加速
 * ② 第三方 TTS API：OpenAI 兼容，支持试听
 * ③ AI (LLM)：角色识别与情感标注，支持连接测试
 * ④ 引擎模式：自动 / 仅本地 / 仅云端；全局语速
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var modelStatus: TextView
    private lateinit var bar: android.widget.ProgressBar

    /** 更新任务进行中标记（防重复下载） */
    @Volatile private var updateBusy = false
    private var updateJob: kotlinx.coroutines.Job? = null
    private var modelJob: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = getSharedPreferences("ai_tts", MODE_PRIVATE)
        modelStatus = findViewById(R.id.tvModelStatus)
        bar = findViewById(R.id.bar)
        supportActionBar?.title = "设置中心"

        setupModelSection()
        setupCloudTtsSection()
        setupLlmSection()
        setupEngineSection()
        setupVoiceSection()
        setupUpdateSection()
    }

    // ---------- ⑥ 检查更新 ----------
    private fun setupUpdateSection() {
        val etUrl = findViewById<EditText>(R.id.etUpdateUrl)
        val etMirror = findViewById<EditText>(R.id.etUpdateMirror)
        val barU = findViewById<android.widget.ProgressBar>(R.id.barUpdate)
        val tvStatus = findViewById<TextView>(R.id.tvUpdateStatus)
        etUrl.setText(prefs.getString("update_url", ""))
        etMirror.setText(prefs.getString("update_mirror", ""))
        etUrl.onFocusChangeListener = android.view.View.OnFocusChangeListener { _, _ ->
            prefs.edit().putString("update_url", etUrl.text.toString().trim()).apply()
        }
        etMirror.onFocusChangeListener = android.view.View.OnFocusChangeListener { _, _ ->
            prefs.edit().putString("update_mirror", etMirror.text.toString().trim()).apply()
        }

        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener {
            val url = etUrl.text.toString().trim()
            if (url.isEmpty()) { toast("请先填写更新地址"); return@setOnClickListener }
            // 已有下载任务进行中 → 不再重复下载
            if (updateBusy) { toast("更新任务进行中，请等待完成（可看下方进度）"); return@setOnClickListener }
            val mirror = etMirror.text.toString().trim()
            prefs.edit().putString("update_url", url).putString("update_mirror", mirror).apply()
            tvStatus.text = "正在检查更新…"
            val btn = findViewById<Button>(R.id.btnCheckUpdate)
            updateBusy = true
            btn.isEnabled = false
            findViewById<Button>(R.id.btnCancelUpdate).visibility = android.view.View.VISIBLE
            updateJob = lifecycleScope.launch {
                try {
                    val info = com.ai.audiobook.update.Updater.check(url, BuildConfig.VERSION_NAME, mirror)
                    tvStatus.text = "发现新版本 v${info.versionName}，开始下载…"
                    val apk = com.ai.audiobook.update.Updater.download(
                        this@SettingsActivity, info.apkUrl,
                        onProgress = { p ->
                            runOnUiThread {
                                val pct = (p * 100).toInt()
                                barU.progress = pct
                                tvStatus.text = "下载中 $pct%（下载期间按钮已锁定，不会重复下载）"
                            }
                        },
                        mirror = mirror,
                        isCancelled = { updateJob?.isActive != true })
                    tvStatus.text = "下载完成，正在打开安装器…"
                    com.ai.audiobook.update.Updater.install(this@SettingsActivity, apk)
                } catch (e: Exception) {
                    tvStatus.text = if (e.message?.contains("取消") == true)
                        "已取消下载（已下载部分保留，下次将自动续传）"
                    else "更新失败：${e.message?.take(60)}（可重新点击检查更新）"
                    toast(e.message ?: "检查更新失败")
                } finally {
                    updateBusy = false
                    btn.isEnabled = true
                    barU.progress = 0
                    findViewById<Button>(R.id.btnCancelUpdate).visibility = android.view.View.GONE
                }
            }
        }
        findViewById<Button>(R.id.btnCancelUpdate).setOnClickListener {
            updateJob?.cancel()
        }
    }

    // ---------- ① 本地模型 ----------
    private fun setupModelSection() {
        val mm = ModelManager(this)
        refreshModelStatus(mm)
        val spinModels = findViewById<Spinner>(R.id.spinModels)
        spinModels.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            mm.catalog.map { "${it.desc}（约${it.sizeMb}MB）" })

        findViewById<Button>(R.id.btnDownload).setOnClickListener {
            val info = mm.catalog[spinModels.selectedItemPosition]
            val mirror = findViewById<EditText>(R.id.etMirror).text.toString().trim()
            prefs.edit().putString("mirror", mirror).apply()
            mm.mirrorPrefix = mirror
            findViewById<Button>(R.id.btnDownload).isEnabled = false
            findViewById<Button>(R.id.btnCancelDownload).visibility = android.view.View.VISIBLE
            modelJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    mm.download(info,
                        onProgress = { p -> runOnUiThread { bar.progress = (p * 100).toInt() } },
                        isCancelled = { modelJob?.isActive != true })
                    withContext(Dispatchers.Main) {
                        toast("模型下载完成")
                        refreshModelStatus(mm)
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        if (e.message?.contains("取消") == true) {
                            toast("已取消下载（已下载部分保留，下次自动续传）")
                        } else toast("下载失败：${e.message}")
                        refreshModelStatus(mm)
                    }
                } finally {
                    withContext(Dispatchers.Main) {
                        findViewById<Button>(R.id.btnDownload).isEnabled = true
                        findViewById<Button>(R.id.btnCancelDownload).visibility = android.view.View.GONE
                    }
                }
            }
        }
        findViewById<Button>(R.id.btnCancelDownload).setOnClickListener { modelJob?.cancel() }
        findViewById<Button>(R.id.btnDelete).setOnClickListener {
            mm.deleteModel()
            toast("本地模型已删除")
            refreshModelStatus(mm)
        }
        findViewById<EditText>(R.id.etMirror).setText(prefs.getString("mirror", ""))
    }

    private fun refreshModelStatus(mm: ModelManager) {
        val engine = TtsEngine.get(this)
        modelStatus.text = when {
            engine.modelExists ->
                "✅ 本地模型已就绪（${engine.modelFile.name}，完全离线可用）"
            else -> "❌ 未安装本地模型（可下载，或改用云端 API）"
        }
    }

    // ---------- ② 第三方 TTS API ----------
    private fun setupCloudTtsSection() {
        val etUrl = findViewById<EditText>(R.id.etTtsUrl)
        val etKey = findViewById<EditText>(R.id.etTtsKey)
        val etModel = findViewById<EditText>(R.id.etTtsModel)
        val etVoice = findViewById<EditText>(R.id.etTtsVoice)
        etUrl.setText(prefs.getString("tts_base_url", "https://api.openai.com/v1"))
        etKey.setText(prefs.getString("tts_api_key", ""))
        etModel.setText(prefs.getString("tts_model", "tts-1"))
        etVoice.setText(prefs.getString("tts_voice", "alloy"))

        val save = {
            prefs.edit()
                .putString("tts_base_url", etUrl.text.toString())
                .putString("tts_api_key", etKey.text.toString())
                .putString("tts_model", etModel.text.toString())
                .putString("tts_voice", etVoice.text.toString())
                .apply()
        }

        findViewById<Button>(R.id.btnTtsTest).setOnClickListener {
            save()
            toast("正在试听云端语音…")
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val samples = CloudTtsClient().synthesize(
                        etUrl.text.toString(), etKey.text.toString(),
                        etModel.text.toString(), etVoice.text.toString(),
                        "你好，这是第三方语音合成接口的试听效果，可用于云端高质量朗读。", 1.0f,
                    )
                    play(samples)
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { toast("试听失败：${e.message}") }
                }
            }
        }
        listOf(etUrl, etKey, etModel, etVoice).forEach {
            it.onFocusChangeListener = android.view.View.OnFocusChangeListener { _, _ -> save() }
        }
    }

    // ---------- ③ AI (LLM) ----------
    private fun setupLlmSection() {
        val etUrl = findViewById<EditText>(R.id.etLlmUrl)
        val etKey = findViewById<EditText>(R.id.etLlmKey)
        val etModel = findViewById<EditText>(R.id.etLlmModel)
        val cbUse = findViewById<CheckBox>(R.id.cbUseLlm)
        etUrl.setText(prefs.getString("llm_base_url", "https://api.deepseek.com/v1"))
        etKey.setText(prefs.getString("llm_api_key", ""))
        etModel.setText(prefs.getString("llm_model", "deepseek-chat"))
        cbUse.isChecked = prefs.getBoolean("use_llm", false)

        val save = {
            prefs.edit()
                .putString("llm_base_url", etUrl.text.toString())
                .putString("llm_api_key", etKey.text.toString())
                .putString("llm_model", etModel.text.toString())
                .putBoolean("use_llm", cbUse.isChecked)
                .apply()
        }
        cbUse.setOnCheckedChangeListener { _, _ -> save() }
        listOf(etUrl, etKey, etModel).forEach {
            it.onFocusChangeListener = android.view.View.OnFocusChangeListener { _, _ -> save() }
        }

        findViewById<Button>(R.id.btnLlmTest).setOnClickListener {
            save()
            toast("正在测试 LLM 连接…")
            lifecycleScope.launch(Dispatchers.IO) {
                val msg = try {
                    LlmClient().apply {
                        configure(etUrl.text.toString(), etKey.text.toString(), etModel.text.toString())
                    }.chat("回复两个字：成功").take(20)
                } catch (e: Exception) {
                    "失败：${e.message?.take(60)}"
                }
                withContext(Dispatchers.Main) { toast("LLM $msg") }
            }
        }
    }

    // ---------- ④ 引擎模式 / 全局语速 ----------
    private fun setupEngineSection() {
        val spinMode = findViewById<Spinner>(R.id.spinEngineMode)
        val modes = listOf("自动（本地优先，无本地模型时用云端）", "仅本地模型", "仅云端 API")
        spinMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)
        val saved = prefs.getString("engine_mode", "auto")
        spinMode.setSelection(when (saved) { "local" -> 1; "cloud" -> 2; else -> 0 })
        spinMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                prefs.edit().putString("engine_mode",
                    when (pos) { 1 -> "local"; 2 -> "cloud"; else -> "auto" }).apply()
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        val etSpeed = findViewById<EditText>(R.id.etGlobalSpeed)
        etSpeed.setText(prefs.getString("global_speed", "1.0"))
        etSpeed.onFocusChangeListener = android.view.View.OnFocusChangeListener { _, _ ->
            prefs.edit().putString("global_speed", etSpeed.text.toString()).apply()
        }

        // ⑦ 朗读行为
        val cbKeepOn = findViewById<CheckBox>(R.id.cbKeepScreenOn)
        cbKeepOn.isChecked = prefs.getBoolean("keep_screen_on", false)
        cbKeepOn.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("keep_screen_on", checked).apply()
            toast(if (checked) "听书时屏幕将保持常亮（回到主界面生效）" else "已关闭屏幕常亮")
        }
    }

    // ---------- ⑤ 音色管理：逐角色试听 + 自定义编号 ----------
    private val voiceSids = mutableMapOf<String, android.widget.EditText>()

    private fun setupVoiceSection() {
        val container = findViewById<android.widget.LinearLayout>(R.id.voiceContainer)
        val overrides = loadOverrides()
        val labels = mapOf(
            "narrator" to "旁白", "elder_male" to "男声·中年", "old_male" to "男声·年长",
            "male2" to "男声·年轻", "child" to "童声", "female" to "女声", "female2" to "女声2",
        )
        val samples = mapOf(
            "narrator" to "苍莽山脉深处，石村静卧在群峰之间。这里是旁白的声音。",
            "elder_male" to "大哥，此事非同小可，还需从长计议。",
            "old_male" to "孩子，在这方天地，唯有力量才是一切的根本。",
            "male2" to "放心，这件事交给我，一定办妥。",
            "child" to "我还要吃烤肉，老爷爷你别抢！",
            "female" to "姐姐，你看那边山上的花，开得多好看。",
            "female2" to "嗯，我也觉得如此，那就这样定下了。",
        )

        for ((role, label) in labels) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val tv = TextView(this).apply { text = label; setPadding(0, 0, 24, 0) }
            val et = EditText(this).apply {
                hint = "sid"
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(((overrides[role] ?: com.ai.audiobook.analyzer.VoiceRegistry.DEFAULT[role]) ?: 85).toString())
                layoutParams = android.widget.LinearLayout.LayoutParams(180, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val btn = Button(this).apply { text = "试听" }
            btn.setOnClickListener {
                val sid = et.text.toString().toIntOrNull()?.coerceIn(0, 102)
                if (sid == null) { toast("请输入 0~102 的音色编号"); return@setOnClickListener }
                previewVoice(sid, samples[role] ?: "你好，这是音色试听。")
            }
            row.addView(tv)
            row.addView(et, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(btn)
            container.addView(row)
            voiceSids[role] = et
        }

        findViewById<Button>(R.id.btnSaveVoices).setOnClickListener {
            val map = mutableMapOf<String, Int>()
            for ((role, et) in voiceSids) {
                et.text.toString().toIntOrNull()?.coerceIn(0, 102)?.let { map[role] = it }
            }
            prefs.edit().putString("voice_overrides",
                com.google.gson.Gson().toJson(map)).apply()
            toast("音色已保存，朗读时生效")
        }
    }

    private fun loadOverrides(): Map<String, Int> = runCatching {
        com.google.gson.Gson().fromJson(
            prefs.getString("voice_overrides", "{}") ?: "{}",
            object : com.google.gson.reflect.TypeToken<Map<String, Int>>() {}.type
        ) as Map<String, Int>
    }.getOrDefault(emptyMap())

    private fun previewVoice(sid: Int, sample: String) {
        val engine = TtsEngine.get(this)
        if (!engine.modelExists) { toast("本地模型未就绪，无法试听"); return }
        toast("正在合成试听…")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val audio = engine.synthesize(sample, sid, 1.0f)
                play(audio.samples)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("试听失败：${e.message}") }
            }
        }
    }

    /** 本地合成试听（AudioTrack 播放） */
    private fun play(samples: FloatArray) {
        val buf = java.nio.ByteBuffer.allocate(samples.size * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (s in samples) buf.putFloat(s)
        buf.flip()
        val track = AudioTrack(AudioManager.STREAM_MUSIC, 24000, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT, samples.size * 4, AudioTrack.MODE_STATIC)
        track.write(buf, samples.size * 4, AudioTrack.WRITE_BLOCKING)
        track.play()
        val ms = (samples.size / 24f)
        Thread.sleep(ms.toLong())
        track.release()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
