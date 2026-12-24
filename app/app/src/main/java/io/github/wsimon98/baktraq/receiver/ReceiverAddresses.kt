package io.github.wsimon98.baktraq.receiver

import java.net.Inet4Address
import java.net.NetworkInterface

/** The addresses to give the gadget: one per local IPv4 address of this phone. */
object ReceiverAddresses {
    fun urls(port: Int): List<String> = ipv4().map { "ws://$it:$port/record/" }

    fun ipv4(): List<String> {
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        return ifaces.filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            // Wi-Fi and the hotspot first: those are the ones the gadget can reach.
            .sortedBy { i -> val n = i.name.lowercase(); if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    }
}
