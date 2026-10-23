package dev.vhyng.virtualengine.host;

/**
 * JNI 入口。符号名必须与 Rust 导出的 Java_dev_vhyng_virtualengine_host_NativeEngine_* 一致。
 */
public final class NativeEngine {
    static {
        System.loadLibrary("virtual_engine");
    }

    private NativeEngine() {}

    public static native String nativeHandshake();

    public static native String nativeProbe(String kind);

    public static native void nativeOpen(String root);

    public static native long nativeCreateSpace(String name);

    public static native String nativeListSpaces();

    public static native void nativeDeleteSpace(long spaceId);

    public static native String nativeListInstalled(long spaceId);

    public static native boolean nativeReleaseLease(int slotId, long generation);

    public static native String nativeBeginStaging(long spaceId);

    public static native String nativeStagingFile(String ticket, String name);

    public static native void nativeAbortStaging(String ticket);

    public static native String nativeInspectStaged(String ticket);

    public static native String nativeCommitInstall(
            long spaceId,
            String ticket,
            String packageName,
            String metadataJson);

    public static native String nativeUninstall(long spaceId, String packageName, boolean keepData);

    public static native String nativePrepareLaunch(long spaceId, String packageName);

    public static native String nativeLaunchPayload(int slotId, long generation);

    public static native boolean nativeNoteReady(int slotId, long generation);

    public static native boolean nativeConfirmProcessAbsent(int slotId);

    public static native boolean nativeNoteDeath(int slotId, long generation);

    public static native boolean nativeNoteStopping(int slotId, long generation);

    public static native boolean nativeCancelBeforeStart(int slotId, long generation);
}
