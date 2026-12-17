package com.fortochka.vpn

import android.Manifest
import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView

class AppsActivity : Activity() {
    private data class Item(val pkg: String, val label: String, val info: ApplicationInfo) {
        var icon: Drawable? = null
    }

    private val include get() = Prefs.mode == Prefs.MODE_INCLUDE
    private val selected = mutableSetOf<String>()
    private var all = listOf<Item>()
    private var shown = listOf<Item>()
    private lateinit var adapter: BaseAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        selected += if (include) Prefs.includeApps else Prefs.excludeApps
        findViewById<TextView>(R.id.title).text = if (include) "Через VPN" else "Без VPN"
        findViewById<TextView>(R.id.hint).text = if (include) {
            "Отмеченные приложения пойдут через Форточку, остальные — напрямую."
        } else {
            "Отмеченные приложения пойдут напрямую (например, игры), остальные — через Форточку."
        }
        val list = findViewById<ListView>(R.id.list)
        adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(p: Int) = shown[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: layoutInflater.inflate(R.layout.item_app, parent, false)
                val it = shown[p]
                if (it.icon == null) it.icon = runCatching { it.info.loadIcon(packageManager) }.getOrNull()
                v.findViewById<ImageView>(R.id.icon).setImageDrawable(it.icon)
                v.findViewById<TextView>(R.id.name).text = it.label
                v.findViewById<TextView>(R.id.pkg).text = it.pkg
                v.findViewById<CheckBox>(R.id.check).isChecked = it.pkg in selected
                return v
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ ->
            val pkg = shown[p].pkg
            if (!selected.remove(pkg)) selected.add(pkg)
            adapter.notifyDataSetChanged()
        }
        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = filter(s?.toString() ?: "")
        })
        findViewById<Button>(R.id.done).setOnClickListener { finish() }

        Thread {
            val pm = packageManager
            val items = pm.getInstalledApplications(0)
                .filter { it.packageName != packageName && hasInternet(pm, it.packageName) }
                .map { Item(it.packageName, it.loadLabel(pm).toString(), it) }
                .filter { pm.getLaunchIntentForPackage(it.pkg) != null || it.pkg in selected }
                .sortedWith(compareBy<Item>({ it.pkg !in selected }, { it.label.lowercase() }))
            runOnUiThread {
                all = items
                filter(findViewById<EditText>(R.id.search).text.toString())
            }
        }.start()
    }

    private fun hasInternet(pm: PackageManager, pkg: String) =
        pm.checkPermission(Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED

    private fun filter(q: String) {
        val t = q.trim().lowercase()
        shown = if (t.isEmpty()) all else all.filter { it.label.lowercase().contains(t) || it.pkg.contains(t) }
        adapter.notifyDataSetChanged()
    }

    override fun onPause() {
        super.onPause()
        if (include) Prefs.includeApps = selected.toSet() else Prefs.excludeApps = selected.toSet()
        if (VpnStatus.state == VpnState.CONNECTED) FortVpnService.send(this, FortVpnService.ACTION_RELOAD)
    }
}
