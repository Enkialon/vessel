package dev.vhyng.virtualengine

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class GuestNotificationChannelsTest {
    @Test
    fun channelQueriesUseRealIdentityAndIsolateGuestsAndHost() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        val bridge = context.classLoader.loadClass("dev.vhyng.virtualengine.runtime.GuestNotificationChannels")
        val install = bridge.getDeclaredMethod("install", String::class.java, String::class.java, String::class.java)
        val instance = bridge.getField("INSTANCE").get(null)
        // install also enables the narrowly scoped platform reflection used below.
        install.invoke(instance, context.packageName, "org.example.first", "notification-test-bootstrap")
        val field = NotificationManager::class.java.getDeclaredField("sService").apply { isAccessible = true }
        val proxy = field.get(null)
        val handler = java.lang.reflect.Proxy.getInvocationHandler(proxy)
        val real = handler.javaClass.getDeclaredField("real").apply { isAccessible = true }.get(handler)
        val serviceType = Class.forName("android.app.INotificationManager")
        val sliceType = Class.forName("android.content.pm.ParceledListSlice")
        val marker = "channel-test-${System.nanoTime()}"
        val userId = Process.myUid() / 100_000
        val ownedIds = mutableSetOf<String>()
        val ownedGroups = mutableSetOf<String>()
        fun call(name: String, vararg args: Any): Any? = serviceType.methods.single {
            it.name == name && it.parameterCount == args.size
        }.invoke(field.get(null), *args)
        fun slice(items: List<Any>) = sliceType.getConstructor(List::class.java).newInstance(items)
        fun channels(pkg: String): List<NotificationChannel> {
            val result = call("getNotificationChannels", context.packageName, pkg, userId)!!
            @Suppress("UNCHECKED_CAST")
            return result.javaClass.getMethod("getList").invoke(result) as List<NotificationChannel>
        }
        fun select(guest: String, dir: String) {
            field.set(null, real)
            install.invoke(instance, context.packageName, guest, dir)
        }
        try {
            manager.createNotificationChannel(NotificationChannel(marker, marker, NotificationManager.IMPORTANCE_LOW))
            ownedIds += marker
            select("org.example.first", "$marker/space-one/first")
            // IDs equal to the package are ordinary IDs, never attribution arguments.
            val id = "org.example.first"
            call("createNotificationChannelGroups", "org.example.first",
                slice(listOf(NotificationChannelGroup(id, marker))))
            val original = NotificationChannel(id, marker, NotificationManager.IMPORTANCE_LOW).apply {
                description = "preserve channel metadata"
                group = id
                enableVibration(true)
            }
            call("createNotificationChannels", "org.example.first", slice(listOf(original)))
            assertEquals(id, original.id)
            val first = channels("org.example.first").single()
            assertEquals(id, first.id)
            assertEquals(id, first.group)
            assertEquals(original.description, first.description)
            assertTrue(first.shouldVibrate())
            val hostChannels = manager.notificationChannels.filter { it.name == marker }
            ownedIds += hostChannels.map { it.id }
            ownedGroups += manager.notificationChannelGroups.filter { it.name == marker }.map { it.id }
            assertEquals(2, hostChannels.size)
            assertTrue(hostChannels.any { it.id == marker })

            select("org.example.second", "$marker/space-one/second")
            assertTrue(channels("org.example.second").isEmpty())
            call("createNotificationChannels", "org.example.second",
                slice(listOf(NotificationChannel(id, marker, NotificationManager.IMPORTANCE_DEFAULT))))
            ownedIds += manager.notificationChannels.filter { it.name == marker }.map { it.id }
            assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channels("org.example.second").single().importance)
            // The same package imported into another space must also have a distinct namespace.
            select("org.example.first", "$marker/space-two/first")
            assertTrue(channels("org.example.first").isEmpty())

            select("org.example.first", "$marker/space-one/first")
            assertEquals(NotificationManager.IMPORTANCE_LOW, channels("org.example.first").single().importance)
            assertEquals(manager.areNotificationsEnabled(), call("areNotificationsEnabled", "org.example.first"))
            val one = call("getNotificationChannel", context.packageName, userId,
                "org.example.first", id) as NotificationChannel
            assertEquals(id, one.id)
            val group = call("getNotificationChannelGroup", "org.example.first", id) as NotificationChannelGroup
            assertEquals(id, group.id)
            assertEquals(listOf(id), group.channels.map { it.id })
            call("deleteNotificationChannelGroup", "org.example.first", id)
            assertTrue(channels("org.example.first").isEmpty())
            assertNotNull(manager.getNotificationChannel(marker))
            select("org.example.second", "$marker/space-one/second")
            assertEquals(id, channels("org.example.second").single().id)
        } finally {
            field.set(null, real)
            ownedIds.forEach(manager::deleteNotificationChannel)
            ownedGroups.forEach(manager::deleteNotificationChannelGroup)
        }
    }
}
