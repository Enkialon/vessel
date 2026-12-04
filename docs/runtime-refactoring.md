# Vessel Android 运行时设计与重构计划

本文细化现有架构中的 Android 运行时改造，供后续逐项实施和验收。表格中的目标行为均为待实现项。项目范围和整体里程碑见 [架构设计](../01_架构设计.md) 与 [开发计划](../02_开发计划.md)，现有验证结果见 [能力矩阵](capability-matrix.md) 和 [兼容性日志](compatibility-log.md)。

## 设计原则

- **一个状态只由一层负责。** Rust 维护 APK 注册表、存储约束和槽位租约。宿主主进程的 Kotlin 会话服务编排启动、挂载、停止和死亡确认。客人进程维护 ClassLoader、资源、Application 和组件实例。Activity 的生命周期只负责当前界面实例。
- **优先实现通用的 Android 语义。** 用导入的通用夹具验证行为。复现 APK 只提供诊断线索，生产逻辑按平台契约和当前客人身份判断，不写特定产品的分支。
- **公开 SDK 优先，私有接口集中管理。** 遇到公开 SDK 无法完成的系统能力，明确返回 `UNSUPPORTED`。现有 Activity 桥接所需的框架内部访问，由 Android 16 适配代码集中校验和调用。保留 `targetSdk 36`，逐项约束现有豁免，不扩大为全局豁免。
- **真实系统身份贯穿调用。** 保留真实权限、签名和系统安装身份，不修改目标应用的完整性或风控结果。空间目录提供同一宿主 UID 下的逻辑数据隔离，安全边界见 [ADR-009](adr/ADR-009.md)。
- **按失败场景验收。** 每次变更同时验证成功、失败和重复调用。涉及进程、资源或持久状态的改动还要验证中途失败、重新启动和清理。

## 第一阶段 · 拆开会话与 Activity 生命周期

当前 [GuestStubActivity](../android/engine-host/src/main/kotlin/dev/vhyng/virtualengine/host/stub/GuestStubActivity.kt) 的最后一个宿主实例销毁时会触发停止并结束客人进程。旋转触发重建时，新实例拿旧 generation 重新 claim，可能撞上停止流程。当前 [HostOrchestrator](../android/engine-host/src/main/kotlin/dev/vhyng/virtualengine/host/HostOrchestrator.kt) 的 claim 还会在客人运行时初始化前调用 `noteReady`，应把领取启动参数和运行时就绪分成两个事件。

按以下顺序改动。

1. 在 [GuestSessionService](../android/engine-host/src/main/kotlin/dev/vhyng/virtualengine/host/session/GuestSessionService.kt) 和现有 [IGuestSession](../android/engine-host/src/main/aidl/dev/vhyng/virtualengine/host/IGuestSession.aidl) 中区分首次领取、运行时就绪、界面挂载、解除挂载和请求停止。宿主按 `(slotId, generation)` 管理会话，并校验调用进程身份。同一代、同一进程的重复领取要幂等；运行时完成初始化后再报告就绪。
2. 将当前每次 Activity 绑定时新建的 Binder 存活标记移到客人进程的会话对象。每个会话只登记一次死亡监听。挂载用实例标记区分旧 Activity 和新 Activity，避免晚到的旧实例回调解除新挂载。让会话协调对象活过短暂解绑，覆盖配置重建期间两个 Activity 都未绑定的窗口。
3. 配置变更时销毁旧的客人 Activity 实例，保留同一进程中的 Application、ClassLoader 和会话。新实例重新挂载，按支持范围恢复 Activity 状态。若交接超时且没有仍需运行的组件，由会话服务进入停止流程。普通前后台切换保持会话。
4. 复用 [Rust 槽位状态机](../rust/crates/engine-process/src/lib.rs) 与 [ADR-006](adr/ADR-006.md) 的 generation 规则。主动退出按当前 generation 请求停止，已启动的进程确认死亡后再释放。确认尚未启动的租约走现有取消路径。迟到或重复的停止、死亡回调都不能影响下一代租约。等待死亡超时后保留占用状态，直到确认原进程已退出。

| 场景 | 验收条件 |
|---|---|
| 启动中或前台旋转 | 客人继续运行，PID 和 generation 保持一致，Application 只初始化一次 |
| 双 Activity 或快速重建 | 旧实例销毁回调不会撤销新挂载，也不会误停仍被使用的会话 |
| 按返回键结束最后一个 Activity、主动停止或客人进程崩溃 | 各自按预期结束会话，确认死亡后槽可复用 |
| 绑定失败、初始化失败或交接超时 | 错误阶段可定位。未启动的租约可取消，已启动的槽等待死亡确认 |
| 旧回调迟到或同一操作重试 | 新 generation 不受影响，清理和状态推进至多生效一次 |

