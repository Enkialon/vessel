package dev.vhyng.virtualengine.host

internal interface NativeGateway {
    fun handshakeJson(): String

    fun probe(kind: String): String

    fun open(root: String) {}

    fun createSpace(name: String): Long

    fun listSpacesJson(): String

    fun deleteSpace(spaceId: Long)

    fun listInstalledJson(spaceId: Long): String

    fun releaseLease(slotId: Int, generation: Long): Boolean

    fun beginStaging(spaceId: Long): String = throw UnsupportedOperationException("native")

    fun stagingFile(ticket: String, name: String): String = throw UnsupportedOperationException("native")

    fun abortStaging(ticket: String): Unit = throw UnsupportedOperationException("native")

    fun inspectStaged(ticket: String): String = throw UnsupportedOperationException("native")

    fun commitInstall(spaceId: Long, ticket: String, packageName: String, metadataJson: String): String =
        throw UnsupportedOperationException("native")

    fun uninstall(spaceId: Long, packageName: String, keepData: Boolean): String =
        throw UnsupportedOperationException("native")

    fun prepareLaunch(spaceId: Long, packageName: String): String = throw UnsupportedOperationException("native")

    fun launchPayload(slotId: Int, generation: Long): String = throw UnsupportedOperationException("native")

    fun noteReady(slotId: Int, generation: Long): Boolean = throw UnsupportedOperationException("native")

    fun confirmProcessAbsent(slotId: Int): Boolean = false

    fun noteDeath(slotId: Int, generation: Long): Boolean = throw UnsupportedOperationException("native")

    fun noteStopping(slotId: Int, generation: Long): Boolean = throw UnsupportedOperationException("native")

    fun cancelBeforeStart(slotId: Int, generation: Long): Boolean = throw UnsupportedOperationException("native")
}

internal object JniNativeGateway : NativeGateway {
    override fun handshakeJson(): String = NativeEngine.nativeHandshake()

    override fun probe(kind: String): String = NativeEngine.nativeProbe(kind)

    override fun open(root: String) {
        NativeEngine.nativeOpen(root)
    }

    override fun createSpace(name: String): Long = NativeEngine.nativeCreateSpace(name)

    override fun listSpacesJson(): String = NativeEngine.nativeListSpaces()

    override fun deleteSpace(spaceId: Long) {
        NativeEngine.nativeDeleteSpace(spaceId)
    }

    override fun listInstalledJson(spaceId: Long): String = NativeEngine.nativeListInstalled(spaceId)

    override fun releaseLease(slotId: Int, generation: Long): Boolean =
        NativeEngine.nativeReleaseLease(slotId, generation)

    override fun beginStaging(spaceId: Long): String = NativeEngine.nativeBeginStaging(spaceId)

    override fun stagingFile(ticket: String, name: String): String = NativeEngine.nativeStagingFile(ticket, name)

    override fun abortStaging(ticket: String) = NativeEngine.nativeAbortStaging(ticket)

    override fun inspectStaged(ticket: String): String = NativeEngine.nativeInspectStaged(ticket)

    override fun commitInstall(spaceId: Long, ticket: String, packageName: String, metadataJson: String): String =
        NativeEngine.nativeCommitInstall(spaceId, ticket, packageName, metadataJson)

    override fun uninstall(spaceId: Long, packageName: String, keepData: Boolean): String =
        NativeEngine.nativeUninstall(spaceId, packageName, keepData)

    override fun prepareLaunch(spaceId: Long, packageName: String): String =
        NativeEngine.nativePrepareLaunch(spaceId, packageName)

    override fun launchPayload(slotId: Int, generation: Long): String =
        NativeEngine.nativeLaunchPayload(slotId, generation)

    override fun noteReady(slotId: Int, generation: Long): Boolean = NativeEngine.nativeNoteReady(slotId, generation)

    override fun confirmProcessAbsent(slotId: Int): Boolean = NativeEngine.nativeConfirmProcessAbsent(slotId)

    override fun noteDeath(slotId: Int, generation: Long): Boolean = NativeEngine.nativeNoteDeath(slotId, generation)

    override fun noteStopping(slotId: Int, generation: Long): Boolean =
        NativeEngine.nativeNoteStopping(slotId, generation)

    override fun cancelBeforeStart(slotId: Int, generation: Long): Boolean =
        NativeEngine.nativeCancelBeforeStart(slotId, generation)
}
