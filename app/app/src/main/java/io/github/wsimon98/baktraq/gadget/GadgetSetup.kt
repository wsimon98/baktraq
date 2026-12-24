package io.github.wsimon98.baktraq.gadget

import android.net.Network
import io.github.wsimon98.baktraq.net.Body
import io.github.wsimon98.baktraq.net.Http
import io.github.wsimon98.baktraq.net.str
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

class GadgetException(msg: String) : IOException(msg)

data class ReceiverConfig(val address: String, val keySet: Boolean)

data class AccessPoint(val ssid: String, val rssi: Int, val authmode: Int)

/** The gadget's own set-up hotspot at 192.168.4.1 (not a server). All calls go over [Network]. */
object GadgetSetup {
    /** The set-up hotspot's name starts with this. */
    const val HOTSPOT_PREFIX = "baktraq-"
    private const val BASE = "http://192.168.4.1"

    private fun get(n: Network, path: String) = Http.call(BASE + path, network = n, connectMs = 5_000, readMs = 15_000)

    fun scan(n: Network): List<AccessPoint> {
        val o = get(n, "/scan").json() ?: throw GadgetException("No scan answer from the gadget")
        val aps = o.optJSONArray("aps") ?: JSONArray()
        return (0 until aps.length()).map { aps.getJSONObject(it) }
            .map { AccessPoint(it.str("ssid"), it.optInt("rssi", -100), it.optInt("authmode")) }
            .filter { it.ssid.isNotBlank() }
            .groupBy { it.ssid }.map { (_, v) -> v.maxBy { it.rssi } }
            .sortedByDescending { it.rssi }
    }

    fun saved(n: Network): List<String> = runCatching {
        val a = JSONArray(get(n, "/saved/list").body)
        (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    /** Returns null on success, else the gadget's error. Takes up to ~15 s. */
    fun submit(n: Network, ssid: String, password: String): String? {
        val r = Http.call("$BASE/submit", "POST", body = Body.json(JSONObject().put("ssid", ssid).put("password", password)),
            network = n, connectMs = 5_000, readMs = 40_000)
        val o = r.json() ?: return "No answer from the gadget (HTTP ${r.code})"
        return if (o.optBoolean("success")) null else o.str("error").ifBlank { "The gadget could not join that network" }
    }

    fun config(n: Network): ReceiverConfig {
        val r = get(n, "/advanced/config")
        val o = r.json()
        if (!r.ok || o == null) throw GadgetException("Could not read the gadget's receiver settings")
        val address = o.opt("rec_url") as? String
        val keySet = o.opt("rec_key_set") as? Boolean
        if (address == null || keySet == null) throw GadgetException("The gadget did not send its receiver settings")
        return ReceiverConfig(address, keySet)
    }

    /** Stores receiver settings. Returns null on success, or a short error. */
    fun setReceiver(n: Network, address: String? = null, key: String? = null): String? {
        val body = JSONObject()
        address?.let { body.put("rec_url", it) }
        key?.let { body.put("rec_key", it) }
        val r = Http.call("$BASE/advanced/submit", "POST", body = Body.json(body),
            network = n, connectMs = 5_000, readMs = 15_000)
        return if (r.ok && r.json()?.optBoolean("success") == true) null
            else "Could not save the receiver on the gadget (HTTP ${r.code})."
    }

    fun exit(n: Network): Boolean = runCatching {
        Http.call("$BASE/exit", "POST", body = Body.json(JSONObject()), network = n, connectMs = 5_000, readMs = 10_000)
            .json()?.optBoolean("success") == true
    }.getOrDefault(false)
}
