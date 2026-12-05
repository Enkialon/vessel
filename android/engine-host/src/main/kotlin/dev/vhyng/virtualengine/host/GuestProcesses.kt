package dev.vhyng.virtualengine.host

import java.io.File
import android.os.Process
import android.system.Os
import android.system.ErrnoException
import android.system.OsConstants
import java.util.concurrent.ConcurrentHashMap

internal object GuestProcesses {
    private val guestSuffix = Regex(":guest(?:Legacy)?([0-3])")
    private data class Identity(val generation: Long, val pid: Int, val startTime: String, val legacyNative: Boolean)
    private val claimed = ConcurrentHashMap<Int, Identity>()

    fun track(slotId: Int, generation: Long, pid: Int, packageName: String): String? {
        if (pid <= 0) return null
        if (runCatching { Os.stat("/proc/$pid").st_uid }.getOrNull() != Process.myUid()) return null
        val start = startTimeOf(pid) ?: return null
        val existing = claimed[slotId]
        // Before the guest renames its argv[0], the kernel name proves which declared
        // slot this process belongs to. A repeated claim after the rename keeps the
        // identity established by the first one.
        if (existing?.generation != generation || existing.pid != pid || existing.startTime != start) {
            val command = readCommand(File("/proc/$pid/cmdline")) ?: return null
            val legacyNative = when (command) {
                "$packageName:guest$slotId" -> false
                "$packageName:guestLegacy$slotId" -> true
                else -> return null
            }
            claimed[slotId] = Identity(generation, pid, start, legacyNative)
        }
        return start
    }

    fun legacyNative(slotId: Int, generation: Long, pid: Int): Boolean? =
        claimed[slotId]?.takeIf { it.generation == generation && it.pid == pid }?.legacyNative

    fun forget(slotId: Int, generation: Long, pid: Int) {
        claimed.computeIfPresent(slotId) { _, value ->
            if (value.generation == generation && value.pid == pid) null else value
        }
    }

    fun aliveSlots(): Set<Int> {
        val alive = GuestProcessMarkers.aliveSlots().toMutableSet()
        claimed.forEach { (slot, identity) ->
            if (sameProcessMayBeAlive(identity.pid, identity.startTime)) alive += slot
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

    fun sameProcessMayBeAlive(pid: Int, startTime: String): Boolean {
        if (pid <= 0) return false
        startTimeOf(pid)?.let { return it == startTime }
        return try {
            Os.kill(pid, 0)
            true
        } catch (error: ErrnoException) {
            error.errno != OsConstants.ESRCH
        }
    }

    /** Kernel start time of the pid, used to detect pid reuse. */
    fun startTimeOf(pid: Int): String? = runCatching {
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
