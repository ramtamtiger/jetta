package dev.carbridge.jetabridge.core.link

/**
 * Parses and validates what the user typed into the address field.
 *
 * Two problems this solves, both seen in a real log:
 *
 * 1. `10.46.0.237` was submitted as `10.46.0237` — one dot lost while typing — and the app
 *    spent six connection attempts on an address that can never work.
 * 2. The user then corrected the field, but the running retry loop kept using the old value.
 *
 * So the address is validated *before* a connection starts, and the error names the actual
 * problem instead of "could not connect".
 */
object HostAddress {

    sealed interface Result {
        data class Valid(val host: String) : Result
        data class Invalid(val reason: String) : Result
    }

    private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val HOSTNAME = Regex("""^[A-Za-z0-9]([A-Za-z0-9\-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9\-]{0,61}[A-Za-z0-9])?)*$""")

    /**
     * Normalises common typing slips and validates the result.
     *
     * Accepts an optional `host:port` form so pasting a whole endpoint works.
     */
    fun parse(raw: String): Result {
        var text = raw.trim()
        if (text.isEmpty()) return Result.Invalid("Address is empty")

        // Strip a pasted scheme and path: "http://10.0.0.1:5000/" -> "10.0.0.1:5000"
        text = text.removePrefix("http://").removePrefix("https://").removePrefix("tcp://")
        text = text.substringBefore('/')

        // Take an explicit port if the user pasted one.
        val colon = text.lastIndexOf(':')
        if (colon > 0 && text.count { it == ':' } == 1) {
            val portPart = text.substring(colon + 1)
            if (portPart.all(Char::isDigit) && portPart.isNotEmpty()) {
                text = text.substring(0, colon)
            }
        }

        // A dot swallowed by a numeric keyboard leaves "10.46.0237" — two dots instead of
        // three. That cannot be repaired reliably, so it is rejected with a message that says
        // what to check rather than a generic "could not connect" after six retries.
        val ipMatch = IPV4.matchEntire(text)
        if (ipMatch != null) {
            val parts = ipMatch.groupValues.drop(1)
            if (parts.any { it.length > 3 }) {
                return Result.Invalid("Looks like a dot is missing in '$text'")
            }
            val octets = parts.map { it.toIntOrNull() }
            if (octets.any { it == null || it > 255 }) {
                return Result.Invalid("Each part of the IP address must be 0-255: '$text'")
            }
            return Result.Valid(text)
        }

        // Anything made only of digits and dots is meant to be an IP address, so a failed
        // IPv4 parse is a typo, not a hostname. Without this branch "10.46.0237" would pass
        // the hostname rule below and be handed to the socket as a name.
        if (text.all { it.isDigit() || it == '.' }) {
            return Result.Invalid("Looks like a dot is missing in '$text'")
        }

        if (!HOSTNAME.matches(text)) {
            return Result.Invalid("'$text' is not a valid address")
        }
        return Result.Valid(text)
    }

    /** Parses a port field; returns null when it is not a usable TCP port. */
    fun parsePort(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }
}
