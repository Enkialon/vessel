package dev.vhyng.virtualengine.host.session

/**
 * Session bookkeeping for one guest process, keyed by `(slotId, generation)`.
 *
 * A slot is claimed once, reports readiness after the in-process guest runtime is
 * initialized, and mounts any number of Activity instances. Unmounting the last
 * instance only starts a handover window: a rotation or a guest Activity-to-Activity
 * navigation mounts the next instance inside that window and keeps the process alive.
 * When the window closes the session is handed to the service, which stops the process
 * and waits for the death confirmation.
 *
 * Pure state: the service supplies the clock and performs the native and process calls.
 * Every method ignores callbacks whose `(slotId, generation, pid)` no longer matches, so
 * a late callback from a previous generation cannot affect the next lease.
 */
internal class GuestSessionRegistry(
    private val handoverMs: Long = HANDOVER_TIMEOUT_MS,
    private val finishMs: Long = FINISH_TIMEOUT_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    data class Session internal constructor(
        val slotId: Int,
        val generation: Long,
        val pid: Int,
    ) {
        internal var payload: String? = null
        internal var ready = false
        internal lateinit var startTime: String
        internal val mounts = linkedSetOf<Int>()
        internal var stopAt: Long? = null
        internal var hasComponents = false
        internal var stopping = false

        val isMounted: Boolean get() = mounts.isNotEmpty()
    }

    sealed interface Claim {
        /** A new session was created; the caller still has to fetch the launch payload. */
        data class Created(val session: Session) : Claim

        /** Same process asked again for the same generation; return the cached payload. */
        data class Repeated(val session: Session, val payload: String) : Claim

        /** Another process owns this generation, or the slot already belongs to a newer generation. */
        data object Conflict : Claim
    }

    private val sessions = LinkedHashMap<Int, Session>()

    @Synchronized
    fun claim(slotId: Int, generation: Long, pid: Int): Claim {
        val existing = sessions[slotId]
        if (existing != null) {
            if (existing.generation != generation || existing.pid != pid || existing.stopping) {
                return Claim.Conflict
            }
            val payload = existing.payload
            return if (payload == null) Claim.Created(existing) else Claim.Repeated(existing, payload)
        }
        val session = Session(slotId, generation, pid)
        sessions[slotId] = session
        return Claim.Created(session)
    }

    /** Drops a session whose launch payload could not be produced. */
    @Synchronized
    fun discard(slotId: Int, generation: Long, pid: Int) {
        val session = session(slotId, generation, pid) ?: return
        sessions.remove(session.slotId)
    }

    @Synchronized
    fun setPayload(slotId: Int, generation: Long, pid: Int, payload: String): Boolean {
        val session = session(slotId, generation, pid) ?: return false
        session.payload = payload
        return true
    }

    @Synchronized
    fun markReady(slotId: Int, generation: Long, pid: Int): Boolean {
        val session = session(slotId, generation, pid) ?: return false
        if (session.stopping) return false
        session.ready = true
        return true
    }

    @Synchronized
    fun mount(slotId: Int, generation: Long, pid: Int, instance: Int): Boolean {
        val session = session(slotId, generation, pid) ?: return false
        if (session.stopping) return false
        session.mounts += instance
        session.stopAt = null
        return true
    }

    /** Give the launcher time to mount a new Activity before the idle sweep. */
    @Synchronized
    fun reserveReopen(session: Session) {
        session.stopAt = clock() + handoverMs
    }

    /**
     * Tracks started Services and other components that keep the guest process alive.
     * Starting one cancels a pending stop; stopping the last one starts the handover
     * window when no UI is mounted.
     */
    @Synchronized
    fun setComponents(slotId: Int, generation: Long, pid: Int, running: Boolean): Boolean {
        val session = session(slotId, generation, pid) ?: return false
        if (session.stopping) return false
        session.hasComponents = running
        if (running) {
            session.stopAt = null
        } else if (session.mounts.isEmpty() && session.stopAt == null) {
            session.stopAt = clock() + finishMs
        }
        return true
    }

    /**
     * Detaches one Activity instance. The tag check keeps a late destroy callback from
     * clearing a newer mount. Only the last mount starts the handover window, and only
     * when no started component still needs the process.
     */
    @Synchronized
    fun unmount(slotId: Int, generation: Long, pid: Int, instance: Int, finishing: Boolean): Boolean {
        val session = session(slotId, generation, pid) ?: return false
        if (session.stopping) return false
        if (!session.mounts.remove(instance)) return true
        if (session.mounts.isNotEmpty() || session.hasComponents) return true
        val window = if (finishing) finishMs else handoverMs
        session.stopAt = clock() + window
        return true
    }

    /**
     * The guest process declared that it does not need the session any more. Ignored
     * while another Activity instance or a started component is still alive: a finishing
     * Activity can be one that just launched its successor.
     */
    @Synchronized
    fun requestStop(slotId: Int, generation: Long, pid: Int, finishing: Boolean = true): Boolean {
        val session = session(slotId, generation, pid) ?: return false
        if (session.stopping || session.mounts.isNotEmpty() || session.hasComponents) return false
        val at = clock() + if (finishing) finishMs else handoverMs
        val current = session.stopAt
        session.stopAt = if (current == null) at else minOf(current, at)
        return true
    }

    /** Returns sessions whose handover window has closed. The coordinator holds its lock
     * until it either marks the stop accepted or schedules a retry. */
    @Synchronized
    fun expired(now: Long = clock()): List<Session> =
        sessions.values.filter { session ->
            !session.stopping && !session.hasComponents && session.stopAt?.let { now >= it } == true
        }

    @Synchronized
    fun markStopping(session: Session) {
        session.stopping = true
        session.stopAt = null
    }

    @Synchronized
    fun remove(slotId: Int, generation: Long, pid: Int): Session? {
        val session = session(slotId, generation, pid) ?: return null
        sessions.remove(slotId)
        return session
    }

    @Synchronized
    fun session(slotId: Int, generation: Long, pid: Int): Session? =
        sessions[slotId]?.takeIf { it.generation == generation && it.pid == pid }

    @Synchronized
    fun sessionForSlot(slotId: Int): Session? = sessions[slotId]

    @Synchronized
    fun hasPendingStop(): Boolean = sessions.values.any { !it.hasComponents && it.stopAt != null }

    companion object {
        /** Rotation and guest Activity-to-Activity navigation normally complete well inside this. */
        const val HANDOVER_TIMEOUT_MS = 5_000L

        /** A finishing Activity gets a shorter window so back ends the session promptly. */
        const val FINISH_TIMEOUT_MS = 800L
    }
}
