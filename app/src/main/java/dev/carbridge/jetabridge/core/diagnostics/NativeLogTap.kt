package dev.carbridge.jetabridge.core.diagnostics

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileWriter
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort capture of the app's own logcat, where the QingLink native SDK
 * (`CoreLog.cpp:nslog`, `CastManager.cpp`, `BaseConnecter.cpp`, ...) writes.
 *
 * Android does not offer a Java callback for C++ `__android_log_print`. Reading logcat for
 * our own PID usually works on Android 7+, but some firmware blocks even that. Failure must
 * never affect the link, so this class only records one diagnostic warning and stops.
 *
 * The file is truncated at process start and read with `logcat -T <now>`, so an export
 * never shows a stale buffer from a previous run. Every accepted line is flushed immediately.
 */
object NativeLogTap {
    private const val TAG = "NativeLogTap"
    private const val FILE_NAME = "sdk-native.txt"
    private const val PREV_FILE_NAME = "sdk-native-prev.txt"

    private val started = AtomicBoolean(false)

    private val interesting = Regex(
        """(?i)(QingLink|CoreLog|CastManager|BaseConnecter|TransportCore|LinkServer|QingCast|QingP2P|JettaLink|nslog|Fatal signal|Abort message|SIGABRT|SIGSEGV|AndroidRuntime|FATAL EXCEPTION|tombstone)""",
    )

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        val dir = File(app.filesDir, "diagnostics").apply { mkdirs() }
        val file = File(dir, FILE_NAME)
        val now = Date()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(now)
        // Preserve the previous process's native log for crash diagnosis, but never mix it
        // into the current session. Export labels the two blocks separately.
        runCatching {
            if (file.exists() && file.length() > 0L) {
                file.copyTo(File(dir, PREV_FILE_NAME), overwrite = true)
            }
        }
        runCatching {
            file.writeText(
                "=== SDK LOGCAT session $stamp pid=${android.os.Process.myPid()} ===\n",
            )
        }

        Thread({
            var process: Process? = null
            try {
                val logcatFrom = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                process = ProcessBuilder(
                    "/system/bin/logcat",
                    "-v", "threadtime",
                    "-T", logcatFrom,
                    "--pid=${android.os.Process.myPid()}",
                ).redirectErrorStream(true).start()

                FileWriter(file, true).use { out ->
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (true) {
                            val raw = reader.readLine() ?: break
                            val lower = raw.lowercase()
                            if (raw.contains("logcat:", ignoreCase = true) &&
                                (lower.contains("permission") || lower.contains("not allowed") ||
                                    lower.contains("invalid") || lower.contains("failed"))
                            ) {
                                Diag.log.warn(TAG, "SDK_LOGCAT_UNAVAILABLE ${raw.take(200)}")
                                break
                            }
                            val line = SdkLogDecoder.decode(raw)
                            if (!interesting.containsMatchIn(line)) continue
                            out.append(line).append('\n')
                            out.flush()
                        }
                    }
                }
                val code = runCatching { process.waitFor() }.getOrDefault(-1)
                Diag.log.info(TAG, "SDK_LOGCAT_STOPPED code=$code")
            } catch (t: Throwable) {
                Diag.log.warn(TAG, "SDK_LOGCAT_UNAVAILABLE ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { process?.destroy() }
            }
        }, "qinglink-sdk-logcat").apply { isDaemon = true }.start()
    }

    /** Last lines of the current session's native capture, or null when there is none. */
    fun tail(context: Context, maxLines: Int = 2_000): String? =
        tailFile(File(File(context.filesDir, "diagnostics"), FILE_NAME), maxLines)

    /** Native log of the process before the current one (for crash diagnosis). */
    fun previousTail(context: Context, maxLines: Int = 2_000): String? =
        tailFile(File(File(context.filesDir, "diagnostics"), PREV_FILE_NAME), maxLines)

    private fun tailFile(file: File, maxLines: Int): String? {
        if (!file.exists() || file.length() == 0L) return null
        return runCatching {
            val lines = file.readLines()
            if (lines.size > maxLines) {
                lines.takeLast(maxLines).joinToString("\n")
            } else {
                lines.joinToString("\n")
            }
        }.getOrNull()
    }

    fun clear(context: Context) {
        val dir = File(context.filesDir, "diagnostics")
        runCatching { File(dir, FILE_NAME).delete() }
        runCatching { File(dir, PREV_FILE_NAME).delete() }
    }
}