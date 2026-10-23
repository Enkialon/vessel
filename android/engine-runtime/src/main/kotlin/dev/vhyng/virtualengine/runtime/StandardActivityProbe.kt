package dev.vhyng.virtualengine.runtime

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

object StandardActivityProbe {
    fun tryStart(context: Context, packageName: String, activityClass: String): String {
        val intent = Intent().setClassName(packageName, activityClass)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            "startActivity 返回了。这和预期不符，需要再核对设备。"
        } catch (error: ActivityNotFoundException) {
            "No-Go：${error.javaClass.simpleName}。系统只启动 Manifest 里已经声明的组件。"
        }
    }
}
