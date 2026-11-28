# HyperOS Torch

English · [简体中文](README.zh-CN.md)

An LSPosed module for the Xiaomi HyperOS flashlight panel. It exposes the built-in brightness slider on devices where Camera2 can switch the torch on and off but does not provide usable brightness control. It writes the requested brightness to a configurable LED sysfs node and restores the last level on the next turn-on.

## Compatibility

The module does not check the device model. Older Xiaomi phones that meet the requirements below may also work, but have not been tested. The module cannot add a flashlight panel to a ROM that lacks one.

- Android 13 or later and an [LSPosed](https://github.com/LSPosed/LSPosed) framework that provides **modern Xposed API 102** and remote preferences. See the [official module guide](https://github.com/LSPosed/LSPosed/wiki/Develop-Xposed-Modules-Using-Modern-Xposed-API) and the [libxposed API 102 sources](https://github.com/libxposed/api/tree/102.0.0).
- A compatible native flashlight panel in the Xiaomi **System UI Plug-in** (`miui.systemui.plugin`). The hooks target the implementations in `17.0.2.50.1` and `18.3.2.40.1`; other plug-in versions would need compatible panel and torch-control code.
- The device needs working Camera2 torch on/off and a brightness node writable by the process receiving the torch command, usually `com.android.systemui`. Root and LSPosed alone do not grant that process access to the node.

## Install and configure

1. Install the module APK. Enable it in LSPosed and select **System UI** (`com.android.systemui`) and **System UI Plug-in** (`miui.systemui.plugin`) as its scope.
2. Restart the phone after first enabling the module or upgrading from `1.0.0`. Open **HyperOS Torch** to view or save settings.
3. Open the system flashlight panel from Control Center and move the slider. Turn the flashlight off and back on from the panel or the Control Center tile to check that the level is restored.

| Setting | Default from `系统界面组件修改.sh` |
| --- | --- |
| Minimum brightness | `13` |
| Maximum brightness | `130` |
| Brightness node | `/sys/class/leds/led:torch_0/brightness` |

Enter positive integers with `minimum ≤ maximum` and an absolute path under `/sys/`. Use a range supported by your device's driver. For a positive slider level, the module takes `floor(level × maximum / 100)` and raises it to the configured minimum if needed. The range is read on the next brightness operation; a new node is used after the next off/on cycle. The app follows the system language and can also be set to English or Simplified Chinese in Android's app language settings.

## API 102 hot reload

Installing a newer APK can automatically reload the module in SystemUI and any running plug-in process that has already loaded version `1.1.0` or later. The module replaces its hooks in place, including those in the already loaded plug-in, and keeps the active node and remembered brightness. Look for `Hot reload completed in …` under `HyperOSTorch` in the LSPosed log. Version `1.0.0` cannot accept a reload, so upgrading from it needs one reboot. Saving settings takes effect through remote preferences independently of APK updates.

## What changed between plug-in versions

| Plug-in version | DEX | Camera command receiver | `saveTorchStatus` |
| --- | --- | --- | --- |
| `17.0.2.50.1` | `classes3.dex` | `MiFlashlightOperationReceiver` | `MiFlashlightManager.saveTorchStatus(boolean)` |
| `18.3.2.40.1` | `classes2.dex` | `MiFlashlightOnSystemUiReceiver` | `ToggleChangeReceiver.Companion.saveTorchStatus(Context, boolean)` |

Both versions store the normalized slider value in `Settings.Global` under `mi_flashlight_strength`. The old `operateBright()` insertion could read that value through the manager instance. The new `saveTorchStatus()` only writes the on/off flag and has no manager instance. Both the toggle notification receiver and the panel's camera callback can call it.

The native panel runs in `miui.systemui.plugin:flashlight`. In `18.3.2.40.1`, it sends camera commands to `com.android.systemui`, where `LocalMiuiQSTilePlugin` registers the new receiver. This is why the module scopes both packages and also locates the plug-in class loader inside SystemUI.

The native slider has `100` logical levels. The panel and the Control Center tile in `系统界面_17.03.260226.r.apk` use the Camera2 on/off switch. The tile restores `mi_flashlight_strength`; `miui_flashlight_strength` is the separate integer extra in panel commands. Explicit Camera2 strength requests outside the tile retain their original level. Dragging to zero and the panel and tile's Super Flash resets do not overwrite the saved level.

The module APK does not contain the Xiaomi APKs, the community script, or the disassembly JARs.

## Build

Install JDK 21, Android SDK Platform 37.0 (`platforms;android-37.0`) and Build Tools 36.0.0. Set `ANDROID_HOME` to the SDK directory or configure `sdk.dir` in `local.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The installable debug APK is `app/build/outputs/apk/debug/app-debug.apk`. On Windows, use `gradlew.bat`.

On pushes to `main` and manual runs on `main`, the **Build APK** workflow uses Gradle to produce an R8-optimized, resource-shrunk APK signed with the release key. After verifying the certificate and LSPosed metadata, it uploads one artifact: **HyperOSTorch-release**, containing the signed APK and `SHA256SUMS`. Pull requests run unit tests, lint and R8 checks without signing or uploading an APK.

The signing step reads the PKCS#12 keystore (alias `hyperostorch`) and its password from the repository Actions secrets `ANDROID_KEYSTORE_BASE64` and `ANDROID_KEYSTORE_PASSWORD`.

The release certificate differs from the debug certificate. Uninstall the debug build once when switching to the Actions APK; later builds signed with the same release key can update it in place.

## Troubleshooting

- If the settings screen is waiting for the framework, check that the module is enabled and the framework reports API 102 or later, then reopen the screen.
- If the slider is missing, check both scope entries and look for `Installed flashlight panel hooks` and `Installed flashlight hooks via …` under `HyperOSTorch` in the LSPosed logs. The ROM needs an entry point to the native flashlight panel.
- If only the first turn-on works, look at one complete cycle under `HyperOSTorch`: `Applied brightness … (QTI current set before Camera2 ON)`, `Camera2 OFF`, then another `Applied brightness …`. An ON without the QTI suffix used only the post-ON write. `Cannot stage QTI torch current` gives the reason when the channel is recognized but could not be prepared. The ROM also logs Camera2 errors under `MiFlash_OperationReceiver` or `FlashlightController`.
- If the slider moves but the light stays at a fixed brightness, check for `Cannot write brightness node` in the same logs. `ENOENT` usually means the path is wrong; `EACCES` or `EPERM` means the target process cannot write the node. The module uses the process's existing permissions.
- To revert to stock behavior, disable the module and restart the phone.

## Credits

KameYuki and 相见即是缘.
