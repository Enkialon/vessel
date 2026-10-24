package dev.vhyng.virtualengine

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class GuestContentObserversTest {
    @Test
    fun guestObserversReceiveChangesAndCanUnregisterWhileSystemObserversStillWork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val type = context.classLoader.loadClass("dev.vhyng.virtualengine.runtime.GuestContentObservers")
        type.getDeclaredMethod("install", Set::class.java).invoke(
            type.getField("INSTANCE").get(null), setOf("org.example.guest.items"),
        )
        val resolver = context.contentResolver
        val root = Uri.parse("content://org.example.guest.items/items")
        val child = root.buildUpon().appendPath("1").build()
        val seen = mutableListOf<Uri?>()
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uri: Uri?) { seen += uri }
        }
        resolver.registerContentObserver(root, true, observer)
        // This registration must still be handled by the real content service.
        resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        try {
            resolver.notifyChange(child, null, 0)
            assertEquals(listOf(child), seen)
            resolver.notifyChange(Uri.parse("content://org.example.guest.items/other"), null, 0)
            assertEquals(listOf(child), seen)
            resolver.notifyChange(child, observer, 0)
            assertEquals(listOf(child), seen)
        } finally {
            resolver.unregisterContentObserver(observer)
        }
        resolver.notifyChange(child, null, 0)
        assertEquals(listOf(child), seen)
    }
}
