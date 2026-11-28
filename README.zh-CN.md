# 澎湃手电筒

[English](README.md) · 简体中文

这是一个为小米澎湃 OS 原生手电筒界面编写的 LSPosed 模块。设备的 Camera2 能开关手电筒、但不支持调节亮度时，模块启用系统亮度滑块，并将亮度写入可配置的 LED sysfs 节点。下一次开灯时，沿用上次亮度。

## 兼容性

- Android 13 或更新版本，以及提供 **现代 Xposed API 102** 和远程配置的 [LSPosed](https://github.com/LSPosed/LSPosed) 框架。开发依据见 [官方模块指南](https://github.com/LSPosed/LSPosed/wiki/Develop-Xposed-Modules-Using-Modern-Xposed-API) 和 [libxposed API 102 源码](https://github.com/libxposed/api/tree/102.0.0)。
- 系统界面组件（`miui.systemui.plugin`）需要提供原生手电筒面板。适配依据是下表的两份 APK，实际效果仍需真机确认。
- Camera2 必须能够正常开关手电筒。接收开关命令的进程（通常是 `com.android.systemui`）还必须能写入亮度节点。设备已 Root、已安装 LSPosed，并不意味着这个进程能写节点。

## 安装与配置

1. 安装模块 APK，在 LSPosed 中启用模块，作用域勾选 **系统界面**（`com.android.systemui`）与 **系统界面组件**（`miui.systemui.plugin`）。
2. 首次启用模块或从 `1.0.0` 升级后，重启手机。打开 **澎湃手电筒** 查看或保存配置。
3. 从控制中心进入系统手电筒面板，拖动亮度滑块。可分别在面板和控制中心磁贴上关灯再开灯，检查是否恢复了上次亮度。

| 配置项 | `系统界面组件修改.sh` 中的默认值 |
| --- | --- |
| 亮度最小值 | `13` |
| 亮度最大值 | `130` |
| 亮度节点 | `/sys/class/leds/led:torch_0/brightness` |

最小值和最大值须为正整数，且最小值不得大于最大值。节点须填写 `/sys/` 下的绝对路径，亮度范围以设备驱动支持的值为准。模块将正亮度档位换算为 `向下取整(档位 × 最大值 / 100)`，低于最小值时写入最小值。新范围在下一次调节或开灯时生效；修改节点后，关灯再开灯即可使用新节点。界面默认跟随系统语言，也可在 Android 应用语言设置中选用简体中文或英语。

## API 102 热重载

系统界面和组件进程已加载 `1.1.0` 或更新版本时，覆盖安装更新的 APK 可由框架自动触发热重载。模块会原地替换已加载组件中的 Hook，并保留当前亮度节点和记忆值。成功后可在 LSPosed 日志的 `HyperOSTorch` 标签下看到 `Hot reload completed in …`。`1.0.0` 无法接受热重载，从该版升级需要先重启一次。保存配置通过远程偏好设置直接生效，与 APK 热重载无关。

## 新旧版差异与亮度记忆

| 系统界面组件版本 | DEX | 相机命令接收器 | `saveTorchStatus` |
| --- | --- | --- | --- |
| `17.0.2.50.1` | `classes3.dex` | `MiFlashlightOperationReceiver` | `MiFlashlightManager.saveTorchStatus(boolean)` |
| `18.3.2.40.1` | `classes2.dex` | `MiFlashlightOnSystemUiReceiver` | `ToggleChangeReceiver.Companion.saveTorchStatus(Context, boolean)` |

两版的滑块亮度都保存在 `Settings.Global` 的 `mi_flashlight_strength`，以 `0–1` 的比例表示。旧版可以在管理器的 `saveTorchStatus()` 内调用 `operateBright()`，通过当前管理器读回这个比例。新版的 `saveTorchStatus()` 只写入开关状态，方法内没有管理器实例；开关状态通知和面板的相机回调都可能调用它。

原生面板运行在 `miui.systemui.plugin:flashlight` 进程。`18.3.2.40.1` 把相机命令发给 `com.android.systemui`，由 `LocalMiuiQSTilePlugin` 在该进程注册新版接收器。因此模块的作用域包含两个包，也会获取系统界面进程里动态加载的组件类加载器。

原生滑块有 `100` 个逻辑档位。面板和 `系统界面_17.03.260226.r.apk` 的控制中心磁贴都走 Camera2 开关。磁贴从 `mi_flashlight_strength` 恢复记忆亮度；名称相近的 `miui_flashlight_strength` 是面板广播里的整数档位。磁贴以外的 Camera2 请求仍使用调用方指定的亮度。滑到零关灯、面板和磁贴的「超级手电筒」重置都不会覆盖记忆值。

`marble` 的 [QTI LED 驱动](https://github.com/MiCode/Xiaomi_Kernel_OpenSource/blob/marble-s-oss/drivers/leds/leds-qti-flash.c) 会在关灯时清除通道配置。开灯瞬间，驱动只接通已配置的通道；等开关动作结束才写亮度，可能只改变电流设定，灯仍然不亮。识别到 QTI 手电筒通道且可恢复原设置时，模块先写目标电流，再由 Camera2 开灯。开灯成功后重写所选亮度，避免被 HAL 的默认值覆盖。其他节点仍只在 Camera2 成功后写入。节点不可写时，面板及支持原生调光的磁贴仍可使用 Camera2 调光。

收到 Camera2 的开灯确认后，模块会再应用一次最新滑块值。关灯只走 Camera2，同时取消待写亮度。Camera2 拒绝开灯时，模块会回滚预设电流；只有通道原本为零、且仍未绑定触发器时，才通过 `brightness` 恢复零值，避免解绑相机的 LED 触发器。从 `1.0.0` 升级后重启一次，可以重新初始化旧版可能解绑的触发器。

模块 APK 不包含小米 APK、社区脚本或反编译 JAR。

## 构建

安装 JDK 21、Android SDK Platform 37.0（`platforms;android-37.0`）和 Build Tools 36.0.0。将 `ANDROID_HOME` 指向 SDK 目录，或在 `local.properties` 中设置 `sdk.dir`。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

可安装的调试版 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。运行 `./gradlew :app:assembleRelease` 可构建未签名的正式版：R8 会压缩、优化代码并移除未使用的资源。Windows 可使用 `gradlew.bat`。

GitHub Actions 的 **Build APK** 工作流会测试并构建拉取请求。推送到 `main` 或在 `main` 上手动运行后，可下载 **HyperOSTorch-release** 产物，内含已签名 APK 和 `SHA256SUMS`。签名在独立的运行器上进行，使用仓库 Actions Secrets 中的 `ANDROID_KEYSTORE_BASE64`（Base64 编码的 PKCS#12 密钥库，别名为 `hyperostorch`）和 `ANDROID_KEYSTORE_PASSWORD`；证书校验通过后才上传 APK。

正式版与调试版证书不同。首次切换到 Actions 构建的 APK 时需先卸载调试版；之后使用同一正式密钥签名的版本可直接覆盖安装。

## 排查

- 设置一直显示等待框架：确认模块已启用、管理器支持 API 102 或更新版本，然后重新打开设置界面。
- 原生面板不显示滑块：检查两项作用域，并在 LSPosed 日志中查找 `HyperOSTorch` 下的 `Installed flashlight panel hooks` 和 `Installed flashlight hooks via …`。ROM 本身需要提供进入原生手电筒面板的入口。
- 只有第一次能亮：在 `HyperOSTorch` 日志中对照一次完整的开、关、再开，依次查找 `Applied brightness … (QTI current set before Camera2 ON)`、`Camera2 OFF` 和第二条 `Applied brightness …`。没有 QTI 后缀，表示此次只在开灯后写了节点；若识别到了通道却无法预设电流，原因见 `Cannot stage QTI torch current`。ROM 还会在 `MiFlash_OperationReceiver` 或 `FlashlightController` 下记录 Camera2 错误。
- 滑块能动、灯光不变：在相同日志中查找 `Cannot write brightness node`。`ENOENT` 通常表示节点路径不正确；`EACCES` 或 `EPERM` 表示目标进程没有节点写权限。模块使用进程已有的权限。
- 如需恢复原状，在 LSPosed 中禁用模块并重启手机。

## 致谢

KameYuki、相见即是缘。