## 第二阶段 · 收拢 Android 16 框架适配与启动失败处理

[GuestActivityBridge](../android/engine-runtime/src/main/kotlin/dev/vhyng/virtualengine/runtime/GuestActivityBridge.kt) 目前同时负责客人环境初始化、组件启动、生命周期分发和窗口处理。优先把最容易随框架变化的部分从启动流程中移出。

1. 先收拢 `Activity.attach` 和 `dispatchActivityResult`。每个私有方法用已验证的完整签名查找，调用位置明确传递参数含义。发现设备上的签名不在支持范围时，报告方法及失败阶段，返回 `UNSUPPORTED`。去掉按「最多参数」选重载和按类型顺序猜位置的路径。
2. 将启动流程明确为准备、初始化和界面挂载。准备阶段校验 APK 路径、入口组件与所需框架接口。初始化阶段建立进程内的客人运行环境。挂载阶段创建具体 Activity，成功后才将其登记为可用实例。
3. 针对每个启动阶段定义清理动作。可撤销的资源和引用就地释放。进程级框架状态已部分改动且无法可靠恢复时，报告失败并终止该客人进程，按第一阶段的死亡确认流程清理。客人回调抛出的异常保留原始原因，同一 Activity 结果只分发一次。
4. 用现有的结构化日志记录阶段、slot、generation、PID 和错误原因。已有资源、Provider 初始化和导航行为通过原有入口回归，避免重构把客人行为改掉。

验收包括保留 Activity 导航、自定义 Parcelable 结果和单次回调语义。增加框架接口不可用、初始化中途失败与失败后重启的检查。只有新启动能得到干净的客人环境，才算清理完成。

## 第三阶段 · 统一清单解析与组件缓存

[LauncherActivity](../android/engine-runtime/src/main/kotlin/dev/vhyng/virtualengine/runtime/LauncherActivity.kt) 目前以正则截取 Activity 块，再在块内查找 `MAIN` 和 `LAUNCHER`。同一组件里两个不同的 `intent-filter` 可能被错误合并成启动匹配。

1. 复用 APK 清单解码产物，用结构化 XML 解析 Action、Category、组件名和别名。只有同一个 `intent-filter` 同时声明 `MAIN` 和 `LAUNCHER` 才算启动入口。保留正常入口优先级和组件启用状态的判定，单独记录历史回退规则并用测试覆盖。
2. 让入口选择和 [ArchiveComponents](../android/engine-runtime/src/main/kotlin/dev/vhyng/virtualengine/runtime/ArchiveComponents.kt) 共用同一份解析结果。缓存版本变化后从原 APK 重建，使用原子替换发布完整缓存。缓存重建或持久化失败时应可诊断，损坏的缓存可重新生成。
3. 覆盖自闭合标签、分开的 Intent Filter、多个候选入口、禁用组件、Activity Alias 和旧缓存重建。校验首装与缓存命中走出同一个结果。

## 第四阶段 · 按能力扩展标准组件

在前三阶段稳定后，从同一客人进程内、当前 APK 自己声明的显式 Service 开始。沿用现有组件归属和启用规则。由客人运行时管理 Service 实例及主线程生命周期，逐步接入实际的 `GuestContext` 调用路径和 [ComponentGateway](../android/engine-runtime/src/main/kotlin/dev/vhyng/virtualengine/runtime/ComponentGateway.kt)。

首个可交付范围是 `startService` 和 `stopService`。用通用夹具验证实例创建、重复启动、停止和正常会话退出时的清理。进程被系统终止的场景单独验证宿主状态回收，因为此时 Android 不保证组件销毁回调。绑定服务、前台服务、静态广播、跨进程 Provider 和 Alarm 逐项设计和验收，尚未提供的能力继续明确失败。

## 验证与交付

在每个阶段结束时运行相关单元测试和构建，涉及生命周期或真实系统服务语义的改动需在 Android 16 真机上跑通导入夹具。

```bash
cargo test --locked --manifest-path rust/Cargo.toml
./gradlew :android:engine-host:verifyHostJni :android:engine-host:testDebugUnitTest :android:engine-runtime:testDebugUnitTest
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
```

真机验收记录设备与系统版本、夹具、操作步骤、预期与实际结果。至少观察被测会话的 PID、generation 和状态，并验证下一次启动能否正常工作。实际行为变化落地后同步更新 [API 契约](api-contracts.md)、[能力矩阵](capability-matrix.md) 和 [兼容性日志](compatibility-log.md)。
