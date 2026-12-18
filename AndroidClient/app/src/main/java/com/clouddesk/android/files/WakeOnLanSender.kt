package com.clouddesk.android.files

import com.clouddesk.android.core.WakeOnLan
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sends a Wake-on-LAN magic packet (core [WakeOnLan]) as a UDP broadcast on port 9.
 *
 * HONEST LIMIT: this only works when the phone is on the SAME LAN as the PC and the
 * PC's network adapter/BIOS has Wake-on-LAN enabled. Broadcasts do not cross the
 * internet (routers drop them), so waking a PC from mobile data will not work
 * without a VPN or an always-on relay on that network.
 */
object WakeOnLanSender {

    /** Returns the list of broadcast addresses the packet was sent to. Throws on a bad MAC. */
    suspend fun wake(macText: String): List<String> = withContext(Dispatchers.IO) {
        val mac = WakeOnLan.parseMac(macText)
            ?: throw IllegalArgumentException("That MAC address is not valid. It looks like AA:BB:CC:DD:EE:FF.")
        val packet = WakeOnLan.magicPacket(mac)
        val targets = broadcastTargets()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            for (target in targets) {
                val address = InetAddress.getByName(target)
                socket.send(DatagramPacket(packet, packet.size, address, WakeOnLan.DEFAULT_PORT))
            }
        }
        targets
    }

    /** 255.255.255.255 plus the directed broadcast of every up IPv4 interface. */
    private fun broadcastTargets(): List<String> {
        val out = LinkedHashSet<String>()
        out.add("255.255.255.255")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out.toList()
            for (iface in java.util.Collections.list(interfaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val host = addr.address?.hostAddress ?: continue
                    if (!host.contains('.')) continue // IPv4 only
                    val broadcast = addr.broadcast?.hostAddress
                        ?: WakeOnLan.broadcastAddress(host, addr.networkPrefixLength.toInt())
                    if (broadcast != null) out.add(broadcast)
                }
            }
        } catch (e: Exception) {
            // Interface enumeration is best-effort; the global broadcast still went out.
        }
        return out.toList()
    }
}
