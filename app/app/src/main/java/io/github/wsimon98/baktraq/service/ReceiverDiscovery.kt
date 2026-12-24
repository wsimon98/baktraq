package io.github.wsimon98.baktraq.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper

/** Announces the open receiver port. All registration state is handled on the main thread. */
internal class ReceiverDiscovery(private val context: Context, private val failed: (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var registration: NsdManager.RegistrationListener? = null
    private var multicast: WifiManager.MulticastLock? = null

    fun start(name: String, receiverPort: Int) {
        stop()
        val callback = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                main.post {
                    if (registration === this) failed(false) else unregister(this)
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                main.post { registrationFailed(this) }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        registration = callback
        runCatching {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            multicast = wifi.createMulticastLock("baktraq:discovery").apply { setReferenceCounted(false) }
            multicast?.acquire()
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = "_baktraq._tcp"
                port = receiverPort
                setAttribute("v", "2")
            }
            context.getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, callback)
        }.onFailure { registrationFailed(callback) }
    }

    fun stop() {
        val old = registration
        registration = null
        if (old != null) unregister(old)
        releaseMulticast()
    }

    private fun registrationFailed(callback: NsdManager.RegistrationListener) {
        if (registration !== callback) return
        stop()
        failed(true)
    }

    private fun unregister(callback: NsdManager.RegistrationListener) {
        runCatching { context.getSystemService(NsdManager::class.java).unregisterService(callback) }
    }

    private fun releaseMulticast() {
        multicast?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicast = null
    }
}
