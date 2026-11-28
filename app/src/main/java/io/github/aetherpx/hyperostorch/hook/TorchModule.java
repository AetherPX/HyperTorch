package io.github.aetherpx.hyperostorch.hook;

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

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import dalvik.system.DelegateLastClassLoader;
import dalvik.system.PathClassLoader;
import io.github.aetherpx.hyperostorch.TorchSettings;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.error.HookFailedError;

public final class TorchModule extends XposedModule {
    static final String TAG = "HyperOSTorch";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PLUGIN = "miui.systemui.plugin";
    private static final String CAMERA_ID = "miui_flashlight_camera_id";
    private static final String STRENGTH = "miui_flashlight_strength";
    private static final String USE_STRENGTH_API = "miui_flashlight_is_can_use_strength_level";
    private static final String MIUI_CONTROLLER =
            "com.android.systemui.controlcenter.policy.MiuiFlashlightControllerImpl";
    private static final String MIUI_TILE_TOGGLE = MIUI_CONTROLLER + "$$ExternalSyntheticLambda3";
    private static final String RECEIVER_CALL = "receiver";
    private static final String TILE_CALL = "tile";

    private final FlashlightPluginHooks plugin = new FlashlightPluginHooks(this);
    private final TorchNode node = new TorchNode(this);
    private final Map<Executable, HookHandle> previousHooks = new HashMap<>();
    private AtomicReference<Map.Entry<Context, String>> host = new AtomicReference<>();
    private ThreadLocal<String> torchCaller = new ThreadLocal<>();
    private ApplicationInfo targetApp;
    private ClassLoader targetLoader;
    private SharedPreferences preferences;
    private String primaryCamera;

    @Override
    public synchronized void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (targetLoader != null || !param.isFirstPackage()
                || !(SYSTEM_UI.equals(pkg) || PLUGIN.equals(pkg))) {
            return;
        }

