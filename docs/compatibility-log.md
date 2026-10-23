# 兼容性日志

## 2026-10-23 · 去掉内置测试 APK

`guest/sdk-demo` 和 `guest/standard-activity` 已从工程移除。宿主不再打包这两个 APK。安装验证改为从文件选择普通应用。

## 2026-10-23 · 安装、合作式入口、标准 Activity

Rust 工作区测试 23 个通过：握手能力含 `virtual-install` 和 `guest-entrypoint`，不含 `dex-loading` 或 `standard-activity`；zip 路径穿越不产生安装记录；两个空间共享一份 catalog；1000 次槽位循环、四槽满后 `CONFLICT`、超时不释放活进程。`verifyHostJni` 额外拒绝了带 `../` 条目的 zip。JVM 测试覆盖空安装列表 `INVALID_ARGUMENT`，以及 Service、广播、Provider、闹钟的 `UNSUPPORTED`。`assembleDebug` 成功，宿主 APK 带上 `assets/guest-sdk-demo.apk` 和 `assets/guest-standard-activity.apk`。示例 APK 只引用 `GuestEntrypoint`，不把宿主运行时打进去。

同一台小米 23116PN5BC 已装上 `0.2.0` debug APK。进程拉起后 logcat 有 `handshake result=ok`（core `0.1.0`，abi `arm64-v8a`）和 `list_spaces result=ok`。当时锁屏仍开着（`mDreamingLockscreen=true`，焦点在 NotificationShade），没有点到安装、启动或卸载。因此这次没有真机记录：两个空间的数据隔离、示例入口的文件和网络，以及标准 Activity 的 `ActivityNotFoundException`。代码里的标准 Activity 探针只在 `startActivity` 抛出 `ActivityNotFoundException` 时记 No-Go，没有隐藏 API 桥。没有做长时间 FD 或内存剖面；示例界面如果跑起来，只会显示当时的 `/proc/self/fd` 数量。

## 2026-10-23 · M1 空间与注册表

Rust 测试 21 个通过。覆盖空间 id 不复用、两空间同包数据隔离、符号链接删除不越过目录、1000 次并发 reserve/release、陈旧 death、重复释放、超时不复用槽，以及把数据库里的 `ACTIVE` 恢复成未确认 `DEAD`。

`verifyHostJni` 在开发机加载宿主库：创建 A、B，删除 A 后 id 不复用，空安装列表是 `[]`，未确认死亡的租约释放返回 false，空白空间名抛 `INVALID_ARGUMENT`。JVM 单元测试和 `assembleDebug` 通过。panic 探针仍会在 stderr 打出默认钩子，调用方收到 `NATIVE_PANIC`。

同一台小米 23116PN5BC 已装上新的 debug APK。进程拉起后 logcat 有 `handshake result=ok`（core `0.1.0`，abi `arm64-v8a`）和 `list_spaces result=ok`。`run-as` 看到 `<filesDir>/virtual-engine/` 下的 `catalog`、`spaces`、`staging`、`logs`、`registry/engine.db`。

当时锁屏是开着的（`mDreamingLockscreen=true`），界面停在通知栏，没能点到「创建空间」和「删除最后创建的空间」。这两个按钮还没有真机点击记录。

## 2026-10-23 · 小米真机

| 项 | 值 |
|---|---|
| 设备 | Xiaomi 23116PN5BC（shennong），序列号 9d535117 |
| 系统 | Android 16，SDK 36，构建号 `BP2A.250605.031.A3` |
| ABI | arm64-v8a |
| 页面大小 | 4096（4 KB）。16 KB 对齐的 `libvirtual_engine.so` 可以加载 |

已安装 `app-debug.apk` 并打开首页。界面显示应用版本 `0.1.0-m0`、SDK 36、ABI `arm64-v8a`、页面大小 4096。Native handshake 为 core `0.1.0`、`USERLAND_VIRTUAL` / `SCAFFOLD`，`SYSTEM_PROFILE` 为 `RESERVED`。

打开「USB 调试（安全设置）」之后，adb 可以模拟点击。真机结果：

- 错误探针：`NATIVE_FAILURE`
- panic 探针：`NATIVE_PANIC`，进程没有退出
- `:guest0` 到 `:guest3` 分别跑在 `dev.vhyng.virtualengine:guestN`，界面显示对应 slot 和 pid

Gradle 的 `connectedDebugAndroidTest` 仍会因 `INSTALL_GRANT_ALL_REQUESTED_PERMISSIONS` 被系统拒绝。shell 也不能直接启动未导出的 stub。

## 2026-10-23 · M0 构建机记录

| 项 | 值 |
|---|---|
| 构建机 | Linux 7.0.0-38-generic，x86_64 |
| JDK | 17.0.2（Gradle 实际使用） |
| Gradle / AGP | 9.6.0 / 9.4.1 |
| Kotlin | 2.2.10（AGP 内置 Kotlin） |
| Rust | 1.99.1 |
| compileSdk / minSdk / targetSdk | 36 / 36 / 36 |
| NDK | 28.2.13676358 |
| 打包 ABI | arm64-v8a |
| native 链接平台 | API 35。该 NDK sysroot 没有 API 36 的 crt/liblog；库本身不使用 API 36 符号 |
| ELF LOAD 对齐 | `0x4000`（16 KB） |
| 调试 APK | `app/build/outputs/apk/debug/app-debug.apk` |
| APK 内 native 库 | `lib/arm64-v8a/libvirtual_engine.so` |
| Manifest 进程 | `:guest0` `:guest1` `:guest2` `:guest3`，均不导出 |

### 已执行的验证

- `cargo test --manifest-path rust/Cargo.toml`：7 个测试通过。覆盖握手能力边界、错误码、panic 不逃出探针。
- `./gradlew :android:engine-host:verifyHostJni`：开发机 JVM 加载宿主 `.so`，握手 JSON 含 `coreVersion=0.1.0` 与 `USERLAND_VIRTUAL`。`error`、`panic`、`nope` 分别抛出 `NATIVE_FAILURE`、`NATIVE_PANIC`、`INVALID_ARGUMENT`。panic 仍会在 stderr 打出 Rust 默认钩子日志，进程不退出，调用方收到的是错误码。
- `./gradlew test`：JVM 单元测试 9 个通过（契约解析 3、编排器 4、加载门闩 2）。
- `./gradlew :app:assembleDebug`：成功。

### 真机上还没完成的部分

- `HomeScreenTest` 能装上，但 `ActivityScenario` 启动后没有返回结果，随后被停掉。首页、探针和 stub 是用 adb 点击后从界面和 logcat 读到的。

## 标准 Activity 预检（不是真机结论）

公开 SDK 可以做三件事：`DexClassLoader` 加载 DEX、`ResourcesProvider.loadFromApk` 加载资源、`PackageManager.getPackageArchiveInfo` 读取元数据。

公开 SDK 做不到的是：把未安装 APK 里的 Activity 注册进系统，并让系统把 `onCreate` 到 `onDestroy` 直接派发给那个类。系统只会启动 Manifest 里已经声明的组件。

M0 决定：主线继续做 `USERLAND_VIRTUAL` 和后面的合作式 guest。标准 Activity 仍是 M5 的 Go/No-Go，不在这一步引入隐藏 API，也不把整个项目标成 No-Go。这个判断来自平台约束，还不是 Android 16 真机实测。
