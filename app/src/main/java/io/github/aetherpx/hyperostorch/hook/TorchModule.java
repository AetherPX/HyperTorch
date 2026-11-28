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
import java.lang.reflect.Method;
import java.util.Locale;

import dalvik.system.DelegateLastClassLoader;
import dalvik.system.PathClassLoader;
import io.github.aetherpx.hyperostorch.TorchSettings;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.error.HookFailedError;

public final class TorchModule extends XposedModule {
    static final String TAG = "HyperOSTorch";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PLUGIN = "miui.systemui.plugin";
    private static final String SAVED_STRENGTH = "mi_flashlight_strength";
    private static final String CAMERA_ID = "miui_flashlight_camera_id";
    private static final String STRENGTH = "miui_flashlight_strength";
    private static final String USE_STRENGTH_API = "miui_flashlight_is_can_use_strength_level";

    private final ThreadLocal<ReceiverRequest> receiverRequest = new ThreadLocal<>();
    private final TorchNode node = new TorchNode(this);
    private volatile Context hostContext;
    private volatile String pluginApk;
    private String primaryCamera;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (!param.isFirstPackage() || !(SYSTEM_UI.equals(pkg) || PLUGIN.equals(pkg))) {
            return;
        }

        Method setTorchMode;
        try {
            SharedPreferences preferences = getRemotePreferences(TorchSettings.GROUP);
            setTorchMode = installTorchModeHook(preferences);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | HookFailedError error) {
            log(Log.ERROR, TAG, "Cannot initialize the camera hook or remote settings", error);
            return;
        }

