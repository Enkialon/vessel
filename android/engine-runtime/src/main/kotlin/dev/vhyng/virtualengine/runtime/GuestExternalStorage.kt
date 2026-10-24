package dev.vhyng.virtualengine.runtime

import java.io.File

/** Guest storage stays beneath the external directory owned by the real host UID. */
internal object GuestExternalStorage {
    fun root(hostExternalFiles: File?, dataDir: File): File? {
        if (hostExternalFiles == null) return null
        // dataDir is <engine>/spaces/<space>/apps/<encoded-package>/data.
        val app = requireNotNull(dataDir.parentFile)
        val space = requireNotNull(app.parentFile?.parentFile)
        return File(hostExternalFiles, "virtual/${space.name}/${app.name}")
    }

    fun files(root: File?, type: String?): File? {
        if (root == null) return null
        val files = File(root, "files")
        if (type == null) return files
        require(!File(type).isAbsolute && !type.contains('\\') && !type.contains('\u0000') &&
            type.split('/').none { it == ".." || it == "." }) { "external directory type is invalid" }
        return File(files, type)
    }
}
