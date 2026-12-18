package io.github.aetherpx.hypertorch.hook;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.provider.Settings;
import android.util.Log;

import org.luckypray.dexkit.wrap.DexMethod;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import dalvik.system.DelegateLastClassLoader;
import dalvik.system.PathClassLoader;
import io.github.aetherpx.hypertorch.TorchSettings;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.error.HookFailedError;

import static io.github.aetherpx.hypertorch.hook.FlashlightTargets.CAMERA_ID;
import static io.github.aetherpx.hypertorch.hook.FlashlightTargets.EXTRA_STRENGTH;
import static io.github.aetherpx.hypertorch.hook.FlashlightTargets.SAVED_STRENGTH;
import static io.github.aetherpx.hypertorch.hook.FlashlightTargets.USE_STRENGTH_API;

public final class TorchModule extends XposedModule {
    static final String TAG = "HyperTorch";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PLUGIN = "miui.systemui.plugin";
    private static final String RECEIVER_CALL = "receiver";
    private static final String TILE_CALL = "tile";
    private static final String MI_OS_VERSION = "ro.mi.os.version.name";

    private final FlashlightPluginHooks plugin = new FlashlightPluginHooks(this);
    private final TorchNode node = new TorchNode(this);
    private final Map<Executable, HookHandle> previousHooks = new HashMap<>();
    private AtomicReference<Map.Entry<Context, String>> host = new AtomicReference<>();
    private ThreadLocal<String> torchCaller = new ThreadLocal<>();
    private ApplicationInfo targetApp;
    private ClassLoader targetLoader;
    private SharedPreferences preferences;
    private String primaryCamera;
    private boolean hostObservesTorch;

    @Override
    public synchronized void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (targetLoader != null || !param.isFirstPackage()
                || !(SYSTEM_UI.equals(pkg) || PLUGIN.equals(pkg))) {
            return;
        }
        if (!hasMiOsVersion()) {
            log(Log.INFO, TAG, MI_OS_VERSION + " is absent; hooks are disabled");
            return;
        }

