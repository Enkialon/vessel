package dev.vhyng.virtualengine.host

import java.io.File

internal object GuestProcesses {
    private val guestSuffix = Regex(":guest([0-3])")

    fun aliveSlots(): Set<Int> {
        val alive = mutableSetOf<Int>()
        val proc = File("/proc").listFiles() ?: return alive
        for (dir in proc) {
            if (dir.name.toIntOrNull() == null) continue
            val command = readCommand(File(dir, "cmdline")) ?: continue
            val match = guestSuffix.find(command) ?: continue
            alive += match.groupValues[1].toInt()
        }
        return alive
    }

    fun stillAlive(pid: Int, slotId: Int): Boolean {
        if (pid <= 0) return false
        val command = readCommand(File("/proc/$pid/cmdline")) ?: return false
        return command.contains(":guest$slotId")
    }

    private fun readCommand(file: File): String? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}
