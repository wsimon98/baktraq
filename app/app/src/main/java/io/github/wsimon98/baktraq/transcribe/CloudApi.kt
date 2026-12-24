package io.github.wsimon98.baktraq.transcribe

import android.util.Base64
import io.github.wsimon98.baktraq.data.Prefs
import io.github.wsimon98.baktraq.data.Provider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Minimal OpenAI-compatible client (works for OpenRouter, Groq, OpenAI and custom servers). */
object CloudApi {

    private const val STT_PROMPT =
        "Transcribe this audio verbatim. Output only the spoken words with normal punctuation. " +
            "No commentary, no labels, no quotes. If there is no intelligible speech, output nothing."

    fun transcribe(p: Prefs, wav: ByteArray): String {
        require(p.allowsApi()) { "API processing disabled or key missing" }
        return if (p.provider.sttViaChat) {
            val content = JSONArray()
                .put(JSONObject().put("type", "text").put("text", STT_PROMPT))
                .put(JSONObject().put("type", "input_audio").put("input_audio",
                    JSONObject().put("data", Base64.encodeToString(wav, Base64.NO_WRAP)).put("format", "wav")))
            val body = JSONObject()
                .put("model", p.sttModel)
                .put("temperature", 0)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
            chatContent(post(p, "/chat/completions", "application/json", body.toString().toByteArray()))
        } else {
            val boundary = "----baktraq${System.nanoTime()}"
            val bos = ByteArrayOutputStream()
            fun field(name: String, value: String) {
                bos.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            field("model", p.sttModel)
            field("response_format", "json")
            bos.write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n").toByteArray())
            bos.write(wav)
            bos.write("\r\n--$boundary--\r\n".toByteArray())
            val res = post(p, "/audio/transcriptions", "multipart/form-data; boundary=$boundary", bos.toByteArray())
            JSONObject(res).optString("text").trim()
        }
    }

    fun chat(p: Prefs, system: String, user: String): String {
        require(p.allowsApi()) { "API processing disabled or key missing" }
        val body = JSONObject()
            .put("model", p.chatModel)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        return chatContent(post(p, "/chat/completions", "application/json", body.toString().toByteArray()))
    }

    private fun chatContent(res: String): String {
        val msg = JSONObject(res).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val c = msg.opt("content")
        return when (c) {
            is String -> c
            is JSONArray -> (0 until c.length()).joinToString("") { c.getJSONObject(it).optString("text") }
            else -> ""
        }.trim()
    }

    private fun post(p: Prefs, path: String, type: String, body: ByteArray): String {
        val base = if (path == "/chat/completions" && p.provider == Provider.CUSTOM && p.summaryBaseUrl.isNotBlank()) p.summaryBaseUrl.trimEnd('/') else p.baseUrl()
        require(base.startsWith("http")) { "Set a base URL for the custom provider" }
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15_000
            c.readTimeout = 120_000
            c.doOutput = true
            if (p.apiKey.isNotBlank()) c.setRequestProperty("Authorization", "Bearer ${p.apiKey}")
            c.setRequestProperty("Content-Type", type)
            c.setRequestProperty("X-Title", "baktraq")
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                val err = runCatching { JSONObject(text).getJSONObject("error").optString("message") }.getOrNull()
                throw IOException("HTTP $code: ${err ?: text.take(200)}")
            }
            return text
        } finally {
            c.disconnect()
        }
    }
}
