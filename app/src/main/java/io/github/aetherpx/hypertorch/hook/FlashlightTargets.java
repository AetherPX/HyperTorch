package io.github.aetherpx.hypertorch.hook;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.github.aetherpx.hypertorch.hook.DexArguments.callsWith;
import static io.github.aetherpx.hypertorch.hook.TorchDex.*;

/** Identify Xiaomi flashlight code by its protocol and Android API calls, independently of vendor symbols. */
final class FlashlightTargets {
    static final String CAMERA_ID = "miui_flashlight_camera_id";
    static final String EXTRA_STRENGTH = "miui_flashlight_strength";
    static final String USE_STRENGTH_API = "miui_flashlight_is_can_use_strength_level";
    static final String SAVED_STRENGTH = "mi_flashlight_strength";
    private static final int HALF_BITS = Float.floatToIntBits(0.5f);
    private static final String CONTEXT = "Landroid/content/Context;";
    private static final String INTENT = "Landroid/content/Intent;";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String STRING = "Ljava/lang/String;";
    private static final String VIEW = "Landroid/view/View;";
    private static final String CLICK_LISTENER = "Landroid/view/View$OnClickListener;";
    private static final String CALLBACK = "Landroid/hardware/camera2/CameraManager$TorchCallback;";
    private static final String CAMERA = "Landroid/hardware/camera2/CameraManager;";
    private static final String MODE = CAMERA + "->setTorchMode(Ljava/lang/String;Z)V";
    private static final String STRENGTH = CAMERA + "->turnOnTorchWithStrengthLevel(Ljava/lang/String;I)V";
    private static final String GLOBAL = "Landroid/provider/Settings$Global;->";
    private static final String GET = GLOBAL + "getFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)F";
    private static final String GET_NO_DEFAULT = GLOBAL + "getFloat(Landroid/content/ContentResolver;Ljava/lang/String;)F";
    private static final String PUT = GLOBAL + "putFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)Z";
    private static final String MAX_KEY = "Landroid/hardware/camera2/CameraCharacteristics;->FLASH_INFO_STRENGTH_MAXIMUM_LEVEL:Landroid/hardware/camera2/CameraCharacteristics$Key;";
    private static final Set<String> RESET_CALLS = Set.of(PUT, CONTEXT + "->getContentResolver()Landroid/content/ContentResolver;",
            "Landroid/os/SystemProperties;->getInt(Ljava/lang/String;I)I", "Landroid/util/Slog;->d(Ljava/lang/String;Ljava/lang/String;)I",
            "Landroid/util/Log;->d(Ljava/lang/String;Ljava/lang/String;)I");

    record Entry(Method method, List<Method> callers) {}
    record Range(Method init, FieldReference maximum, Method lookup, FieldReference manager) {}
    record Button(Entry click, Method save) {}
    record Panel(Entry receiver, Range range, Button button, String callback) {}
    record Host(Method tile, Method reset, String callback, Entry factory) {}

    private final TorchDex dex;
    private final Consumer<String> report;

    FlashlightTargets(TorchDex dex, Consumer<String> report) {
        this.dex = dex;
        this.report = report;
    }

    private <T> T unique(String role, List<T> candidates) {
        if (candidates.size() == 1) return candidates.get(0);
        report.accept(role + ": " + candidates.size() + " matches; skipping");
        return null;
    }

    private Entry entry(Method method, Predicate<ClassDef> scope) {
        return new Entry(method, dex.callers(method, scope));
    }

    boolean hasPanelCommands() {
        return dex.containsString(EXTRA_STRENGTH) && dex.containsString(CAMERA_ID);
    }

    Panel panel() {
        List<Method> operations = dex.find(EXTRA_STRENGTH,
                c -> "Landroid/content/BroadcastReceiver;".equals(c.getSuperclass()),
                (c, m) -> signature(m, "V", CONTEXT, INTENT) && literal(m, CAMERA_ID) && literal(m, EXTRA_STRENGTH)
                        && literal(m, USE_STRENGTH_API) && calls(m, INTENT + "->getIntExtra(Ljava/lang/String;I)I")
                        && switchesCamera(c, m));
        List<Entry> commands = new ArrayList<>();
        for (Method operation : operations) {
            Entry command = entry(operation, c -> operation.getDefiningClass().equals(c.getType()));
            if (onReceive(operation) || command.callers().stream().anyMatch(FlashlightTargets::onReceive)) commands.add(command);
        }
        Entry receiver = unique("flashlight command", commands);
        Method read = unique("saved flashlight brightness reader", dex.find(SAVED_STRENGTH, c -> holds(c, CONTEXT),
                m -> signature(m, "F") && readsSavedStrength(m)));
        String manager = read == null ? null : read.getDefiningClass();
        Method callback = unique("panel torch callback", dex.find(CALLBACK, c -> CALLBACK.equals(c.getSuperclass()),
                m -> m.getName().equals("onTorchModeUnavailable") && signature(m, "V", STRING)
                        && (refs(m, null, MethodReference.class).anyMatch(call -> call.getDefiningClass().equals(manager))
                            || literal(m, "Not rear camera torch, ignore this callback, "))));
        return new Panel(receiver, read == null ? null : range(read), manager == null ? null : button(manager),
                callback == null ? null : callback.getDefiningClass());
    }

