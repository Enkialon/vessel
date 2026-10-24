package dev.vhyng.virtualengine.runtime

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import org.junit.Test

class GuestExternalStorageTest {
    @Test
    fun spacesAndGuestsHaveSeparateDirectoriesWithinHostStorage() {
        val volume = File("/volume/Android/data/org.example.host/files")
        val first = GuestExternalStorage.root(volume, File("/engine/spaces/1/apps/guest-a/data"))!!
        val second = GuestExternalStorage.root(volume, File("/engine/spaces/2/apps/guest-a/data"))!!
        val other = GuestExternalStorage.root(volume, File("/engine/spaces/1/apps/guest-b/data"))!!
        assertEquals(File(volume, "virtual/1/guest-a"), first)
        assertNotEquals(first, second)
        assertNotEquals(first, other)
        assertEquals(File(first, "files"), GuestExternalStorage.files(first, null))
        assertEquals(File(first, "files/Pictures/nested"), GuestExternalStorage.files(first, "Pictures/nested"))
    }

    @Test
    fun unavailableVolumeStaysUnavailableAndTypesCannotEscape() {
        assertNull(GuestExternalStorage.root(null, File("/engine/spaces/1/apps/guest/data")))
        assertNull(GuestExternalStorage.files(null, null))
        val root = File("/volume/guest")
        for (type in listOf("../other", "/other", "Pictures/../../other", "..\\other")) {
            assertFailsWith<IllegalArgumentException> { GuestExternalStorage.files(root, type) }
        }
    }
}
