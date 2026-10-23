# API 契约

日期：2026-10-23。安装、卸载和合作式启动走这条契约。未声明的 Service、广播、Provider 和闹钟不在契约里。

## Kotlin

`VirtualEngineApi` 是唯一对 UI 暴露的引擎入口。

| 方法 | 行为 |
|---|---|
| `handshake()` | 返回 Rust core 版本、ABI、能力列表和两个后端的状态 |
| `probeNative(kind)` | `ok` 返回 `ok`；`error` 抛 `NATIVE_FAILURE`；`panic` 抛 `NATIVE_PANIC`；其他值抛 `INVALID_ARGUMENT` |
| `createSpace(name)` | 创建空间并返回新的正整数 id。空白或带路径分隔符的名字抛 `INVALID_ARGUMENT` |
| `listSpaces()` | 返回 `{id, name, state}`。删除后的 id 不再出现 |
| `deleteSpace(spaceId)` | 只删除这个空间的目录和记录。不存在抛 `NOT_FOUND`。槽仍被占用抛 `CONFLICT` |
| `listInstalled(spaceId)` | 读取该空间的安装记录。没有记录时是空列表。空间不存在抛 `NOT_FOUND` |
| `releaseLease(slotId, generation)` | 只有 generation 匹配且死亡已确认时才释放。陈旧 generation、重复释放、进程仍占用都返回 `false` |
| `installApks(spaceId, uris)` | 复制到 staging，校验 zip 和签名后提交。空列表抛 `INVALID_ARGUMENT`。签名失败、路径穿越、`sharedUserId`、ABI 或 minSdk 不支持时失败，并放弃 staging |
| `uninstall(handle, keepData)` | 解除这个空间的安装记录。`keepData=false` 删除该空间的数据目录。catalog 仍被其他空间引用时保留 |
| `prepareLaunch(handle)` | 占用一个空闲槽并进入 `STARTING`，返回 slot、generation、入口类和 Activity 类名。包已占槽或池满时抛 `CONFLICT` |

`GuestLoadGate.refuseToLoad` 不打开调用方给出的路径，直接抛 `UNSUPPORTED`。`GuestRuntime.load` 只接受规范化后落在 `filesDir/virtual-engine/catalog/` 里的 APK。

`ComponentGateway` 的 `startService`、`bindService`、`sendBroadcast`、`queryProvider`、`scheduleAlarm` 都抛 `UNSUPPORTED`。

空间 id 由 SQLite `AUTOINCREMENT` 分配，删除后不复用，也不是 Android `UserHandle`。

握手 JSON 使用严格字段，未知字段拒绝解码：

```json
{
  "coreVersion": "0.1.0",
  "abi": "arm64-v8a",
  "capabilities": ["handshake", "structured-errors", "userland-virtual-scaffold", "spaces", "slot-leases", "virtual-install", "guest-entrypoint"],
  "primaryBackend": "USERLAND_VIRTUAL",
  "backends": [
    {"backend": "USERLAND_VIRTUAL", "status": "SCAFFOLD", "reason": "..."},
    {"backend": "SYSTEM_PROFILE", "status": "RESERVED", "reason": "..."}
  ]
}
```

`virtual-install` 表示 staging、签名校验和 revision 提交已经可用。`guest-entrypoint` 表示合作式入口可以在预声明进程里加载。这里没有 `dex-loading` 或 `standard-activity`。

## JNI

库名：`libvirtual_engine.so`

| Java 方法 | Rust 符号 |
|---|---|
| `NativeEngine.nativeHandshake()` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeHandshake` |
| `NativeEngine.nativeProbe(String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeProbe` |
| `NativeEngine.nativeOpen(String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeOpen` |
| `NativeEngine.nativeCreateSpace(String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeCreateSpace` |
| `NativeEngine.nativeListSpaces()` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeListSpaces` |
| `NativeEngine.nativeDeleteSpace(long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeDeleteSpace` |
| `NativeEngine.nativeListInstalled(long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeListInstalled` |
| `NativeEngine.nativeReleaseLease(int, long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeReleaseLease` |
| `NativeEngine.nativeBeginStaging(long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeBeginStaging` |
| `NativeEngine.nativeStagingFile(String, String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeStagingFile` |
| `NativeEngine.nativeAbortStaging(String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeAbortStaging` |
| `NativeEngine.nativeInspectStaged(String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeInspectStaged` |
| `NativeEngine.nativeCommitInstall(long, String, String, String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeCommitInstall` |
| `NativeEngine.nativeUninstall(long, String, boolean)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeUninstall` |
| `NativeEngine.nativePrepareLaunch(long, String)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativePrepareLaunch` |
| `NativeEngine.nativeLaunchPayload(int, long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeLaunchPayload` |
| `NativeEngine.nativeNoteReady(int, long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeNoteReady` |
| `NativeEngine.nativeNoteDeath(int, long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeNoteDeath` |
| `NativeEngine.nativeNoteStopping(int, long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeNoteStopping` |
| `NativeEngine.nativeCancelBeforeStart(int, long)` | `Java_dev_vhyng_virtualengine_host_NativeEngine_nativeCancelBeforeStart` |

失败时抛出 `NativeEngineException`，消息为 `CODE|message`。Rust panic 在边界被捕获后变成 `NATIVE_PANIC`，不把进程打崩，也不返回成功。新增的业务错误码是 `NOT_FOUND` 和 `CONFLICT`。

注册表放在 `<filesDir>/virtual-engine/registry/engine.db`。JNI 不暴露 SQL。

## 进程池

宿主 Manifest 合并进四个不导出的 Activity：`:guest0`、`:guest1`、`:guest2`、`:guest3`，以及只在主进程运行的 `GuestSessionService`。没有 generation 的启动只报告 slot、进程名和 pid。带 generation 的启动先向主进程 claim，generation 匹配才拿到 catalog 路径。Activity 销毁时先记 `STOPPING` 再结束本进程，槽要等死亡确认后才释放。从未真正 `startActivity` 的租约走 `cancelBeforeStart`。

槽状态机有 4 个槽，状态是 `FREE/RESERVED/STARTING/ACTIVE/STOPPING/DEAD/FAILED`。启动恢复把仍占用的槽降为未确认的 `DEAD`。中断的 `STAGING` 在打开注册表时变成 `FAILED`，不会被提升成已安装。
