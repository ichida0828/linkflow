package app.linkflow.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * 従量回線（5G等）検知、Tailscale IP（100.64.0.0/10）抽出、接続経路判定を行うモニター。
 */
class NetworkMonitor(private val context: Context) {

    data class NetworkSnapshot(
        val isMetered: Boolean = false,
        val isWifiConnected: Boolean = false,
        val hasCellular: Boolean = false,
        val tailscaleIp: String? = null,
        val localLanIps: List<String> = emptyList(),
    )

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _snapshot = MutableStateFlow(readCurrentSnapshot())
    val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    private var callback: ConnectivityManager.NetworkCallback? = null
    private var onChangedListener: ((NetworkSnapshot) -> Unit)? = null

    fun start(onChanged: ((NetworkSnapshot) -> Unit)? = null) {
        onChangedListener = onChanged
        refresh()
        if (callback != null) return

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refreshAndNotify()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                refreshAndNotify()
            }

            override fun onLost(network: Network) {
                refreshAndNotify()
            }
        }
        callback = cb
        runCatching {
            connectivityManager.registerDefaultNetworkCallback(cb)
        }
    }

    fun stop() {
        val cb = callback ?: return
        callback = null
        onChangedListener = null
        runCatching {
            connectivityManager.unregisterNetworkCallback(cb)
        }
    }

    fun refresh(): NetworkSnapshot {
        val latest = readCurrentSnapshot()
        _snapshot.value = latest
        return latest
    }

    private fun refreshAndNotify() {
        val previous = _snapshot.value
        val latest = refresh()
        if (latest != previous) {
            onChangedListener?.invoke(latest)
        }
    }

    private fun readCurrentSnapshot(): NetworkSnapshot {
        val activeNetwork = connectivityManager.activeNetwork
        val caps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val hasCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val isMetered = when {
            caps != null -> !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            else -> connectivityManager.isActiveNetworkMetered
        }

        val allAddresses = collectInterfaceAddresses()
        val tailscaleIp = extractTailscaleIp(allAddresses)
        val lanIps = allAddresses
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !isTailscaleAddress(it) && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()

        return NetworkSnapshot(
            isMetered = isMetered,
            isWifiConnected = isWifi,
            hasCellular = hasCellular,
            tailscaleIp = tailscaleIp,
            localLanIps = lanIps,
        )
    }

    private fun collectInterfaceAddresses(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces()
            ?.toList()
            ?.filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            ?.flatMap { iface -> iface.inetAddresses.toList() }
            .orEmpty()
    }.getOrDefault(emptyList())

    companion object {
        /**
         * Tailscale の CGNAT 帯域 100.64.0.0/10（100.64.0.0 〜 100.127.255.255）を抽出する。
         */
        fun extractTailscaleIp(addresses: Iterable<InetAddress>): String? =
            addresses.firstOrNull { isTailscaleAddress(it) }?.hostAddress

        fun isTailscaleAddress(address: InetAddress): Boolean {
            if (address !is Inet4Address) return false
            val b = address.address
            if (b.size != 4) return false
            val first = b[0].toInt() and 0xFF
            val second = b[1].toInt() and 0xFF
            return first == 100 && second in 64..127
        }

        fun isTailscaleIp(host: String?): Boolean {
            val trimmed = host?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            val parts = trimmed.split('.')
            if (parts.size != 4) return false
            val nums = parts.map { it.toIntOrNull() ?: return false }
            if (nums.any { it !in 0..255 }) return false
            return nums[0] == 100 && nums[1] in 64..127
        }

        /**
         * 接続先ホストと現在のネットワーク状態から通信経路を判定する。
         */
        fun resolveTransport(
            connectedHost: String?,
            snapshot: NetworkSnapshot,
        ): Protocol.TransportType {
            if (connectedHost.isNullOrBlank()) return Protocol.TransportType.DISCONNECTED
            if (isTailscaleIp(connectedHost)) return Protocol.TransportType.TAILSCALE
            if (snapshot.isWifiConnected) return Protocol.TransportType.LAN
            return Protocol.TransportType.TETHERING
        }
    }
}
