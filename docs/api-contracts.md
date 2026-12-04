# API 契约

日期：2026-12-04。安装、卸载和合作式启动走这条契约。未声明的 Service、广播、Provider 和闹钟不在契约里。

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

`ComponentGateway` 的 `bindService`、`sendBroadcast`、`queryProvider`、`scheduleAlarm` 都抛 `UNSUPPORTED`。`startService`/`stopService` 走客人进程内的显式、同进程 Service 注册表，见下文「客人组件」。

标准 Activity 的启动分成准备、初始化、挂载三个阶段。准备阶段校验 APK 路径、入口组件和 Android 16 框架签名；初始化阶段建立进程内客人环境；挂载阶段创建 Activity 实例。框架签名不在已验证范围内时抛 `UNSUPPORTED`，消息带方法和阶段。初始化中途失败会把该进程标记为不可再用，经会话死亡流程终止，不会在同一进程里重试。

显式同进程跳转按客人清单组件判断 `FLAG_ACTIVITY_SINGLE_TOP`。目标是当前已挂载的客人组件时，宿主将新 Intent 转交给原实例的 `onNewIntent`。目标不同则创建新的客人界面实例，即使两者共用同一个宿主 stub 类。

客人 Context 提供 Android 16 的禁用状态 AutofillManager，用于界面库初始化。它没有系统 Autofill 后端，客人普通输入继续走系统输入法。标准客人界面的 View 子树也标记为不参与自动填充。

Debug 构建在 Logcat 的 `VirtualEngine` 标签下记录 `event=guest_bridge`。记录包含 slot、generation、PID、桥接操作和结果。异常记录保留原始栈帧及异常类型，同一会话内的重复错误合并。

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

宿主 Manifest 合并进四个不导出的 Activity：`:guest0`、`:guest1`、`:guest2`、`:guest3`，以及只在主进程运行的 `GuestSessionService`。没有 generation 的启动只报告 slot、进程名和 pid。

宿主主进程的会话协调对象按 `(slotId, generation, pid)` 管理会话，AIDL 事件是：

| 方法 | 语义 |
|---|---|
| `claim(slot, generation, client)` | 领取启动参数，返回 payload JSON 或 `ERR\|CODE\|message`。同一代、同一进程重复领取返回同一 payload；其他进程领取同代返回 `CONFLICT`。不会把槽置为 `ACTIVE` |
| `ready(slot, generation)` | 客人运行时（Application/ClassLoader/Provider）初始化完成后调用，槽从 `STARTING` 进入 `ACTIVE`，重复调用幂等。会话已停止接收挂载时返回 `false` |
| `mount(slot, generation, instance)` | 一个宿主 stub Activity 实例挂载了客人界面。`instance` 是实例标记。已进入停止流程时返回 `false` |
| `unmount(slot, generation, instance, finishing)` | 解除挂载。旧实例的迟到回调不会解除新挂载；最后一个挂载解除后才进入交接窗口，`finishing=true` 用较短窗口 |
| `components(slot, generation, running)` | 客人进程是否仍有必须保活的标准组件（当前是已启动的 Service） |
| `requestStop(slot, generation, finishing)` | 客人请求结束空闲会话。仍有挂载或运行中组件时被忽略。等候配置重建时使用较长交接窗口 |
| `abort(slot, generation)` | 初始化污染了客人进程。允许从 `STARTING` 进入 `STOPPING`，即使已有组件也结束进程，确认死亡后释放槽 |

会话服务校验调用 UID 和进程身份。配置变更时旧的客人 Activity 实例被销毁，Application、ClassLoader 和会话保留；新实例在交接窗口内挂载即取消停止。窗口超时且没有仍需运行的组件时，会话先记 `STOPPING`、结束客人进程，并轮询确认死亡后才释放槽；等待死亡超时则保留占用，等死亡回调继续清理。迟到或重复的停止、死亡回调按 generation 校验，不影响下一代租约。从未真正 `startActivity` 的租约由宿主 UI 走 `cancelBeforeStart`。客人进程在绑定前记录 generation、PID 和内核启动时间。绑定或领取失败时退出客人进程，宿主凭记录确认死亡后回收同一代租约。

## 客人组件

宿主为四个槽位分别启动独立的 Android 任务。系统最近任务可以切换客人和 Box，普通返回仍按客人页面栈处理。再次启动同一空间里的同一客人时，宿主只复用仍存活、已就绪且未停止的会话，并核对任务的槽位和 generation。有页面栈时将原任务带回前台，页面栈已结束时在原会话重新挂载入口。重新挂载期间保留交接窗口，避免空闲回收与启动交错。应用菜单中的「停止运行」结束会话，槽位在确认进程死亡后释放。

同一客人进程内的显式 Service 由 `GuestServices` 管理：`onCreate`、重复 `startService` 各一次 `onStartCommand`、`stopService`/`stopSelf`/`stopSelfResult` 到 `onDestroy`，全部在主线程执行。只在以下条件全部满足时启动：

- Intent 带显式组件，包名是当前客人包名；
- 组件在当前 APK 的 `<service>` 里声明；
- `GuestComponentSettings` 判定为启用；
- `android:process` 为空或等于当前客人进程。

客人进程持有会话绑定。已启动的 Service 让会话保持存活，最后一个 Service 销毁且没有界面挂载时，通过该绑定通知宿主并结束空闲会话。绑定 Service、前台 Service、跨客人进程 Service、静态广播和闹钟仍未桥接，继续返回 `UNSUPPORTED`。

通过 `PendingIntent.getBroadcast` 创建的客人广播令牌，只支持当前 APK 声明且启用的显式同进程 BroadcastReceiver，且每个令牌只含一个 Intent。系统持有宿主 UID 创建的代理令牌；原始客人 Intent 和分发映射保留在客人进程内，不将虚拟包名作为系统调用身份。映射随客人进程结束而失效，因此不能用于冷启动投递。隐式、跨进程和多 Intent 广播 PendingIntent 仍为 `UNSUPPORTED`。

清单入口由结构化 XML 解析决定：只有同一个 `<intent-filter>` 同时声明 `MAIN` 和 `LAUNCHER` 才算启动器；组件声明顺序决定优先级；`activity-alias` 返回它的 `targetActivity`。没有启动过滤器时保留历史回退：取第一个启用组件。解析结果写入 `components.json`，缓存 schema 变化或文件损坏时从原 APK 重建，并以原子替换发布。

槽状态机有 4 个槽，状态是 `FREE/RESERVED/STARTING/ACTIVE/STOPPING/DEAD/FAILED`。启动恢复把仍占用的槽降为未确认的 `DEAD`。中断的 `STAGING` 在打开注册表时变成 `FAILED`，不会被提升成已安装。
