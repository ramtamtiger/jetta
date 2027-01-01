package dev.carbridge.jetabridge.core.sandbox

import android.content.Context
import android.content.pm.PackageManager
import dev.carbridge.jetabridge.core.diagnostics.Diag
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Thin Shizuku wrapper used by the sandbox settings and privileged shell helper. */
object ShizukuSupport {
    private const val TAG = "Shizuku"
    private const val MAX_OUTPUT_CHARS = 64 * 1024
    private const val DEFAULT_TIMEOUT_MS = 8_000L
    const val REQUEST_CODE = 4107

    fun isAvailable(): Boolean = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean {
        if (!isAvailable()) return false
        return runCatching {
            rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermission() {
        if (!isAvailable()) return
        runCatching { rikka.shizuku.Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { Diag.log.warn(TAG, "SHIZUKU_REQUEST_FAILED ${it.message}") }
    }

    fun addPermissionListener(listener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener) {
        if (!isAvailable()) return
        runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(listener) }
    }

    fun removePermissionListener(listener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener) {
        runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(listener) }
    }

    fun openManager(context: Context) {
        val intent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.manager")
        if (intent == null) {
            Diag.log.warn(TAG, "SHIZUKU_MANAGER_NOT_INSTALLED")
            return
        }
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Diag.log.warn(TAG, "SHIZUKU_MANAGER_OPEN_FAILED ${it.message}") }
    }

    /**
     * Runs a command through Shizuku's privileged shell.
     *
     * stdout and stderr are drained concurrently on reader threads, otherwise a command that
     * writes more than the pipe buffer to stderr while we block reading stdout deadlocks, and
     * the wait is bounded so a stuck shell command cannot freeze the caller forever.
     *
     * @return exit code and merged stdout/stderr, or null when Shizuku is unavailable/failed.
     */
    fun exec(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Pair<Int, String>? {
        if (!isAvailable()) {
            Diag.log.warn(TAG, "SHIZUKU_PING_FALSE command=${command.take(120)}")
            return null
        }
        if (!hasPermission()) {
            Diag.log.warn(TAG, "SHIZUKU_EXEC_NULL reason=no-permission command=${command.take(120)}")
            return null
        }
        return try {
            // Shizuku.newProcess is private in API 13; invoke reflectively.
            val method = rikka.shizuku.Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            )
            method.isAccessible = true
            val process = method.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null,
            ) as Process
            val outBuffer = StringBuilder()
            val errBuffer = StringBuilder()
            val outReader = drain(process.inputStream, outBuffer)
            val errReader = drain(process.errorStream, errBuffer)
            // Do NOT call process.waitFor(timeoutMs, TimeUnit): Shizuku's remote Process
            // throws IllegalArgumentException("process hasn't exited") from exitValue(),
            // which the timed default implementation does not catch (it expects
            // IllegalThreadStateException). The blocking waitFor() is implemented properly
            // by the remote process; run it on a helper thread to keep our timeout.
            val finished = awaitExit(process, timeoutMs)
            if (!finished) {
                runCatching { process.destroy() }
                outReader.join(250)
                errReader.join(250)
                Diag.log.warn(TAG, "SHIZUKU_EXEC_NULL reason=timeout command=${command.take(120)}")
                Diag.log.warn(
                    TAG,
                    "SHIZUKU_SHELL_TIMEOUT timeoutMs=$timeoutMs command=${command.take(140)}",
                )
                return Pair(-1, "TIMEOUT after ${timeoutMs}ms")
            }
            outReader.join(500)
            errReader.join(500)
            val output = synchronized(outBuffer) { outBuffer.toString() }.trim()
            val err = synchronized(errBuffer) { errBuffer.toString() }.trim()
            val text = (output + (if (err.isBlank()) "" else "\n$err")).trim()
            val exit = runCatching { process.exitValue() }.getOrElse {
                Diag.log.warn(TAG, "SHIZUKU_EXEC_NULL reason=exit-value-unavailable ${it.javaClass.simpleName}: ${it.message}")
                return null
            }
            Pair(exit, text)
        } catch (t: Throwable) {
            val cause = if (t is InvocationTargetException) t.targetException ?: t else t
            Diag.log.warn(TAG, "SHIZUKU_SHELL_FAILED ${cause.javaClass.simpleName}: ${cause.message}")
            cause.stackTraceToString().lineSequence().take(8).forEach { line ->
                Diag.log.warn(TAG, "  $line")
            }
            null
        }
    }

    /** Waits with a timeout using the remote Process's blocking waitFor(), never isAlive/exitValue early. */
    private fun awaitExit(process: Process, timeoutMs: Long): Boolean {
        val done = CountDownLatch(1)
        val waiter = Thread({
            try {
                process.waitFor()
            } catch (_: Throwable) {
            } finally {
                done.countDown()
            }
        }, "shizuku-wait").apply {
            isDaemon = true
            start()
        }
        return try {
            val ok = done.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!ok) runCatching { process.destroy() }
            ok
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { process.destroy() }
            false
        }
    }

    private fun drain(stream: InputStream, target: StringBuilder): Thread {
        val thread = Thread({
            try {
                stream.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        synchronized(target) {
                            val room = MAX_OUTPUT_CHARS - target.length
                            if (room > 0) target.append(buffer, 0, minOf(read, room))
                        }
                    }
                }
            } catch (_: Throwable) {
                // Stream closed after destroy/timeout; nothing useful to report here.
            }
        }, "shizuku-shell-reader").apply {
            isDaemon = true
            start()
        }
        return thread
    }

    /** Backwards-compatible text-only shell helper. */
    fun shell(command: String): String? = exec(command)?.second
}
