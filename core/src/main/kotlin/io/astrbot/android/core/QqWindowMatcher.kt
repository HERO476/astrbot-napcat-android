package io.astrbot.android.core

data class XWindowInfo(
    val id: String,
    val title: String,
    val className: String,
    val width: Int,
    val height: Int,
    val geometry: String,
)

/** Pure parsers for diagnosing and identifying the QQ/X11 window without trusting one title spelling. */
object QqWindowMatcher {
    private val treeLine = Regex("""^\s*(0x[0-9a-fA-F]+)\s+(?:"([^"]*)"|\(has no name\)):\s*(?:\(([^)]*)\))?\s*(\d+)x(\d+)\+(-?\d+)\+(-?\d+)""")
    private val viewable = Regex("""Map State:\s*IsViewable""")
    private val psLine = Regex("""^\s*(\d+)\s+(.*)$""")

    fun parseTree(output: String): List<XWindowInfo> = output.lineSequence().mapNotNull { line ->
        val match = treeLine.find(line) ?: return@mapNotNull null
        val classes = match.groupValues[3].split(' ').joinToString(" ") { it.trim('"') }.trim()
        XWindowInfo(
            id = match.groupValues[1],
            title = match.groupValues[2],
            className = classes,
            width = match.groupValues[4].toIntOrNull() ?: 0,
            height = match.groupValues[5].toIntOrNull() ?: 0,
            geometry = "${match.groupValues[4]}x${match.groupValues[5]}+${match.groupValues[6]}+${match.groupValues[7]}",
        )
    }.toList()

    fun isViewable(xwininfoIdOutput: String): Boolean = viewable.containsMatchIn(xwininfoIdOutput)

    fun parseXprop(output: String): Map<String, String> = output.lineSequence().mapNotNull { line ->
        val index = line.indexOf('=')
        if (index <= 0) return@mapNotNull null
        val key = line.substring(0, index).substringBefore('(').trim()
        val value = line.substring(index + 1).trim()
        if (key.isBlank()) null else key to value
    }.toMap()

    fun windowPid(xprop: Map<String, String>): Long? =
        xprop["_NET_WM_PID"]?.let { Regex("""\d+""").find(it)?.value?.toLongOrNull() }

    fun parseProcesses(psOutput: String): Map<Long, String> = psOutput.lineSequence().mapNotNull { line ->
        val match = psLine.find(line) ?: return@mapNotNull null
        val pid = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
        pid to match.groupValues[2]
    }.toMap()

    fun qqProcessIds(psOutput: String, binaryPath: String = "/opt/QQ/qq"): Set<Long> {
        data class Row(val pid: Long, val ppid: Long?, val args: String)
        val rows = psOutput.lineSequence().mapNotNull { line ->
            val match = Regex("""^\s*(\d+)\s+(\d+)\s+(.*)$""").find(line)
            if (match != null) {
                Row(match.groupValues[1].toLongOrNull() ?: return@mapNotNull null,
                    match.groupValues[2].toLongOrNull(), match.groupValues[3])
            } else {
                val simple = psLine.find(line) ?: return@mapNotNull null
                Row(simple.groupValues[1].toLongOrNull() ?: return@mapNotNull null, null, simple.groupValues[2])
            }
        }.toList()
        val direct = rows.filter { it.args.contains(binaryPath) || it.args.contains("opt/QQ/qq") }.map { it.pid }.toMutableSet()
        if (direct.isEmpty()) return emptySet()
        // Include QQ's Electron child processes by walking parent links.
        var changed = true
        while (changed) {
            changed = false
            rows.forEach { row ->
                if (row.pid !in direct && row.ppid != null && row.ppid in direct) {
                    direct.add(row.pid)
                    changed = true
                }
            }
        }
        return direct
    }

    fun matches(window: XWindowInfo, pid: Long?, qqPids: Set<Long>, minSize: Int = 120): Boolean {
        if (window.width < minSize || window.height < minSize) return false
        if (pid != null && qqPids.isNotEmpty() && pid in qqPids) return true
        val label = "${window.title} ${window.className}".lowercase()
        return label.contains("qq") || label.contains("linuxqq")
    }
}
