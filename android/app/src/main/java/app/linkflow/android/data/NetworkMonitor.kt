package app.linkflow.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 従量回線（5G等）検知、ローカル LAN IP 抽出、接続経路判定を行うモニター。
 */
class NetworkMonitor(private val context: Context) {

    data class NetworkSnapshot(
        val isMetered: Boolean = false,
        val isWifiConnected: Boolean = false,
        val hasCellular: Boolean = false,
        val localLanIps: List<String> = emptyList(),
        val hasLocalDirectInterface: Boolean = false,
        /** Wi-Fi・テザリングなど、モバイル回線以外の IPv4。中継・P2P の間に PC へ伝える（学内 LAN などのグローバル IP も含む） */
        val directIps: List<String> = emptyList(),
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

            // 同じ Wi-Fi のまま IP だけが変わったときも気づけるようにする
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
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

        val interfaceSnapshot = collectInterfaceSnapshot()

        return NetworkSnapshot(
            isMetered = isMetered,
            isWifiConnected = isWifi,
            hasCellular = hasCellular,
            localLanIps = interfaceSnapshot.lanIps,
            hasLocalDirectInterface = isWifi || interfaceSnapshot.hasNonCellularSiteLocal,
            directIps = interfaceSnapshot.directIps,
        )
    }

    private data class InterfaceSnapshot(
        val lanIps: List<String>,
        val hasNonCellularSiteLocal: Boolean,
        val directIps: List<String> = emptyList(),
    )

    private fun collectInterfaceSnapshot(): InterfaceSnapshot = runCatching {
        val lanIps = LinkedHashSet<String>()
        val directIps = LinkedHashSet<String>()
        var hasNonCellularSiteLocal = false
        val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (iface in ifaces) {
            val active = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!active) continue
            val isCell = isCellularInterfaceName(iface.name.orEmpty())
            for (addr in iface.inetAddresses.toList()) {
                if (!isCell && addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    addr.hostAddress?.let { directIps.add(it) }
                }
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    addr.hostAddress?.let { lanIps.add(it) }
                    if (!isCell) {
                        hasNonCellularSiteLocal = true
                    }
                }
            }
        }
        InterfaceSnapshot(
            lanIps = lanIps.toList(),
            hasNonCellularSiteLocal = hasNonCellularSiteLocal,
            directIps = directIps.toList(),
        )
    }.getOrDefault(InterfaceSnapshot(lanIps = emptyList(), hasNonCellularSiteLocal = false))

    companion object {
        private val CELLULAR_IF_PREFIXES = listOf(
            "rmnet",
            "v4-rmnet",
            "ccmni",
            "pdp",
            "wwan",
            "epdg",
            "tun",
            "ppp",
        )

        internal fun isCellularInterfaceName(name: String): Boolean {
            val lower = name.trim().lowercase()
            return CELLULAR_IF_PREFIXES.any { lower.startsWith(it) }
        }

        /**
         * 接続先ホストと現在のネットワーク状態から通信経路を判定する。
         */
        fun resolveTransport(
            connectedHost: String?,
            snapshot: NetworkSnapshot,
            isRelay: Boolean = false,
            isP2p: Boolean = false,
        ): Protocol.TransportType {
            if (isRelay && isP2p) return Protocol.TransportType.P2P
            if (isRelay || connectedHost == Protocol.RELAY_VIRTUAL_HOST) {
                return Protocol.TransportType.RELAY
            }
            if (connectedHost.isNullOrBlank()) return Protocol.TransportType.DISCONNECTED
            if (snapshot.isWifiConnected) return Protocol.TransportType.LAN
            return Protocol.TransportType.TETHERING
        }
    }
}
