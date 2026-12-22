package dev.carbridge.jetabridge.core.diagnostics

import java.nio.charset.StandardCharsets

/**
 * Decodes the QingLink SDK's obfuscated Java/native log text.
 *
 * The SDK writes messages as `[[<mapped bytes>`, where the mapping table is the static
 * `d` field of `com.qinggan.qinglink.Log` (the same table the working 0.7.5 app uses).
 * Reflection keeps the decoder out of the SDK's own logging path; if the field is absent
 * the helper returns the original line unchanged.
 */
object SdkLogDecoder {
    private val inverse: ByteArray? = runCatching {
        val field = Class.forName("com.qinggan.qinglink.Log").getDeclaredField("d")
        field.isAccessible = true
        val table = field.get(null) as ByteArray
        if (table.size != 256) return@runCatching null
        val seen = BooleanArray(256)
        val result = ByteArray(256)
        for (i in table.indices) {
            val value = table[i].toInt() and 0xFF
            if (seen[value]) return@runCatching null
            seen[value] = true
            result[value] = i.toByte()
        }
        result
    }.getOrNull()

    fun decode(text: String): String {
        val map = inverse ?: return text
        val marker = text.indexOf("[[")
        if (marker < 0) return text
        return runCatching {
            val encoded = text.substring(marker + 2).toByteArray(StandardCharsets.UTF_8)
            for (i in encoded.indices) {
                encoded[i] = map[encoded[i].toInt() and 0xFF]
            }
            text.substring(0, marker) + String(encoded, StandardCharsets.UTF_8)
        }.getOrDefault(text)
    }
}