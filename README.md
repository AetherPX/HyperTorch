# HyperOS Torch

English · [简体中文](README.zh-CN.md)

An LSPosed module for the Xiaomi HyperOS flashlight panel. It exposes the built-in brightness slider on devices where Camera2 can switch the torch on and off but does not provide usable brightness control. It writes the requested brightness to a configurable LED sysfs node and restores the last level on the next turn-on.

## Compatibility

- Android 13 or later, with [Vector 2.2+](https://github.com/JingMatrix/Vector/releases) or another LSPosed build that supports **modern Xposed API 102** and remote preferences.
- The Xiaomi **System UI Plug-in** (`miui.systemui.plugin`) must provide the native flashlight panel. The hooks are based on the supplied APKs below; the actual behavior still needs checking on a device.
- The device needs working Camera2 torch on/off and a brightness node writable by the process receiving the torch command, usually `com.android.systemui`. Root and LSPosed alone do not grant that process access to the node.

## Install and configure

1. Install the module APK. Enable it in LSPosed and select **System UI** (`com.android.systemui`) and **System UI Plug-in** (`miui.systemui.plugin`) as its scope.
2. Restart the phone so SystemUI and the plug-in load the module. Open **HyperOS Torch** to view or save settings.
3. Open the system flashlight panel from Control Center and move the slider. Turn the flashlight off and back on from the panel or the Control Center tile to check that the level is restored.

| Setting | Default from `系统界面组件修改.sh` |
| --- | --- |
| Minimum brightness | `13` |
| Maximum brightness | `130` |
| Brightness node | `/sys/class/leds/led:torch_0/brightness` |

Enter positive integers with `minimum ≤ maximum` and an absolute path under `/sys/`. Use a range supported by your device's driver. For a positive slider level, the module takes `floor(level × maximum / 100)` and raises it to the configured minimum if needed. `0` is reserved for off. The range is read on the next brightness operation; a new node is used after the next off/on cycle. The app follows the system language and can also be set to English or Simplified Chinese in Android's app language settings.

## What changed between plug-in versions

| Plug-in version | DEX | Camera command receiver | `saveTorchStatus` |
| --- | --- | --- | --- |
| `17.0.2.50.1` | `classes3.dex` | `MiFlashlightOperationReceiver` | `MiFlashlightManager.saveTorchStatus(boolean)` |
| `18.3.2.40.1` | `classes2.dex` | `MiFlashlightOnSystemUiReceiver` | `ToggleChangeReceiver.Companion.saveTorchStatus(Context, boolean)` |

Both versions store the normalized slider value in `Settings.Global` under `mi_flashlight_strength`. The old `operateBright()` insertion could read that value through the manager instance. The new `saveTorchStatus()` only writes the on/off flag and has no manager instance. Both the toggle notification receiver and the panel's camera callback can call it.

The native panel runs in `miui.systemui.plugin:flashlight`. In `18.3.2.40.1`, it sends camera commands to `com.android.systemui`, where `LocalMiuiQSTilePlugin` registers the new receiver. This is why the module scopes both packages and also locates the plug-in class loader inside SystemUI.

The module sets the manager's logical maximum to `100` during initialization and after camera discovery, so the native slider passes its capability check. The plug-in's camera receiver uses its existing `CameraManager.setTorchMode()` branch. After the camera call succeeds, the module writes the slider's requested level to sysfs. When SystemUI turns on the primary rear torch directly through `setTorchMode()`, it instead scales the saved `mi_flashlight_strength` using the same integer percentage as the native panel. The module preserves that value when the panel resets it to `100%` on a drag-to-off or to `50%` on the newer Super Flash button. The system still handles switch state, low-battery events and thermal events.

The module APK does not contain the Xiaomi APKs, the community script, or the disassembly JARs.

## Build

Install JDK 21, Android SDK Platform 37.0 (`platforms;android-37.0`) and Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or configure `sdk.dir` in `local.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The installable debug APK is `app/build/outputs/apk/debug/app-debug.apk`. On Windows, use `gradlew.bat`.

## Troubleshooting

- If the settings screen is waiting for the framework, check that the module is enabled and the framework reports API 102 or later, then reopen the screen.
- If the slider is missing, check both scope entries and look for `Installed flashlight hooks via …` under `HyperOSTorch` in the LSPosed logs. The ROM needs an entry point to the native flashlight panel.
- If the slider moves but the light stays at a fixed brightness, check for `Cannot write brightness node` in the same logs. `ENOENT` usually means the path is wrong; `EACCES` or `EPERM` means the target process cannot write the node. The module uses the process's existing permissions.
- To revert to stock behavior, disable the module and restart the phone.

## Credits

The sysfs approach and defaults come from `系统界面组件修改.sh`, which credits AetherPX, KameYuki and 相见即是缘.
