package io.github.aetherpx.hypertorch.hook;

import android.util.Log;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.github.aetherpx.hypertorch.TorchSettings;
import io.github.libxposed.api.XposedInterface.Chain;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.error.HookFailedError;

final class FlashlightPluginHooks {
    private static final Float BUTTON_RESET_STRENGTH = 0.5f;

    private final TorchModule module;
    private final Map<ClassLoader, List<String>> scanned = new HashMap<>();
    private Set<ClassLoader> discoveredLoaders = new HashSet<>();
    private Map<ClassLoader, List<String>> apkPaths = new HashMap<>();
    private AtomicReference<Consumer<ClassLoader>> installer = new AtomicReference<>();
    private ThreadLocal<Float> stockReset = new ThreadLocal<>();
    private boolean reloading;

    FlashlightPluginHooks(TorchModule module) {
        this.module = module;
    }

    void discover(ClassLoader loader, List<String> paths) {
        Consumer<ClassLoader> install;
        synchronized (discoveredLoaders) {
            apkPaths.put(loader, paths);
            discoveredLoaders.add(loader);
            install = installer.get();
        }
        if (install != null) {
            install.accept(loader);
        }
    }

    void installKnownLoaders(ClassLoader appLoader, List<String> paths) {
        List<ClassLoader> loaders;
        synchronized (discoveredLoaders) {
            installer.set(this::installIfPresent);
            if (!paths.isEmpty()) {
                discoveredLoaders.add(appLoader);
                apkPaths.put(appLoader, paths);
            }
            loaders = new ArrayList<>(discoveredLoaders);
        }
        loaders.forEach(this::installIfPresent);
    }

    synchronized void saveReloadState(Map<String, Object> state) {
        synchronized (discoveredLoaders) {
            // An in-flight factory hook can still report a loader during the swap. Keep the
            // discovery set and forward later discoveries to the new code via the empty slot.
            reloading = true;
            installer.set(null);
            state.put("discoveredLoaders", discoveredLoaders);
            state.put("pluginInstaller", installer);
            state.put("pluginApkPaths", apkPaths);
        }
        state.put("stockReset", stockReset);
    }

    @SuppressWarnings("unchecked")
    void restoreReloadState(Map<?, ?> state) {
        discoveredLoaders = (Set<ClassLoader>) state.get("discoveredLoaders");
        installer = (AtomicReference<Consumer<ClassLoader>>) state.get("pluginInstaller");
        if (state.containsKey("pluginApkPaths")) {
            apkPaths = (Map<ClassLoader, List<String>>) state.get("pluginApkPaths");
        }
        stockReset = (ThreadLocal<Float>) state.get("stockReset");
    }

    private synchronized void installIfPresent(ClassLoader loader) {
        if (reloading) return;
        List<String> paths;
        synchronized (discoveredLoaders) {
            paths = apkPaths.get(loader);
        }
        // A 1.2.1 hot reload carries loaders but not their APK paths.
        if (paths == null) paths = module.previousPluginPaths(loader);
        if (paths.isEmpty() || paths.equals(scanned.get(loader))) return;
        try {
            if (installPanel(loader, module.targets(paths).panel())) scanned.put(loader, paths);
        } catch (IOException | RuntimeException | LinkageError error) {
            module.log(Log.WARN, TorchModule.TAG, "Cannot read flashlight plug-in DEX " + paths, error);
        }
    }

    boolean installPanel(ClassLoader loader, FlashlightTargets.Panel panel) {
        boolean receiver = panel.receiver() == null || installReceiver(loader, panel.receiver());
        boolean range = panel.range() == null || installRange(loader, panel.range());
        boolean button = panel.button() == null || installButton(loader, panel.button());
        boolean callback = module.watchPanelTorchStatus(loader, panel.callback());
        return receiver && range && button && callback;
    }

    private boolean installReceiver(ClassLoader loader, FlashlightTargets.Entry receiver) {
        try {
            Method operate = TorchDex.bind(receiver.method(), loader);
            module.deoptimizeCallers(receiver.callers(), loader);
            module.installHook(operate, module::interceptReceiver);
            module.log(Log.INFO, TorchModule.TAG, "Installed flashlight command hook: " + operate);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            module.log(Log.WARN, TorchModule.TAG, "Cannot install flashlight command hook", error);
            return false;
        }
    }

    private boolean installRange(ClassLoader loader, FlashlightTargets.Range range) {
        List<HookHandle> handles = new ArrayList<>();
        try {
            Constructor<?> managerInit = TorchDex.constructor(range.init(), loader);
            Field maximum = TorchDex.field(range.maximum(), loader);
            Field lookupManager = TorchDex.field(range.manager(), loader);
            Method lookup = TorchDex.bind(range.lookup(), loader);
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
            module.log(Log.INFO, TorchModule.TAG, "Installed flashlight panel hooks: " + maximum);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            for (HookHandle handle : handles) {
                handle.unhook();
            }
            module.log(Log.WARN, TorchModule.TAG, "Cannot install flashlight panel hooks", error);
            return false;
        }
    }

    private boolean installButton(ClassLoader loader, FlashlightTargets.Button button) {
        HookHandle saveHook = null;
        try {
            Method click = TorchDex.bind(button.click().method(), loader);
            Method save = TorchDex.bind(button.save(), loader);
            module.deoptimizeCallers(button.click().callers(), loader);
            module.deoptimize(click);
            saveHook = module.installHook(save, chain -> BUTTON_RESET_STRENGTH.equals(stockReset.get())
                    && BUTTON_RESET_STRENGTH.equals(chain.getArg(0)) ? null : chain.proceed());
            module.installHook(click, this::preserveButtonStrength);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            if (saveHook != null) saveHook.unhook();
            module.log(Log.WARN, TorchModule.TAG, "Cannot install panel button brightness hooks", error);
            return false;
        }
    }

    private Object preserveButtonStrength(Chain chain) throws Throwable {
        Float previous = stockReset.get();
        stockReset.set(BUTTON_RESET_STRENGTH);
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
