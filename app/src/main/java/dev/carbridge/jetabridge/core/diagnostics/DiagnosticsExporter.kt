package dev.carbridge.jetabridge.core.diagnostics

import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Writes the in-memory log to a shareable, human-readable text file.
 *
 * The file goes into the app's own cache directory and is handed out through a
 * FileProvider, so no storage permission is needed and no other app can read it unless the
 * user explicitly shares it.
 */
object DiagnosticsExporter {

    private val FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .withZone(ZoneId.systemDefault())
    private val SAVED_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z")
        .withZone(ZoneId.systemDefault())
    private val ENTRY_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS XXX")

    fun export(context: Context, versionName: String): File {
        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val file = File(directory, "jetta-bridge-$versionName-${FILE_STAMP.format(Instant.now())}.txt")

        val entries = Diag.log.snapshot()
        val zone = ZoneId.systemDefault()
        val text = buildString {
            appendLine("Jetta Bridge — журнал диагностики")
            appendLine("Версия приложения: $versionName")
            appendLine("Сохранено: ${SAVED_STAMP.format(Instant.now())}")
            appendLine("Записей: ${entries.size}, потеряно при переполнении: ${Diag.log.droppedCount()}")
            appendLine("Часовой пояс: $zone")
            appendLine()
            appendLine("Уровни: DEBUG — подробности, INFO — событие, WARN — предупреждение, ERROR — ошибка")
            appendLine()
            appendLine("=== СОБЫТИЯ ===")
            if (entries.isEmpty()) {
                appendLine("(записей нет)")
            }
            entries.forEach { entry ->
                val stamp = ENTRY_STAMP.format(entry.timestamp.atZone(zone))
                val messageLines = entry.message.split('\n')
                appendLine("$stamp ${entry.level.name.padEnd(5)} [${entry.tag}] ${messageLines.first()}")
                messageLines.drop(1).forEach { line -> appendLine("    $line") }
            }
            Diag.log.historyTail()?.let { history ->
                appendLine()
                appendLine("=== ИСТОРИЯ НА ДИСКЕ (включая предыдущий запуск) ===")
                appendLine(DiagLog.maskSecrets(history))
            }
            CrashRecorder.lastCrash(context)?.let { crash ->
                appendLine()
                appendLine("=== ПОСЛЕДНИЙ СБОЙ ===")
                appendLine(DiagLog.maskSecrets(crash))
            }
            NativeLogTap.tail(context)?.let { sdkLog ->
                appendLine()
                appendLine("=== SDK LOGCAT (текущая сессия) ===")
                appendLine(DiagLog.maskSecrets(sdkLog))
            }
            val previousWasCrash = ExitJournal.lastExit(context)?.reason?.let { reason ->
                reason == ApplicationExitInfo.REASON_CRASH ||
                    reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                    reason == ApplicationExitInfo.REASON_ANR
            } == true
            if (previousWasCrash) {
                NativeLogTap.previousTail(context)?.let { previous ->
                    appendLine()
                    appendLine("=== SDK LOGCAT (сессия перед крашем) ===")
                    appendLine(DiagLog.maskSecrets(previous))
                }
            }
        }
        file.writeText(text)
        Diag.log.info("Diagnostics", "Exported ${file.name}")
        return file
    }

    /** Version name of the running app, without pulling BuildConfig into this package. */
    fun runningVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")

    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
