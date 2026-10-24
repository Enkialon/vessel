package dev.vhyng.virtualengine.host

import java.io.File
import android.os.Process
import android.system.Os
import java.util.concurrent.ConcurrentHashMap

internal object GuestProcesses {
    private val guestSuffix = Regex(":guest([0-3])")
    private data class Identity(val generation: Long, val pid: Int, val startTime: String)
    private val claimed = ConcurrentHashMap<Int, Identity>()

    fun track(slotId: Int, generation: Long, pid: Int): Boolean {
        if (runCatching { Os.stat("/proc/$pid").st_uid }.getOrNull() != Process.myUid()) return false
        val start = startTime(pid) ?: return false
        claimed[slotId] = Identity(generation, pid, start)
        return true
    }

    fun forget(slotId: Int, generation: Long, pid: Int) {
        claimed.computeIfPresent(slotId) { _, value ->
            if (value.generation == generation && value.pid == pid) null else value
        }
    }

    fun aliveSlots(): Set<Int> {
        val alive = mutableSetOf<Int>()
        claimed.forEach { (slot, identity) ->
            if (startTime(identity.pid) == identity.startTime) alive += slot
        }
        val proc = File("/proc").listFiles() ?: return alive
        for (dir in proc) {
            if (dir.name.toIntOrNull() == null) continue
            if (runCatching { Os.stat(dir.path).st_uid }.getOrNull() != Process.myUid()) continue
            val command = readCommand(File(dir, "cmdline")) ?: continue
            val match = guestSuffix.find(command) ?: continue
            alive += match.groupValues[1].toInt()
        }
        return alive
    }

    fun stillAlive(pid: Int, slotId: Int): Boolean {
        if (pid <= 0) return false
        claimed[slotId]?.takeIf { it.pid == pid }?.let { return startTime(pid) == it.startTime }
        val command = readCommand(File("/proc/$pid/cmdline")) ?: return false
        return command.contains(":guest$slotId")
    }

    private fun startTime(pid: Int): String? = runCatching {
        val fields = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(Regex("\\s+"))
        if (fields.firstOrNull() in listOf("Z", "X")) null else fields.getOrNull(19)
    }.getOrNull()

    private fun readCommand(file: File): String? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}