        FlashlightPluginHooks plugin = new FlashlightPluginHooks(this);
        ClassLoader loader = param.getClassLoader();
        if (SYSTEM_UI.equals(pkg)) {
            watchSystemUiApplication(param);
            if (!watchPluginContext(loader, plugin)) {
                watchLoader(PathClassLoader.class, plugin);
                watchLoader(DelegateLastClassLoader.class, plugin);
            }
            if (setTorchMode.getDeclaringClass() == CameraManager.class) {
                deoptimizeTileToggle(loader);
            }
        }
        plugin.installIfPresent(loader);
    }

    private Method installTorchModeHook(SharedPreferences preferences) throws NoSuchMethodException {
        Hooker interceptor = chain -> interceptTorchMode(chain, preferences);
        // Hook the dispatch below the public wrapper, which ART can inline into tile code.
        try {
            Class<?> global = Class.forName(CameraManager.class.getName() + "$CameraManagerGlobal",
                    false, CameraManager.class.getClassLoader());
            Method dispatch = null;
            for (Method method : global.getDeclaredMethods()) {
                if (!method.getName().equals("setTorchMode")) {
                    continue;
                }
                Class<?>[] args = method.getParameterTypes();
                if (method.getReturnType() == void.class && args.length >= 2
                        && args[0] == String.class && args[1] == boolean.class) {
                    if (dispatch != null) {
                        dispatch = null;
                        break;
                    }
                    dispatch = method;
                }
            }
            if (dispatch != null) {
                hook(dispatch).setId("torch-mode").intercept(interceptor);
                return dispatch;
            }
        } catch (ClassNotFoundException | LinkageError | SecurityException ignored) {
            // Some ROMs may only expose the public CameraManager method.
        } catch (RuntimeException | HookFailedError error) {
            log(Log.WARN, TAG, "Cannot hook the camera dispatch; using CameraManager.setTorchMode", error);
        }
        Method publicMethod = CameraManager.class.getMethod("setTorchMode", String.class, boolean.class);
        hook(publicMethod).setId("torch-mode").intercept(interceptor);
        return publicMethod;
    }

    private void watchSystemUiApplication(PackageReadyParam param) {
        try {
            Class<?> type = Class.forName(param.getApplicationInfo().className, false, param.getClassLoader());
            Method onCreate = type.getMethod("onCreate");
            hook(onCreate).intercept(chain -> {
                Application app = (Application) chain.getThisObject();
                if (SYSTEM_UI.equals(app.getPackageName())) {
                    try {
                        ApplicationInfo info = app.getPackageManager().getApplicationInfo(PLUGIN, 0);
                        pluginApk = info.sourceDir;
                        hostContext = app;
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

    private boolean watchPluginContext(ClassLoader loader, FlashlightPluginHooks plugin) {
        try {
            Class<?> factory = Class.forName(
                    "com.android.systemui.shared.plugins.PluginInstance$PluginFactory", false, loader);
            Method createContext = factory.getDeclaredMethod("createPluginContext");
            hook(createContext).intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof Context context && PLUGIN.equals(context.getPackageName())) {
                    plugin.installIfPresent(context.getClassLoader());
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

    private void watchLoader(Class<? extends ClassLoader> type, FlashlightPluginHooks plugin) {
        // SystemUI loads the plug-in APK inside its own process, outside package callbacks.
        for (Constructor<?> constructor : type.getConstructors()) {
            Class<?>[] parameters = constructor.getParameterTypes();
            if (parameters.length == 0 || parameters[0] != String.class) {
                continue;
            }
            try {
                hook(constructor).intercept(chain -> {
                    Object result = chain.proceed();
                    if (isPluginPath((String) chain.getArg(0))) {
                        plugin.installIfPresent((ClassLoader) chain.getThisObject());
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
        for (String name : new String[] {
                "com.android.systemui.controlcenter.policy.MiuiFlashlightControllerImpl",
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

    Object interceptReceiver(Chain chain) throws Throwable {
        Intent intent = (Intent) chain.getArg(1);
        String cameraId = intent.getStringExtra(CAMERA_ID);
        int level = intent.getIntExtra(STRENGTH, -1);
        if (cameraId == null || level < 0 || level > TorchSettings.LOGICAL_MAX) {
            return chain.proceed();
        }

        // Keep the original receiver and let it take its own setTorchMode branch.
        Intent adjusted = new Intent(intent).putExtra(USE_STRENGTH_API, false);
        Context context = (Context) chain.getArg(0);
        ReceiverRequest previous = receiverRequest.get();
        receiverRequest.set(new ReceiverRequest(context, cameraId, level,
                intent.getBooleanExtra(USE_STRENGTH_API, false)));
        try {
            return chain.proceed(new Object[] { context, adjusted });
        } finally {
            if (previous == null) {
                receiverRequest.remove();
            } else {
                receiverRequest.set(previous);
            }
        }
    }

    private Object interceptTorchMode(Chain chain, SharedPreferences preferences) throws Throwable {
        String cameraId = (String) chain.getArg(0);
        boolean enabled = (boolean) chain.getArg(1);
        ReceiverRequest request = receiverRequest.get();
        boolean fromReceiver = request != null && request.cameraId().equals(cameraId)
                && (request.level() > 0) == enabled;
        Context context = fromReceiver ? request.context() : hostContext;
        if (cameraId == null || context == null) {
            return chain.proceed();
        }

        synchronized (node) {
            // Keep the camera call and write ordered with respect to concurrent ON/OFF requests.
            Object result = chain.proceed();
            if (!enabled) {
                node.turnOff(cameraId);
            } else if (fromReceiver) {
                primaryCamera = cameraId;
                if (!node.apply(cameraId, request.level(), TorchSettings.read(preferences))
                        && request.useNativeStrength()) {
                    applyNativeStrength(request);
                }
            } else if (isPrimaryCamera(context, cameraId)) {
                float saved = Settings.Global.getFloat(context.getContentResolver(), SAVED_STRENGTH, 1f);
                node.apply(cameraId, TorchSettings.rememberedLevel(saved), TorchSettings.read(preferences));
            }
            return result;
        }
    }

    private void applyNativeStrength(ReceiverRequest request) {
        CameraManager camera = request.context().getSystemService(CameraManager.class);
        if (camera == null) {
            return;
        }
        try {
            CameraCharacteristics info = camera.getCameraCharacteristics(request.cameraId());
            Integer maximum = info.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
            if (maximum != null && maximum >= TorchSettings.LOGICAL_MAX) {
                camera.turnOnTorchWithStrengthLevel(request.cameraId(), request.level());
            }
        } catch (CameraAccessException | IllegalArgumentException | SecurityException error) {
            log(Log.WARN, TAG, "Cannot set native torch strength", error);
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

    private record ReceiverRequest(Context context, String cameraId, int level, boolean useNativeStrength) {}
}
