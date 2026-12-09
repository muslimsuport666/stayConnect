package com.stayconnect.app.wifi

import com.stayconnect.app.data.WifiSecurity

/**
 * Стандартный формат Wi-Fi QR-кода, который понимают камеры Android и iOS:
 * WIFI:T:WPA;S:<ssid>;P:<пароль>;H:true;;
 */
object WifiQr {
    data class Payload(
        val ssid: String,
        val password: String,
        val security: WifiSecurity,
        val hidden: Boolean,
    )

    private val special = setOf('\\', ';', ',', ':', '"')

    fun escape(value: String): String = buildString {
        for (c in value) {
            if (c in special) append('\\')
            append(c)
        }
    }

    fun build(ssid: String, password: String, security: WifiSecurity, hidden: Boolean): String =
        buildString {
            append("WIFI:")
            append("T:").append(
                when (security) {
                    WifiSecurity.WPA -> "WPA"
                    WifiSecurity.WEP -> "WEP"
                    WifiSecurity.OPEN -> "nopass"
                }
            ).append(';')
            append("S:").append(escape(ssid)).append(';')
            if (security != WifiSecurity.OPEN) append("P:").append(escape(password)).append(';')
            if (hidden) append("H:true;")
            append(';')
        }

    fun parse(text: String): Payload? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("WIFI:", ignoreCase = true)) return null
        val body = trimmed.substring(5)
        val fields = mutableMapOf<String, String>()

        var i = 0
        while (i < body.length && body[i] != ';') {
            val colon = body.indexOf(':', i)
            if (colon < 0) break
            val key = body.substring(i, colon).uppercase()
            val value = StringBuilder()
            var j = colon + 1
            while (j < body.length) {
                val c = body[j]
                if (c == '\\' && j + 1 < body.length) {
                    value.append(body[j + 1])
                    j += 2
                    continue
                }
                if (c == ';') break
                value.append(c)
                j++
            }
            fields.putIfAbsent(key, value.toString())
            i = j + 1
        }

        val ssid = fields["S"]?.unquote().orEmpty()
        if (ssid.isEmpty()) return null
        val password = fields["P"]?.unquote().orEmpty()
        val type = fields["T"].orEmpty().uppercase()
        val security = when {
            type == "WEP" -> WifiSecurity.WEP
            type.startsWith("WPA") || type == "SAE" -> WifiSecurity.WPA
            type == "NOPASS" -> WifiSecurity.OPEN
            password.isNotEmpty() -> WifiSecurity.WPA
            else -> WifiSecurity.OPEN
        }
        return Payload(
            ssid = ssid,
            password = if (security == WifiSecurity.OPEN) "" else password,
            security = security,
            hidden = fields["H"].equals("true", ignoreCase = true),
        )
    }

    private fun String.unquote(): String =
        if (length >= 2 && startsWith('"') && endsWith('"')) substring(1, length - 1) else this
}
