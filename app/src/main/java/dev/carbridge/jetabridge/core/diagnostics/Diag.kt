package dev.carbridge.jetabridge.core.diagnostics

/**
 * Process-wide diagnostics sink.
 *
 * A single instance is intentional: the accessibility service, the transport, the mirror
 * engine and the UI all append to the same ring buffer, so an exported log tells one
 * chronological story instead of several unrelated ones.
 */
object Diag {
    val log: DiagLog = DiagLog()

    /** Last high-level step, included in a crash record before the stack trace. */
    @Volatile
    var lastStep: String = "app_start"

    fun markStep(step: String) {
        lastStep = step
    }

    /** Identity line written once at startup so a log is always attributable. */
    fun buildIdentity(versionName: String, versionCode: Int, transport: String): String =
        "APP_BUILD version=$versionName($versionCode) transport=$transport ui=compose mirrorTouch=accessibility"
}
