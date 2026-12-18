package com.fortochka.vpn

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var power: FrameLayout
    private lateinit var powerIcon: ImageView
    private lateinit var status: TextView
    private lateinit var sub: TextView
    private lateinit var check: TextView
    private lateinit var server: TextView
    private lateinit var key: EditText
    private lateinit var mode: RadioGroup
    private lateinit var appsBtn: Button
    private lateinit var ru: CheckBox
    private val ui = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { render() }
    private var bindingUi = false
    private val tick = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        power = findViewById(R.id.power)
        powerIcon = findViewById(R.id.powerIcon)
        status = findViewById(R.id.status)
        sub = findViewById(R.id.sub)
        check = findViewById(R.id.check)
        server = findViewById(R.id.server)
        key = findViewById(R.id.key)
        mode = findViewById(R.id.mode)
        appsBtn = findViewById(R.id.apps)
        ru = findViewById(R.id.ru)
        findViewById<TextView>(R.id.version).text = "Форточка ${BuildConfig.VERSION_NAME}"

        power.setOnClickListener { toggle() }
        findViewById<Button>(R.id.paste).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text.isNullOrBlank()) toast("Буфер обмена пуст") else { key.setText(text.trim()); saveKey() }
        }
        findViewById<Button>(R.id.save).setOnClickListener { saveKey() }
        appsBtn.setOnClickListener { startActivity(Intent(this, AppsActivity::class.java)) }
        findViewById<Button>(R.id.log).setOnClickListener { showLog() }

        bindingUi = true
        key.setText(Prefs.key)
        mode.check(
            when (Prefs.mode) {
                Prefs.MODE_INCLUDE -> R.id.modeInclude
                Prefs.MODE_EXCLUDE -> R.id.modeExclude
                else -> R.id.modeAll
            },
        )
        ru.isChecked = Prefs.ruDirect
        bindingUi = false

        mode.setOnCheckedChangeListener { _, id ->
            if (bindingUi) return@setOnCheckedChangeListener
            Prefs.mode = when (id) {
                R.id.modeInclude -> Prefs.MODE_INCLUDE
                R.id.modeExclude -> Prefs.MODE_EXCLUDE
                else -> Prefs.MODE_ALL
            }
            renderApps()
            settingsChanged()
        }
        ru.setOnCheckedChangeListener { _, checked ->
            if (bindingUi) return@setOnCheckedChangeListener
            Prefs.ruDirect = checked
            settingsChanged()
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val data = intent?.dataString ?: return
        if (data.startsWith("vless://")) {
            key.setText(data)
            saveKey()
        }
    }

    override fun onResume() {
        super.onResume()
        VpnStatus.listen(listener)
        renderApps()
        render()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        VpnStatus.unlisten(listener)
        ui.removeCallbacks(tick)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun settingsChanged() {
        if (VpnStatus.state == VpnState.CONNECTED) FortVpnService.send(this, FortVpnService.ACTION_RELOAD)
    }

    private fun saveKey() {
        val raw = Keys.clean(key.text.toString())
        if (raw.isBlank()) { toast("Вставьте ключ"); return }
        server.text = "Проверяю ключ…"
        Thread {
            try {
                val s = Keys.resolve(raw)
                Prefs.key = raw
                Prefs.server = s
                runOnUiThread {
                    key.setText(raw)
                    toast("Ключ сохранён: ${s.name}")
                    render()
                    settingsChanged()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast(e.message ?: "Ключ не подошёл")
                    render()
                }
            }
        }.start()
    }

    private fun toggle() {
        when (VpnStatus.state) {
            VpnState.CONNECTED -> FortVpnService.send(this, FortVpnService.ACTION_STOP)
            VpnState.STOPPED -> {
                if (Prefs.server == null) {
                    toast("Сначала вставьте ключ доступа")
                    key.requestFocus()
                    return
                }
                val prep = VpnService.prepare(this)
                if (prep != null) startActivityForResult(prep, 1) else start()
            }
            else -> {}
        }
    }

    private fun start() {
        VpnStatus.error = null
        FortVpnService.send(this, FortVpnService.ACTION_START)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1) {
            if (resultCode == RESULT_OK) start() else toast("Без разрешения VPN не включится")
        }
    }

    private fun showLog() {
        val text = AppLog.dump()
        val tv = TextView(this).apply {
            setText(text)
            setTextIsSelectable(true)
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(32, 24, 32, 24)
        }
        val sv = android.widget.ScrollView(this).apply { addView(tv) }
        android.app.AlertDialog.Builder(this)
            .setTitle("Журнал")
            .setView(sv)
            .setPositiveButton("Скопировать") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Форточка журнал", text))
                toast("Журнал скопирован — отправьте его в поддержку")
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun renderApps() {
        val n = when (Prefs.mode) {
            Prefs.MODE_INCLUDE -> Prefs.includeApps.size
            Prefs.MODE_EXCLUDE -> Prefs.excludeApps.size
            else -> -1
        }
        appsBtn.visibility = if (n < 0) View.GONE else View.VISIBLE
        appsBtn.text = if (Prefs.mode == Prefs.MODE_INCLUDE) "Через VPN: выбрать приложения ($n)" else "Без VPN: выбрать приложения ($n)"
    }

    private fun render() {
        val s = Prefs.server
        server.text = s?.let { "Сервер: ${it.name}" } ?: "Ключ не добавлен"
        val st = VpnStatus.state
        power.setBackgroundResource(if (st == VpnState.CONNECTED) R.drawable.power_on else R.drawable.power_off)
        powerIcon.alpha = when (st) {
            VpnState.CONNECTED -> 1f
            VpnState.STOPPED -> 0.6f
            else -> 0.85f
        }
        when (st) {
            VpnState.CONNECTED -> {
                status.text = "Подключено"
                status.setTextColor(getColor(R.color.green))
                val sec = (System.currentTimeMillis() - VpnStatus.since) / 1000
                sub.text = String.format("%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
            }
            VpnState.STARTING -> {
                status.text = "Подключаюсь…"
                status.setTextColor(getColor(R.color.yellow))
                sub.text = ""
            }
            VpnState.STOPPING -> {
                status.text = "Отключаюсь…"
                status.setTextColor(getColor(R.color.muted))
                sub.text = ""
            }
            VpnState.STOPPED -> {
                status.text = "Отключено"
                status.setTextColor(getColor(R.color.text))
                val err = VpnStatus.error
                sub.text = err ?: "Нажмите кнопку, чтобы открыть форточку"
                sub.setTextColor(getColor(if (err != null) R.color.red else R.color.muted))
                check.text = ""
                return
            }
        }
        sub.setTextColor(getColor(R.color.muted))
        check.text = VpnStatus.check
        check.setTextColor(getColor(if (VpnStatus.check.startsWith("Нет")) R.color.red else R.color.green))
    }
}
