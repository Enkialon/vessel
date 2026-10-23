package dev.vhyng.virtualengine.host;

import java.io.File;
import java.io.FileOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class HostJniCheck {
    public static void main(String[] args) throws Exception {
        String json = NativeEngine.nativeHandshake();
        require(json.contains("\"coreVersion\":\"0.1.0\""), "handshake coreVersion");
        require(json.contains("\"primaryBackend\":\"USERLAND_VIRTUAL\""), "handshake backend");
        require(json.contains("handshake"), "handshake capability");
        require(!json.contains("standard-activity"), "handshake must not claim standard activity");

        String ok = NativeEngine.nativeProbe("ok");
        require("ok".equals(ok), "ok probe");

        try {
            NativeEngine.nativeProbe("error");
            throw new AssertionError("error probe returned instead of throwing");
        } catch (NativeEngineException error) {
            require(error.getMessage() != null && error.getMessage().startsWith("NATIVE_FAILURE|"), "error code");
        }

        try {
            NativeEngine.nativeProbe("panic");
            throw new AssertionError("panic probe returned instead of throwing");
        } catch (NativeEngineException error) {
            require(error.getMessage() != null && error.getMessage().startsWith("NATIVE_PANIC|"), "panic code");
        }

        try {
            NativeEngine.nativeProbe("nope");
            throw new AssertionError("unknown probe returned instead of throwing");
        } catch (NativeEngineException error) {
            require(error.getMessage() != null && error.getMessage().startsWith("INVALID_ARGUMENT|"), "invalid code");
        }

        File root = new File(System.getProperty("java.io.tmpdir"), "ve-m1-" + System.nanoTime());
        NativeEngine.nativeOpen(root.getAbsolutePath());
        long first = NativeEngine.nativeCreateSpace("A");
        long second = NativeEngine.nativeCreateSpace("B");
        require(first > 0 && second > first, "space ids increase");
        String listed = NativeEngine.nativeListSpaces();
        require(listed.contains("\"id\":" + first + ","), "list contains first space");
        require(listed.contains("\"name\":\"A\""), "list name A");
        require(listed.contains("\"name\":\"B\""), "list name B");
        require("[]".equals(NativeEngine.nativeListInstalled(first)), "no installs yet");
        NativeEngine.nativeDeleteSpace(first);
        String afterDelete = NativeEngine.nativeListSpaces();
        require(!afterDelete.contains("\"id\":" + first + ","), "deleted id is gone");
        require(afterDelete.contains("\"id\":" + second + ","), "second space remains");
        try {
            NativeEngine.nativeDeleteSpace(first);
            throw new AssertionError("deleted space still exists");
        } catch (NativeEngineException error) {
            require(error.getMessage() != null && error.getMessage().startsWith("NOT_FOUND|"), "deleted space");
        }
        long third = NativeEngine.nativeCreateSpace("C");
        require(third != first && third > second, "space id is not reused");
        require(!NativeEngine.nativeReleaseLease(0, 1L), "release without a confirmed death");
        try {
            NativeEngine.nativeCreateSpace(" ");
            throw new AssertionError("blank space name returned instead of throwing");
        } catch (NativeEngineException error) {
            require(error.getMessage() != null && error.getMessage().startsWith("INVALID_ARGUMENT|"), "blank space");
        }

        long zipSpace = NativeEngine.nativeCreateSpace("zip");
        String ticket = NativeEngine.nativeBeginStaging(zipSpace);
        String base = NativeEngine.nativeStagingFile(ticket, "base.apk");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(base))) {
            zip.putNextEntry(new ZipEntry("../outside.txt"));
            zip.write(new byte[] {1});
            zip.closeEntry();
        }
        try {
            NativeEngine.nativeInspectStaged(ticket);
            throw new AssertionError("zip slip was accepted");
        } catch (NativeEngineException error) {
            require(error.getMessage() != null && error.getMessage().startsWith("INVALID_ARGUMENT|"), "zip slip");
        }
        NativeEngine.nativeAbortStaging(ticket);

        System.out.println("host jni check ok");
    }

    private static void require(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }

    private HostJniCheck() {}
}
