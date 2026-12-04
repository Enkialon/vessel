# virtual-engine

Android 16 多用户应用虚拟运行引擎。当前里程碑是 **M0 工程骨架**。

首页是导入应用的图标网格：用右下角的 `+` 或其上方按钮导入 APK，点击图标启动，长按查看应用信息和卸载。左上角的三道横线打开空间抽屉，可切换、新建和删除空间，当前空间只在抽屉里用勾选表示。引擎版本、平台信息和 native handshake 只保留在不出现在界面入口的开发者控制台。从文件安装的普通应用在预声明进程 `:guest0` 到 `:guest3` 里打开。

开发者控制台不声明 launcher，也不从界面链接，需要时用 adb 启动：

```bash
adb shell am start -n dev.vhyng.virtualengine/.MainActivity
```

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
