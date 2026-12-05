package dev.vhyng.virtualengine.host.session

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import dev.vhyng.virtualengine.api.AppHandle
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.LaunchDescriptor
import dev.vhyng.virtualengine.host.EngineLog
import dev.vhyng.virtualengine.host.GuestProcesses
import dev.vhyng.virtualengine.host.GuestProcessMarkers
import dev.vhyng.virtualengine.host.HostOrchestrator
import dev.vhyng.virtualengine.host.IGuestSession
import dev.vhyng.virtualengine.host.mapNativeFailure
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Owns every guest session in the host main process.
 *
 * The coordinator is process-scoped on purpose. During a configuration change both the
 * old and the new stub Activity are briefly unbound from [GuestSessionService]; keeping
 * the state here means the session, the death registration and the generation check
 * survive that window and a service instance recreation.
 *
 * Responsibilities: validate the calling process, claim once, separate readiness from
 * claiming, track mounted Activity instances, and run the stop path (announce STOPPING,
 * ask the guest process to exit, wait for the real death before releasing the slot).
 */
internal object GuestSessionCoordinator {
    private const val SWEEP_INTERVAL_MS = 100L
    private const val DEATH_TIMEOUT_MS = 8_000L
    private const val SLOT_COUNT = 4
    private const val STARTUP_WATCH_MS = 15_000L

