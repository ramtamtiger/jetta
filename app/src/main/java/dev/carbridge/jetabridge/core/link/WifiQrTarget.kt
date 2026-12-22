package dev.carbridge.jetabridge.core.link

/** Wi-Fi Direct target read from the head unit's QR code. */
data class WifiQrTarget(
    val name: String,
    val address: String,
    val board: String,
) {
    fun label(): String = name + if (board.isEmpty()) "" else " · $board"
}

/**
 * Parser for the QR formats used by the FAW VW Link / J-Link head-unit apps:
 *  - "WIFI:T:P2P;S:<name>;M:<mac>;H:<board>;;"  (Jetta J-Link "Android Wi-Fi")
 *  - JSON with a "P2P_Name" string                  (FAW VW Link)
 * Kept in our own code; behaviour mirrors what the working app accepts.
 */
object WifiQrTargetParser {
    private val MAC = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

    fun parse(raw: String?): WifiQrTarget? {
        if (raw == null || raw.length > 4096) return null
        val text = raw.trim()
        return if (text.startsWith("WIFI:")) parseWifiQr(text) else parseJsonQr(text)
    }

    private fun parseWifiQr(text: String): WifiQrTarget? {
        if (!text.endsWith(";;")) return null
        val fields = HashMap<String, String>()
        val current = StringBuilder()
        var escaping = false
        for (i in 5 until text.length) {
            val c = text[i]
            if (c.isISOControl()) return null
            when {
                escaping -> { current.append(c); escaping = false }
                c == '\\' -> escaping = true
                c == ';' -> {
                    putField(fields, current.toString()) ?: return null
                    current.setLength(0)
                }
                else -> current.append(c)
            }
        }
        if (escaping || current.isNotEmpty()) return null
        if (fields["T"] != "P2P") return null

        val name = fields["S"] ?: return null
        val mac = fields["M"]?.lowercase() ?: return null
        val board = fields["H"] ?: ""
        if (name.isBlank() || name.length > 128) return null
        if (!MAC.matches(mac)) return null
        if (mac == "00:00:00:00:00:00" || mac == "ff:ff:ff:ff:ff:ff") return null
        // unicast MAC only (low bit of the first octet cleared)
        if ((mac.substring(0, 2).toInt(16) and 1) != 0) return null
        if (board.length > 64) return null
        return WifiQrTarget(name, mac, board)
    }

    private fun putField(fields: MutableMap<String, String>, field: String): Boolean? {
        if (field.isEmpty()) return true
        // Field is "<one-char key>:<value>".
        if (field.length < 3 || field[1] != ':') return null
        val key = field.substring(0, 1)
        if (fields.containsKey(key)) return null
        fields[key] = field.substring(2)
        return true
    }

    private fun parseJsonQr(text: String): WifiQrTarget? {
        if (!text.startsWith("{")) return null
        val key = "\"P2P_Name\""
        val keyAt = text.indexOf(key)
        if (keyAt < 0) return null
        var i = keyAt + key.length
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != ':') return null
        i++
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != '"') return null
        i++
        val value = StringBuilder()
        while (i < text.length) {
            val c = text[i]
            when {
                c == '"' -> {
                    val name = value.toString().trim()
                    if (name.isEmpty() || name.length > 128) return null
                    if (name.any { it.isISOControl() }) return null
                    return WifiQrTarget(name, "", "")
                }
                c == '\\' && i + 1 < text.length -> {
                    i++
                    when (val e = text[i]) {
                        '"', '\\', '/' -> value.append(e)
                        'b' -> value.append('\b')
                        'f' -> value.append('\u000C')
                        'n' -> value.append('\n')
                        'r' -> value.append('\r')
                        't' -> value.append('\t')
                        'u' -> {
                            if (i + 4 >= text.length) return null
                            val hex = text.substring(i + 1, i + 5)
                            val code = hex.toIntOrNull(16) ?: return null
                            value.append(code.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                }
                else -> value.append(c)
            }
            i++
        }
        return null
    }
}
