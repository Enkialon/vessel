package dev.vhyng.virtualengine.host.stub

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import dev.vhyng.virtualengine.host.EngineLog
import dev.vhyng.virtualengine.host.IGuestSession
import dev.vhyng.virtualengine.host.session.GuestSessionService
import dev.vhyng.virtualengine.runtime.GuestActivityBridge
import dev.vhyng.virtualengine.runtime.GuestPayload
import dev.vhyng.virtualengine.runtime.GuestRuntime
import org.json.JSONObject

open class GuestStubActivity : Activity() {
    private var generation: Long = -1
    private var claimed = false
    private var bound = false
    private var session: IGuestSession? = null
    private var hosted: Activity? = null
    private var guestResumed = false
    private lateinit var body: TextView

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val api = IGuestSession.Stub.asInterface(service)
            session = api
            val slot = slotOf(this@GuestStubActivity)
            val raw = try {
                api.claim(slot, generation, Binder())
            } catch (error: Throwable) {
                show("claim 失败\n${error.javaClass.simpleName}: ${error.message}")
                return
            }
            if (raw.startsWith("ERR|")) {
                show(raw)
                return
            }
            claimed = true
            showPayload(raw)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            session = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        body = TextView(this).apply {
            setPadding(48, 48, 48, 48)
            textSize = 16f
        }
        setContentView(ScrollView(this).apply { addView(body) })
        val slot = slotOf(this)
        generation = intent.getLongExtra(EXTRA_GENERATION, -1L)
        if (generation < 0L) {
            showProcess(slot)
            return
        }
        val requested = intent.getIntExtra(EXTRA_SLOT, -1)
        if (slot < 0 || requested != slot) {
            show("槽位和进程不一致。slot=$slot extra=$requested")
            return
        }
        bound = bindService(Intent(this, GuestSessionService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            show("无法绑定宿主会话")
        }
    }

    private fun showProcess(slot: Int) {
        val process = Application.getProcessName()
        val pid = Process.myPid()
        show("预声明进程已启动\nslot=$slot\nprocess=$process\npid=$pid\n\n按返回键把结果交回宿主。这次没有加载 APK。")
        setResult(
            RESULT_OK,
            Intent().apply {
                putExtra(EXTRA_SLOT, slot)
                putExtra(EXTRA_PROCESS, process)
                putExtra(EXTRA_PID, pid)
            },
        )
        EngineLog.event(
            "stub_started",
            mapOf("slot" to slot.toString(), "process" to process, "pid" to pid.toString()),
        )
    }

    private fun showPayload(raw: String) {
        val payload = parsePayload(raw, slotOf(this))
        val entry = payload.entryClass
        if (entry.isNullOrBlank()) {
            try {
                hosted = GuestActivityBridge.start(this, payload)
                guestResumed = true
            } catch (error: Throwable) {
                android.util.Log.e(EngineLog.TAG, "Guest Activity startup failed", error)
                show(buildString {
                    appendLine("客人启动失败")
                    appendLine("${error.javaClass.simpleName}: ${error.message}")
                    error.stackTrace.take(12).forEach { appendLine(it.toString()) }
                })
            }
            return
        }
        try {
            val guestView = GuestRuntime.load(this, payload)
            setContentView(ScrollView(this).apply { addView(guestView) })
        } catch (error: Throwable) {
            show("合作式入口没有跑起来\n${error.javaClass.simpleName}: ${error.message}")
        }
    }

    override fun onPause() {
        if (guestResumed) {
            hosted?.let { runCatching { instrumentation().callActivityOnPause(it) } }
            guestResumed = false
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        val guest = hosted
        if (guest != null && !guestResumed) {
            runCatching { instrumentation().callActivityOnResume(guest) }
            guestResumed = true
        }
    }

    override fun onDestroy() {
        hosted?.let { guest ->
            val instrumentation = runCatching { instrumentation() }.getOrNull()
            if (instrumentation != null) {
                runCatching { instrumentation.callActivityOnPause(guest) }
                runCatching { instrumentation.callActivityOnStop(guest) }
                runCatching { instrumentation.callActivityOnDestroy(guest) }
            }
            hosted = null
        }
        val slot = slotOf(this)
        if (generation >= 0L && bound) {
            runCatching {
                if (claimed) {
                    session?.stopping(slot, generation, Process.myPid())
                } else {
                    session?.abandon(slot, generation)
                }
            }
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onDestroy()
        if (generation >= 0L) {
            Process.killProcess(Process.myPid())
        }
    }

    private fun instrumentation(): Instrumentation {
        var type: Class<*>? = javaClass
        while (type != null) {
            val field = runCatching { type.getDeclaredField("mInstrumentation") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field.get(this) as Instrumentation
            }
            type = type.superclass
        }
        error("mInstrumentation")
    }

    private fun show(message: String) {
        body.text = message
        if (body.parent == null) {
            setContentView(ScrollView(this).apply { addView(body) })
        }
    }

    companion object {
        const val EXTRA_SLOT = "dev.vhyng.virtualengine.extra.SLOT"
        const val EXTRA_GENERATION = "dev.vhyng.virtualengine.extra.GENERATION"
        const val EXTRA_PROCESS = "dev.vhyng.virtualengine.extra.PROCESS"
        const val EXTRA_PID = "dev.vhyng.virtualengine.extra.PID"
    }
}

class GuestStubActivity0 : GuestStubActivity()
class GuestStubActivity1 : GuestStubActivity()
class GuestStubActivity2 : GuestStubActivity()
class GuestStubActivity3 : GuestStubActivity()

internal fun slotOf(activity: Activity): Int = when (activity) {
    is GuestStubActivity0 -> 0
    is GuestStubActivity1 -> 1
    is GuestStubActivity2 -> 2
    is GuestStubActivity3 -> 3
    else -> -1
}

private fun parsePayload(raw: String, slotId: Int): GuestPayload {
    val json = JSONObject(raw)
    return GuestPayload(
        slotId = slotId,
        packageName = json.getString("packageName"),
        apkPath = json.getString("apkPath"),
        nativeLibDir = json.getString("nativeLibDir"),
        entryClass = json.optNullable("entryClass"),
        activityClass = json.optNullable("activityClass"),
        dataDir = json.getString("dataDir"),
        filesDir = json.getString("filesDir"),
        cacheDir = json.getString("cacheDir"),
        databasesDir = json.getString("databasesDir"),
        prefsDir = json.getString("prefsDir"),
    )
}

private fun JSONObject.optNullable(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)