    private val lock = Any()
    private val registry = GuestSessionRegistry()
    private val launches = mutableMapOf<Int, LaunchDescriptor>()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "guest-session-sweep").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var engine: HostOrchestrator? = null
    private var sweepScheduled = false

    fun attach(context: Context) {
        GuestProcessMarkers.install(context)
        synchronized(lock) {
            appContext = context.applicationContext
            if (engine == null) engine = HostOrchestrator(context.applicationContext)
        }
    }

    fun <T> withSessionLock(action: () -> T): T = synchronized(lock, action)

    fun reopen(handle: AppHandle): LaunchDescriptor? = synchronized(lock) {
        launches.values.firstNotNullOfOrNull { launch ->
            if (launch.spaceId != handle.spaceId || launch.packageName != handle.packageName) {
                return@firstNotNullOfOrNull null
            }
            val session = registry.sessionForSlot(launch.slotId) ?: return@firstNotNullOfOrNull null
            if (session.generation != launch.generation || !session.ready || session.stopping ||
                GuestProcesses.startTimeOf(session.pid) != session.startTime
            ) {
                return@firstNotNullOfOrNull null
            }
            val legacyNative = GuestProcesses.legacyNative(launch.slotId, launch.generation, session.pid)
                ?: return@firstNotNullOfOrNull null
            if (!session.isMounted) {
                registry.reserveReopen(session)
                armSweep()
            }
            log("session_reopen", session.slotId, session.generation, session.pid)
            launch.copy(legacyNative = legacyNative)
        }
    }

    fun stopGuest(handle: AppHandle): LaunchDescriptor? = synchronized(lock) {
        val launch = launches.values.firstOrNull {
            it.spaceId == handle.spaceId && it.packageName == handle.packageName
        } ?: return@synchronized null
        val session = registry.sessionForSlot(launch.slotId) ?: return@synchronized null
        if (session.generation == launch.generation && stop(session)) launch else null
    }

    fun watchStartup(engine: HostOrchestrator, launch: LaunchDescriptor) {
        val slotId = launch.slotId
        val generation = launch.generation
        synchronized(lock) { launches[slotId] = launch }
        val deadline = SystemClock.uptimeMillis() + STARTUP_WATCH_MS
        fun check() {
            synchronized(lock) {
                if (registry.sessionForSlot(slotId)?.generation == generation) return
                runCatching { engine.recoverFailedStarts() }.onFailure {
                    log("session_start_recovery_failed", slotId, generation, 0, "reason" to it.toString())
                }
            }
            if (SystemClock.uptimeMillis() < deadline) {
                scheduler.schedule({ check() }, 500, TimeUnit.MILLISECONDS)
            }
        }
        scheduler.schedule({ check() }, 500, TimeUnit.MILLISECONDS)
    }

    val binder: IGuestSession.Stub = object : IGuestSession.Stub() {
        override fun claim(slotId: Int, generation: Long, client: IBinder?): String {
            val pid = callerPid()
            if (slotId !in 0 until SLOT_COUNT || generation < 0L || client == null) {
                return failure(EngineErrorCode.INVALID_ARGUMENT, "槽位、generation 或死亡标记无效")
            }
            return synchronized(lock) {
                registry.sessionForSlot(slotId)?.let { existing ->
                    if (existing.pid != pid || existing.generation != generation) {
                        val startedAt = runCatching { existing.startTime }.getOrNull()
                        val alive = if (startedAt != null) {
                            GuestProcesses.sameProcessMayBeAlive(existing.pid, startedAt)
                        } else {
                            GuestProcesses.startTimeOf(existing.pid) != null
                        }
                        if (!alive) {
                            // A dead owner must not keep the slot reserved: every retry
                            // would receive a fresh generation and another CONFLICT.
                            log("session_stale_cleanup", slotId, existing.generation, existing.pid)
                            confirmDeath(existing, "claim")
                        }
                    }
                }
                when (val claim = registry.claim(slotId, generation, pid)) {
                    is GuestSessionRegistry.Claim.Conflict -> {
                        log("session_claim", slotId, generation, pid, "result" to "conflict")
                        failure(EngineErrorCode.CONFLICT, "这个槽位已有其他进程的租约或正在停止")
                    }
                    is GuestSessionRegistry.Claim.Repeated -> claim.payload
                    is GuestSessionRegistry.Claim.Created -> claimCreated(claim.session, client)
                }
            }
        }

        override fun ready(slotId: Int, generation: Long): Boolean = synchronized(lock) {
            val pid = callerPid()
            val session = registry.session(slotId, generation, pid) ?: return@synchronized false
            if (session.stopping) return@synchronized false
            if (session.ready) return@synchronized true
            val active = runCatching { engine().noteGuestReady(slotId, generation) }.getOrDefault(false)
            if (active) registry.markReady(slotId, generation, pid)
            log("session_ready", slotId, generation, pid, "result" to if (active) "ok" else "rejected")
            active
        }

        override fun mount(slotId: Int, generation: Long, instance: Int): Boolean = synchronized(lock) {
            val pid = callerPid()
            val mounted = registry.mount(slotId, generation, pid, instance)
            if (mounted) log("session_mount", slotId, generation, pid, "instance" to instance.toString())
            mounted
        }

        override fun unmount(slotId: Int, generation: Long, instance: Int, finishing: Boolean) {
            val pid = callerPid()
            synchronized(lock) {
                if (!registry.unmount(slotId, generation, pid, instance, finishing)) return
                log("session_unmount", slotId, generation, pid, "instance" to instance.toString(),
                    "finishing" to finishing.toString())
                armSweep()
            }
        }

        override fun components(slotId: Int, generation: Long, running: Boolean) {
            val pid = callerPid()
            synchronized(lock) {
                if (!registry.setComponents(slotId, generation, pid, running)) return
                log("session_components", slotId, generation, pid, "running" to running.toString())
                if (!running) armSweep()
            }
        }

        override fun requestStop(slotId: Int, generation: Long, finishing: Boolean) {
            val pid = callerPid()
            synchronized(lock) {
                if (!registry.requestStop(slotId, generation, pid, finishing)) return
                log("session_stop_requested", slotId, generation, pid, "state" to "idle")
                armSweep()
            }
        }

        override fun abort(slotId: Int, generation: Long): Boolean = synchronized(lock) {
            val session = registry.session(slotId, generation, callerPid()) ?: return@synchronized false
            stop(session)
        }
    }

    private fun claimCreated(session: GuestSessionRegistry.Session, client: IBinder): String {
        val (slotId, generation, pid) = session
        val packageName = checkNotNull(appContext).packageName
        val startTime = GuestProcesses.track(slotId, generation, pid, packageName)
        if (startTime == null) {
            registry.discard(slotId, generation, pid)
            log("session_claim", slotId, generation, pid, "result" to "unverified")
            return failure(EngineErrorCode.UNSUPPORTED, "无法记录客人进程的 PID 和启动时间")
        }
        session.startTime = startTime
        return try {
            val payload = engine().launchPayload(slotId, generation)
            client.linkToDeath({
                scheduler.execute {
                    awaitDeath(session, SystemClock.uptimeMillis() + DEATH_TIMEOUT_MS, "binder")
                }
            }, 0)
            registry.setPayload(slotId, generation, pid, payload)
            log("session_claim", slotId, generation, pid, "result" to "ok")
            payload
        } catch (error: Throwable) {
            registry.discard(slotId, generation, pid)
            GuestProcesses.forget(slotId, generation, pid)
            val mapped = mapNativeFailure(error)
            val code = if (mapped.code == EngineErrorCode.NOT_FOUND) EngineErrorCode.CONFLICT else mapped.code
            log("session_claim", slotId, generation, pid, "result" to "error", "code" to code.name)
            failure(code, mapped.message.orEmpty().removePrefix("[${mapped.code}] "))
        }
    }

    private fun confirmDeath(session: GuestSessionRegistry.Session, source: String) {
        val (slotId, generation, pid) = session
        synchronized(lock) {
            if (registry.session(slotId, generation, pid) !== session) return
            // A failed native write keeps the process identity available for the next retry.
            try {
                engine().noteGuestDeath(slotId, generation)
            } catch (error: Throwable) {
                log("session_death_recovery_failed", slotId, generation, pid, "reason" to error.toString())
                scheduler.schedule({ confirmDeath(session, source) }, 1, TimeUnit.SECONDS)
                return
            }
            registry.remove(slotId, generation, pid)
            if (launches[slotId]?.generation == generation) launches.remove(slotId)
            GuestProcesses.forget(slotId, generation, pid)
            GuestProcessMarkers.clear(slotId, generation, pid)
            log("session_death", slotId, generation, pid, "source" to source)
        }
    }

    /** Called only with the coordinator lock held. */
    private fun stop(session: GuestSessionRegistry.Session): Boolean {
        if (session.stopping) return true
        val (slotId, generation, pid) = session
        val accepted = runCatching { engine().noteGuestStopping(slotId, generation) }
            .onFailure { log("session_stop_failed", slotId, generation, pid, "reason" to it.toString()) }
            .getOrDefault(false)
        if (!accepted) return false

        registry.markStopping(session)
        log("session_stop", slotId, generation, pid)
        if (pid > 0 && pid != Process.myPid() && GuestProcesses.startTimeOf(pid) == session.startTime) {
            runCatching { Process.killProcess(pid) }
                .onFailure { log("session_kill_failed", slotId, generation, pid, "reason" to it.toString()) }
        }
        val deadline = SystemClock.uptimeMillis() + DEATH_TIMEOUT_MS
        scheduler.schedule({ awaitDeath(session, deadline, "poll") }, 40, TimeUnit.MILLISECONDS)
        return true
    }

    private fun awaitDeath(session: GuestSessionRegistry.Session, deadline: Long, source: String) {
        val (slotId, generation, pid) = session
        synchronized(lock) {
            if (registry.session(slotId, generation, pid) !== session) return
            if (!GuestProcesses.sameProcessMayBeAlive(pid, session.startTime)) {
                confirmDeath(session, source)
                return
            }
            if (SystemClock.uptimeMillis() < deadline) {
                scheduler.schedule({ awaitDeath(session, deadline, source) }, 40, TimeUnit.MILLISECONDS)
            } else {
                log("session_death_timeout", slotId, generation, pid)
            }
        }
    }

    private fun armSweep() {
        if (sweepScheduled) return
        sweepScheduled = true
        scheduler.schedule({ sweep() }, SWEEP_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun sweep() {
        synchronized(lock) {
            sweepScheduled = false
            for (session in registry.expired()) stop(session)
            if (registry.hasPendingStop()) armSweep()
        }
    }

    private fun callerPid(): Int {
        val uid = Binder.getCallingUid()
        if (uid != Process.myUid()) {
            throw SecurityException("guest session caller uid=$uid")
        }
        return Binder.getCallingPid()
    }

    private fun engine(): HostOrchestrator =
        checkNotNull(engine) { "会话服务尚未绑定应用上下文" }

    private fun failure(code: EngineErrorCode, message: String): String =
        "ERR|$code|$message"

    private fun log(
        event: String,
        slotId: Int,
        generation: Long,
        pid: Int,
        vararg extra: Pair<String, String>,
    ) {
        EngineLog.event(
            event,
            mapOf(
                "slot" to slotId.toString(),
                "generation" to generation.toString(),
                "pid" to pid.toString(),
                *extra,
            ),
        )
    }
}
