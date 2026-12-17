package com.fortochka.vpn

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.os.Build
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File

class FortApp : Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        val base = filesDir.apply { mkdirs() }
        val work = File(filesDir, "work").apply { mkdirs() }
        val temp = cacheDir.apply { mkdirs() }
        try {
            Libbox.setup(
                SetupOptions().also {
                    it.basePath = base.path
                    it.workingPath = work.path
                    it.tempPath = temp.path
                    // https://github.com/golang/go/issues/68760
                    it.fixAndroidStack = Build.VERSION.SDK_INT in Build.VERSION_CODES.N..Build.VERSION_CODES.N_MR1 ||
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    it.logMaxLines = 500
                    it.debug = false
                },
            )
            Libbox.redirectStderr(File(work, "stderr.log").path)
        } catch (e: Throwable) {
            setupError = e.message ?: e.toString()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Подключение", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
    }

    companion object {
        const val CHANNEL = "vpn"
        lateinit var app: FortApp
        var setupError: String? = null
        val connectivity by lazy { app.getSystemService(ConnectivityManager::class.java)!! }
    }
}
