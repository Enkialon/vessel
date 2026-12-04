# 兼容性日志

## 2026-12-04 · 客人广播 PendingIntent

Android 校验 `IActivityManager.getIntentSender*` 的创建包名必须属于调用 UID。客人进程使用宿主 UID，因此直接用虚拟包名创建广播 PendingIntent 会抛 `SecurityException`。现在只对当前客人清单中已启用、显式、同进程的单个 BroadcastReceiver 做宿主令牌代理：系统令牌由宿主真实 UID 持有，原客人 Intent 留在客人进程，私有动态接收器收到发送后再调用客人接收器。同步设置的 `AsUser` 调用也接入现有虚拟同步回退，不请求或伪造 `WRITE_SYNC_SETTINGS`。

限制仍然明确：代理映射只在当前客人进程存活期间有效；跨进程、隐式、多 Intent 的客人广播 PendingIntent，冷启动后的接收投递和通知发布仍未桥接。Android 16 真机启动 Soul 后，客人主 Activity 成功挂载且进程继续运行；本轮未观察到新的 PendingIntent 或同步设置致命异常。具体 PendingIntent 投递路径尚未在真机触发验收。

## 2026-12-04 · 会话页跳转与输入焦点

在小米 23116PN5BC、Android 16 上从聊天列表点击会话行。修复前，两个客人组件共用的宿主 stub 被 `SINGLE_TOP` 错误复用。成功创建会话页后，系统 Autofill 又因客人组件未注册而导致主线程等待 5 秒。加载窗口的 `NOT_FOCUSABLE` 也曾残留在新窗口上。

显式跳转按客人清单组件决定是否保留 `SINGLE_TOP`。宿主转发同组件的 `onNewIntent`，加载界面保持窗口可聚焦。Android 16 仍可能按启发式为已排除的输入框触发 Autofill，Compose 又要求 Autofill 服务对象可获取。客人 Context 现在返回平台的禁用状态 AutofillManager，View 子树仍设置为不参与自动填充。

真机以 slot 0、generation 207、PID 17649 复测。路由事件到会话挂载为 84 毫秒，Android 记录宿主页绘制为 53 毫秒。窗口取得焦点，输入框可打开系统键盘，复测期间未再出现 5 秒 Autofill 超时。Debug 版在真机同时输出带 slot、generation、PID 和原始栈帧的 `guest_bridge` 事件。

## 2026-12-04 · 修复会话回收与停止竞态

停止确认和挂载判定由同一会话锁串行执行。Rust 接受当前 generation 的停止后，宿主拒绝后续领取与挂载，并保留槽位直到确认原进程死亡。客人进程在绑定前持久化 PID 和内核启动时间，绑定或首次领取失败后退出，宿主按 generation 回收。部分初始化失败可终止仍处于 STARTING 的会话，即使已经出现运行组件。会话 Binder 绑定移到客人应用上下文，最后一个 Activity 销毁后，Service 仍能上报进入空闲。Android 16 真机复验待执行。

## 2026-12-04 · 会话生命周期、启动阶段与同进程 Service

按 [运行时重构计划](runtime-refactoring.md) 拆分会话与 Activity 生命周期。`IGuestSession` 现在区分 claim、ready、mount、unmount、components、requestStop 和 abort。claim 只领取启动参数，运行时初始化完成后才 ready；宿主主进程按 `(slotId, generation, pid)` 管理会话，重复领取幂等，其他进程领取同代返回 `CONFLICT`。死亡监听移到客人进程的会话客户端，每个会话只登记一次。

配置变更时旧的客人 Activity 实例被销毁，Application、ClassLoader 和租约保留；新实例用实例标记挂载，旧的解除挂载回调不会撤销新挂载。最后一个挂载解除后等待交接窗口（5 秒；结束中的 Activity 800 毫秒），窗口内没有新挂载且没有运行中组件时，会话记 `STOPPING`、结束客人进程并轮询确认死亡；确认死亡后才释放槽，超时则保留占用。客人在绑定前写入 `(slot, generation, pid, 启动时间)` 进程标记：客人用 `setArgV0` 改名后 `/proc` 的 `:guestN` 扫描看不到它，宿主重启也会丢掉内存表，这个标记让活性判断仍以真实启动时间为准，避免把仍在运行的槽当成已死亡释放。`GuestStubActivity` 不再在 `onDestroy` 直接杀进程，也不再在旋转时把租约推进停止流程。之前日志里「旋转后 `claim` 返回 CONFLICT」的路径按此设计处理，真机尚未复测。