        targetApp = param.getApplicationInfo();
        targetLoader = param.getClassLoader();
        installHooks();
    }

    /** The hooks only target MIUI/HyperOS classes, so stay inert on AOSP or other ROMs. */
    @SuppressLint("PrivateApi") // SystemProperties has no public SDK equivalent.
    private static boolean hasMiOsVersion() {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class).invoke(null, MI_OS_VERSION);
            return value instanceof String name && !name.isEmpty();
        } catch (ReflectiveOperationException | LinkageError | SecurityException error) {
            return false;
        }
    }

    @Override
    public synchronized boolean onHotReloading(HotReloadingParam param) {
        if (targetLoader == null) {
            return false;
        }
        // Keep framework and platform objects only. In-flight hooks share the torch state and lock
        // with their replacements, so an OFF arriving during the swap still clears the active node.
        Map<String, Object> state = new HashMap<>();
        state.put("targetApp", targetApp);
        state.put("targetLoader", targetLoader);
        state.put("host", host);
        state.put("torchCaller", torchCaller);
        node.saveReloadState(state);
        plugin.saveReloadState(state);
        param.setSavedInstanceState(state);
        return true;
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void onHotReloaded(HotReloadedParam param) {
        if (!(param.getSavedInstanceState() instanceof Map<?, ?> state)) {
            super.onHotReloaded(param);
            return;
        }
        targetApp = (ApplicationInfo) state.get("targetApp");
        targetLoader = (ClassLoader) state.get("targetLoader");
        host = (AtomicReference<Map.Entry<Context, String>>) state.get("host");
        torchCaller = (ThreadLocal<String>) state.get("torchCaller");
        node.restoreReloadState(state);
        plugin.restoreReloadState(state);

        synchronized (previousHooks) {
            for (HookHandle handle : param.getOldHookHandles()) {
                previousHooks.put(handle.getExecutable(), handle);
            }
        }
        try {
            installHooks();
        } finally {
            synchronized (previousHooks) {
                previousHooks.values().forEach(HookHandle::unhook);
                previousHooks.clear();
            }
        }
        log(Log.INFO, TAG, "Hot reload completed in " + param.getProcessName());
    }

    HookHandle installHook(Executable target, Hooker hooker) {
        return installHook(target, ExceptionMode.DEFAULT, hooker);
    }

    private HookHandle installHook(Executable target, ExceptionMode mode, Hooker hooker) {
        synchronized (previousHooks) {
            HookHandle previous = previousHooks.get(target);
            // replaceHook retains the old exception mode. For the redirected strength call,
            // replacing by the same API 102 id also sets the mode when upgrading from 1.1.0.
            if (previous != null && mode == ExceptionMode.DEFAULT) {
                try {
                    HookHandle replacement = previous.replaceHook(hooker);
                    previousHooks.remove(target);
                    return replacement;
                } catch (RuntimeException | HookFailedError error) {
                    log(Log.WARN, TAG, "Cannot replace hook for " + target, error);
                }
            }
            HookHandle handle = hook(target).setId("hyperos-torch").setExceptionMode(mode).intercept(hooker);
            previousHooks.remove(target);
            return handle;
        }
    }

    private void installHooks() {
        if (SYSTEM_UI.equals(targetApp.packageName)) {
            watchSystemUiApplication();
            FlashlightTargets symbols = null;
            FlashlightTargets.Host ui = null;
            FlashlightTargets.Panel embedded = null;
            try {
                try {
                    symbols = targets(codePaths(targetApp));
                    ui = symbols.host();
                    if (symbols.hasPanelCommands()) embedded = symbols.panel();
                } catch (IOException | RuntimeException | LinkageError error) {
                    log(Log.WARN, TAG, "Cannot read SystemUI DEX", error);
                }
                hostObservesTorch = ui != null && watchTorchStatus(targetLoader, ui.callback());
                installCameraHook("setTorchMode", boolean.class, symbols, ExceptionMode.DEFAULT,
                        chain -> interceptHostTorch(chain, (boolean) chain.getArg(1), false));
                if (ui != null && watchTileToggle(targetLoader, ui)) {
                    // A failure from the replacement binary Camera2 call must reach the tile. In
                    // protective mode an exception before proceed() would run the original request.
                    installCameraHook("turnOnTorchWithStrengthLevel", int.class, null, ExceptionMode.PASSTHROUGH,
                            chain -> interceptHostTorch(chain, true, true));
                }
                if (ui == null || !watchPluginContext(targetLoader, ui.factory())) {
                    watchLoader(PathClassLoader.class);
                    watchLoader(DelegateLastClassLoader.class);
                }
                if (embedded != null) plugin.installPanel(targetLoader, embedded);
            } finally {
                if (symbols != null) symbols.close();
            }
        }
        plugin.installKnownLoaders(targetLoader, PLUGIN.equals(targetApp.packageName) ? codePaths(targetApp) : List.of());
    }

    FlashlightTargets targets(List<String> paths) throws IOException {
        return new FlashlightTargets(new TorchDex(paths), message -> log(Log.INFO, TAG, message));
    }

    boolean watchPanelTorchStatus(ClassLoader loader, String callback) {
        return hostObservesTorch || callback == null || watchTorchStatus(loader, callback);
    }

    private boolean watchTorchStatus(ClassLoader loader, String callbackName) {
        if (callbackName == null) return false;
        HookHandle changedHook = null;
        try {
            Class<?> callback = TorchDex.owner(callbackName, loader).asSubclass(CameraManager.TorchCallback.class);
            Method changed = callback.getDeclaredMethod("onTorchModeChanged", String.class, boolean.class);
            Method unavailable = callback.getDeclaredMethod("onTorchModeUnavailable", String.class);
            changedHook = installHook(changed, chain -> {
                node.onCameraStatus((String) chain.getArg(0), (boolean) chain.getArg(1), false);
                return chain.proceed();
            });
            installHook(unavailable, chain -> {
                node.onCameraStatus((String) chain.getArg(0), false, true);
                return chain.proceed();
            });
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            if (changedHook != null) changedHook.unhook();
            log(Log.WARN, TAG, "Cannot observe torch status via " + callbackName, error);
            return false;
        }
    }

    private void installCameraHook(String name, Class<?> valueType, FlashlightTargets fallback,
            ExceptionMode mode, Hooker interceptor) {
        // Hook the dispatch below the public wrapper, which ART can inline into tile code.
        try {
            Class<?> global = Class.forName(CameraManager.class.getName() + "$CameraManagerGlobal",
                    false, CameraManager.class.getClassLoader());
            Method dispatch = null;
            for (Method method : global.getDeclaredMethods()) {
                if (!method.getName().equals(name)) {
                    continue;
                }
                Class<?>[] args = method.getParameterTypes();
                if (method.getReturnType() == void.class && args.length >= 2
                        && args[0] == String.class && args[1] == valueType) {
                    if (dispatch != null) {
                        dispatch = null;
                        break;
                    }
                    dispatch = method;
                }
            }
            if (dispatch != null) {
                installHook(dispatch, mode, interceptor);
                return;
            }
        } catch (ClassNotFoundException | LinkageError | SecurityException ignored) {
            // Some ROMs may only expose the public CameraManager method.
        } catch (RuntimeException | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot hook the camera dispatch for " + name, error);
        }
        try {
            installHook(CameraManager.class.getMethod(name, String.class, valueType), mode, interceptor);
            if (fallback != null) deoptimizeCallers(fallback.binaryCameraCallers(), targetLoader);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot hook CameraManager." + name, error);
        }
    }

    private void watchSystemUiApplication() {
        try {
            Class<?> type = Class.forName(targetApp.className, false, targetLoader);
            Method onCreate = type.getMethod("onCreate");
            installHook(onCreate, chain -> {
                Application app = (Application) chain.getThisObject();
                if (SYSTEM_UI.equals(app.getPackageName())) {
                    try {
                        ApplicationInfo info = app.getPackageManager().getApplicationInfo(PLUGIN, 0);
                        host.set(Map.entry(app, info.sourceDir));
                    } catch (PackageManager.NameNotFoundException ignored) {
                        // Leave the stock SystemUI path alone if the Xiaomi plug-in is absent.
                    }
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot watch SystemUI application startup", error);
        }
    }

    private boolean watchPluginContext(ClassLoader loader, FlashlightTargets.Entry factory) {
        if (factory == null) return false;
        try {
            Method createContext = TorchDex.bind(factory.method(), loader);
            if (!Context.class.isAssignableFrom(createContext.getReturnType())) return false;
            deoptimizeCallers(factory.callers(), loader);
            installHook(createContext, chain -> {
                Object result = chain.proceed();
                if (result instanceof Context context && PLUGIN.equals(context.getPackageName())) {
                    plugin.discover(context.getClassLoader(), codePaths(context.getApplicationInfo()));
                }
                return result;
            });
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot watch the SystemUI plug-in factory", error);
        }
        return false;
    }

    private void watchLoader(Class<? extends ClassLoader> type) {
        // SystemUI loads the plug-in APK inside its own process, outside package callbacks.
        for (Constructor<?> constructor : type.getConstructors()) {
            Class<?>[] parameters = constructor.getParameterTypes();
            if (parameters.length == 0 || parameters[0] != String.class) {
                continue;
            }
            try {
                installHook(constructor, chain -> {
                    Object result = chain.proceed();
                    List<String> paths = pluginPaths((String) chain.getArg(0));
                    if (!paths.isEmpty()) {
                        plugin.discover((ClassLoader) chain.getThisObject(), paths);
                    }
                    return result;
                });
            } catch (RuntimeException | HookFailedError error) {
                log(Log.WARN, TAG, "Cannot watch " + constructor, error);
            }
        }
    }

    private static List<String> codePaths(ApplicationInfo info) {
        List<String> paths = new ArrayList<>();
        paths.add(info.sourceDir);
        if (info.splitSourceDirs != null) paths.addAll(Arrays.asList(info.splitSourceDirs));
        return paths;
    }

    List<String> previousPluginPaths(ClassLoader loader) {
        if (PLUGIN.equals(targetApp.packageName)) return codePaths(targetApp);
        if (loader == targetLoader) return List.of();
        return installedPluginPaths();
    }

    private List<String> installedPluginPaths() {
        Map.Entry<Context, String> systemUi = host.get();
        if (systemUi != null) {
            try {
                return codePaths(systemUi.getKey().getPackageManager().getApplicationInfo(PLUGIN, 0));
            } catch (PackageManager.NameNotFoundException ignored) {
                // The plug-in was removed or its package is not yet visible.
            }
        }
        return List.of();
    }

    private List<String> pluginPaths(String dexPath) {
        if (dexPath == null) return List.of();
        List<String> paths = new ArrayList<>();
        List<String> installed = installedPluginPaths();
        for (String path : dexPath.split(File.pathSeparator)) {
            if (installed.contains(path) || (installed.isEmpty() && isPluginApk(path))) paths.add(path);
        }
        return paths;
    }

    private static boolean isPluginApk(String path) {
        String name = new File(path).getName().toLowerCase(Locale.ROOT);
        return name.endsWith(".apk") && (path.contains("/" + PLUGIN + "-")
                || name.equals("miuisystemuiplugin.apk") || name.equals("systemuiplugin.apk"));
    }

    void deoptimizeCallers(List<DexMethod> callers, ClassLoader loader) {
        for (var caller : callers) {
            try {
                deoptimize(TorchDex.bind(caller, loader));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                log(Log.WARN, TAG, "Cannot deoptimize " + caller, error);
            }
        }
    }

    private boolean watchTileToggle(ClassLoader loader, FlashlightTargets.Host ui) {
        if (ui.tile() == null) return false;
        try {
            Method toggle = TorchDex.bind(ui.tile(), loader);
            deoptimize(toggle);
            installHook(toggle, chain -> {
                String previous = torchCaller.get();
                torchCaller.set(TILE_CALL);
                try {
                    return chain.proceed();
                } finally {
                    restoreTorchCaller(previous);
                }
            });
        } catch (ReflectiveOperationException | LinkageError | RuntimeException | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot watch the SystemUI tile toggle", error);
            return false;
        }
        return true;
    }

    Object interceptReceiver(Chain chain) throws Throwable {
        Intent intent = (Intent) chain.getArg(1);
        String cameraId = intent.getStringExtra(CAMERA_ID);
        int level = intent.getIntExtra(EXTRA_STRENGTH, -1);
        if (cameraId == null || level < 0 || level > TorchSettings.LOGICAL_MAX) {
            return chain.proceed();
        }

        Context context = (Context) chain.getArg(0);
        if (!(context.getSystemService(Context.CAMERA_SERVICE) instanceof CameraManager camera)) {
            return chain.proceed();
        }
        synchronized (node.activeState()) {
            String previous = torchCaller.get();
            torchCaller.set(RECEIVER_CALL);
            try {
                if (level == 0) {
                    Object result = chain.proceed();
                    node.onTorchOff(cameraId);
                    return result;
                }
                // The advertised 100 levels belong to the panel. The receiver must use the
                // binary Camera2 switch even when the HAL advertises a strength API.
                boolean requestedNative = intent.getBooleanExtra(USE_STRENGTH_API, false);
                boolean applied = node.turnOn(cameraId, level, readSettings(), () -> {
                    if (requestedNative) {
                        chain.proceed(new Object[] {context, new Intent(intent).putExtra(USE_STRENGTH_API, false)});
                    } else {
                        chain.proceed();
                    }
                });
                if (!applied && requestedNative) {
                    applyNativeStrength(camera, cameraId, level);
                }
                return null;
            } catch (CameraAccessException | IllegalArgumentException | SecurityException error) {
                log(Log.WARN, TAG, "Flashlight receiver command failed for camera " + cameraId, error);
                throw error;
            } finally {
                restoreTorchCaller(previous);
            }
        }
    }

    private void restoreTorchCaller(String previous) {
        if (previous == null) {
            torchCaller.remove();
        } else {
            torchCaller.set(previous);
        }
    }

    private Object interceptHostTorch(Chain chain, boolean enabled, boolean nativeStrength) throws Throwable {
        String cameraId = (String) chain.getArg(0);
        Map.Entry<Context, String> systemUi = host.get();
        String caller = torchCaller.get();
        if (cameraId == null || systemUi == null || RECEIVER_CALL.equals(caller)) {
            return chain.proceed();
        }

        synchronized (node.activeState()) {
            if (nativeStrength && !TILE_CALL.equals(caller)) {
                Object result = chain.proceed();
                node.onExplicitStrength(cameraId);
                return result;
            }
            Context context = systemUi.getKey();
            if (!enabled) {
                Object result = chain.proceed();
                node.onTorchOff(cameraId);
                return result;
            }
            if (!isPrimaryCamera(context, cameraId)) {
                return chain.proceed();
            }
            if (!nativeStrength) {
                float saved = Settings.Global.getFloat(context.getContentResolver(), SAVED_STRENGTH, 1f);
                int level = TorchSettings.rememberedLevel(saved);
                node.turnOn(cameraId, level, readSettings(), chain::proceed);
                return null;
            }

            // The tile already converted mi_flashlight_strength to this level. Open the same
            // binary gate as the panel, then let the node apply the configured range.
            int level = (int) chain.getArg(1);
            CameraManager camera = context.getSystemService(CameraManager.class);
            if (camera == null || level < 1 || level > TorchSettings.LOGICAL_MAX) {
                return chain.proceed();
            }
            torchCaller.set(RECEIVER_CALL);
            try {
                if (!node.turnOn(cameraId, level, readSettings(), () -> camera.setTorchMode(cameraId, true))) {
                    applyNativeStrength(camera, cameraId, level);
                }
            } catch (CameraAccessException | IllegalArgumentException error) {
                if (error instanceof CameraAccessException cameraError
                        && cameraError.getReason() != CameraAccessException.CAMERA_ERROR) {
                    throw error;
                }
                log(Log.WARN, TAG, "SystemUI torch switch failed; trying the tile's native strength request", error);
                return chain.proceed();
            } finally {
                restoreTorchCaller(caller);
            }
            return null;
        }
    }

    private void applyNativeStrength(CameraManager camera, String cameraId, int level) {
        try {
            CameraCharacteristics info = camera.getCameraCharacteristics(cameraId);
            Integer maximum = info.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
            if (maximum != null && maximum >= TorchSettings.LOGICAL_MAX) {
                camera.turnOnTorchWithStrengthLevel(cameraId, level);
            }
        } catch (CameraAccessException | IllegalArgumentException | SecurityException error) {
            log(Log.WARN, TAG, "Cannot apply native torch strength for camera " + cameraId, error);
        }
    }

    private TorchSettings readSettings() {
        try {
            if (preferences == null) {
                preferences = getRemotePreferences(TorchSettings.GROUP);
            }
            return TorchSettings.read(preferences);
        } catch (RuntimeException error) {
            log(Log.WARN, TAG, "Cannot read torch settings", error);
            return null;
        }
    }

    private boolean isPrimaryCamera(Context context, String cameraId) {
        if (primaryCamera == null) {
            CameraManager camera = context.getSystemService(CameraManager.class);
            if (camera == null) {
                return false;
            }
            try {
                // Match the plug-in's camera discovery on a cold start, before the panel has opened.
                for (String id : camera.getCameraIdList()) {
                    CameraCharacteristics info = camera.getCameraCharacteristics(id);
                    if (Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))
                            && Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK)
                                    .equals(info.get(CameraCharacteristics.LENS_FACING))) {
                        primaryCamera = id;
                        break;
                    }
                }
            } catch (CameraAccessException | IllegalArgumentException | SecurityException error) {
                log(Log.WARN, TAG, "Cannot resolve the rear flashlight camera", error);
            }
        }
        return cameraId.equals(primaryCamera);
    }
}
