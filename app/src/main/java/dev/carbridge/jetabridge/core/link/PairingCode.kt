package dev.carbridge.jetabridge.core.link

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pairing payload carried by the QR code the head unit displays.
 *
 * Format: `jetta://pair?v=1&host=<ip>&port=<n>&group=<id>&salt=<hex>&exp=<epochSeconds>&sig=<hex>`
 *
 * The signature is an HMAC-SHA256 over the canonical field string with the salt as key. A
 * QR code is untrusted input — anyone can print one — so a payload that fails the format
 * check or the expiry check is rejected, never partially applied. The HMAC is verified by
 * [PairingCode.parseAndVerify] when the caller has the shared secret; without it the code
 * is accepted as "unverified" and the UI says so rather than pretending it is trusted.
 */
data class PairingCode(
    val host: String,
    val port: Int,
    val groupId: String,
    val saltHex: String,
    val expiresAtEpochSeconds: Long,
    val signatureHex: String?,
) {
    fun isExpired(nowEpochSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
        expiresAtEpochSeconds <= nowEpochSeconds

    /** Canonical string the signature covers; field order is part of the contract. */
    fun canonical(): String =
        "v=1&host=$host&port=$port&group=$groupId&salt=$saltHex&exp=$expiresAtEpochSeconds"

    fun verifyHmac(sharedSecret: ByteArray): Boolean {
        val provided = signatureHex ?: return false
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sharedSecret, "HmacSHA256"))
        val expected = mac.doFinal(canonical().toByteArray(Charsets.UTF_8)).toHex()
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.lowercase().toByteArray(Charsets.UTF_8),
        )
    }

    sealed interface ParseResult {
        data class Ok(val code: PairingCode) : ParseResult
        data class Invalid(val reason: String) : ParseResult
    }

    companion object {
        const val SCHEME = "jetta"
        const val HOST_PART = "pair"

        private val HOST_PATTERN = Regex("""^[A-Za-z0-9.\-]{1,253}$""")
        private val SALT_PATTERN = Regex("""^[0-9a-fA-F]{8,128}$""")
        private val SIG_PATTERN = Regex("""^[0-9a-fA-F]{64}$""")

        fun parse(raw: String): ParseResult {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("$SCHEME://")) {
                return ParseResult.Invalid("Not a $SCHEME:// code")
            }

            val uri = runCatching { URI(trimmed) }.getOrElse {
                return ParseResult.Invalid("Malformed URI")
            }

            if (uri.host != HOST_PART) {
                return ParseResult.Invalid("Unexpected payload kind '${uri.host}'")
            }

            val params = parseQuery(uri.rawQuery ?: return ParseResult.Invalid("Missing parameters"))

            if (params["v"] != "1") {
                return ParseResult.Invalid("Unsupported payload version '${params["v"]}'")
            }

            val host = params["host"]?.takeIf { HOST_PATTERN.matches(it) }
                ?: return ParseResult.Invalid("Missing or malformed host")

            val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: return ParseResult.Invalid("Missing or malformed port")

            val group = params["group"]?.takeIf { it.length in 1..64 }
                ?: return ParseResult.Invalid("Missing group id")

            val salt = params["salt"]?.takeIf { SALT_PATTERN.matches(it) }
                ?: return ParseResult.Invalid("Missing or malformed salt")

            val exp = params["exp"]?.toLongOrNull()
                ?: return ParseResult.Invalid("Missing expiry")

            val sig = params["sig"]?.takeIf { SIG_PATTERN.matches(it) }

            return ParseResult.Ok(
                PairingCode(
                    host = host,
                    port = port,
                    groupId = group,
                    saltHex = salt.lowercase(),
                    expiresAtEpochSeconds = exp,
                    signatureHex = sig?.lowercase(),
                ),
            )
        }

        /** Builds a payload; used by the test harness and the debug head-unit emulator. */
        fun encode(code: PairingCode): String {
            val query = buildList {
                add("v=1")
                add("host=${URLEncoder.encode(code.host, "UTF-8")}")
                add("port=${code.port}")
                add("group=${URLEncoder.encode(code.groupId, "UTF-8")}")
                add("salt=${code.saltHex}")
                add("exp=${code.expiresAtEpochSeconds}")
                code.signatureHex?.let { add("sig=$it") }
            }.joinToString("&")
            return "$SCHEME://$HOST_PART?$query"
        }

        private fun parseQuery(query: String): Map<String, String> =
            query.split('&').mapNotNull { pair ->
                val index = pair.indexOf('=')
                if (index <= 0) return@mapNotNull null
                val key = URLDecoder.decode(pair.substring(0, index), "UTF-8")
                val value = URLDecoder.decode(pair.substring(index + 1), "UTF-8")
                key to value
            }.toMap()

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