启动流程拆成准备、初始化、挂载。`FrameworkAccess` 集中 `Activity.attach`（Android 16 的 20 参数签名）、`dispatchActivityResult`、`perform*`、`ActivityThread` 与 `ContextImpl` 访问，签名逐项解析；不在支持范围时抛 `UNSUPPORTED` 并在消息里带阶段和方法，不再按参数个数选重载或按类型猜顺序。初始化失败会把进程标记为不可再用并经会话死亡流程终止；挂载失败销毁半创建的实例并结束会话。客人回调异常保留原始原因，结果只分发一次。

清单入口改为结构化 XML 解析：同一个 `<intent-filter>` 同时声明 MAIN 和 LAUNCHER 才算启动器，保留声明顺序、别名目标和「没有启动过滤器时取第一个启用组件」的历史回退。入口选择与 `ArchiveComponents` 共用同一份解析结果；缓存 schema 升至 6，旧缓存或损坏文件从原 APK 重建，`components.json` 以临时文件原子替换发布，重建和持久化失败写入结构化日志。

同一客人进程内的显式 Service 开始有实现：当前 APK 声明、已启用、`android:process` 为空或等于当前进程时，`Context.startService`/`stopService` 与 `Service.stopSelf`/`stopSelfResult` 进入 `GuestServices`，在客人主线程调用 `onCreate`/`onStartCommand`/`onDestroy` 并维护 startId。运行中的 Service 通过会话的 `components` 事件保活进程；最后一个 Service 销毁且没有界面挂载时才结束会话。绑定、前台、跨客人进程 Service、静态广播和闹钟仍返回 `UNSUPPORTED`。

验证结果：`cargo test --locked` 25 项通过；`verifyHostJni` 通过；Kotlin 单元测试 41 项通过（api 4、runtime 20、host 17），新增 `GuestSessionRegistryTest`、`GuestServiceResolverTest`，并扩充 `LauncherActivityTest` 覆盖同组件分离过滤器、多候选、禁用入口、别名和历史回退，以及网关仍拒绝未桥接组件的断言；`:app:assembleDebug` 与 `:app:assembleDebugAndroidTest` 通过。新增真机夹具 `FixtureService` 和 `GuestServicesTest`、缓存命中与首装一致性测试，但本次没有在 Android 16 真机上执行，以下项目仍待真机验收：旋转期间 PID/generation 不变且 Application 只初始化一次；双 Activity 与快速重建；返回键、主动停止和客人崩溃三条结束路径；绑定失败、初始化失败和交接超时；Service 的创建、重复启动、停止与会话退出清理；旧缓存重建与首装/命中结果一致。未在本次变更中使用任何具体应用身份作为接口或断言。

## 2026-12-04 · 启动入口解析、导航栏颜色与清单缓存

客人清单里的自闭合 `<activity .../>` 被 `[^>]*` 贪婪吞掉了 `/>` 的 `/`，使 `/>` 分支永远匹配不上，正则继续吃到下一个 `</activity>`，把下一个 Activity 的 MAIN/LAUNCHER 过滤器并进当前块。结果是清单里第一个自闭合、没有启动过滤器的 Activity 被当成启动入口。以导入应用复现时，引擎拉起 `component.increase.motivate.MotivateContainerActivity`；该组件在正常启动流程之外抛 `RuntimeException: url 为空，请在 DomainsManager 类中配置 increase 对应 url`（SoulNet.java:145），`dev.vhyng.virtualengine:guest0` 随即退出。标签属性改为惰性消费后，同一清单解析出的启动入口是 `component.startup.main.MainActivity`。选择规则仍是「清单顺序里第一个已启用且声明 MAIN/LAUNCHER 的组件」，没有按包名分支。

