package com.LiveTalk.livetalk

import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class SpeechTranslationResult(
    val original: String,
    val translated: String
)

object GeminiTranslator {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var endpointIndex = 0

    private val endpoints = listOf(
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-lite-latest:generateContent",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent",
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent"
    )

    fun transcribeAndTranslate(
        wavBytes: ByteArray,
        sourceLang: String,
        targetLang: String,
        onResult: (SpeechTranslationResult?) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        val apiKey = BuildConfig.GEMINI_API_KEY.trim()
        if (apiKey.isEmpty()) {
            mainHandler.post {
                onError("GEMINI_API_KEY is missing")
                onResult(null)
            }
            return
        }

        executor.execute {
            val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
            val prompt = buildString {
                append("Listen to this short speech clip in $sourceLang. ")
                if (sourceLang.equals(targetLang, ignoreCase = true)) {
                    append("Transcribe accurately in $sourceLang and put the same text in both fields. ")
                } else {
                    append("Transcribe accurately in $sourceLang and translate naturally into $targetLang. ")
                }
                append("Return ONLY valid JSON: {\"original\":\"...\",\"translated\":\"...\"}. ")
                append("If there is only silence, breathing, or background noise, return {\"original\":\"\",\"translated\":\"\"}.")
            }

            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject().apply {
                                            put(
                                                "inlineData",
                                                JSONObject().apply {
                                                    put("mimeType", "audio/wav")
                                                    put("data", base64Audio)
                                                }
                                            )
                                        }
                                    )
                                    .put(
                                        JSONObject().apply {
                                            put("text", prompt)
                                        }
                                    )
                            )
                        }
                    )
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", 0.1)
                        put("responseMimeType", "application/json")
                    }
                )
            }.toString()

            var lastError = ""
            val startIdx = endpointIndex
            for (offset in endpoints.indices) {
                val idx = (startIdx + offset) % endpoints.size
                val url = endpoints[idx]
                val result = postJson(url, apiKey, payload)
                if (result.first in 200..299) {
                    endpointIndex = idx
                    val parsed = parseResponse(result.second)
                    mainHandler.post { onResult(parsed) }
                    return@execute
                } else {
                    lastError = "HTTP ${result.first}: ${extractErrorMessage(result.second)}"
                    // Retry next model/endpoint on auth, unavailable model, rate limit, or overload
                    if (result.first !in listOf(0, 400, 401, 403, 404, 429, 500, 503)) {
                        break
                    }
                }
            }

            mainHandler.post {
                onError(lastError.ifBlank { "Translation request failed" })
                onResult(null)
            }
        }
    }

    private fun postJson(urlStr: String, apiKey: String, body: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to text
        } catch (e: Exception) {
            0 to (e.message ?: "Network error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseResponse(jsonText: String): SpeechTranslationResult? {
        return try {
            val root = JSONObject(jsonText)
            val text = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                .orEmpty()
                .trim()
            if (text.isEmpty()) return null

            val clean = text
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val obj = JSONObject(clean)
            val original = obj.optString("original").trim()
            val translated = obj.optString("translated").trim()
            val timestampOnly = Regex("^\\d{1,2}:\\d{2}$").matches(original)
            if ((original.isEmpty() && translated.isEmpty()) || timestampOnly) null
            else SpeechTranslationResult(
                original = original.ifEmpty { translated },
                translated = translated.ifEmpty { original }
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun extractErrorMessage(jsonText: String): String {
        return try {
            JSONObject(jsonText).optJSONObject("error")?.optString("message") ?: jsonText.take(120)
        } catch (_: Exception) {
            jsonText.take(120)
        }
    }
}
