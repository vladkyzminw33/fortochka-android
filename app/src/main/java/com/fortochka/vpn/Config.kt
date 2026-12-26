package com.fortochka.vpn

import org.json.JSONArray
import org.json.JSONObject

/** Builds a sing-box 1.13 configuration for Android. */
object Config {
    private fun obj(vararg pairs: Pair<String, Any?>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }
    private fun arr(vararg items: Any?) = JSONArray().apply { items.forEach { put(it) } }

    private fun outbound(s: Server): JSONObject {
        val o = obj("type" to "vless", "tag" to "proxy", "server" to s.host, "server_port" to s.port, "uuid" to s.uuid)
        if (s.flow.isNotBlank()) o.put("flow", s.flow)
        if (s.security == "reality" || s.security == "tls") {
            val tls = obj("enabled" to true)
            when {
                s.sni.isNotBlank() -> tls.put("server_name", s.sni)
                s.hostHeader.isNotBlank() -> tls.put("server_name", s.hostHeader)
            }
            if (s.alpn.isNotBlank()) tls.put("alpn", JSONArray(s.alpn.split(",")))
            val fp = s.fp.ifBlank { if (s.security == "reality") "chrome" else "" }
            if (fp.isNotBlank()) tls.put("utls", obj("enabled" to true, "fingerprint" to fp))
            if (s.security == "reality") {
                val r = obj("enabled" to true, "public_key" to s.pbk)
                if (s.sid.isNotBlank()) r.put("short_id", s.sid)
                tls.put("reality", r)
            }
            o.put("tls", tls)
        }
        when (s.network) {
            "ws" -> o.put("transport", obj("type" to "ws").apply {
                if (s.path.isNotBlank()) put("path", s.path)
                if (s.hostHeader.isNotBlank()) put("headers", obj("Host" to s.hostHeader))
            })
            "grpc" -> o.put("transport", obj("type" to "grpc").apply {
                if (s.serviceName.isNotBlank()) put("service_name", s.serviceName)
            })
            "httpupgrade" -> o.put("transport", obj("type" to "httpupgrade").apply {
                if (s.path.isNotBlank()) put("path", s.path)
                if (s.hostHeader.isNotBlank()) put("host", s.hostHeader)
            })
        }
        return o
    }

    fun build(s: Server, mode: String, apps: Set<String>, ruDirect: Boolean, geosite: String?, geoip: String?, selfPackage: String, logPath: String? = null): String {
        val tun = obj(
            "type" to "tun",
            "tag" to "tun-in",
            "address" to arr("172.19.0.1/30"),
            "mtu" to 9000,
            "auto_route" to true,
            "strict_route" to true,
        )
        when (mode) {
            Prefs.MODE_INCLUDE -> tun.put("include_package", JSONArray((apps + selfPackage).toList()))
            Prefs.MODE_EXCLUDE -> if (apps.isNotEmpty()) tun.put("exclude_package", JSONArray((apps - selfPackage).toList()))
        }

        val ruleSets = JSONArray()
        val ruTags = JSONArray()
        if (ruDirect && geosite != null) {
            ruleSets.put(obj("type" to "local", "tag" to "geosite-ru", "format" to "binary", "path" to geosite)); ruTags.put("geosite-ru")
        }
        if (ruDirect && geoip != null) {
            ruleSets.put(obj("type" to "local", "tag" to "geoip-ru", "format" to "binary", "path" to geoip)); ruTags.put("geoip-ru")
        }
        val rules = arr(
            obj("action" to "sniff"),
            obj("protocol" to "dns", "action" to "hijack-dns"),
            obj("ip_is_private" to true, "outbound" to "direct"),
        )
        if (ruTags.length() > 0) rules.put(obj("rule_set" to ruTags, "outbound" to "direct"))
        // QUIC inside a TCP tunnel stalls on lossy mobile networks: refuse it so apps (YouTube, Chrome) switch to TCP
        rules.put(obj("network" to "udp", "port" to 443, "action" to "reject"))

        val route = obj(
            "rules" to rules,
            "final" to "proxy",
            "auto_detect_interface" to true,
            "default_domain_resolver" to "dns-local",
        )
        if (ruleSets.length() > 0) route.put("rule_set", ruleSets)

        val dns = obj(
            "servers" to arr(
                obj("type" to "https", "tag" to "dns-remote", "server" to "1.1.1.1", "detour" to "proxy"),
                obj("type" to "local", "tag" to "dns-local"),
            ),
            "final" to "dns-remote",
            "strategy" to "ipv4_only",
        )
        if (ruDirect && geosite != null) dns.put("rules", arr(obj("rule_set" to arr("geosite-ru"), "server" to "dns-local")))

        return obj(
            "log" to obj("level" to "info", "timestamp" to true).apply { if (logPath != null) put("output", logPath) },
            "dns" to dns,
            "inbounds" to arr(tun),
            "outbounds" to arr(outbound(s), obj("type" to "direct", "tag" to "direct")),
            "route" to route,
        ).toString(2)
    }
}