第二个启动失败来自导航栏颜色回退：`windowBackground` 指向 drawable 而非颜色时，`TypedArray.getColor()` 抛 `Resources$NotFoundException`，异常沿 `fitNavigationBar` 逃出 Activity 启动路径并终止客人。颜色探测现在把「不是 ColorStateList」视为没有主题色，继续回退到黑色；这是 `getColor` 对非颜色资源的正常拒绝，不是吞掉客人异常。

清单缓存 schema 升至 5，旧缓存从原 APK 重建。catalog 安装产物是只读的，重建后的 `components.json` 原先无法写回磁盘，导致每次启动都重新解析整个 APK；写入前先恢复可写。

`LauncherActivityTest` 增加自闭合 Activity 不吸收下一个启动过滤器的回归；`:android:engine-runtime:testDebugUnitTest --tests '*LauncherActivityTest*'` 与 `:app:assembleDebug` 通过。Android 16 真机覆盖安装后，启动该客人得到 `guest_activity_ready component=cn.soulapp.android.component.startup.main.MainActivity`，随后客人自行跳转 `RnContainerActivity`、`ChatNoticeActivity`、`H5Activity`、`LocationSquareActivity` 等组件，crash 缓冲区无新记录；catalog 的 `components.json` 已重写为 schema 5，`launchers` 首项为 MainActivity。

仍未解决：`GuestStubActivity0..3` 没有声明 `configChanges`。启动期间发生旋转（该客人的 MainActivity 固定竖屏，设备当时横屏）会销毁 stub；`onDestroy` 释放租约并杀掉进程，系统用同一 generation 重新拉起 stub 时 `claim` 返回 `ERR|CONFLICT|[CONFLICT] 租约 generation 不匹配`，界面停在错误页。该路径出现在 00:45:34 的日志里，本次没有修改。

## 2026-10-27 · 配置存储、结果分发与网页会话隔离

