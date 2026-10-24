package dev.vhyng.virtualengine.host.stub

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Process
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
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
    private var guestStarted = false
    private var retainedHost = false
    private lateinit var body: TextView

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val api = IGuestSession.Stub.asInterface(service)
            session = api
            val slot = slotOf(this@GuestStubActivity)
            val raw = try {
                api.claim(slot, generation, Binder())
            } catch (error: Throwable) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                show("claim 失败\n${error.javaClass.simpleName}: ${error.message}")
                return
            }
            if (raw.startsWith("ERR|")) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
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
        showLaunchSplash()
        GuestActivityBridge.retainHost(this)
        retainedHost = true
        // The loading window cannot handle input while guest initialization runs.
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        bound = bindService(Intent(this, GuestSessionService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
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
                guestStarted = true
                guestResumed = true
                hosted?.onWindowFocusChanged(hasWindowFocus())
            } catch (error: Throwable) {
                android.util.Log.e(EngineLog.TAG, "Guest Activity startup failed", error)
                show(buildString {
                    appendLine("客人启动失败")
                    appendLine("${error.javaClass.simpleName}: ${error.message}")
                    error.stackTrace.take(12).forEach { appendLine(it.toString()) }
                })
            } finally {
                window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            }
            return
        }
        try {
            val guestView = GuestRuntime.load(this, payload)
            setContentView(ScrollView(this).apply { addView(guestView) })
        } catch (error: Throwable) {
            show("合作式入口没有跑起来\n${error.javaClass.simpleName}: ${error.message}")
        } finally {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }

    override fun onPause() {
        if (guestResumed) {
            hosted?.let { runCatching { GuestActivityBridge.pause(it) }
                .onFailure { android.util.Log.e(EngineLog.TAG, "Guest pause failed", it) } }
            guestResumed = false
        }
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        hosted?.let { guest ->
            if (!guestStarted) {
                guestStarted = runCatching { GuestActivityBridge.startActivity(guest) }
                    .onFailure { android.util.Log.e(EngineLog.TAG, "Guest start failed", it) }.isSuccess
            }
        }
    }

    override fun onStop() {
        if (guestStarted) {
            hosted?.let { runCatching { GuestActivityBridge.stop(it) }
                .onFailure { android.util.Log.e(EngineLog.TAG, "Guest stop failed", it) } }
            guestStarted = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val guest = hosted
        if (guest != null && !guestResumed) {
            guestResumed = runCatching { GuestActivityBridge.resume(guest) }
                .onFailure { android.util.Log.e(EngineLog.TAG, "Guest resume failed", it) }.isSuccess
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hosted?.onWindowFocusChanged(hasFocus)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        hosted?.let { guest ->
            Activity::class.java.getDeclaredMethod(
                "onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java,
            ).apply { isAccessible = true }.invoke(guest, requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        hosted?.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onDestroy() {
        hosted?.let { guest ->
            if (guestResumed) runCatching { GuestActivityBridge.pause(guest) }
            if (guestStarted) runCatching { GuestActivityBridge.stop(guest) }
            runCatching { GuestActivityBridge.destroy(guest) }
                .onFailure { android.util.Log.e(EngineLog.TAG, "Guest destroy failed", it) }
            hosted = null
        }
        val slot = slotOf(this)
        val lastHost = retainedHost && GuestActivityBridge.releaseHost(this)
        if (generation >= 0L && bound) {
            runCatching {
                if (claimed && lastHost) {
                    session?.stopping(slot, generation, Process.myPid())
                } else if (!claimed && lastHost) {
                    session?.abandon(slot, generation)
                }
            }
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onDestroy()
        if (generation >= 0L && lastHost) {
            Process.killProcess(Process.myPid())
        }
    }

    private fun showLaunchSplash() {
        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
        val bitmap = launchIcon()
        if (bitmap == null && label.isEmpty()) return
        val size = (96 * resources.displayMetrics.density).toInt()
        val gap = (16 * resources.displayMetrics.density).toInt()
        val icon = ImageView(this).apply {
            if (bitmap != null) setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = label.ifEmpty { "启动中" }
        }
        val name = TextView(this).apply {
            text = label
            setTextColor(Color.BLACK)
            textSize = 18f
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(icon, LinearLayout.LayoutParams(size, size))
            if (label.isNotEmpty()) {
                addView(name, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = gap })
            }
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(column, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ))
        })
        android.util.Log.i("VirtualEngine", "event=launch_icon")
    }

    private fun launchIcon(): android.graphics.Bitmap? {
        val path = intent.getStringExtra(EXTRA_ICON) ?: return null
        val root = File(filesDir, "virtual-engine").canonicalFile
        val icon = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        if (!icon.path.startsWith(root.path + File.separator) || !icon.isFile) return null
        val decoded = BitmapFactory.decodeFile(icon.path) ?: return null
        return roundedIcon(decoded)
    }

    private fun roundedIcon(source: android.graphics.Bitmap): android.graphics.Bitmap {
        val side = minOf(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        val square = if (source.width == side && source.height == side) {
            source
        } else {
            android.graphics.Bitmap.createBitmap(source, left, top, side, side)
        }
        val out = android.graphics.Bitmap.createBitmap(side, side, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.shader = android.graphics.BitmapShader(
            square,
            android.graphics.Shader.TileMode.CLAMP,
            android.graphics.Shader.TileMode.CLAMP,
        )
        val radius = side * 0.22f
        canvas.drawRoundRect(0f, 0f, side.toFloat(), side.toFloat(), radius, radius, paint)
        if (square !== source) square.recycle()
        source.recycle()
        return out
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
        const val EXTRA_ICON = "dev.vhyng.virtualengine.extra.ICON"
        const val EXTRA_LABEL = "dev.vhyng.virtualengine.extra.LABEL"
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
