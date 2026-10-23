# 能力矩阵

日期：2026-10-23。状态描述当前代码，不把探针失败写成已支持。

| 能力 | 优先方案 | 状态 | 说明 |
|---|---|---|---|
| 引擎握手 / 版本 / 后端边界 | JNI + Rust | 已实现 | 能力含 `spaces`、`slot-leases`、`virtual-install`、`guest-entrypoint`。不含 `dex-loading` 或 `standard-activity` |
| 结构化错误 | `EngineException` + JNI 错误码 | 已实现 | 未实现的组件调用仍是 `UNSUPPORTED` |
| 预声明进程池 | Manifest `:guest0`–`:guest3` | 已实现 | 宿主进程持有槽状态机。guest 通过 Binder 领取 generation |
| 多空间模型 | `SpaceId` + SQLite | 已实现 | Id 不复用。同一 revision 的数据目录按空间分开 |
| 路径边界 | Rust 目录解析 | 已实现 | 拒绝 `..`、绝对路径、反斜杠和符号链接逃逸。包目录键是十六进制 |
| APK 导入 | SAF / asset → staging → apksig → commit | 已实现 | 签名在 Kotlin 用 apksig 校验。zip 路径、体积和 arm64 原生库在 Rust 校验。`sharedUserId`、minSdk 超出 1..=36、没有 arm64-v8a 的原生库返回失败 |
| 合作式 guest | `GuestEntrypoint` + DexClassLoader | 已实现 | 只加载 catalog 里由宿主批准的 APK。任意路径仍被 `GuestLoadGate` 拒绝 |
| 标准 Activity | 公开 `startActivity` | No-Go | 未在宿主 Manifest 声明的 Activity 预期得到 `ActivityNotFoundException`。不提供隐藏 API 桥 |
| 包可见性 | `PackageVisibilityAdapter` | 有限实现 | 只在 `GuestContext.queryPackage` 上，对虚拟包名读归档信息。绕过这个包装的 Binder 调用看不到虚拟包 |
| Service / Provider / Broadcast / Alarm | `ComponentGateway` | 明确拒绝 | 四个调用都抛 `UNSUPPORTED`，不声明伪组件 |
| 四槽并发 | 状态机 | 已实现 | 第五个 reserve 是 `CONFLICT`。没有做长时间 FD / 内存剖面 |
| `SYSTEM_PROFILE` | 系统用户真实安装 | `RESERVED` | v1 不实现 |
| 兼容 Hook | 无 | 未引入 | 没有 native 文件 hook，也没有伪造权限 |