对照通用 Context 运行语义，修复了 FilePreferences 的独立陈旧副本、值类型丢失和监听器被忽略的问题。每个客人文件在进程内共用实例；编辑在内存中原子合并，磁盘写入串行排序，过时 apply 快照可合并跳过，commit 等待真实写入结果。集合与 getAll 返回副本，类型不匹配按 Android 语义抛出 ClassCastException。监听器在主线程回调；Activity 停止和销毁时等待待写任务。老 .prefs 文件保持历史读取转换，重新写入的键使用带类型的格式；旧文件已抹除的原始类型无法反推。语义依据 [SharedPreferences API](https://developer.android.com/reference/android/content/SharedPreferences) 与 [Android 16 SharedPreferencesImpl](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android16-release/core/java/android/app/SharedPreferencesImpl.java)。

Activity 结果使用 Android 16 带 reason 的五参数 dispatchActivityResult，原四参数查找会失败。调用前设置客人 ClassLoader；客人回调抛出异常时直接传播原异常，禁止重新投递同一结果。依据 [Android 16 Activity 分发实现](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android16-release/core/java/android/app/Activity.java)。

WebView 目录改用客人数据目录派生的稳定后缀，避免复用进程槽时复用另一客人的 Cookie。无法设置隔离目录时返回 UNSUPPORTED，不静默沿用已初始化的共享目录。使用 [WebView.setDataDirectorySuffix](https://developer.android.com/reference/android/webkit/WebView#setDataDirectorySuffix(java.lang.String))，首次采用独立目录需重建网页会话。旧槽位目录无法可靠判定所属客人，未迁入新目录；客人卸载后的宿主 WebView 目录清理仍是缺口。

独立导入的测试夹具改成只依赖 Android 的 Java 类，解决 instrumentation APK 不携带宿主 Kotlin 运行库导致的启动失败，并加入自定义 Parcelable 返回值。构建、运行时单元测试通过；真机 12 项回归通过：配置存储 4 项、结果单次分发及异常传播 1 项、元数据 2 项、通知渠道隔离 1 项、组件状态 1 项、本地内容观察者 1 项、WebView 隔离 1 项、导入客人的完整 Activity 往返 1 项。WebView 探针通过同一进程名的四次启动，验证两个数据目录互不继承 Cookie 且各自跨重启保留。探针 Activity 仅存在于 debug 构建。

本批修改不包含产品身份判断或修改服务端拒绝结果；这些通用回归通过不代表此前的账号登录拒绝已经解决。

## 2026-10-27 · 通知渠道的宿主身份与客人隔离

登录响应处理路径中，调试器捕获到 `NotificationManager.getNotificationChannels()` 的 `SecurityException`：系统拒绝宿主包查询虚拟客人包的渠道。该次渠道初始化随后返回空对象，调用者继续访问字段而触发空指针。异常已被客人捕获，普通 logcat 与 crash 缓冲区没有完整记录；需在异常抛出时取栈，不能仅根据最后的空指针定位。

新增通用通知渠道桥接：渠道、分组的创建、查询与删除使用真实宿主身份；按客人数据目录生成持久命名空间，区分不同包及同包不同空间。向客人返回查询结果时过滤其他命名空间并还原 ID，保留系统记录的用户设置。权限查询返回宿主的真实状态；显式查询其他包仍接受系统校验。通知发布、取消及活动通知查询尚未桥接资源和 PendingIntent，保持 `UNSUPPORTED`，不伪造成功。

`:android:engine-runtime:test`、`:app:assembleDebug`、`:app:assembleDebugAndroidTest` 通过。Android 16 真机 `GuestNotificationChannelsTest` 通过，覆盖真实 IPC 下的宿主与两客人隔离、同包不同空间、分组与渠道 ID 往返、元数据保留、真实权限查询，以及删除一个客人分组不影响宿主与另一客人渠道。

覆盖安装修复版后，用短信验证码再次触发同一条登录响应处理路径。调试器单步确认渠道初始化不再抛 `SecurityException`，执行越过原来的空指针位置，且更新服务方法正常返回。随后客人界面显示「应用版本过低」，正文称当前版本过低或经非官方渠道下载，需要升级后重试。不能据此宣称登录完成；没有修改版本、签名、安装身份，也没有绕过检查。运营商一键登录后来出现的「运营商异常」不在此次短信路径验证结论内。

继续检查版本提示时，在弹层关闭回调中读取到其保留的 `CommonRequestResponse`：`success=false`、`error=1049`、请求异常字段 `requestThrowable=null`；原始响应 JSON 为 `message="error"`、`data.error_code=1049`。该次请求路径为 `/passport/auth/one_login_with_mask_mobile/`，响应描述即界面正文。由账号响应的 `ResponseErrorHandler1049` 打开升级弹层，不能称为登录成功回调，也不是通知异常的兜底提示。运行时从客人的 `PackageManager.getPackageInfo()` 查询得到版本名 `40.8.0`、版本号 `400801`，与安装时保存值一致，未发现该查询返回空版本或宿主版本。尚无证据区分服务端的版本策略与来源/完整性策略，也未据此推断请求最终携带的所有元数据均正确。

进一步读取同一类失败响应的 `data.monitor_info`，其中记录 `failure_stage="login"`、`error_code=1049`、`fail_info="1049:need_upgrade_error"`，以及 `carrier_mask_login_error_code=2029`、`carrier_mask_login_fail_info="2029:env_not_safe:phase_2"`。这提供了安全环境校验失败的明确诊断，不能继续将弹层解释为普通版本过旧；该字段没有揭示 phase_2 的具体检测项，尚不能归因于签名、安装来源、调试器或某个单独信号。没有修改检查结果或伪造身份来消除此拒绝。

## 2026-10-27 · 清单应用元数据缓存

对照 APK 清单与客人运行时，发现缓存只保留少数 `ApplicationInfo` 字段，导致清单里的 target SDK 34 在运行时变成 0。缓存 schema 升至 3，保留原清单的 min/target SDK、flags、应用名称、权限、task affinity、组件工厂及标签图标字段；旧 schema 从原 APK 重建。宿主 target SDK 不变，客人的 UID、系统安装状态仍由既有真实身份规则处理。

构建及运行时单元测试通过。`ArchiveComponentsMetadataTest` 两项真机测试通过，覆盖字段往返、缓存对象修改隔离与旧缓存迁移。重新启动后，调试器确认客人读到 target SDK 34，但登录仍返回上述拒绝，因此元数据修复不是已证实的登录根因。额外执行的 `GuestActivityNavigationTest` 未通过；失败日志是测试 APK 在独立客人 ClassLoader 下缺少 `kotlin.jvm.internal.Intrinsics`，该测试结果不计作通过。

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
