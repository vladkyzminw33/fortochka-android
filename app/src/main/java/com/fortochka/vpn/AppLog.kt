package com.fortochka.vpn

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small diagnostic log the user can copy and send. */
object AppLog {
    private val dir by lazy { File(FortApp.app.filesDir, "logs").apply { mkdirs() } }
    private val appLog by lazy { File(dir, "app.log") }
    val coreLog by lazy { File(dir, "core.log") }
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun write(line: String) {
        try {
            if (appLog.length() > 200_000) appLog.writeText("")
            appLog.appendText("${fmt.format(Date())} $line\n")
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun startSession() {
        runCatching { if (coreLog.length() > 300_000) coreLog.writeText("") }
        write("---- connect, app ${BuildConfig.VERSION_NAME}, android ${android.os.Build.VERSION.RELEASE} (${android.os.Build.MODEL})")
    }

    private fun tail(f: File, lines: Int): String = try {
        f.readLines().takeLast(lines).joinToString("\n")
    } catch (_: Exception) {
        ""
    }

    fun dump(): String {
        val stderr = File(FortApp.app.filesDir, "work/stderr.log")
        val key = Prefs.server
        return buildString {
            append("Форточка ").append(BuildConfig.VERSION_NAME).append('\n')
            append("Android ").append(android.os.Build.VERSION.RELEASE).append(", ").append(android.os.Build.MODEL).append('\n')
            append("Сервер: ").append(key?.let { "${it.host}:${it.port} ${it.security}/${it.network}" } ?: "нет").append('\n')
            append("Состояние: ").append(VpnStatus.state).append(' ').append(VpnStatus.check).append(' ').append(VpnStatus.error ?: "").append("\n\n")
            append("== приложение ==\n").append(tail(appLog, 60)).append("\n\n")
            append("== ядро ==\n").append(tail(coreLog, 120)).append("\n")
            val err = tail(stderr, 40)
            if (err.isNotBlank()) append("\n== stderr ==\n").append(err).append('\n')
        }
    }
}
