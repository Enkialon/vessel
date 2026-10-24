package dev.vhyng.virtualengine.runtime

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import java.lang.reflect.InvocationTargetException

/** Bridges guest Activity launches to declared host components with real system tokens. */
internal class GuestInstrumentation(
    private val real: Instrumentation,
    private val host: Activity,
    private val route: (Intent) -> Intent,
) : Instrumentation() {
    // These virtual platform methods are hidden from android.jar. Their JVM signatures
    // override Instrumentation's entry points without broadening hidden API exemptions.
    fun execStartActivity(
        who: Context, thread: IBinder, token: IBinder?, target: Activity?,
        intent: Intent, requestCode: Int, options: Bundle?,
    ): ActivityResult? = execute(thread, token, Activity::class.java, host, intent, requestCode, options)

    fun execStartActivity(
        who: Context, thread: IBinder, token: IBinder?, resultWho: String?,
        intent: Intent, requestCode: Int, options: Bundle?,
    ): ActivityResult? = execute(thread, token, String::class.java, resultWho, intent, requestCode, options)

    private fun execute(
        thread: IBinder, token: IBinder?, targetType: Class<*>, target: Any?,
        intent: Intent, requestCode: Int, options: Bundle?,
    ): ActivityResult? = try {
        Instrumentation::class.java.getDeclaredMethod(
            "execStartActivity", Context::class.java, IBinder::class.java, IBinder::class.java,
            targetType, Intent::class.java, Int::class.javaPrimitiveType, Bundle::class.java,
        ).apply { isAccessible = true }
            .invoke(real, host, thread, token, target, route(intent), requestCode, options) as ActivityResult?
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}
