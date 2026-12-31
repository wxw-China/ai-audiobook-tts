package com.ai.audiobook.ai

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

/**
 * 第三方 TTS API 客户端（OpenAI /v1/audio/speech 兼容协议）。
 * 兼容：OpenAI TTS、SiliconFlow、GPT-SoVITS 自建网关、CosyVoice 网关等。
 * 返回 WAV 16bit 音频并解码为 PCM 浮点采样。
 */
class CloudTtsClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    fun synthesize(
        baseUrl: String, apiKey: String, model: String, voice: String,
        text: String, speed: Float, targetRate: Int = 24000,
    ): FloatArray {
        val body = """
            {"model":"$model","input":${json(text)},"voice":"$voice",
             "response_format":"wav","speed":$speed}
        """.trimIndent()
        val req = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/audio/speech")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "TTS HTTP ${resp.code}" }
            val bytes = resp.body!!.bytes()
            val (samples, rate) = decodeWav(bytes)
            return if (rate == targetRate) samples else resample(samples, rate, targetRate)
        }
    }

    /** 极简 WAV 解码（16bit PCM） */
    private fun decodeWav(bytes: ByteArray): Pair<FloatArray, Int> {
        var pos = 12
        var channels = 1; var rate = 24000; var bits = 16
        var dataOff = -1; var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readInt(bytes, pos + 4)
            when (id) {
                "fmt " -> {
                    channels = readShort(bytes, pos + 10)
                    rate = readInt(bytes, pos + 12)
                    bits = readShort(bytes, pos + 22)
                }
                "data" -> { dataOff = pos + 8; dataLen = size; break }
            }
            pos += 8 + size + (size % 2)
        }
        check(dataOff > 0) { "WAV 无 data 块" }
        val bytesPerSample = bits / 8
        val n = dataLen / bytesPerSample / channels
        val out = FloatArray(n)
        for (i in 0 until n) {
            val off = dataOff + i * bytesPerSample * channels
            val v = (bytes[off].toInt() and 0xFF) or (bytes[off + 1].toInt() shl 8)
            out[i] = v.toShort().toFloat() / 32767f
        }
        return out to rate
    }

    /** 线性重采样到目标采样率 */
    private fun resample(input: FloatArray, from: Int, to: Int): FloatArray {
        if (from <= 0 || input.isEmpty()) return input
        val ratio = from.toDouble() / to
        val n = (input.size / ratio).toInt()
        val out = FloatArray(n)
        for (i in out.indices) {
            val p = i * ratio
            val i0 = p.toInt().coerceAtMost(input.size - 1)
            val i1 = (i0 + 1).coerceAtMost(input.size - 1)
            out[i] = (input[i0] * (1 - (p - i0)) + input[i1] * (p - i0)).toFloat()
        }
        return out
    }

    private fun json(s: String) =
        com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(s)

    private fun readInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun readShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
}
