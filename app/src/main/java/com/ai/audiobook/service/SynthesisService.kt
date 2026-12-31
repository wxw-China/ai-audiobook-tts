package com.ai.audiobook.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.ai.audiobook.R
import com.ai.audiobook.analyzer.Segment
import com.ai.audiobook.analyzer.VoiceRegistry
import com.ai.audiobook.tts.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * 合成播放前台服务：
 * 逐段合成 → AudioTrack 边合成边播（不等整章合成完），支持 暂停/继续/停止、
 * 睡眠定时、音频焦点（被音乐/来电抢占时自动暂停）、通知栏媒体控制、
 * 章节播完回调（用于自动连播下一章）。
 */
class SynthesisService : LifecycleService() {

    inner class Binder1 : Binder() { val service = this@SynthesisService }

    /** 主界面实现：本章自然播完时回调（用于"自动连播下一章"） */
    interface Listener { fun onChapterFinished() }
    var listener: Listener? = null

    companion object {
        const val ACTION_PAUSE = "com.ai.audiobook.PAUSE"
        const val ACTION_RESUME = "com.ai.audiobook.RESUME"
        const val ACTION_STOP = "com.ai.audiobook.STOP"
        private const val CHANNEL = "tts"
        private const val NOTIF_ID = 1
        const val SAMPLE_RATE = 24000
    }

    private val engine by lazy { TtsEngine.get(this) }
    private val prefs by lazy { getSharedPreferences("ai_tts", MODE_PRIVATE) }
    private var track: AudioTrack? = null
    private var playJob: Job? = null
    private var segments: List<Segment> = emptyList()

    @Volatile var isPlaying = false; private set
    @Volatile var isPaused = false; private set
    var progress = 0; private set          // 当前段索引（1 起）
    var total = 0; private set

    /** 睡眠定时截止时间戳（0=未启用）；到点自动暂停 */
    @Volatile var sleepDeadline = 0L; private set

