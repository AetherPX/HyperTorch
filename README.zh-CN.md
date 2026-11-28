# HyperTorch

[English](README.md) · 简体中文

HyperTorch 通过 LSPosed 将小米澎湃 OS 原生手电筒面板的最大档位设为 `100`，让面板显示自带的亮度滑块。开关仍由 Android 的 Camera2 控制；即使 Camera2 不提供分级调光，模块也可以通过 LED 驱动调节亮度。

滑块位于 `1–100` 档时，模块按 `档位 × 设定的最大值 ÷ 100` 向下取整，结果低于设定的最小值时取最小值。处理手电筒命令的进程将这个值写入 LED 驱动的亮度节点。滑到 `0` 时由 Camera2 关灯。

## 兼容性

- Android 13 或更新版本，以及支持**现代 Xposed API 102** 和远程偏好设置的 [LSPosed](https://github.com/LSPosed/LSPosed) 框架。参见 [官方模块指南](https://github.com/LSPosed/LSPosed/wiki/Develop-Xposed-Modules-Using-Modern-Xposed-API) 和 [libxposed API 102 源码](https://github.com/libxposed/api/tree/102.0.0)。
- ROM 需自带原生手电筒面板。已知可用的小米系统界面组件（`miui.systemui.plugin`）版本：**18.3.2.40.1**。
- Camera2 必须能开关手电筒，处理命令的进程（通常是 `com.android.systemui`）必须能写入所选亮度节点。设备已 Root 不代表该进程有写权限。

模块不限制机型；满足这些条件的其他小米旧设备也可能可用，但尚未实测。

## 安装与配置

HyperTorch 的包名为 `io.github.aetherpx.hypertorch`。Android 会将它与旧包 `io.github.aetherpx.hyperostorch` 分开安装。如果用过旧版，先记下自定义亮度范围和节点，在 LSPosed 中停用旧模块，再按下列步骤启用新模块。旧模块的作用域和配置不会自动迁移。

1. 安装模块 APK，在 LSPosed 中启用模块，作用域勾选**系统界面**（`com.android.systemui`）与**系统界面组件**（`miui.systemui.plugin`）。
2. 首次启用模块或从模块 `1.0.0` 升级后，重启手机。打开 **HyperTorch**，按设备驱动支持的范围和节点保存配置。
3. 从控制中心打开原生手电筒面板，拖动滑块调节亮度。

| 配置项 | 默认值 |
| --- | --- |
| 亮度最小值 | `13` |
| 亮度最大值 | `130` |
| 亮度节点 | `/sys/class/leds/led:torch_0/brightness` |

最小值和最大值须为正整数，且最小值不得大于最大值。节点须填写 `/sys/` 下的绝对路径。新范围在下一次调节亮度或开灯时生效；修改节点后，关灯再开灯即可使用新节点。界面默认跟随系统语言，也可在 Android 的应用语言设置中选择简体中文或英语。

## API 102 热重载

系统界面或组件进程已经加载模块 `1.1.0` 或更新版本时，覆盖安装包名和签名相同的新版 APK 可触发 LSPosed 热重载。模块会在运行中的进程内替换 Hook，保留正在使用的亮度节点。成功后可在 LSPosed 日志的 `HyperTorch` 标签下看到 `Hot reload completed in …`。模块 `1.0.0` 不支持热重载，从该版升级需要重启一次。保存设置通过远程偏好设置生效，无需重新安装 APK。

## 构建

安装 JDK 21、Android SDK Platform 37.0（`platforms;android-37.0`）和 Build Tools 36.0.0。将 `ANDROID_HOME` 指向 SDK 目录，或在 `local.properties` 中设置 `sdk.dir`。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

调试版 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。Windows 可使用 `gradlew.bat`。

推送到 `main` 或在 `main` 上手动运行 [Build APK](https://github.com/AetherPX/HyperOSTorch/actions/workflows/build.yml) 时，Gradle 会直接生成经过 R8 优化和资源裁剪的正式签名 APK。工作流校验证书和 LSPosed 元数据后，只上传 **HyperTorch-release** 一个产物，内含 `HyperTorch-release.apk` 和 `SHA256SUMS`。拉取请求只运行单元测试、Lint 和 R8 检查。

签名使用仓库 Actions Secrets 中的 `ANDROID_KEYSTORE_BASE64`（Base64 编码的 PKCS#12 密钥库）和 `ANDROID_KEYSTORE_PASSWORD`。密钥别名见 [Gradle 签名配置](app/build.gradle.kts)。同包名的调试版与正式版证书不同，切换前需卸载调试版；包名和签名均相同的正式版可直接覆盖安装。

_调光思路致谢：KameYuki、相见即是缘。_

## 许可证

HyperTorch 采用 [Apache License 2.0](LICENSE)（`Apache-2.0`）。
