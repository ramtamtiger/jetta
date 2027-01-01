package dev.carbridge.jetabridge.core.sandbox

import android.graphics.Rect

internal data class StackTask(
    val rootTaskId: Int,
    val taskId: Int,
    val displayId: Int,
    val component: String,
    val bounds: Rect? = null,
)

internal fun parseStacks(output: String): List<StackTask> {
    if (output.lineSequence().any { it.trimStart().startsWith("Display #") }) {
        return parseActivityHistory(output)
    }
    val result = ArrayList<StackTask>()
    var rootId = -1
    var rootDisplay = -1
    val rootRe = Regex("(?:RootTask|Stack|Task) id=(\\d+).*?displayId=(-?\\d+)")
    val taskRe = Regex(
        "taskId=(\\d+):\\s+(\\S+)(?: bounds=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\])?",
    )
    for (line in output.lineSequence()) {
        val rm = rootRe.find(line)
        if (rm != null) {
            rootId = rm.groupValues[1].toIntOrNull() ?: -1
            rootDisplay = rm.groupValues[2].toIntOrNull() ?: -1
            continue
        }
        val tm = taskRe.find(line)
        if (tm != null && rootDisplay >= 0) {
            val g = tm.groupValues
            val bounds = if (g[3].isNotEmpty()) {
                val l = g[3].toIntOrNull()
                val t = g[4].toIntOrNull()
                val r = g[5].toIntOrNull()
                val b = g[6].toIntOrNull()
                if (l != null && t != null && r != null && b != null) Rect(l, t, r, b) else null
            } else {
                null
            }
            result.add(
                StackTask(
                    rootTaskId = rootId,
                    taskId = g[1].toIntOrNull() ?: continue,
                    displayId = rootDisplay,
                    component = g[2],
                    bounds = bounds,
                ),
            )
        }
    }
    return result
}

// Only accept history entries within a matching Task on an explicit display.
// Resumed-activity summaries and entries from other users are not launch evidence.
private fun parseActivityHistory(output: String): List<StackTask> {
    val displayHeader = Regex("""^\s*Display #(\d+)\b""")
    val taskHeader = Regex("""^(\s*)\* Task\{[^#]*#(\d+)\b""")
    val history = Regex("""^\s*\* Hist\s+#\d+:\s+ActivityRecord\{\S+ u0 (\S+/\S+) t(\d+)\}""")
    var display = -1
    var root = -1
    var rootIndent = Int.MAX_VALUE
    var task = -1
    val entries = mutableListOf<StackTask>()
    for (line in output.lineSequence()) {
        val header = displayHeader.find(line)
        if (header != null) {
            display = header.groupValues[1].toIntOrNull() ?: -1
            task = -1
            rootIndent = Int.MAX_VALUE
            continue
        }
        if (display < 0) continue
        val node = taskHeader.find(line)
        if (node != null) {
            task = node.groupValues[2].toIntOrNull() ?: -1
            val indent = node.groupValues[1].length
            if (indent <= rootIndent) {
                root = task
                rootIndent = indent
            }
            continue
        }
        val record = history.find(line) ?: continue
        if (root >= 0 && task >= 0 && task == record.groupValues[2].toIntOrNull()) {
            entries.add(StackTask(root, task, display, record.groupValues[1]))
            task = -1
        }
    }
    return entries
}
