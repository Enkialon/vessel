package dev.vhyng.virtualengine.host.stub

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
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
import dev.vhyng.virtualengine.api.ErrorLog
import dev.vhyng.virtualengine.host.EngineLog
import dev.vhyng.virtualengine.runtime.GuestActivityBridge
import dev.vhyng.virtualengine.runtime.GuestBridgeLog
import dev.vhyng.virtualengine.runtime.GuestPayload
import dev.vhyng.virtualengine.runtime.GuestRuntime
import dev.vhyng.virtualengine.runtime.GuestServices
import org.json.JSONObject

open class GuestStubActivity : Activity() {
    private var generation: Long = -1
    private var hosted: Activity? = null
    private var guestResumed = false
    private var guestStarted = false
    private var instanceTag = 0
    private lateinit var body: TextView

    private var pendingPayload: String? = null
    private var payloadStarted = false
    private val startPayload = Runnable { startPendingPayload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ErrorLog.install(this)
        instanceTag = GuestSessionClient.nextInstance()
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
        if (isTaskRoot) {
            intent.getStringExtra(EXTRA_LABEL)?.takeIf(String::isNotBlank)?.let { label ->
                setTaskDescription(ActivityManager.TaskDescription.Builder().setLabel(label).build())
            }
        }
        showLaunchSplash()
        if (!GuestSessionClient.attach(this, slot, generation, instanceTag, ::deliverPayload)) {
            show("客人进程已绑定另一代会话")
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

    /**
     * Let the launch window take focus and draw the splash before the guest runtime
     * blocks the main thread. Starting the guest inside the focus callback makes the
     * system wait more than five seconds for that focus event and kills the process.
     */
    private fun deliverPayload(raw: String) {
        if (payloadStarted) return
        pendingPayload = raw
        window.decorView.removeCallbacks(startPayload)
        window.decorView.postDelayed(startPayload, if (hasWindowFocus()) 0L else 400L)
    }

    private fun startPendingPayload() {
        if (payloadStarted) return
        val raw = pendingPayload ?: return
        pendingPayload = null
        payloadStarted = true
        window.decorView.removeCallbacks(startPayload)
        showPayload(raw)
    }

    private fun showPayload(raw: String) {
        try {
            val payload = parsePayload(raw, slotOf(this))
            GuestBridgeLog.configure(
                payload.slotId, generation, applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            )
            if (payload.entryClass.isNullOrBlank()) {
                GuestServices.onComponentsChanged = GuestSessionClient::components
                hosted = GuestActivityBridge.start(this, payload, null)
                guestStarted = true
                guestResumed = true
                hosted?.onWindowFocusChanged(hasWindowFocus())
            } else {
                val guestView = GuestRuntime.load(this, payload)
                setContentView(ScrollView(this).apply { addView(guestView) })
            }
            if (!GuestSessionClient.markReady() || !GuestSessionClient.mount(instanceTag)) {
                throw IllegalStateException("宿主已拒绝挂载客人会话")
            }
        } catch (error: Throwable) {
            android.util.Log.e(EngineLog.TAG, "Guest startup failed", error)
            ErrorLog.record(
                "guest_startup_failed",
                mapOf("slot" to slotOf(this).toString(), "generation" to generation.toString()),
                error,
            )
            if (GuestActivityBridge.processUnusable()) {
                GuestSessionClient.abortStartup()
            } else {
                GuestSessionClient.requestStop()
            }
            show("客人启动失败\n${error.javaClass.simpleName}: ${error.message}")
            finish()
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
        if (hasFocus && pendingPayload != null) {
            window.decorView.post(startPayload)
        }
        hosted?.onWindowFocusChanged(hasFocus)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        hosted?.let { GuestActivityBridge.newIntent(it, intent) }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val guest = hosted ?: return
        GuestActivityBridge.activityResult(guest, requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        hosted?.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // The stub window hosts the guest view tree. Those Parcelables belong to the
        // guest ClassLoader and cannot be restored by the host process, so saving the
        // hierarchy would crash the next cold start with ClassNotFoundException.
        // The guest runtime is rebuilt from the launch payload instead.
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        // Ignore hierarchy state written by an older build for the same reason.
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(startPayload)
        val finishing = isFinishing
        val changing = isChangingConfigurations
        EngineLog.event(
            "stub_destroy",
            mapOf(
                "slot" to slotOf(this).toString(),
                "generation" to generation.toString(),
                "pid" to Process.myPid().toString(),
                "finishing" to finishing.toString(),
                "changing" to changing.toString(),
            ),
        )
        hosted?.let { guest ->
            if (guestResumed) runCatching { GuestActivityBridge.pause(guest) }
            if (guestStarted) runCatching { GuestActivityBridge.stop(guest) }
            runCatching { GuestActivityBridge.destroy(guest) }
                .onFailure { android.util.Log.e(EngineLog.TAG, "Guest destroy failed", it) }
            hosted = null
        }
        if (generation >= 0L) GuestSessionClient.detach(instanceTag, finishing)
        super.onDestroy()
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
        const val EXTRA_GUEST_STATE = "dev.vhyng.virtualengine.extra.GUEST_STATE"
    }
}

class GuestStubActivity0 : GuestStubActivity()
class GuestStubActivity1 : GuestStubActivity()
class GuestStubActivity2 : GuestStubActivity()
class GuestStubActivity3 : GuestStubActivity()
class GuestStubActivityLegacy0 : GuestStubActivity()
class GuestStubActivityLegacy1 : GuestStubActivity()
class GuestStubActivityLegacy2 : GuestStubActivity()
class GuestStubActivityLegacy3 : GuestStubActivity()

internal fun slotOf(activity: Activity): Int = when (activity) {
    is GuestStubActivity0 -> 0
    is GuestStubActivity1 -> 1
    is GuestStubActivity2 -> 2
    is GuestStubActivity3 -> 3
    is GuestStubActivityLegacy0 -> 0
    is GuestStubActivityLegacy1 -> 1
    is GuestStubActivityLegacy2 -> 2
    is GuestStubActivityLegacy3 -> 3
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
