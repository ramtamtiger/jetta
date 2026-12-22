package dev.carbridge.jetabridge.core.diagnostics

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the stack trace of an uncaught exception before the process dies.
 *
 * Android's own crash dialog is not always visible and logcat is gone after the app
 * restarts, so a crash that happens once looks identical to "it just closed". This handler
 * writes the trace to a file in app storage and into the diagnostics ring buffer, which the
 * user can then export and send.
 *
 * The handler deliberately does as little as possible: no allocation-heavy work, no I/O
 * beyond one small file, and it always chains to the previous handler so the system still
 * reports the crash normally.
 */
object CrashRecorder {

    private const val DIR = "crashes"
    private const val LAST_CRASH = "last-crash.txt"
    private const val TAG = "Crash"

    @Volatile
    private var installed = false

    /** Installs the handler once per process. */
    fun install(context: Context) {
        if (installed) return
        installed = true

        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(appContext, thread, error) }
            // Let the platform handle it as usual so the crash is still reported.
            previous?.uncaughtException(thread, error)
        }
    }

    private fun record(context: Context, thread: Thread, error: Throwable) {
        val stack = StringWriter().also { writer ->
            PrintWriter(writer).use { error.printStackTrace(it) }
        }.toString()

        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val body = buildString {
            appendLine("time=$stamp")
            appendLine("thread=${thread.name}")
            appendLine("type=${error.javaClass.name}")
            appendLine("message=${error.message}")
            appendLine("step=${Diag.lastStep}")
            appendLine("version=${DiagnosticsExporter.runningVersion(context)}")
            appendLine("--- stack ---")
            append(stack)
        }

        runCatching {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            File(dir, LAST_CRASH).writeText(body)
        }

        // The log line is what ends up in an exported diagnostics file.
        Diag.log.error(TAG, "CRASH ${error.javaClass.name}: ${error.message}")
        Diag.log.error(TAG, "CRASH_STEP=${Diag.lastStep}")
        stack.lineSequence().take(200).forEach { line ->
            if (line.isNotBlank()) Diag.log.error(TAG, "  $line")
        }
    }

    /** Contents of the last recorded crash, or null when there is none. */
    fun lastCrash(context: Context): String? {
        val file = File(File(context.filesDir, DIR), LAST_CRASH)
        return if (file.exists()) runCatching { file.readText() }.getOrNull() else null
    }

    fun clear(context: Context) {
        runCatching { File(File(context.filesDir, DIR), LAST_CRASH).delete() }
    }
}
