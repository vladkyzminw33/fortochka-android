package com.fortochka.vpn

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.nekohasekai.libbox.InterfaceUpdateListener
import java.net.NetworkInterface

/** Tracks the system default (non-VPN) network and reports it to sing-box. */
object NetMonitor {
    @Volatile
    var defaultNetwork: Network? = null
    private var listener: InterfaceUpdateListener? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val thread by lazy { HandlerThread("NetMonitor").apply { start() } }

    fun start() {
        if (callback != null) return
        val cm = FortApp.connectivity
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = update(network)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(network)
            override fun onLost(network: Network) {
                if (defaultNetwork == network) update(null)
            }
        }
        val handler = Handler(thread.looper)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .build(),
                cb, handler,
            )
        } else {
            cm.registerDefaultNetworkCallback(cb, handler)
        }
        callback = cb
        defaultNetwork = cm.activeNetwork
    }

    fun stop() {
        callback?.let { runCatching { FortApp.connectivity.unregisterNetworkCallback(it) } }
        callback = null
    }

    fun setListener(l: InterfaceUpdateListener?) {
        listener = l
        notifyListener(defaultNetwork)
    }

    private fun update(network: Network?) {
        if (network == defaultNetwork && network != null) {
            // capabilities change on the same network: still re-report, interface may change
        }
        defaultNetwork = network
        notifyListener(network)
    }

    private fun notifyListener(network: Network?) {
        val l = listener ?: return
        if (network == null) {
            l.updateDefaultInterface("", -1, false, false)
            return
        }
        repeat(10) {
            val lp = FortApp.connectivity.getLinkProperties(network)
            val name = lp?.interfaceName
            if (name != null) {
                try {
                    val index = NetworkInterface.getByName(name).index
                    l.updateDefaultInterface(name, index, false, false)
                    return
                } catch (_: Exception) {
                }
            }
            Thread.sleep(100)
        }
    }
}