    // ---------- 音频焦点 ----------
    private var focusRequested = false
    private var resumeOnFocus = false      // 被短暂抢占时暂停，抢回后自动续播
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (isPlaying) { resumeOnFocus = true; pause() }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeOnFocus && isPaused) { resumeOnFocus = false; resume() }
            }
        }
    }

    private fun requestFocus(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val ok = if (Build.VERSION.SDK_INT >= 26) {
            am.requestAudioFocus(
                AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener(focusListener).build()
            )
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        focusRequested = ok == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return focusRequested
    }

    private fun abandonFocus() {
        if (!focusRequested) return
        runCatching {
            val am = getSystemService(AudioManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                am.abandonAudioFocusRequest(
                    AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setOnAudioFocusChangeListener(focusListener).build())
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        }
        focusRequested = false
    }

    override fun onBind(intent: Intent) = super.onBind(intent) as? Binder1 ?: Binder1()

    /** 通知栏媒体控制按钮 */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_STOP -> stopPlayback()
        }
        return START_NOT_STICKY
    }

    // ---------- 睡眠定时 ----------
    /** 设定 N 分钟后自动暂停；minutes<=0 取消定时。返回实际截止时间戳 */
    fun setSleepTimer(minutes: Int): Long {
        sleepDeadline = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0L
        if (minutes > 0) updateNotification(stateText("定时 ${minutes} 分钟"))
        return sleepDeadline
    }
    fun sleepRemainingMin(): Int =
        if (sleepDeadline == 0L) 0
        else (((sleepDeadline - System.currentTimeMillis()) / 60_000L).toInt() + 1).coerceAtLeast(0)

    private fun sleepReached(): Boolean =
        sleepDeadline != 0L && System.currentTimeMillis() >= sleepDeadline

    // ---------- 播放控制 ----------
    fun startPlay(segments: List<Segment>) {
        if (segments.isEmpty()) { updateNotification(stateText("没有可朗读的内容")); return }
        if (!engine.init()) { updateNotification(stateText("模型未就绪，请先下载")); return }
        playJob?.cancel()
        this.segments = segments
        VoiceRegistry.assign(segments)
        total = segments.size; progress = 0
        isPlaying = true; isPaused = false
        requestFocus()
        startForeground(NOTIF_ID, buildNotification(stateText("准备播放…")))
        playJob = lifecycleScope.launch(Dispatchers.Default) {
            try {
                val finished = consume(segments)
                if (finished) listener?.onChapterFinished()
            } catch (t: Throwable) {
                if (t !is kotlinx.coroutines.CancellationException)
                    updateNotification(stateText("播放出错：${t.message?.take(40) ?: "未知"}"))
            } finally {
                // 章节自然播完：保留通知等主界面切下一章；其余情况回收资源
                if (!finishedNormally()) shutdownAudio()
                else updateNotification(stateText("本章播完"))
            }
        }
    }

    /** 本章是否自然播完（未被暂停/停止/打断） */
    private fun finishedNormally(): Boolean = !isPaused && !sleepReached() && segments.isNotEmpty()

    fun pause() {
        if (!isPlaying && !isPaused) return
        isPlaying = false; isPaused = true
        updateNotification(stateText("已暂停"))
    }

    /** 从当前段继续（保留剩余段落，无需重新分析文本） */
    fun resume() {
        if (segments.isEmpty()) return
        if (isPlaying) return
        isPaused = false
        resumeOnFocus = false
        if (sleepReached()) sleepDeadline = 0L   // 手动继续视为取消定时
        isPlaying = true
        val rest = segments.drop((progress - 1).coerceAtLeast(0).coerceAtMost(segments.size))
        playJob?.cancel()
        playJob = lifecycleScope.launch(Dispatchers.Default) {
            try {
                val finished = consume(rest)
                if (finished) listener?.onChapterFinished()
            } catch (t: Throwable) {
                if (t !is kotlinx.coroutines.CancellationException)
                    updateNotification(stateText("播放出错：${t.message?.take(40) ?: "未知"}"))
            } finally {
                if (!finishedNormally()) shutdownAudio()
                else updateNotification(stateText("本章播完"))
            }
        }
    }

    fun stopPlayback() {
        isPlaying = false; isPaused = false
        segments = emptyList()
        playJob?.cancel(); playJob = null
        shutdownAudio()
    }

    /** 暂停期间挂起等待；停止时退出 */
    private suspend fun awaitResume() {
        while (!isPlaying && isPaused) delay(150)
    }

    /** 逐段播放；返回是否自然播完全部段落（未暂停/停止/定时到点） */
    private suspend fun consume(list: List<Segment>): Boolean {
        val globalSpeed = prefs.getString("global_speed", "1.0")?.toFloatOrNull()
            ?.coerceIn(0.5f, 2f) ?: 1f
        for ((i, seg) in list.withIndex()) {
            awaitResume()
            if (!isPlaying) return false        // 被停止/打断
            if (sleepReached()) { pause(); updateNotification(stateText("定时已到，已暂停")); return false }
            if (seg.text.isBlank()) continue
            progress = total - list.size + i + 1
            updateNotification(stateText("[$progress/$total] ${seg.speaker}: ${seg.text.take(18)}…"))
            val ok = playSegment(seg, seg.speed * globalSpeed)
            if (!ok) return false               // 暂停/停止中断：resume 会从当前段重播
            delay(300)                          // 段间停顿
        }
        return !isPaused && !sleepReached()
    }

    private suspend fun playSegment(seg: Segment, speed: Float): Boolean {
        // 流式合成：生成一小块就写一块（首音延迟约1秒，内存占用恒定）
        try {
            val streamed = engine.synthesizeStreaming(
                seg.text, seg.sid, speed,
                onChunk = { chunk -> playPcm(chunk, SAMPLE_RATE) },
                shouldContinue = { isPlaying && !sleepReached() },
            )
            if (streamed && isPlaying && !sleepReached()) return true
            if (!isPlaying || sleepReached()) return false
        } catch (e: Exception) { /* 流式不可用回落阻塞式 */ }
        val audio = runCatching { engine.synthesize(seg.text, seg.sid, speed) }.getOrNull()
            ?: return true     // 单段合成失败：跳过该段继续
        playPcm(audio.samples, audio.sampleRate)
        return isPlaying && !sleepReached()
    }

    private fun playPcm(samples: FloatArray, sampleRate: Int) {
        val bufSize = maxOf(8192, min(samples.size, 1 shl 16))
        if (track == null || track!!.sampleRate != sampleRate) {
            track?.release()
            track = AudioTrack(
                AudioManager.STREAM_MUSIC, sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT, bufSize * 4, AudioTrack.MODE_STREAM,
            )
            track!!.play()
        }
        var pos = 0
        while (pos < samples.size && isPlaying && !sleepReached()) {
            val n = min(bufSize, samples.size - pos)
            track!!.write(samples, pos, n, AudioTrack.WRITE_BLOCKING)
            pos += n
        }
    }

    private fun shutdownAudio() {
        track?.release(); track = null
        abandonFocus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        stopSelf()
    }

    private fun stateText(s: String): String =
        if (sleepDeadline != 0L) "$s（定时剩 ${sleepRemainingMin()} 分钟）" else s

    // ---------- 通知 ----------
    private fun pending(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, SynthesisService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "听书播放", NotificationManager.IMPORTANCE_LOW)
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("AI 听书")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (isPlaying) b.addAction(0, "暂停", pending(ACTION_PAUSE, 1))
        else b.addAction(0, "继续", pending(ACTION_RESUME, 2))
        b.addAction(0, "停止", pending(ACTION_STOP, 3))
        return b.build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        playJob?.cancel()
        track?.release()
        super.onDestroy()
    }
}