    private static boolean onReceive(Method method) {
        return method.getName().equals("onReceive") && signature(method, "V", CONTEXT, INTENT);
    }

    private static boolean readsSavedStrength(Method method) {
        return literal(method, SAVED_STRENGTH) && (callsWith(method, GET, SAVED_STRENGTH, null)
                || callsWith(method, GET_NO_DEFAULT, SAVED_STRENGTH));
    }

    private static boolean switchesCamera(ClassDef receiver, Method operation) {
        if (calls(operation, MODE) && calls(operation, STRENGTH)) return true;
        // Compilers can extract the Camera2 calls into helpers. Follow only statically resolved
        // calls in this receiver; a virtual override or a neighbouring method is not evidence.
        var helpers = new HashMap<MethodReference, Method>();
        for (Method method : receiver.getDirectMethods()) {
            if (!method.getName().startsWith("<") && !method.equals(operation)) helpers.put(method, method);
        }
        var pending = new ArrayDeque<Method>();
        pending.add(operation);
        boolean binary = false, strength = false;
        while (!pending.isEmpty()) {
            for (var call : refs(pending.removeFirst(), null, MethodReference.class).collect(Collectors.toList())) {
                if (CAMERA.equals(call.getDefiningClass())) {
                    binary |= MODE.equals(call.toString());
                    strength |= STRENGTH.equals(call.toString());
                    if (binary && strength) return true;
                } else {
                    Method helper = helpers.remove(call);
                    if (helper != null) pending.addLast(helper);
                }
            }
        }
        return false;
    }

    private Range range(Method read) {
        String manager = read.getDefiningClass();
        Predicate<ClassDef> own = c -> manager.equals(c.getType());
        FieldReference max = unique("maximum used to normalize saved brightness", refs(read, Opcode.IGET, FieldReference.class)
                .filter(f -> manager.equals(f.getDefiningClass()) && f.getType().equals("I")).distinct().collect(Collectors.toList()));
        if (max == null) return null;
        Method init = unique("brightness manager constructor", dex.find(manager, own,
                m -> m.getName().equals("<init>") && m.getParameterTypes().contains(CONTEXT) && writes(m, max)));
        if (init == null) return null;
        List<Method> setters = dex.find(manager, own, m -> m.getReturnType().equals("V")
                && !m.getName().startsWith("<") && m.getParameterTypes().contains("I") && writes(m, max));
        Method lookup = unique("camera maximum lookup", dex.find("FLASH_INFO_STRENGTH_MAXIMUM_LEVEL", c -> holds(c, manager),
                m -> !AccessFlags.STATIC.isSet(m.getAccessFlags()) && signature(m, OBJECT, OBJECT)
                        && calls(m, CAMERA + "->getCameraIdList()[Ljava/lang/String;")
                        && refs(m, Opcode.SGET_OBJECT, FieldReference.class).anyMatch(f -> MAX_KEY.equals(f.toString()))
                        && (writes(m, max) || refs(m, null, MethodReference.class).anyMatch(setters::contains))));
        if (lookup == null) return null;
        FieldReference capture = unique("captured brightness manager", refs(lookup, Opcode.IGET_OBJECT, FieldReference.class)
                .filter(f -> lookup.getDefiningClass().equals(f.getDefiningClass()) && manager.equals(f.getType()))
                .distinct().collect(Collectors.toList()));
        return capture == null ? null : new Range(init, max, lookup, capture);
    }

    private static boolean writes(Method method, FieldReference field) {
        return refs(method, Opcode.IPUT, FieldReference.class).anyMatch(field::equals);
    }

