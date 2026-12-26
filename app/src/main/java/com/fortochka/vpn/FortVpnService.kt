package com.fortochka.vpn

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.security.KeyStore
import io.nekohasekai.libbox.Notification as BoxNotification
import io.nekohasekai.libbox.NetworkInterface as BoxInterface

enum class VpnState { STOPPED, STARTING, CONNECTED, STOPPING }

object VpnStatus {
    @Volatile var state = VpnState.STOPPED
    @Volatile var error: String? = null
    @Volatile var since = 0L
    @Volatile var serverName = ""
    @Volatile var check = ""
    private val listeners = mutableSetOf<() -> Unit>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun set(s: VpnState, err: String? = null) {
        if (s == VpnState.CONNECTED && state != s) since = System.currentTimeMillis()
        state = s
        if (err != null || s == VpnState.STARTING) error = err
        if (s != VpnState.CONNECTED) check = ""
        main.post { synchronized(listeners) { listeners.toList() }.forEach { it() } }
    }

    fun listen(l: () -> Unit) = synchronized(listeners) { listeners.add(l) }
    fun unlisten(l: () -> Unit) = synchronized(listeners) { listeners.remove(l) }
}

class FortVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    companion object {
        private const val TAG = "Fortochka"
        const val ACTION_START = "com.fortochka.vpn.START"
        const val ACTION_STOP = "com.fortochka.vpn.STOP"
        const val ACTION_RELOAD = "com.fortochka.vpn.RELOAD"
        private const val NOTIFY_ID = 1

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, FortVpnService::class.java).setAction(action)
            if (action == ACTION_START && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }
    }

    private var commandServer: CommandServer? = null
    private var pfd: ParcelFileDescriptor? = null
    private val lock = Object()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                if (VpnStatus.state == VpnState.STARTING) {
                    // startVpn() is still running; it will finish and the user can stop again
                } else if (commandServer == null) {
                    stopSelf()
                } else {
                    Thread { stopVpn() }.start()
                }
            }
            ACTION_RELOAD -> if (VpnStatus.state == VpnState.CONNECTED) Thread { reload() }.start()
            else -> {
                showNotification("Подключаюсь…")
                if (VpnStatus.state == VpnState.STOPPED) {
                    VpnStatus.set(VpnState.STARTING)
                    Thread { startVpn() }.start()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun assetFile(name: String): String? = try {
        val f = File(filesDir, name)
        val ver = File(filesDir, "$name.ver")
        if (!f.exists() || ver.readTextOrNull() != BuildConfig.VERSION_NAME) {
            assets.open(name).use { input -> f.outputStream().use { input.copyTo(it) } }
            ver.writeText(BuildConfig.VERSION_NAME)
        }
        f.path
    } catch (e: Exception) {
        Log.w(TAG, "asset $name", e)
        null
    }

    private fun File.readTextOrNull() = try { readText() } catch (_: Exception) { null }

    private fun buildConfig(): String {
        var server = Prefs.server
        val key = Prefs.key
        if (key.startsWith("http")) {
            // refresh the subscription; keep the saved server if it can't be loaded
            try {
                server = Keys.resolve(key).also { Prefs.server = it }
            } catch (e: Exception) {
                Log.w(TAG, "subscription refresh", e)
            }
        }
        server ?: throw KeyException("Сначала добавьте ключ")
        VpnStatus.serverName = server.name
        val mode = Prefs.mode
        val apps = when (mode) {
            Prefs.MODE_INCLUDE -> Prefs.includeApps
            Prefs.MODE_EXCLUDE -> Prefs.excludeApps
            else -> emptySet()
        }.filter { isInstalled(it) }.toSet()
        if (mode == Prefs.MODE_INCLUDE && apps.isEmpty()) throw KeyException("Выберите приложения, которые пойдут через VPN")
        return Config.build(
            server, mode, apps, Prefs.ruDirect,
            assetFile("geosite-category-ru.srs"), assetFile("geoip-ru.srs"), packageName,
            AppLog.coreLog.path,
        ).also { AppLog.write("config: ${server.name} ${server.host}:${server.port} ${server.security}/${server.network} flow=${server.flow.ifBlank { "-" }} mode=$mode apps=${apps.size} ru=${Prefs.ruDirect}") }
    }

    private fun isInstalled(pkg: String) = try {
        packageManager.getPackageInfo(pkg, 0); true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun startVpn() = synchronized(lock) {
        try {
            FortApp.setupError?.let { throw IllegalStateException(it) }
            if (prepare(this) != null) throw KeyException("Нет разрешения на VPN — нажмите кнопку ещё раз")
            AppLog.startSession()
            val config = buildConfig()
            NetMonitor.start()
            AppLog.write("network: ${NetMonitor.defaultNetwork?.let { FortApp.connectivity.getLinkProperties(it)?.interfaceName } ?: "none"}")
            val server = CommandServer(this, this)
            server.start()
            commandServer = server
            server.startOrReloadService(config, OverrideOptions())
            VpnStatus.set(VpnState.CONNECTED)
            showNotification("Подключено · ${VpnStatus.serverName}")
            AppLog.write("started")
            Thread { selfTest() }.start()
        } catch (e: Throwable) {
            Log.e(TAG, "start", e)
            AppLog.write("start failed: ${e.message ?: e}")
            cleanup()
            VpnStatus.set(VpnState.STOPPED, friendly(e))
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun reload() = synchronized(lock) {
        try {
            val config = buildConfig()
            commandServer?.startOrReloadService(config, OverrideOptions())
            showNotification("Подключено · ${VpnStatus.serverName}")
            VpnStatus.set(VpnState.CONNECTED)
        } catch (e: Throwable) {
            Log.e(TAG, "reload", e)
            VpnStatus.error = friendly(e)
            VpnStatus.set(VpnStatus.state)
        }
    }

    /** Checks that traffic really passes through the server (our own app goes through the tunnel). */
    private fun selfTest() {
        Thread.sleep(1500)
        VpnStatus.check = "Проверяю связь…"
        VpnStatus.set(VpnStatus.state)
        var result = "Нет связи через сервер"
        for (url in listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204")) {
            val t0 = System.currentTimeMillis()
            try {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000; c.instanceFollowRedirects = false
                val code = c.responseCode
                c.disconnect()
                val ms = System.currentTimeMillis() - t0
                AppLog.write("selftest $url -> $code in ${ms}ms")
                if (code in 200..399) { result = "Связь через сервер есть · $ms мс${speedTest()}"; break }
            } catch (e: Exception) {
                AppLog.write("selftest $url failed: $e")
                result = "Нет связи через сервер: ${e.javaClass.simpleName}"
            }
        }
        if (VpnStatus.state == VpnState.CONNECTED) {
            VpnStatus.check = result
            VpnStatus.set(VpnStatus.state)
        }
    }

    /** Small requests can pass while larger downloads freeze (provider throttling), so fetch 1 MB as well. */
    private fun speedTest(): String {
        val want = 1_000_000
        var got = 0
        val t0 = System.currentTimeMillis()
        try {
            val c = java.net.URL("https://speed.cloudflare.com/__down?bytes=$want").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            try {
                c.inputStream.use { input ->
                    val buf = ByteArray(16384)
                    while (System.currentTimeMillis() - t0 < 15000) {
                        val n = input.read(buf)
                        if (n < 0) break
                        got += n
                    }
                }
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            AppLog.write("speed: stopped at $got bytes: $e")
            return if (got > 0) " · загрузка обрывается" else ""
        }
        val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1)
        AppLog.write("speed: $got bytes in ${ms}ms")
        return " · %.1f Мбит/с".format(got * 8 / 1000.0 / ms)
    }

    private fun friendly(e: Throwable): String {
        val m = e.message ?: e.toString()
        return when {
            e is KeyException -> m
            m.contains("missing vpn permission") -> "Нет разрешения на VPN"
            else -> "Не удалось подключиться: $m"
        }
    }

    private fun stopVpn() = synchronized(lock) {
        VpnStatus.set(VpnState.STOPPING)
        cleanup()
        VpnStatus.set(VpnState.STOPPED)
        stopForegroundCompat()
        stopSelf()
    }

    private fun cleanup() {
        commandServer?.let {
            runCatching { it.closeService() }
            runCatching { it.close() }
        }
        commandServer = null
        runCatching { pfd?.close() }
        pfd = null
        NetMonitor.setListener(null)
        NetMonitor.stop()
    }

    override fun onRevoke() {
        Thread { stopVpn() }.start()
    }

    override fun onDestroy() {
        if (commandServer != null) {
            cleanup()
            VpnStatus.set(VpnState.STOPPED)
        }
        super.onDestroy()
    }

    // ---------- notification ----------

    @SuppressLint("NewApi")
    private fun showNotification(text: String) {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, FortVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, FortApp.CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val n = b.setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Форточка VPN")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Отключить", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIFY_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION") stopForeground(true)
        }
    }

    // ---------- CommandServerHandler ----------

    override fun serviceStop() {
        Thread { stopVpn() }.start()
    }

    override fun serviceReload() {
        Thread { reload() }.start()
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
        available = false
        enabled = false
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {}

    override fun writeDebugMessage(message: String) {
        Log.d(TAG, message)
        AppLog.write("debug: $message")
    }

    // ---------- PlatformInterface (adapted from sing-box-for-android, GPL-3.0) ----------

    override fun localDNSTransport(): LocalDNSTransport = LocalResolver

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
    }

    private fun RoutePrefix.toIpPrefix() = IpPrefix(InetAddress.getByName(address()), prefix())

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")
        val builder = Builder().setSession("Форточка").setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

        val a4 = options.inet4Address
        while (a4.hasNext()) a4.next().let { builder.addAddress(it.address(), it.prefix()) }
        val a6 = options.inet6Address
        while (a6.hasNext()) a6.next().let { builder.addAddress(it.address(), it.prefix()) }

        if (options.autoRoute) {
            builder.addDnsServer(options.dnsServerAddress.value)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val r4 = options.inet4RouteAddress
                if (r4.hasNext()) {
                    while (r4.hasNext()) builder.addRoute(r4.next().toIpPrefix())
                } else if (options.inet4Address.hasNext()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val r6 = options.inet6RouteAddress
                if (r6.hasNext()) {
                    while (r6.hasNext()) builder.addRoute(r6.next().toIpPrefix())
                } else if (options.inet6Address.hasNext()) {
                    builder.addRoute("::", 0)
                }
                val e4 = options.inet4RouteExcludeAddress
                while (e4.hasNext()) builder.excludeRoute(e4.next().toIpPrefix())
                val e6 = options.inet6RouteExcludeAddress
                while (e6.hasNext()) builder.excludeRoute(e6.next().toIpPrefix())
            } else {
                val r4 = options.inet4RouteRange
                while (r4.hasNext()) r4.next().let { builder.addRoute(it.address(), it.prefix()) }
                val r6 = options.inet6RouteRange
                while (r6.hasNext()) r6.next().let { builder.addRoute(it.address(), it.prefix()) }
            }

            val inc = options.includePackage
            while (inc.hasNext()) {
                val p = inc.next()
                try { builder.addAllowedApplication(p) } catch (e: PackageManager.NameNotFoundException) { Log.w(TAG, "allow $p", e) }
            }
            val exc = options.excludePackage
            while (exc.hasNext()) {
                val p = exc.next()
                try { builder.addDisallowedApplication(p) } catch (e: PackageManager.NameNotFoundException) { Log.w(TAG, "disallow $p", e) }
            }
        }

        val fd = builder.establish() ?: error("android: the application is not prepared or is revoked")
        pfd = fd
        return fd.fd
    }

    override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("android: connection owner unsupported")
        val uid = FortApp.connectivity.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) error("android: connection owner not found")
        val packages = packageManager.getPackagesForUid(uid)?.toList() ?: emptyList()
        return ConnectionOwner().also {
            it.userId = uid
            it.userName = packages.firstOrNull() ?: ""
            it.setAndroidPackageNames(StringArray(packages.iterator()))
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        NetMonitor.setListener(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        NetMonitor.setListener(null)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val cm = FortApp.connectivity
        val javaIfs = NetworkInterface.getNetworkInterfaces().toList()
        val out = mutableListOf<BoxInterface>()
        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val lp = cm.getLinkProperties(network) ?: continue
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val ni = javaIfs.find { it.name == lp.interfaceName } ?: continue
            val bi = BoxInterface()
            bi.name = lp.interfaceName
            bi.dnsServer = StringArray(lp.dnsServers.mapNotNull { it.hostAddress }.iterator())
            bi.type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            bi.index = ni.index
            runCatching { bi.mtu = ni.mtu }
            bi.addresses = StringArray(ni.interfaceAddresses.map { it.toPrefix() }.iterator())
            var flags = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            if (ni.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (ni.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (ni.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            bi.flags = flags
            bi.metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            out.add(bi)
        }
        return InterfaceArray(out.iterator())
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun readWIFIState(): WIFIState? = null

    override fun systemCertificates(): StringIterator {
        val certs = mutableListOf<String>()
        try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val c = ks.getCertificate(aliases.nextElement())
                certs.add("-----BEGIN CERTIFICATE-----\n" + Base64.encodeToString(c.encoded, Base64.NO_WRAP) + "\n-----END CERTIFICATE-----")
            }
        } catch (e: Exception) {
            Log.w(TAG, "certificates", e)
        }
        return StringArray(certs.iterator())
    }

    override fun clearDNSCache() {}

    override fun sendNotification(notification: BoxNotification) {}

    private class InterfaceArray(private val it: Iterator<BoxInterface>) : NetworkInterfaceIterator {
        override fun hasNext() = it.hasNext()
        override fun next(): BoxInterface = it.next()
    }

    class StringArray(private val it: Iterator<String>) : StringIterator {
        override fun len(): Int = 0
        override fun hasNext() = it.hasNext()
        override fun next(): String = it.next()
    }

    private fun InterfaceAddress.toPrefix(): String = if (address is Inet6Address) {
        "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
    } else {
        "${address.hostAddress}/$networkPrefixLength"
    }
}
