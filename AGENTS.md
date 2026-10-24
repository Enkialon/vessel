# AGENTS.md

这是 Android 16 上的通用用户态虚拟运行引擎。客人是任意导入的 APK，不是某一个产品。

## 禁止按应用做兼容

不要为抖音或任何其他应用写专门兼容。生产代码、适配器和测试断言都不得依赖某个具体应用的身份。

禁止的写法：

- 判断包名、authority、组件名、类名是否属于某个已知应用，例如 `com.ss.android.ugc.aweme`
- 为某个应用的私有 Provider、播放器、插件或风控路径写分支
- 用某个应用的现象当接口，例如只吞掉某一个 authority 的异常
- 把修复命名成某个产品的补丁

某个应用上复现的失败，只用来说明引擎缺了哪一种通用能力。修复必须对所有客人生效，依据是平台行为，不是那个包的实现。

```kotlin
// 禁止：只放行某一个产品
if (authority == "com.ss.android.ugc.aweme.auth_token.SHARE_PROVIDER_AUTHORITY") return

// 允许：当前客人包名下的组件都走同一条规则
if (holdsGuestComponent(packageName, guestPackage)) return
```

测试里的包名只能当夹具数据，用来证明「客人自己的包留下、其他包照常转发」。不要写「抖音能够播放」这类只对一个产品成立的断言。

## 不读取录屏和截图

日志、界面文字、布局转储和代码可以直接读，不用询问。

不要读取录屏和截图，也不要打开会变成画面描述的图片或视频。即使用户打开了 Run Everything，这项也要单独得到用户同意。同意只覆盖用户指出的那一次。需要看画面时，先问用户当前能不能读取。

## 引擎边界

- 主线是 `USERLAND_VIRTUAL`。公开 SDK 做不到的能力返回 `UNSUPPORTED`，不要伪装成功。
- 不伪造权限、签名、安装身份，不绕过目标应用的完整性或风控检查。
- 不降低 `targetSdk`，不把隐藏 API 豁免扩成全局。
- 标准 Activity、Service、Provider、广播的缺口用通用桥接解决。做不到就保持失败并写明原因。
