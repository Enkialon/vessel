package dev.vhyng.virtualengine.host

import android.content.Context
import java.io.File

/**
 * Persisted proof that a pid still belongs to a slot.
 *
 * A guest renames its process (`Process.setArgV0`) to its own application name, so
 * scanning the cmdline of `/proc` entries for `:guestN` stops finding it. A host
 * restart also loses the in-memory PID map. Without another record, the host could
 * confirm a live process as absent and release a slot that is still running. Each
 * guest writes `(slot, generation, pid, startTime)` before binding; the file is only trusted
 * while `/proc` still reports the same start time, which also defeats pid reuse.
 */
internal object GuestProcessMarkers {
    private val startupName = Regex("startup-([0-3])-([0-9]+)-([0-9]+)")
    @Volatile
    private var root: File? = null

    fun install(context: Context) {
        root = File(context.applicationContext.filesDir, "virtual-engine/processes")
    }

    /** Lets the host recover the exact lease even if the guest could not bind to it. */
    fun beginStartup(slotId: Int, generation: Long, pid: Int) {
        val directory = checkNotNull(root)
        directory.mkdirs()
        val start = checkNotNull(GuestProcesses.startTimeOf(pid))
        val file = File(directory, "startup-$slotId-$generation-$pid")
        android.util.AtomicFile(file).run {
            val output = startWrite()
            try {
                output.write(start.toByteArray())
                finishWrite(output)
            } catch (error: Throwable) {
                failWrite(output)
                throw error
            }
        }
    }

    fun recoverFailedStarts(alive: Set<Int>, confirm: (Int, Long) -> Unit) {
        for (file in root?.listFiles().orEmpty()) {
            val (slot, generation, pid, start) = readStartup(file) ?: continue
            if (slot in alive || GuestProcesses.sameProcessMayBeAlive(pid, start)) continue
            confirm(slot, generation)
            file.delete()
        }
    }

    fun clear(slotId: Int, generation: Long, pid: Int) {
        root?.let { File(it, "startup-$slotId-$generation-$pid").delete() }
    }

    /** Slots whose recorded pid and start time still exist, plus stale-file cleanup. */
    fun aliveSlots(): Set<Int> {
        val directory = root ?: return emptySet()
        val files = directory.listFiles() ?: return emptySet()
        val alive = mutableSetOf<Int>()
        for (file in files) {
            readStartup(file)?.let { marker ->
                if (GuestProcesses.sameProcessMayBeAlive(marker.pid, marker.startTime)) alive += marker.slot
            }
            // Retain recognition of the marker published by an older host.
            if (!file.name.startsWith("slot")) continue
            val slot = file.name.removePrefix("slot").toIntOrNull()
            val parts = runCatching { file.readText().trim().split(' ') }.getOrNull()
            val pid = parts?.getOrNull(1)?.toIntOrNull()
            val start = parts?.getOrNull(2)
            if (slot == null || pid == null || start == null || !GuestProcesses.sameProcessMayBeAlive(pid, start)) {
                runCatching { file.delete() }
                continue
            }
            alive += slot
        }
        return alive
    }

    private data class Startup(val slot: Int, val generation: Long, val pid: Int, val startTime: String)

    private fun readStartup(file: File): Startup? {
        val match = startupName.matchEntire(file.name) ?: return null
        val slot = match.groupValues[1].toInt()
        val generation = match.groupValues[2].toLongOrNull() ?: return null
        val pid = match.groupValues[3].toIntOrNull() ?: return null
        val start = runCatching { file.readText().toLongOrNull() }.getOrNull() ?: return null
        return Startup(slot, generation, pid, start.toString())
    }
}
