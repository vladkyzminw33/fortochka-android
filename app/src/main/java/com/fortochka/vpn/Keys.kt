package com.fortochka.vpn

import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder

/** One VPN endpoint parsed from a vless:// key. */
data class Server(
    val name: String,
    val host: String,
    val port: Int,
    val uuid: String,
    val flow: String = "",
    val security: String = "none",
    val sni: String = "",
    val fp: String = "",
    val pbk: String = "",
    val sid: String = "",
    val alpn: String = "",
    val network: String = "tcp",
    val path: String = "",
    val hostHeader: String = "",
    val serviceName: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name); put("host", host); put("port", port); put("uuid", uuid)
        put("flow", flow); put("security", security); put("sni", sni); put("fp", fp)
        put("pbk", pbk); put("sid", sid); put("alpn", alpn); put("network", network)
        put("path", path); put("hostHeader", hostHeader); put("serviceName", serviceName)
    }

    companion object {
        fun fromJson(o: JSONObject) = Server(
            o.optString("name"), o.optString("host"), o.optInt("port"), o.optString("uuid"),
            o.optString("flow"), o.optString("security", "none"), o.optString("sni"), o.optString("fp"),
            o.optString("pbk"), o.optString("sid"), o.optString("alpn"), o.optString("network", "tcp"),
            o.optString("path"), o.optString("hostHeader"), o.optString("serviceName"),
        )
    }
}

class KeyException(message: String) : Exception(message)

object Keys {
    private fun dec(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: Exception) {
        s
    }

    fun parseVless(raw: String): Server {
        val link = raw.trim()
        if (!link.startsWith("vless://")) throw KeyException("Это не vless-ключ")
        val uri = try {
            URI(link)
        } catch (e: Exception) {
            throw KeyException("Ключ повреждён — скопируйте его целиком")
        }
        val uuid = uri.rawUserInfo?.let { dec(it) } ?: ""
        if (uuid.isBlank()) throw KeyException("В ключе нет идентификатора пользователя")
        val host = (uri.host ?: "").trim('[', ']')
        if (host.isBlank()) throw KeyException("В ключе нет адреса сервера")
        val port = uri.port
        if (port !in 1..65535) throw KeyException("В ключе неверный порт")
        val q = mutableMapOf<String, String>()
        uri.rawQuery?.split("&")?.forEach { part ->
            val i = part.indexOf('=')
            if (i > 0) q[dec(part.substring(0, i))] = dec(part.substring(i + 1))
        }
        val security = (q["security"] ?: "none").lowercase().ifBlank { "none" }
        val network = (q["type"] ?: "tcp").lowercase().ifBlank { "tcp" }
        if (network !in listOf("tcp", "ws", "grpc", "httpupgrade")) {
            throw KeyException("Тип подключения «$network» пока не поддерживается")
        }
        when (security) {
            "reality" -> if ((q["pbk"] ?: "").isBlank()) throw KeyException("В reality-ключе нет публичного ключа (pbk)")
            "tls", "none" -> {}
            else -> throw KeyException("Шифрование «$security» не поддерживается")
        }
        val name = uri.fragment?.takeIf { it.isNotBlank() } ?: host
        return Server(
            name = name, host = host, port = port, uuid = uuid,
            flow = q["flow"] ?: "", security = security, sni = q["sni"] ?: "", fp = q["fp"] ?: "",
            pbk = q["pbk"] ?: "", sid = q["sid"] ?: "", alpn = q["alpn"] ?: "", network = network,
            path = q["path"] ?: "", hostHeader = q["host"] ?: "", serviceName = q["serviceName"] ?: "",
        )
    }

    /** Terminals and messengers wrap long keys, so remove whitespace inside a single vless key. */
    fun clean(key: String): String {
        val k = key.trim()
        val i = k.indexOf("vless://")
        if (i >= 0 && !k.substring(i + 8).contains("vless://")) {
            return k.substring(i).filterNot { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '\u00a0' }
        }
        return k
    }

    private fun decodeSubscription(body: String): List<String> {
        var text = body.trim()
        if (!text.contains("://")) {
            val compact = text.filterNot { it == '\n' || it == '\r' || it == ' ' }
            for (flags in listOf(Base64.DEFAULT, Base64.URL_SAFE)) {
                try {
                    text = String(Base64.decode(compact, flags))
                    break
                } catch (_: Exception) {
                }
            }
        }
        return text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Accepts a vless:// link or an http(s) subscription URL. Network call: run off the main thread. */
    fun resolve(rawKey: String): Server {
        val key = clean(rawKey)
        if (key.isBlank()) throw KeyException("Вставьте ключ")
        if (key.startsWith("vless://")) return parseVless(key)
        if (key.startsWith("https://") || key.startsWith("http://")) {
            val conn = URL(key).openConnection() as HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("User-Agent", "Fortochka-Android/${BuildConfig.VERSION_NAME}")
            try {
                if (conn.responseCode != 200) throw KeyException("Сервер подписки ответил ${conn.responseCode}")
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                for (line in decodeSubscription(body)) {
                    if (line.startsWith("vless://")) {
                        try {
                            return parseVless(line)
                        } catch (_: KeyException) {
                        }
                    }
                }
                throw KeyException("В подписке нет подходящих vless-ключей")
            } catch (e: KeyException) {
                throw e
            } catch (e: Exception) {
                throw KeyException("Не удалось загрузить подписку: ${e.message}")
            } finally {
                conn.disconnect()
            }
        }
        throw KeyException("Нужен ключ vless://… или ссылка подписки")
    }
}
