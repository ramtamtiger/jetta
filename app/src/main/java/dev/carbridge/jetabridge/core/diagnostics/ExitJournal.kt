package dev.carbridge.jetabridge.core.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/**
 * Reports why the previous run of the app ended.
 *
 * A foreground service that talks to a car is killed for reasons the user never sees: the OS
 * reclaims memory, the battery optimiser stops it, the user swipes it away, or the process
 * crashes. Without this, the next launch looks identical in every case and a real crash is
 * indistinguishable from a normal stop.
 *
 * Only Android 11 (API 30) and newer keep this history. On older versions the class reports
 * that the information is unavailable rather than guessing.
 */
object ExitJournal {

    data class PreviousExit(
        val reason: Int,
        val reasonLabel: String,
        val timestampMs: Long,
        val description: String?,
        val importance: Int,
        val pssKiB: Long,
        val rssKiB: Long,
        val trace: String?,
    )

    /** Most recent exit, or null when the platform cannot report it or there is none. */
    fun lastExit(context: Context): PreviousExit? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val records = runCatching {
            manager.getHistoricalProcessExitReasons(context.packageName, 0, 1)
        }.getOrNull() ?: return null

        val record = records.firstOrNull() ?: return null
        val trace = if (record.reason == ApplicationExitInfo.REASON_CRASH ||
            record.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            record.reason == ApplicationExitInfo.REASON_ANR
        ) {
            runCatching {
                record.traceInputStream?.bufferedReader()?.use { reader ->
                    reader.readText().take(60_000)
                }
            }.getOrNull()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        return PreviousExit(
            reason = record.reason,
            reasonLabel = labelFor(record.reason),
            timestampMs = record.timestamp,
            description = record.description,
            importance = record.importance,
            pssKiB = record.pss,
            rssKiB = record.rss,
            trace = trace,
        )
    }

    /** Writes the previous exit into the diagnostics log, once, at startup. */
    fun logLastExit(context: Context) {
        val exit = lastExit(context)
        if (exit == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Diag.log.debug("ExitJournal", "PROCESS_EXIT_HISTORY empty")
            } else {
                Diag.log.debug("ExitJournal", "PROCESS_EXIT_HISTORY_UNAVAILABLE api=${Build.VERSION.SDK_INT}")
            }
            return
        }

        val line = buildString {
            append("PROCESS_PREVIOUS_EXIT reason=")
            append(exit.reasonLabel)
            append(" timeMs=")
            append(exit.timestampMs)
            append(" importance=${exit.importance} pssKiB=${exit.pssKiB} rssKiB=${exit.rssKiB}")
            exit.description?.takeIf { it.isNotBlank() }?.let {
                append(" detail=")
                append(it.take(200))
            }
        }
        // A crash is worth waking someone up about; a normal stop is not.
        if (exit.reason == ApplicationExitInfo.REASON_CRASH ||
            exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            exit.reason == ApplicationExitInfo.REASON_ANR
        ) {
            Diag.log.error("ExitJournal", line)
            exit.trace?.let { trace ->
                Diag.log.error("ExitJournal", "PROCESS_PREVIOUS_EXIT_TRACE")
                trace.lineSequence().take(200).forEach { traceLine ->
                    if (traceLine.isNotBlank()) Diag.log.error("ExitJournal", "  $traceLine")
                }
            }
        } else {
            Diag.log.info("ExitJournal", line)
        }
    }

    private fun labelFor(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        else -> "unknown($reason)"
    }
}
