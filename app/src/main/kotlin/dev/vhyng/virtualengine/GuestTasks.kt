package dev.vhyng.virtualengine

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import dev.vhyng.virtualengine.api.LaunchDescriptor
import dev.vhyng.virtualengine.host.stub.GuestStubActivity
import dev.vhyng.virtualengine.host.stub.GuestStubActivity0
import dev.vhyng.virtualengine.host.stub.GuestStubActivity1
import dev.vhyng.virtualengine.host.stub.GuestStubActivity2
import dev.vhyng.virtualengine.host.stub.GuestStubActivity3

internal object GuestTasks {
    private const val ACTION = "dev.vhyng.virtualengine.action.GUEST_TASK"

    fun open(host: Activity, launch: LaunchDescriptor, icon: String?, label: String) {
        val tasks = slotTasks(host, launch.slotId)
        val current = tasks.firstOrNull { (task, base) ->
            matches(base, launch) && task.taskInfo.numActivities > 0
        }
        if (current != null) {
            current.first.moveToFront()
            return
        }
        tasks.forEach { (task, _) -> task.finishAndRemoveTask() }
        host.startActivity(
            Intent(host, stub(launch.slotId))
                .setAction(ACTION)
                .setIdentifier(launch.generation.toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                .putExtra(GuestStubActivity.EXTRA_SLOT, launch.slotId)
                .putExtra(GuestStubActivity.EXTRA_GENERATION, launch.generation)
                .putExtra(GuestStubActivity.EXTRA_ICON, icon)
                .putExtra(GuestStubActivity.EXTRA_LABEL, label),
        )
    }

    fun remove(host: Activity, launch: LaunchDescriptor) {
        slotTasks(host, launch.slotId).forEach { (task, base) ->
            if (matches(base, launch)) task.finishAndRemoveTask()
        }
    }

    private fun matches(base: Intent, launch: LaunchDescriptor): Boolean =
        base.identifier == launch.generation.toString()

    private fun slotTasks(host: Activity, slot: Int): List<Pair<ActivityManager.AppTask, Intent>> {
        val component = ComponentName(host, stub(slot))
        return host.getSystemService(ActivityManager::class.java).appTasks.mapNotNull { task ->
            val base = runCatching { task.taskInfo.baseIntent }.getOrNull() ?: return@mapNotNull null
            if (base.component == component && base.action == ACTION) task to base else null
        }
    }

    private fun stub(slot: Int) = when (slot) {
        0 -> GuestStubActivity0::class.java
        1 -> GuestStubActivity1::class.java
        2 -> GuestStubActivity2::class.java
        3 -> GuestStubActivity3::class.java
        else -> error("Invalid guest slot: $slot")
    }
}
