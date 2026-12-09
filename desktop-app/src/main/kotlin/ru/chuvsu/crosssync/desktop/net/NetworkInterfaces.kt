package ru.chuvsu.crosssync.desktop.net

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class LocalIpv4Address(
    val ip: String,
    val interfaceName: String,
    val displayName: String,
    val isVirtual: Boolean,
)

object NetworkInterfaces {

    private val VIRTUAL_HINTS = listOf(
        "vethernet",
        "hyper-v",
        "wsl",
        "virtualbox",
        "vbox",
        "vmware",
        "vmnet",
        "docker",
        "virbr",
        "veth",
        "br-",
        "npcap",
        "loopback",
        "tailscale",
        "zerotier",
        "wireguard",
        "tap-",
        "tun",
        "radmin",
        "hamachi",
    )

    /**
     * Возвращает список активных локальных не-loopback и не-link-local IPv4-адресов,
     * отсортированный от наиболее вероятного LAN/Wi-Fi адреса к виртуальным интерфейсам.
     */
    fun getLocalIpv4Addresses(): List<LocalIpv4Address> {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()

        val result = mutableListOf<LocalIpv4Address>()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isEligible = runCatching {
                iface.isUp && !iface.isLoopback && !iface.isPointToPoint
            }.getOrDefault(false)
            if (!isEligible) continue

            val name = iface.name.orEmpty()
            val displayName = iface.displayName.orEmpty().ifBlank { name }
            val virtual = isLikelyVirtual(name, displayName)

            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (addr !is Inet4Address) continue
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue

                val ip = addr.hostAddress ?: continue
                result += LocalIpv4Address(
                    ip = ip,
                    interfaceName = name,
                    displayName = displayName,
                    isVirtual = virtual,
                )
            }
        }

        return result
            .distinctBy { it.ip }
            .sortedWith(
                compareBy<LocalIpv4Address>(
                    { it.isVirtual },
                    { !isPrivateLan(it.ip) },
                    { !isWifiOrEthernet(it.interfaceName, it.displayName) },
                    { it.ip },
                ),
            )
    }

    /**
     * Выбирает лучший IPv4-адрес локальной сети для генерации QR-кода.
     */
    fun pickPreferredIpv4(): String? = getLocalIpv4Addresses().firstOrNull()?.ip

    fun getHostDisplayName(): String {
        val fromEnv = System.getenv("COMPUTERNAME")
            ?: System.getenv("HOSTNAME")
        if (!fromEnv.isNullOrBlank()) {
            return fromEnv.trim()
        }
        return runCatching { InetAddress.getLocalHost().hostName }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it != "localhost" }
            ?: "CrossSync PC"
    }

    private fun isLikelyVirtual(name: String, displayName: String): Boolean {
        val combined = "$name $displayName".lowercase()
        return VIRTUAL_HINTS.any { combined.contains(it) }
    }

    private fun isWifiOrEthernet(name: String, displayName: String): Boolean {
        val combined = "$name $displayName".lowercase()
        return combined.contains("wi-fi") ||
                combined.contains("wifi") ||
                combined.contains("wlan") ||
                combined.contains("wireless") ||
                combined.contains("ethernet") ||
                combined.startsWith("eth") ||
                combined.startsWith("enp") ||
                combined.startsWith("wlp")
    }

    private fun isPrivateLan(ip: String): Boolean {
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return when {
            parts[0] == 192 && parts[1] == 168 -> true
            parts[0] == 10 -> true
            parts[0] == 172 && parts[1] in 16..31 -> true
            else -> false
        }
    }
}