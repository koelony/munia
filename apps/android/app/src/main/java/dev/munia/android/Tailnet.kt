package dev.munia.android

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

internal const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

internal fun isTailnetIp(address: String): Boolean {
    val parts = address.split('.').map { it.toIntOrNull() }
    return parts.size == 4 && parts.all { it != null && it in 0..255 } &&
        parts[0] == 100 && parts[1] in 64..127
}

internal enum class TailnetState(val hint: String) {
    ACTIVE("Tailscale on: can reach your Mac away from Wi-Fi."),
    INSTALLED("Tailscale is installed but off. Connect it to the same tailnet as your Mac."),
    ABSENT("Without Tailscale, phone and Mac must be on the same Wi-Fi.");

    companion object {
        fun resolve(installed: Boolean, vpn: Boolean, addresses: List<String>) = when {
            vpn && addresses.any(::isTailnetIp) -> ACTIVE
            installed -> INSTALLED
            else -> ABSENT
        }

        fun detect(context: Context): TailnetState {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = cm.activeNetwork
            val vpn = cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val addresses = cm.getLinkProperties(network)?.linkAddresses.orEmpty()
                .mapNotNull { (it.address as? Inet4Address)?.hostAddress }
            val installed = try {
                context.packageManager.getPackageInfo(TAILSCALE_PACKAGE, PackageManager.PackageInfoFlags.of(0))
                true
            } catch (_: PackageManager.NameNotFoundException) { false }
            return resolve(installed, vpn, addresses)
        }
    }
}

internal val RelayDevice.hasTailnet: Boolean
    get() = (extraLocators + locator).any { isTailnetIp(it.substringBefore(':')) }

internal const val RESCAN_TAILNET = "Re-scan the QR code on your Mac to add Tailscale."
