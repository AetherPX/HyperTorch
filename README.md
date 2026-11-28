# HyperTorch

English · [简体中文](README.zh-CN.md)

HyperTorch uses LSPosed to set the maximum level in Xiaomi's native HyperOS flashlight panel to `100`, making the panel show its built-in brightness slider. Android's Camera2 API still switches the torch on and off. Even when Camera2 offers no brightness control, the module can adjust the light through the LED driver.

For slider levels `1–100`, the module rounds `level × configured maximum / 100` down to an integer and uses the configured minimum if the result is lower. The process handling the torch command writes this value to the LED driver's brightness node. At `0`, Camera2 turns the torch off.

## Compatibility

- Android 13 or later and an [LSPosed](https://github.com/LSPosed/LSPosed) framework that provides **modern Xposed API 102** and remote preferences. See the [official module guide](https://github.com/LSPosed/LSPosed/wiki/Develop-Xposed-Modules-Using-Modern-Xposed-API) and the [libxposed API 102 sources](https://github.com/libxposed/api/tree/102.0.0).
- The ROM must include the native flashlight panel. Known working Xiaomi System UI Plug-in (`miui.systemui.plugin`) version: **18.3.2.40.1**.
- Camera2 must be able to switch the torch on and off, and the process handling the command (usually `com.android.systemui`) must be able to write to the selected brightness node. Root access on the device does not grant that process write access.

The module does not restrict device models. Older Xiaomi phones that meet these requirements may also work, but have not been tested.

## Install and configure

HyperTorch's package name is `io.github.aetherpx.hypertorch`. Android installs it separately from the old `io.github.aetherpx.hyperostorch` package. If you used the old module, note your brightness range and node, disable it in LSPosed, then follow the steps below for the new module. The old module's scope and settings do not carry over.

1. Install the module APK. Enable it in LSPosed and select **System UI** (`com.android.systemui`) and **System UI Plug-in** (`miui.systemui.plugin`) as its scope.
2. Restart the phone after first enabling the module or upgrading from module version `1.0.0`. Open **HyperTorch** and save the brightness range and node supported by your device's driver.
3. Open the native flashlight panel from Control Center and move the slider to adjust the brightness.

| Setting | Default |
| --- | --- |
| Minimum brightness | `13` |
| Maximum brightness | `130` |
| Brightness node | `/sys/class/leds/led:torch_0/brightness` |

Use positive integers with `minimum ≤ maximum` and an absolute node path under `/sys/`. A new range takes effect the next time you adjust the brightness or turn the torch on. To use a new node, turn the torch off and on again. The app follows the system language; you can also choose English or Simplified Chinese in Android's app language settings.

## API 102 hot reload

When System UI or a running plug-in process has already loaded module version `1.1.0` or later, installing a newer APK with the same package name and signature can trigger an LSPosed hot reload. The module replaces its hooks in the running process and keeps the active brightness node. Look for `Hot reload completed in …` under `HyperTorch` in the LSPosed log. Module version `1.0.0` cannot accept a reload, so upgrading from it needs one reboot. Saved settings take effect through remote preferences without reinstalling the APK.

## Build

Install JDK 21, Android SDK Platform 37.0 (`platforms;android-37.0`) and Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or configure `sdk.dir` in `local.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk`. On Windows, use `gradlew.bat`.

On pushes to `main` and manual [Build APK](https://github.com/AetherPX/HyperOSTorch/actions/workflows/build.yml) runs on `main`, Gradle produces a signed release APK with R8 optimization and resource shrinking. After verifying the certificate and LSPosed metadata, the workflow uploads one artifact: **HyperTorch-release**, containing `HyperTorch-release.apk` and `SHA256SUMS`. Pull requests run unit tests, lint and R8 checks only.

Signing uses the repository Actions secrets `ANDROID_KEYSTORE_BASE64` (a base64-encoded PKCS#12 keystore) and `ANDROID_KEYSTORE_PASSWORD`. The key alias is set in the [Gradle signing configuration](app/build.gradle.kts). For the same package name, uninstall the debug build before switching to the release APK because their certificates differ. Later builds with the same package name and release signature can update it in place.

_Thanks to KameYuki and 相见即是缘 for the dimming approach._

## License

HyperTorch is licensed under the [Apache License, Version 2.0](LICENSE) (`Apache-2.0`).
