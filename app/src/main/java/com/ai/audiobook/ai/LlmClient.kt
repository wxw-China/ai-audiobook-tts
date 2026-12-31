package com.ai.audiobook.ai

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * LLM 客户端（OpenAI 兼容协议）。
 * 支持云端 API（GLM/DeepSeek/OpenAI 等）与本地服务（Ollama 的 /v1/chat/completions）。
 * 用途：角色识别 + 情感标注（"接入 AI"的核心点）。
 */
class LlmClient(
    private var baseUrl: String = "https://api.deepseek.com/v1", // 可换任意 OpenAI 兼容地址
    private var apiKey: String = "",
    private var model: String = "deepseek-chat",
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    fun configure(baseUrl: String, apiKey: String, model: String) {
        this.baseUrl = baseUrl.trimEnd('/')
        this.apiKey = apiKey
        this.model = model
    }

    /** 发送 prompt，返回模型文本输出（自动剥离 ```json 围栏） */
    fun chat(prompt: String): String {
        val body = """
            {"model":"$model","temperature":0.3,
             "messages":[{"role":"system","content":"你是有声书导播，只输出 JSON。"},
                         {"role":"user","content":${jsonStr(prompt)}}]}
        """.trimIndent()
        val req = Request.Builder()
            .url("$baseUrl/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "LLM HTTP ${resp.code}" }
            val obj = com.google.gson.JsonParser
                .parseString(resp.body!!.string()).asJsonObject
            val content = obj.getAsJsonArray("choices")[0]
                .asJsonObject.getAsJsonObject("message")
                .get("content").asString
            return content
                .replace(Regex("```(json)?"), "")
                .trim()
                .let { extractJsonArray(it) ?: it }
        }
    }

    private fun extractJsonArray(s: String): String? =
        Regex("\\[.*\\]", RegexOption.DOT_MATCHES_ALL).find(s)?.value

    private fun jsonStr(s: String): String =
        com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(s)
}
