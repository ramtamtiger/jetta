package dev.carbridge.jetabridge.core.diagnostics

import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory ring buffer for diagnostics.
 *
 * Every subsystem logs here. The buffer is bounded so a runaway channel cannot exhaust
 * memory, and secret-looking values are masked *before* the entry is stored, so an exported
 * log never contains a token even if a caller forgot to sanitise its message.
 */
class DiagLog(private val capacity: Int = 2_000) {

    enum class Level { DEBUG, INFO, WARN, ERROR }

    data class Entry(
        val timestamp: Instant,
        val level: Level,
        val tag: String,
        val message: String,
    ) {
        fun format(): String =
            "${TIME_FORMAT.format(timestamp.atOffset(ZoneOffset.UTC))} ${level.name.padEnd(5)} [$tag] $message"
    }

    private val buffer = ArrayDeque<Entry>(capacity)
    private val dropped = AtomicLong(0)
    private val listeners = mutableListOf<(Entry) -> Unit>()
    private var file: File? = null
    private var writer: FileWriter? = null

    @Synchronized
    fun log(level: Level, tag: String, message: String) {
        val entry = Entry(Instant.now(), level, tag, maskSecrets(message))
        if (buffer.size >= capacity) {
            buffer.removeFirst()
            dropped.incrementAndGet()
        }
        buffer.addLast(entry)
        persist(entry)
        listeners.toList().forEach { runCatching { it(entry) } }
    }

    /**
     * Starts appending every entry to [target]. The write is flushed immediately, so the last
     * lines before a crash are on disk even though the in-memory ring buffer dies with the
     * process.
     */
    @Synchronized
    fun attachFileSink(target: File) {
        if (writer != null) return
        runCatching {
            target.parentFile?.mkdirs()
            file = target
            writer = FileWriter(target, true)
        }
    }

    private fun persist(entry: Entry) {
        val out = writer ?: return
        runCatching {
            val stamp = FILE_TIME_FORMAT.format(entry.timestamp.atZone(ZoneId.systemDefault()))
            val lines = entry.message.split('\n')
            out.write("$stamp ${entry.level.name.padEnd(5)} [${entry.tag}] ${lines.first()}\n")
            lines.drop(1).forEach { line -> out.write("    $line\n") }
            out.flush()
        }
    }

    /** Last lines of the on-disk journal, across app restarts. */
    fun historyTail(maxLines: Int = 1_500): String? {
        val target = file ?: return null
        if (!target.exists()) return null
        return runCatching {
            target.readLines().takeLast(maxLines).joinToString("\n")
        }.getOrNull()
    }

    fun debug(tag: String, message: String) = log(Level.DEBUG, tag, message)
    fun info(tag: String, message: String) = log(Level.INFO, tag, message)
    fun warn(tag: String, message: String) = log(Level.WARN, tag, message)
    fun error(tag: String, message: String) = log(Level.ERROR, tag, message)

    @Synchronized
    fun snapshot(): List<Entry> = buffer.toList()

    @Synchronized
    fun clear() {
        buffer.clear()
        dropped.set(0)
        runCatching {
            writer?.close()
            file?.writeText("")
            file?.let { writer = FileWriter(it, true) }
        }
    }

    fun droppedCount(): Long = dropped.get()

    @Synchronized
    fun addListener(listener: (Entry) -> Unit) {
        listeners.add(listener)
    }

    @Synchronized
    fun removeListener(listener: (Entry) -> Unit) {
        listeners.remove(listener)
    }

    fun render(): String = buildString {
        val entries = snapshot()
        appendLine("# Jetta Bridge diagnostics")
        appendLine("# entries=${entries.size} dropped=${droppedCount()}")
        entries.forEach { appendLine(it.format()) }
    }

    companion object {
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
        private val FILE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS XXX")

        /**
         * Masks values that look like credentials.
         *
         * Two shapes are covered: `keyword=value` / `keyword: value`, and the bare
         * `Bearer <token>` form that real HTTP headers use. The pattern is intentionally
         * broad: a false positive costs one unreadable field in a log, a false negative
         * leaks a secret into a file the user is about to send us.
         */
        private val SECRET_PATTERN = Regex(
            """(?i)\b(token|secret|password|passwd|apikey|api_key|auth|authorization|cookie|salt)\b\s*[=:]\s*("[^"]*"|'[^']*'|\S+)""",
        )

        private val BEARER_PATTERN = Regex(
            """(?i)\b(bearer)\s+([A-Za-z0-9._~+/=\-]{8,})""",
        )

        fun maskSecrets(text: String): String {
            // Order matters: strip the bearer token first, otherwise the keyword rule below
            // consumes the word "Bearer" and leaves the token itself in the text.
            val withoutBearer = BEARER_PATTERN.replace(text) { match ->
                "${match.groupValues[1]} [redacted]"
            }
            return SECRET_PATTERN.replace(withoutBearer) { match ->
                "${match.groupValues[1]}=[redacted]"
            }
        }
    }
}