    private Button button(String manager) {
        Method save = unique("saved flashlight brightness writer", dex.find(manager, c -> manager.equals(c.getType()),
                m -> signature(m, "V", "F") && literal(m, SAVED_STRENGTH) && callsWith(m, PUT, SAVED_STRENGTH, null)));
        if (save == null) return null;
        var writers = dex.find(manager, c -> holds(c, manager), m -> signature(m, "V", VIEW) && callsWith(m, save.toString(), HALF_BITS));
        if (writers.isEmpty()) return null; // Older panels do not force 50% on click.
        List<Entry> clicks = new ArrayList<>();
        for (Method writer : writers) {
            String controller = writer.getDefiningClass();
            Entry click = entry(writer, c -> controller.equals(c.getType()) || holds(c, controller));
            var listeners = dex.find(CLICK_LISTENER, c -> c.getInterfaces().contains(CLICK_LISTENER),
                    m -> m.getName().equals("onClick") && signature(m, "V", VIEW)
                            && (writer.equals(m) || click.callers().contains(m)));
            if (!listeners.isEmpty()) clicks.add(click);
        }
        Entry click = unique("panel button brightness reset", clicks);
        return click == null ? null : new Button(click, save);
    }

    Host host() {
        Method tile = unique("Control Center flashlight toggle", dex.find(SAVED_STRENGTH,
                c -> c.getInterfaces().contains("Ljava/lang/Runnable;") || holds(c, CAMERA),
                m -> signature(m, "V") && readsSavedStrength(m) && calls(m, MODE) && calls(m, STRENGTH)));
        Method reset = null;
        if (tile != null) {
            var callees = refs(tile, null, MethodReference.class).filter(m -> signature(m, "V")).collect(Collectors.toSet());
            var owners = callees.stream().map(MethodReference::getDefiningClass).collect(Collectors.toSet());
            var resets = dex.find(SAVED_STRENGTH, c -> owners.contains(c.getType()), m -> callees.contains(m)
                    && literal(m, "ro.miui.support.superflash") && callsWith(m, PUT, SAVED_STRENGTH, HALF_BITS));
            if (!resets.isEmpty()) {
                reset = unique("tile brightness reset", resets);
                if (reset != null && !isStandaloneReset(reset)) {
                    report.accept("Tile brightness helper has additional operations; skipping reset hook");
                    reset = null;
                }
            }
        }
        Method factory = unique("plug-in context factory", dex.find("createApplicationContext",
                c -> holds(c, "Landroid/content/pm/ApplicationInfo;"), m -> m.getParameterTypes().isEmpty()
                        && m.getReturnType().startsWith("L")
                        && calls(m, CONTEXT + "->createApplicationContext(Landroid/content/pm/ApplicationInfo;I)Landroid/content/Context;")
                        && refs(m, null, MethodReference.class).anyMatch(call -> call.getReturnType().equals("Ljava/lang/ClassLoader;"))));
        Entry factoryEntry = factory == null ? null : entry(factory, c -> holds(c, factory.getDefiningClass()));
        Method callback = unique("SystemUI torch callback", dex.find("flashlight_enabled", c -> CALLBACK.equals(c.getSuperclass()),
                m -> m.getName().equals("onTorchModeChanged") && signature(m, "V", STRING, "Z")
                        && literal(m, "flashlight_enabled") && literal(m, "flashlight_available")));
        return new Host(tile, reset, callback == null ? null : callback.getDefiningClass(), factoryEntry);
    }

    // The hook skips this whole helper. Reject a version that also switches the camera, changes
    // another setting/field, or calls other vendor code, even if it still contains the 50% write.
    private static boolean isStandaloneReset(Method method) {
        int writes = 0;
        for (var instruction : method.getImplementation().getInstructions()) {
            if (instruction instanceof ReferenceInstruction ref && ref.getReference() instanceof MethodReference call) {
                String target = call.toString();
                if (!RESET_CALLS.contains(target)) return false;
                if (PUT.equals(target)) writes++;
            } else {
                String op = instruction.getOpcode().name;
                if (!(op.startsWith("move") || op.startsWith("const") || op.startsWith("if-") || op.startsWith("goto")
                        || op.equals("packed-switch") || op.equals("sparse-switch") || instruction instanceof SwitchPayload
                        || op.equals("iget-object") || op.equals("return-void") || op.equals("nop"))) return false;
            }
        }
        return writes == 1;
    }

    List<Method> binaryCameraCallers() {
        return dex.find("setTorchMode", c -> holds(c, CAMERA) || c.getInterfaces().contains("Ljava/lang/Runnable;"),
                m -> m.getReturnType().equals("V") && !m.getName().startsWith("<") && calls(m, MODE));
    }
}
