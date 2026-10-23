# virtual-engine

Android 16 多用户应用虚拟运行引擎。当前里程碑是 **M0 工程骨架**。

首页显示应用版本、平台信息和 Rust core 的 native handshake。`:guest0` 到 `:guest3` 只验证 Manifest 里预声明的进程，不加载第三方 APK。

## 环境

- JDK 17
- Android SDK 36、Build Tools 36.0.0、NDK `28.2.13676358`
- Rust stable，目标 `aarch64-linux-android`
- `cargo-ndk`
- `local.properties` 中的 `sdk.dir`，或环境变量 `ANDROID_HOME`

## 验证

```bash
cargo test --manifest-path rust/Cargo.toml
./gradlew :android:engine-host:verifyHostJni test :app:assembleDebug
```

`verifyHostJni` 在开发机 JVM 上完成 Java 与 `libvirtual_engine.so` 的握手、错误和 panic 往返。`assembleDebug` 产出 arm64 APK。Android 16 真机上的 instrumentation 需要 arm64 设备；本仓库的 `HomeScreenTest` 只在那种设备上运行。
