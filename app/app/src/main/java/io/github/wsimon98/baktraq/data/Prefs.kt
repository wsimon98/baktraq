package io.github.wsimon98.baktraq.data

import android.content.Context
import android.content.SharedPreferences

enum class Engine { OFF, DEVICE, CLOUD }

enum class Provider(
    val label: String,
    val baseUrl: String,
    val defaultSttModel: String,
    val defaultChatModel: String,
) {
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash", "google/gemini-2.5-flash"),
    GROQ("Groq", "https://api.groq.com/openai/v1", "whisper-large-v3-turbo", "llama-3.3-70b-versatile"),
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini-transcribe", "gpt-4o-mini"),
    CUSTOM("Custom (OpenAI-compatible)", "", "whisper-1", "gpt-4o-mini");

    /** OpenRouter has no /audio/transcriptions endpoint: audio goes to a chat model as input_audio. */
    val sttViaChat: Boolean get() = this == OPENROUTER
}

/** Loop lengths in minutes. 0 = infinite (record until stopped). */
val LOOP_CHOICES = listOf(1, 3, 5, 10, 30, 60, 0)

fun loopLabel(min: Int) = if (min == 0) "∞" else "${min}m"

/** A pasted link like https://host/page#KEY becomes KEY. */
fun cleanKey(s: String): String = (if ('#' in s) s.substringAfterLast('#') else s).trim()

