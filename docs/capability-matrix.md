# 能力矩阵

日期：2026-12-04。状态描述当前代码，不把探针失败写成已支持。通用夹具通过不代表任意 APK 的登录或完整性要求已满足。

| 能力 | 优先方案 | 状态 | 说明 |
|---|---|---|---|
| 引擎握手 / 版本 / 后端边界 | JNI + Rust | 已实现 | 能力含 `spaces`、`slot-leases`、`virtual-install`、`guest-entrypoint`。不含 `dex-loading` 或 `standard-activity` |
| 结构化错误 | `EngineException` + JNI 错误码 | 已实现 | 未实现的组件调用仍是 `UNSUPPORTED` |
| 预声明进程池 | Manifest `:guest0`–`:guest3` | 已实现 | 宿主进程持有槽状态机。guest 通过 Binder 领取 generation |
| 会话与 Activity 生命周期 | `GuestSessionService` 协调对象 + 实例标记 | 已实现 | claim/ready/mount/unmount/components/requestStop 分离。配置变更保留 Application、ClassLoader 与租约；最后一个挂载解除后按交接窗口停止；死亡确认后才释放槽 |
| 多空间模型 | `SpaceId` + SQLite | 已实现 | Id 不复用。同一 revision 的数据目录按空间分开 |
| 路径边界 | Rust 目录解析 | 已实现 | 拒绝 `..`、绝对路径、反斜杠和符号链接逃逸。包目录键是十六进制 |
| APK 导入 | SAF / asset → staging → apksig → commit | 已实现 | 签名在 Kotlin 用 apksig 校验。zip 路径、体积和 arm64 原生库在 Rust 校验。`sharedUserId`、minSdk 超出 1..=36、没有 arm64-v8a 的原生库返回失败 |
| 合作式 guest | `GuestEntrypoint` + DexClassLoader | 已实现 | 只加载 catalog 里由宿主批准的 APK。任意路径仍被 `GuestLoadGate` 拒绝 |
| 标准 Activity | 预声明宿主 Activity 与受限生命周期桥 | 有限实现 | 启动分准备/初始化/挂载；框架签名逐项校验，不在支持范围返回 `UNSUPPORTED` 并带阶段。配置变更销毁旧实例、重建新实例并恢复受限的实例状态。同一客人进程的显式清单组件、结果回调及自定义 Parcelable 往返已过真机夹具。系统仍只注册宿主组件；跨客人进程跳转不支持 |
| 客人显式 Service | 客人进程内 `GuestServices` | 有限实现 | 当前 APK 声明、已启用、同进程的显式 Service 支持 `startService`/`stopService`/`stopSelf`/`stopSelfResult` 与 `onCreate`/`onStartCommand`/`onDestroy`。绑定、前台、跨客人进程 Service 返回 `UNSUPPORTED` |
| 包可见性 / 清单元数据 | `GuestPackageMetadata` 与 APK 缓存 | 有限实现 | 客人 Context 可读取自身版本、清单组件、SDK 等元数据和原 APK 证书。其他包及安装来源/权限查询仍由真实系统处理；直接绕过 Context 的 Binder 查询没有虚拟安装记录 |
| 清单入口与组件缓存 | 结构化 XML 解析 | 已实现 | 同一 `intent-filter` 内的 MAIN+LAUNCHER 才算启动器；保留声明顺序、别名目标和历史回退。缓存 schema 变化或损坏时从原 APK 重建，原子替换发布 |
| 同进程 Provider / 内容观察者 | 客人 Application 与本地 transport | 有限实现 | Provider 在 Application.onCreate 之前初始化；本地观察者与系统观察者分别处理。跨客人进程与向系统发布虚拟 Provider 不支持 |
| SharedPreferences | 按客人文件共享实例、类型化存储与原子写入 | 进程内已实现 | 类型、集合隔离、编辑事务、apply/commit 顺序、主线程监听、生命周期待写处理、真实写入失败已过真机测试。旧格式丢失的类型只能保留历史读取转换；不提供跨进程共享保证 |
| WebView 数据目录 | 公共 setDataDirectorySuffix API | 按客人数据目录隔离 | 真机验证同一进程名重启复用时，各空间 Cookie 独立且各自持久化。首次改用独立目录需要重建网页会话；旧槽位目录不迁入，卸载时清理宿主下的 WebView 目录仍待补齐 |
| 通知渠道与分组 | 真实宿主身份与客人命名空间 | 有限实现 | 创建、查询、删除和真实通知权限查询已过真机隔离测试；通知发布与通知资源桥接仍未实现 |
| 广播 PendingIntent | 宿主拥有的系统令牌与客人进程内路由 | 有限实现 | 显式、已启用、同进程、单 Intent 的客人 BroadcastReceiver 仅在当前会话进程存活期间可投递；跨进程、隐式、多 Intent、冷启动投递未桥接 |
| 桌面快捷方式 | 客人 Context 内的 `ShortcutManager` | 有限实现 | 客人没有系统桌面快捷方式，查询为空、清理无效果、发布与固定请求失败；宿主快捷方式不经过此代理 |
| 直接广播 / Alarm | `ComponentGateway` 与真实系统调用 | 未桥接 | 静态广播和 Alarm 返回 UNSUPPORTED；普通 Context 转发系统时，未注册的客人组件不能启动。动态广播仍依赖真实系统权限与宿主 SDK 约束 |
| 四槽并发 | 状态机 | 已实现 | 第五个 reserve 是 `CONFLICT`。没有做长时间 FD / 内存剖面 |
| `SYSTEM_PROFILE` | 系统用户真实安装 | `RESERVED` | v1 不实现 |
| 进程内桥接 | Context 包装与受限反射 | 有限实现 | 不包含 native 文件重定向；不伪造权限、签名、安装来源或系统安装身份 |
