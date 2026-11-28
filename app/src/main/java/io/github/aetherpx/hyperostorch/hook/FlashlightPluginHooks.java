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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.github.aetherpx.hyperostorch.TorchSettings;
import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.error.HookFailedError;

final class FlashlightPluginHooks {
    private static final String PREFIX = "miui.systemui.flashlight.";
    private static final String MANAGER = PREFIX + "MiFlashlightManager";

    private final TorchModule module;
    private final Set<Class<?>> installed = new HashSet<>();
    private Set<ClassLoader> discoveredLoaders = new HashSet<>();
    private AtomicReference<Consumer<ClassLoader>> installer = new AtomicReference<>();
    private ThreadLocal<Float> stockReset = new ThreadLocal<>();

    FlashlightPluginHooks(TorchModule module) {
        this.module = module;
    }

    void discover(ClassLoader loader) {
        Consumer<ClassLoader> install;
        synchronized (discoveredLoaders) {
            discoveredLoaders.add(loader);
            install = installer.get();
        }
        if (install != null) {
            install.accept(loader);
        }
    }

    void installKnownLoaders(ClassLoader appLoader) {
        List<ClassLoader> loaders;
        synchronized (discoveredLoaders) {
            installer.set(this::installIfPresent);
            discoveredLoaders.add(appLoader);
            loaders = new ArrayList<>(discoveredLoaders);
        }
        loaders.forEach(this::installIfPresent);
    }

    void saveReloadState(Map<String, Object> state) {
        synchronized (discoveredLoaders) {
            // An in-flight factory hook can still report a loader during the swap. Keep the
            // discovery set and forward later discoveries to the new code via the empty slot.
            installer.set(null);
            state.put("discoveredLoaders", discoveredLoaders);
            state.put("pluginInstaller", installer);
        }
        state.put("stockReset", stockReset);
    }

    @SuppressWarnings("unchecked")
    void restoreReloadState(Map<?, ?> state) {
        discoveredLoaders = (Set<ClassLoader>) state.get("discoveredLoaders");
        installer = (AtomicReference<Consumer<ClassLoader>>) state.get("pluginInstaller");
        stockReset = (ThreadLocal<Float>) state.get("stockReset");
    }

    private synchronized void installIfPresent(ClassLoader loader) {
        try {
            Class<?> receiver;
            boolean current;
            try {
                receiver = Class.forName(PREFIX + "MiFlashlightOnSystemUiReceiver", false, loader);
                current = true;
            } catch (ClassNotFoundException legacy) {
                receiver = Class.forName(PREFIX + "MiFlashlightOperationReceiver", false, loader);
                current = false;
            }
            installReceiver(receiver, current);
            installPanel(Class.forName(MANAGER, false, loader), current);
        } catch (ClassNotFoundException ignored) {
            // The SystemUI app loader normally does not contain the plug-in classes.
        } catch (LinkageError error) {
            module.log(Log.WARN, TorchModule.TAG, "Cannot load flashlight plug-in classes", error);
        }
    }

    private void installReceiver(Class<?> receiver, boolean current) {
        if (installed.contains(receiver)) {
            return;
        }
        try {
            // Deoptimize the callers of operateCamera, including the new receiver's wrapper.
            module.deoptimize(receiver.getDeclaredMethod("onReceive", Context.class, Intent.class));
            if (current) {
                module.deoptimize(receiver.getDeclaredMethod("doCamera", Context.class, Intent.class));
            }
            Method operate = receiver.getDeclaredMethod("operateCamera", Context.class, Intent.class);
            module.installHook(operate, module::interceptReceiver);
            installed.add(receiver);
            module.log(Log.INFO, TorchModule.TAG, "Installed flashlight hooks via " + receiver.getSimpleName());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            module.log(Log.WARN, TorchModule.TAG, "Cannot install " + receiver.getSimpleName(), error);
        }
    }

    private void installPanel(Class<?> manager, boolean current) {
        if (installed.contains(manager)) {
            return;
        }

        List<HookHandle> handles = new ArrayList<>();
        try {
            ClassLoader loader = manager.getClassLoader();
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

            // These callers must reach the strength preference hook even with ART inlining.
            module.deoptimize(setProgress);
            handles.add(module.installHook(save, chain -> {
                if (chain.getArg(0).equals(stockReset.get())) {
                    return null;
                }
                return chain.proceed();
            }));
            handles.add(module.installHook(setProgress, chain -> {
                return (float) chain.getArg(0) == 0f ? preserveStrength(chain, 1f) : chain.proceed();
            }));
            if (current) {
                Method switchClick = controller.getDeclaredMethod("onSwitchLottieViewClick", View.class);
                // The newer panel's synthetic click listener delegates through this bridge.
                module.deoptimizeIfPresent(loader, controller.getName(), "a", controller, View.class);
                module.deoptimizeIfPresent(loader, PREFIX + "a", "onClick", View.class);
                module.deoptimize(switchClick);
                handles.add(module.installHook(switchClick, chain -> preserveStrength(chain, 0.5f)));
            }
            handles.add(module.installHook(lookup, chain -> {
                Object result = chain.proceed();
                if (result instanceof String) {
                    maximum.setInt(lookupManager.get(chain.getThisObject()), TorchSettings.LOGICAL_MAX);
                }
                return result;
            }));
            handles.add(module.installHook(managerInit, chain -> {
                Object result = chain.proceed();
                maximum.setInt(chain.getThisObject(), TorchSettings.LOGICAL_MAX);
                return result;
            }));
            installed.add(manager);
            module.watchPanelTorchStatus(loader);
            module.log(Log.INFO, TorchModule.TAG, "Installed flashlight panel hooks");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            for (HookHandle handle : handles) {
                handle.unhook();
            }
            module.log(Log.WARN, TorchModule.TAG, "Cannot install flashlight panel hooks", error);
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