class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("baktraq", Context.MODE_PRIVATE)

    var loopMinutes: Int
        get() = sp.getInt("loop", 5)
        set(v) = sp.edit().putInt("loop", v).apply()

    var engine: Engine
        get() = runCatching { Engine.valueOf(sp.getString("engine", Engine.OFF.name)!!) }.getOrDefault(Engine.OFF)
        set(v) = sp.edit().putString("engine", v.name).apply()

    var provider: Provider
        get() = runCatching { Provider.valueOf(sp.getString("provider", Provider.OPENROUTER.name)!!) }.getOrDefault(Provider.OPENROUTER)
        set(v) = sp.edit().putString("provider", v.name).apply()

    var apiKey: String
        get() = sp.getString("key_${provider.name}", "") ?: ""
        set(v) = sp.edit().putString("key_${provider.name}", v.trim()).apply()

    var localOnly: Boolean
        get() = sp.getBoolean("local_only", true)
        set(v) = sp.edit().putBoolean("local_only", v).apply()

    var summaryBaseUrl: String
        get() = sp.getString("summary_base", "") ?: ""
        set(v) = sp.edit().putString("summary_base", v.trim()).apply()

    var autoProcess: Boolean
        get() = sp.getBoolean("auto_process", false)
        set(v) = sp.edit().putBoolean("auto_process", v).apply()

    fun allowsApi(): Boolean = !localOnly && (provider == Provider.CUSTOM || apiKey.isNotBlank())

    var customBaseUrl: String
        get() = sp.getString("custom_base", "") ?: ""
        set(v) = sp.edit().putString("custom_base", v.trim()).apply()

    var sttModel: String
        get() = sp.getString("stt_${provider.name}", null) ?: provider.defaultSttModel
        set(v) = sp.edit().putString("stt_${provider.name}", v.trim()).apply()

    var chatModel: String
        get() = sp.getString("chat_${provider.name}", null) ?: provider.defaultChatModel
        set(v) = sp.edit().putString("chat_${provider.name}", v.trim()).apply()

    /** Seconds of audio per cloud upload while recording live. */
    var chunkSeconds: Int
        get() = sp.getInt("chunk", 15)
        set(v) = sp.edit().putInt("chunk", v).apply()

    /** 0 = keep forever. */
    var autoDeleteDays: Int
        get() = sp.getInt("autodel", 0)
        set(v) = sp.edit().putInt("autodel", v).apply()

    var keepScreenOn: Boolean
        get() = sp.getBoolean("screen_on", false)
        set(v) = sp.edit().putBoolean("screen_on", v).apply()

    fun baseUrl(): String =
        (if (provider == Provider.CUSTOM) customBaseUrl else provider.baseUrl).trimEnd('/')

    // ---- Your server (the user's own baktraq server; independent of "Device only", all off by default)

    var serverHome: String
        get() = sp.getString("server_home", "") ?: ""
        set(v) = sp.edit().putString("server_home", v.trim()).apply()

    var serverAway: String
        get() = sp.getString("server_away", "") ?: ""
        set(v) = sp.edit().putString("server_away", v.trim()).apply()

    /** Accepts a pasted link: whatever follows the last '#' is the key. */
    var serverKey: String
        get() = sp.getString("server_key", "") ?: ""
        set(v) = sp.edit().putString("server_key", cleanKey(v)).apply()

    fun hasServerAddress(): Boolean = serverHome.isNotBlank() || serverAway.isNotBlank()

    var serverSend: Boolean
        get() = sp.getBoolean("server_send", false)
        set(v) = sp.edit().putBoolean("server_send", v).apply()

    var serverAuto: Boolean
        get() = sp.getBoolean("server_auto", false)
        set(v) = sp.edit().putBoolean("server_auto", v).apply()

    var serverWifiOnly: Boolean
        get() = sp.getBoolean("server_wifi", true)
        set(v) = sp.edit().putBoolean("server_wifi", v).apply()

    // ---- Receive on this phone (the gadget sends straight to the phone; off by default)

    var consentShown: Boolean
        get() = sp.getBoolean("consent_shown", false)
        set(v) = sp.edit().putBoolean("consent_shown", v).apply()

    var loopWindowMinutes: Int
        get() = sp.getInt("loop_window", 240)
        set(v) = sp.edit().putInt("loop_window", v).apply()

    var keepMinutes: Int
        get() = sp.getInt("loop_keep", 5)
        set(v) = sp.edit().putInt("loop_keep", v).apply()

    var gadgetSounds: String
        get() = sp.getString("gadget_sounds", "low") ?: "low"
        set(v) = sp.edit().putString("gadget_sounds", v).apply()

    var receiverOn: Boolean
        get() = sp.getBoolean("rx_on", false)
        set(v) = sp.edit().putBoolean("rx_on", v).apply()

    var receiverPort: Int
        get() = sp.getInt("rx_port", 8750)
        set(v) = sp.edit().putInt("rx_port", v).apply()

    val receiverServiceName: String
        get() = sp.getString("rx_service_name", null) ?: run {
            val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
            val name = "baktraq-" + (1..4).map { chars.random() }.joinToString("")
            sp.edit().putString("rx_service_name", name).apply()
            name
        }

    /** The key the gadget must send. Made on first use. */
    val receiverKey: String
        get() = sp.getString("rx_key", null)?.takeIf { it.isNotBlank() } ?: newReceiverKey()

    /** 32 url-safe characters from [java.security.SecureRandom]. The old key stops working. */
    fun newReceiverKey(): String {
        val b = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
        val k = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        sp.edit().putString("rx_key", k).commit()
        return k
    }

    /** Who turns gadget recordings on your server into text, as last seen: "phone", "server" or "" (unknown). */
    var gadgetTranscriber: String
        get() = sp.getString("gadget_transcriber", "") ?: ""
        set(v) = sp.edit().putString("gadget_transcriber", v).apply()

    /** Whether the app has asked Android for this permission before (to tell "refused twice" from "never asked"). */
    fun wasAsked(key: String): Boolean = sp.getBoolean("asked_$key", false)
    fun markAsked(key: String) = sp.edit().putBoolean("asked_$key", true).apply()

    fun widgetLoop(id: Int): Int = sp.getInt("widget_$id", 5)
    fun setWidgetLoop(id: Int, min: Int) = sp.edit().putInt("widget_$id", min).apply()
    fun removeWidget(id: Int) = sp.edit().remove("widget_$id").apply()
}
