package com.ai.audiobook.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.ai.audiobook.analyzer.Segment
import com.ai.audiobook.analyzer.VoiceRegistry
import com.ai.audiobook.tts.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * 合成播放前台服务：
 * 逐段合成 → AudioTrack 边合成边播（不等整章合成完），支持暂停/继续/停止。
 */
class SynthesisService : LifecycleService() {

    inner class Binder1 : Binder() { val service = this@SynthesisService }

    private val engine by lazy { TtsEngine.get(this) }
    private var track: AudioTrack? = null
    @Volatile var isPlaying = false; private set
    var progress = 0; private set          // 当前段索引
    var total = 0; private set

    override fun onBind(intent: Intent) = super.onBind(intent) as? Binder1 ?: Binder1()

    fun startPlay(segments: List<Segment>) {
        if (segments.isEmpty()) { notifyState("没有可朗读的内容"); return }
        if (!engine.init()) { notifyState("模型未就绪，请先下载"); return }
        VoiceRegistry.assign(segments)
        total = segments.size; progress = 0; isPlaying = true
        startForeground(1, buildNotification("准备播放…"))
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                consume(segments)
            } catch (e: Exception) {
                updateNotification("播放出错：${e.message?.take(40)}")
            } finally {
                stopPlayback()
            }
        }
    }

    private suspend fun consume(segments: List<Segment>) {
        for ((i, seg) in segments.withIndex()) {
            if (!isPlaying) break
            if (seg.text.isBlank()) continue
            progress = i + 1
            updateNotification("[$progress/$total] ${seg.speaker}: ${seg.text.take(18)}…")
            // 流式合成：生成一小块就写一块（首音延迟约1秒，内存占用恒定）
            var streamed = false
            try {
                streamed = engine.synthesizeStreaming(
                    seg.text, seg.sid, seg.speed,
                    onChunk = { chunk -> playPcm(chunk, 24000) },
                    shouldContinue = { isPlaying },
                )
            } catch (e: Exception) { streamed = false }
            // 流式不可用时回落阻塞式
            if (!streamed) {
                val audio = runCatching { engine.synthesize(seg.text, seg.sid, seg.speed) }
                    .getOrNull() ?: continue
                playPcm(audio.samples, audio.sampleRate)
            }
            // 段间停顿
            kotlinx.coroutines.delay(300)
        }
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
        while (pos < samples.size && isPlaying) {
            val n = min(bufSize, samples.size - pos)
            track!!.write(samples, pos, n, AudioTrack.WRITE_BLOCKING)
            pos += n
        }
    }

    fun pausePlayback() { isPlaying = false }
    fun resume(segments: List<Segment>) { startPlay(segments.drop((progress).coerceAtMost(total))) }
    fun stopPlayback() {
        isPlaying = false
        track?.release(); track = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notifyState(msg: String) { updateNotification(msg) }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("tts", "听书播放", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(this, "tts")
            .setContentTitle("AI 听书").setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true).build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(1, buildNotification(text))
    }

    override fun onDestroy() { track?.release(); super.onDestroy() }
}
