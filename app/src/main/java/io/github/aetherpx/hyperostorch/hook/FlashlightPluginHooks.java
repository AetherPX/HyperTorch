package io.github.aetherpx.hyperostorch.hook;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.aetherpx.hyperostorch.TorchSettings;
import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.error.HookFailedError;

final class FlashlightPluginHooks {
    private static final String PREFIX = "miui.systemui.flashlight.";
    private static final String MANAGER = PREFIX + "MiFlashlightManager";

    private final TorchModule module;
    private final Set<Class<?>> installed = new HashSet<>();
    private final ThreadLocal<Float> stockReset = new ThreadLocal<>();

    FlashlightPluginHooks(TorchModule module) {
        this.module = module;
    }

    void installIfPresent(ClassLoader loader) {
        try {
            install(Class.forName(MANAGER, false, loader));
        } catch (ClassNotFoundException ignored) {
            // The SystemUI app loader normally does not contain the plug-in classes.
        } catch (LinkageError error) {
            module.log(Log.WARN, TorchModule.TAG, "Cannot load flashlight plug-in classes", error);
        }
    }

    private synchronized void install(Class<?> manager) {
        if (installed.contains(manager)) {
            return;
        }

        List<HookHandle> handles = new ArrayList<>();
        try {
            ClassLoader loader = manager.getClassLoader();
            boolean current;
            Class<?> receiver;
            try {
                receiver = Class.forName(PREFIX + "MiFlashlightOnSystemUiReceiver", false, loader);
                current = true;
            } catch (ClassNotFoundException legacy) {
                receiver = Class.forName(PREFIX + "MiFlashlightOperationReceiver", false, loader);
                current = false;
            }

            Class<?> factory = Class.forName("miui.systemui.flashlight.dagger.MiFlashlightComponent$Factory",
                    false, loader);
            Constructor<?> managerInit = manager.getDeclaredConstructor(Context.class, factory);
            Field maximum = manager.getDeclaredField("maxStrength");
            maximum.setAccessible(true);

            // This callback initializes the max field from the HAL in both APKs.
            Class<?> cameraLookup = Class.forName(MANAGER + "$getCameraId$2", false, loader);
            Field lookupManager = cameraLookup.getDeclaredField("this$0");
            lookupManager.setAccessible(true);
            Method lookup = cameraLookup.getDeclaredMethod("invokeSuspend", Object.class);

            Class<?> controller = Class.forName(PREFIX + "MiFlashlightController", false, loader);
            Method setProgress = controller.getDeclaredMethod("setFlashlightStatus", float.class);
            Method save = manager.getDeclaredMethod("saveLogicStrength", float.class);
            Method operate = receiver.getDeclaredMethod("operateCamera", Context.class, Intent.class);

            // These callers must reach the camera and strength hooks even with ART inlining.
            module.deoptimize(operate);
            module.deoptimize(setProgress);
            handles.add(module.hook(operate).intercept(module::interceptReceiver));
            handles.add(module.hook(save).intercept(chain -> {
                if (chain.getArg(0).equals(stockReset.get())) {
                    return null;
                }
                return chain.proceed();
            }));
            handles.add(module.hook(setProgress).intercept(chain -> {
                return (float) chain.getArg(0) == 0f ? preserveStrength(chain, 1f) : chain.proceed();
            }));
            if (current) {
                Method switchClick = controller.getDeclaredMethod("onSwitchLottieViewClick", View.class);
                module.deoptimize(switchClick);
                handles.add(module.hook(switchClick).intercept(chain -> preserveStrength(chain, 0.5f)));
            }
            handles.add(module.hook(lookup).intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof String) {
                    maximum.setInt(lookupManager.get(chain.getThisObject()), TorchSettings.LOGICAL_MAX);
                }
                return result;
            }));
            handles.add(module.hook(managerInit).intercept(chain -> {
                Object result = chain.proceed();
                maximum.setInt(chain.getThisObject(), TorchSettings.LOGICAL_MAX);
                return result;
            }));
            installed.add(manager);
            module.log(Log.INFO, TorchModule.TAG, "Installed flashlight hooks via " + receiver.getSimpleName());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            for (HookHandle handle : handles) {
                handle.unhook();
            }
            module.log(Log.WARN, TorchModule.TAG, "Cannot install flashlight plug-in hooks", error);
        }
    }

    private Object preserveStrength(Chain chain, float stockValue) throws Throwable {
        Float previous = stockReset.get();
        stockReset.set(stockValue);
        try {
            return chain.proceed();
        } finally {
            if (previous == null) {
                stockReset.remove();
            } else {
                stockReset.set(previous);
            }
        }
    }
}
