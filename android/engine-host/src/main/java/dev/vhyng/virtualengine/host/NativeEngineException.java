package dev.vhyng.virtualengine.host;

/**
 * Rust 通过 JNI ThrowNew 构造。消息格式为 {@code CODE|message}。
 * 使用运行时异常，因为 native 方法不能在签名里声明受检异常。
 */
public final class NativeEngineException extends RuntimeException {
    public NativeEngineException(String message) {
        super(message);
    }
}
