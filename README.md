# HyperOS Torch

English · [简体中文](README.zh-CN.md)

HyperOS Torch uses LSPosed to set the maximum level in Xiaomi's native HyperOS flashlight panel to `100`, making the panel show its built-in brightness slider. Android's Camera2 API still switches the torch on and off. Even when Camera2 offers no brightness control, the module can adjust the light through the LED driver.

For slider levels `1–100`, the module rounds `level × configured maximum / 100` down to an integer and uses the configured minimum if the result is lower. The process handling the torch command writes this value to the LED driver's brightness node (by default, `/sys/class/leds/led:torch_0/brightness`), so it needs write access to that node. At `0`, Camera2 turns the torch off.

Known working Xiaomi System UI Plug-in (`miui.systemui.plugin`) version: **18.3.2.40.1**.

_Thanks to KameYuki and 相见即是缘 for the dimming approach._
