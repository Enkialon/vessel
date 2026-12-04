package dev.vhyng.virtualengine.host.stub

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import dev.vhyng.virtualengine.host.EngineLog
import dev.vhyng.virtualengine.host.GuestProcessMarkers
import dev.vhyng.virtualengine.host.IGuestSession
import dev.vhyng.virtualengine.host.session.GuestSessionService
import java.util.concurrent.atomic.AtomicInteger

/** Lives in the guest process. The application binding serves both Activities and Services. */
internal object GuestSessionClient {
    private const val BIND_TIMEOUT_MS = 10_000L
    private val instances = AtomicInteger()
    private val deathToken = Binder()
    private val main = Handler(Looper.getMainLooper())
    private val bindTimeout = Runnable { terminate("bind", "等待宿主会话连接超时") }
    private val waiting = LinkedHashMap<Int, (String) -> Unit>()
    private val tasksByInstance = LinkedHashMap<Int, Int>()
    private var activityManager: ActivityManager? = null
    private var api: IGuestSession? = null
    private var slot = -1
    private var generation = -1L
    private var payload: String? = null
    private var ready = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            main.removeCallbacks(bindTimeout)
            val session = IGuestSession.Stub.asInterface(service)
            val raw = try {
                session.claim(slot, generation, deathToken)
            } catch (error: Exception) {
                terminate("claim", error.toString())
                return
            }
            if (raw.startsWith("ERR|")) {
                terminate("claim", raw)
                return
            }
            api = session
            payload = raw
            val callbacks = waiting.values.toList()
            waiting.clear()
            if (callbacks.isEmpty()) requestStop(finishing = false)
            callbacks.forEach { it(raw) }
        }

        override fun onServiceDisconnected(name: ComponentName) =
            terminate("disconnect", "宿主会话连接断开")

        override fun onBindingDied(name: ComponentName) =
            terminate("bind", "宿主会话绑定失效")

        override fun onNullBinding(name: ComponentName) =
            terminate("bind", "宿主会话未提供 Binder")
    }

    fun nextInstance(): Int = instances.incrementAndGet()

    /** Called on the main thread. Each Activity removes its callback if destroyed while binding. */
    fun attach(context: Activity, slot: Int, generation: Long, instance: Int, onPayload: (String) -> Unit): Boolean {
        if (this.generation >= 0 && (this.slot != slot || this.generation != generation)) return false
        tasksByInstance[instance] = context.taskId
        waiting[instance] = onPayload
        payload?.let {
            main.post { waiting.remove(instance)?.invoke(it) }
            return true
        }
        if (this.generation >= 0) return true

        this.slot = slot
        this.generation = generation
        val app = context.applicationContext
        activityManager = app.getSystemService(ActivityManager::class.java)
        try {
            GuestProcessMarkers.install(app)
            GuestProcessMarkers.beginStartup(slot, generation, Process.myPid())
            if (app.bindService(
                    Intent(app, GuestSessionService::class.java), connection, Context.BIND_AUTO_CREATE,
                )
            ) {
                main.postDelayed(bindTimeout, BIND_TIMEOUT_MS)
            } else {
                terminate("bind", "无法绑定宿主会话")
            }
        } catch (error: Exception) {
            terminate("bind", error.toString())
        }
        return true
    }

    fun markReady(): Boolean {
        if (!ready) ready = call("ready") { it.ready(slot, generation) }
        return ready
    }

    fun mount(instance: Int): Boolean = call("mount") { it.mount(slot, generation, instance) }

    fun detach(instance: Int, finishing: Boolean) {
        waiting.remove(instance)
        tasksByInstance.remove(instance)
        if (api != null) call("unmount") {
            it.unmount(slot, generation, instance, finishing)
            true
        }
    }

    fun components(running: Boolean) {
        call("components") {
            it.components(slot, generation, running)
            true
        }
    }

    fun requestStop(finishing: Boolean = true) {
        call("request_stop") {
            it.requestStop(slot, generation, finishing)
            true
        }
    }

    fun abortStartup() {
        val accepted = call("abort") { it.abort(slot, generation) }
        terminate("abort", if (accepted) "运行时初始化失败" else "宿主未确认终止请求")
    }

    private inline fun call(stage: String, invoke: (IGuestSession) -> Boolean): Boolean {
        val session = api ?: return false
        return try {
            invoke(session)
        } catch (error: Exception) {
            terminate(stage, error.toString())
            false
        }
    }

    private fun terminate(stage: String, reason: String) {
        EngineLog.event(
            "session_client_failed",
            mapOf("stage" to stage, "slot" to slot.toString(), "generation" to generation.toString(),
                "pid" to Process.myPid().toString(), "reason" to reason),
        )
        // Leaving a rejected task in Recents lets Android recreate the same
        // stub with a launch generation that the host can no longer serve.
        runCatching {
            activityManager?.appTasks?.forEach { task ->
                runCatching {
                    if (task.taskInfo.taskId in tasksByInstance.values) task.finishAndRemoveTask()
                }.onFailure { android.util.Log.w(EngineLog.TAG, "Failed to remove guest task", it) }
            }
        }.onFailure { android.util.Log.w(EngineLog.TAG, "Failed to list guest tasks", it) }
        Process.killProcess(Process.myPid())
    }
}
