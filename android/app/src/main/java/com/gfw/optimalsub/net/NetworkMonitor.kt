package com.gfw.optimalsub.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.gfw.optimalsub.core.NetworkProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnStatus {
    DIRECT_NO_VPN,        // 系统未开启 VPN，直连就绪
    BYPASSED_VPN,         // 系统开了 VPN，但本 App 已被排除绕过，直连就绪
    ROUTED_THROUGH_VPN,   // 本 App 当前流量经过 VPN，测速会失真
}

data class NetworkSnapshot(
    val hasNetwork: Boolean = false,
    val transportLabel: String = "未知",
    val vpnStatus: VpnStatus = VpnStatus.DIRECT_NO_VPN,
    val detectedProfile: NetworkProfile = NetworkProfile.WIFI,
) {
    val isDirectReady: Boolean
        get() = hasNetwork && vpnStatus != VpnStatus.ROUTED_THROUGH_VPN

    val isSystemVpnActive: Boolean
        get() = vpnStatus == VpnStatus.ROUTED_THROUGH_VPN || vpnStatus == VpnStatus.BYPASSED_VPN

    val statusText: String
        get() = when {
            !hasNetwork -> "无网络连接"
            vpnStatus == VpnStatus.DIRECT_NO_VPN -> "$transportLabel · 直连就绪"
            vpnStatus == VpnStatus.BYPASSED_VPN -> "$transportLabel · 直连就绪（已绕过 VPN）"
            else -> "$transportLabel · 检测到 VPN 接管"
        }
}

class NetworkMonitor(context: Context) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val _snapshot = MutableStateFlow(inspectNow())
    val snapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
    }

    init {
        try {
            val request = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, callback)
        } catch (_: Exception) {
        }
    }

    fun refresh() {
        _snapshot.value = inspectNow()
    }

    fun inspectNow(): NetworkSnapshot {
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        val hasNetwork = activeCaps != null

        val appThroughVpn = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

        @Suppress("DEPRECATION")
        val allNetworks = runCatching { cm.allNetworks }.getOrDefault(emptyArray())
        val anySystemVpn = allNetworks.any { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }

        // Android 10+ 下 VPN 的 activeCaps 本身已携带底层物理传输类型（如 Transports: WIFI|VPN），
        // 必须优先读取 activeCaps，避免在 allNetworks 里误命中后台待机的蜂窝网络。
        val physicalCaps = when {
            activeCaps != null && (
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) -> activeCaps

            appThroughVpn -> {
                val nonVpnInternet = allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
                    .filter {
                        !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    }
                nonVpnInternet.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
                    ?: nonVpnInternet.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }
                    ?: nonVpnInternet.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
                    ?: activeCaps
            }

            else -> activeCaps
        }

        val transportLabel = when {
            physicalCaps == null -> "无网络"
            physicalCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            physicalCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            physicalCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            else -> "已联网"
        }

        val vpnStatus = when {
            appThroughVpn -> VpnStatus.ROUTED_THROUGH_VPN
            anySystemVpn -> VpnStatus.BYPASSED_VPN
            else -> VpnStatus.DIRECT_NO_VPN
        }

        val detectedProfile = if (physicalCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            physicalCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        ) {
            NetworkProfile.WIFI
        } else if (physicalCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
            NetworkProfile.CELLULAR
        } else {
            NetworkProfile.WIFI
        }

        return NetworkSnapshot(
            hasNetwork = hasNetwork,
            transportLabel = transportLabel,
            vpnStatus = vpnStatus,
            detectedProfile = detectedProfile,
        )
    }
}