        targetApp = param.getApplicationInfo();
        targetLoader = param.getClassLoader();
        installHooks();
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
        state.put("activeNode", node.activeState());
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
        node.restoreActiveState((AtomicReference<Map.Entry<String, String>>) state.get("activeNode"));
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
        synchronized (previousHooks) {
            HookHandle previous = previousHooks.get(target);
            if (previous != null) {
                try {
                    HookHandle replacement = previous.replaceHook(hooker);
                    previousHooks.remove(target);
                    return replacement;
                } catch (RuntimeException | HookFailedError error) {
                    log(Log.WARN, TAG, "Cannot replace hook for " + target, error);
                }
            }
            return hook(target).setId("hyperos-torch").intercept(hooker);
        }
    }

    private void installHooks() {
        if (SYSTEM_UI.equals(targetApp.packageName)) {
            watchSystemUiApplication();
            installCameraHook("setTorchMode", boolean.class,
                    chain -> interceptHostTorch(chain, (boolean) chain.getArg(1), false));
            if (watchTileToggle(targetLoader)) {
                installCameraHook("turnOnTorchWithStrengthLevel", int.class,
                        chain -> interceptHostTorch(chain, true, true));
            }
            if (!watchPluginContext(targetLoader)) {
                watchLoader(PathClassLoader.class);
                watchLoader(DelegateLastClassLoader.class);
            }
        }
        plugin.installKnownLoaders(targetLoader);
    }

    private void installCameraHook(String name, Class<?> valueType, Hooker interceptor) {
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
                installHook(dispatch, interceptor);
                return;
            }
        } catch (ClassNotFoundException | LinkageError | SecurityException ignored) {
            // Some ROMs may only expose the public CameraManager method.
        } catch (RuntimeException | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot hook the camera dispatch for " + name, error);
        }
        try {
            installHook(CameraManager.class.getMethod(name, String.class, valueType), interceptor);
            deoptimizeTileToggle(targetLoader);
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

    private boolean watchPluginContext(ClassLoader loader) {
        try {
            String instance = "com.android.systemui.shared.plugins.PluginInstance";
            Class<?> factory = Class.forName(instance + "$PluginFactory", false, loader);
            Method createContext = factory.getDeclaredMethod("createPluginContext");
            deoptimizeIfPresent(loader, instance, "loadPlugin");
            installHook(createContext, chain -> {
                Object result = chain.proceed();
                if (result instanceof Context context && PLUGIN.equals(context.getPackageName())) {
                    plugin.discover(context.getClassLoader());
                }
                return result;
            });
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            // Older SystemUI hosts use a different plugin factory; watch the APK class loader there.
        } catch (RuntimeException | LinkageError | HookFailedError error) {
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
                    if (isPluginPath((String) chain.getArg(0))) {
                        plugin.discover((ClassLoader) chain.getThisObject());
                    }
                    return result;
                });
            } catch (RuntimeException | HookFailedError error) {
                log(Log.WARN, TAG, "Cannot watch " + constructor, error);
            }
        }
    }

    private boolean isPluginPath(String dexPath) {
        if (dexPath == null) {
            return false;
        }
        Map.Entry<Context, String> systemUi = host.get();
        String pluginApk = systemUi == null ? null : systemUi.getValue();
        for (String path : dexPath.split(File.pathSeparator)) {
            if (path.equals(pluginApk) || path.contains("/" + PLUGIN + "-")) {
                return true;
            }
            String fileName = new File(path).getName().toLowerCase(Locale.ROOT);
            if (fileName.equals("miuisystemuiplugin.apk") || fileName.equals("systemuiplugin.apk")) {
                return true;
            }
        }
        return false;
    }

    private void deoptimizeTileToggle(ClassLoader loader) {
        deoptimizeIfPresent(loader, MIUI_TILE_TOGGLE, "run");
        for (String name : new String[] {
                MIUI_CONTROLLER,
                "com.android.systemui.statusbar.policy.FlashlightControllerImpl"
        }) {
            try {
                Class<?> controller = Class.forName(name, false, loader);
                for (Method method : controller.getDeclaredMethods()) {
                    if (method.getName().contains("setFlashlight") && method.getReturnType() == void.class) {
                        deoptimize(method);
                    }
                }
            } catch (ReflectiveOperationException | LinkageError ignored) {
                // The vendor and AOSP controller names vary with the host SystemUI build.
            } catch (RuntimeException error) {
                log(Log.WARN, TAG, "Cannot deoptimize flashlight toggle in " + name, error);
            }
        }
    }

    private boolean watchTileToggle(ClassLoader loader) {
        try {
            Method toggle = Class.forName(MIUI_TILE_TOGGLE, false, loader).getDeclaredMethod("run");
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
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Other SystemUI builds can use the binary Camera2 path without this runnable.
            return false;
        } catch (RuntimeException | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot watch the SystemUI tile toggle", error);
            return false;
        }
        try {
            Method reset = Class.forName(MIUI_CONTROLLER, false, loader)
                    .getDeclaredMethod("doSuperFlashlightStrategy");
            // On this host the method only overwrites mi_flashlight_strength with 50%.
            installHook(reset, chain -> host.get() != null && TILE_CALL.equals(torchCaller.get())
                    ? null : chain.proceed());
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Hosts without Super Flash do not reset the saved level here.
        } catch (RuntimeException | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot retain brightness across the SystemUI tile reset", error);
        }
        return true;
    }

    void deoptimizeIfPresent(ClassLoader loader, String className, String methodName,
            Class<?>... parameterTypes) {
        try {
            deoptimize(Class.forName(className, false, loader).getDeclaredMethod(methodName, parameterTypes));
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // The exact caller name can differ between releases.
        } catch (RuntimeException error) {
            log(Log.WARN, TAG, "Cannot deoptimize " + className + "." + methodName, error);
        }
    }

    Object interceptReceiver(Chain chain) throws Throwable {
        Intent intent = (Intent) chain.getArg(1);
        String cameraId = intent.getStringExtra(CAMERA_ID);
        int level = intent.getIntExtra(STRENGTH, -1);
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
                // The advertised 100 levels come from the slider. Let the receiver switch the
                // torch on with Camera2 before applying a level to the LED driver.
                boolean requestedNative = level > 0 && intent.getBooleanExtra(USE_STRENGTH_API, false);
                Object result = requestedNative
                        ? chain.proceed(new Object[] {
                                context, new Intent(intent).putExtra(USE_STRENGTH_API, false)
                        })
                        : chain.proceed();
                if (level == 0) {
                    node.onTorchOff(cameraId);
                } else if (!applyBrightness(cameraId, level) && requestedNative) {
                    applyNativeStrength(camera, cameraId, level);
                }
                return result;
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
        if (cameraId == null || systemUi == null || RECEIVER_CALL.equals(caller)
                || (nativeStrength && !TILE_CALL.equals(caller))) {
            return chain.proceed();
        }

        synchronized (node.activeState()) {
            Context context = systemUi.getKey();
            Object result;
            try {
                result = chain.proceed();
            } catch (CameraAccessException | IllegalArgumentException error) {
                if (!nativeStrength || (error instanceof CameraAccessException cameraError
                        && cameraError.getReason() != CameraAccessException.CAMERA_ERROR)) {
                    throw error;
                }
                CameraManager camera = context.getSystemService(CameraManager.class);
                if (camera == null) {
                    throw error;
                }
                log(Log.WARN, TAG, "SystemUI torch strength request failed; trying on/off", error);
                camera.setTorchMode(cameraId, true);
                // The binary camera hook restores brightness after this succeeds.
                return null;
            }
            if (!enabled) {
                node.onTorchOff(cameraId);
            } else if (isPrimaryCamera(context, cameraId)) {
                float saved = Settings.Global.getFloat(context.getContentResolver(), STRENGTH, 1f);
                applyBrightness(cameraId, TorchSettings.rememberedLevel(saved));
            }
            return result;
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

    private boolean applyBrightness(String cameraId, int level) {
        try {
            if (preferences == null) {
                preferences = getRemotePreferences(TorchSettings.GROUP);
            }
            return node.apply(cameraId, level, TorchSettings.read(preferences));
        } catch (RuntimeException error) {
            log(Log.WARN, TAG, "Cannot read torch settings or apply brightness", error);
            return false;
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
