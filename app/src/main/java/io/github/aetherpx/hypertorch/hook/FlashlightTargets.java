package io.github.aetherpx.hypertorch.hook;

import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.enums.UsingType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.wrap.DexField;
import org.luckypray.dexkit.wrap.DexMethod;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.github.aetherpx.hypertorch.hook.DexArguments.callsWith;
import static io.github.aetherpx.hypertorch.hook.TorchDex.*;

/** Identify Xiaomi flashlight code by its protocol and Android API calls, independently of vendor symbols. */
final class FlashlightTargets implements AutoCloseable {
    static final String CAMERA_ID = "miui_flashlight_camera_id";
    static final String EXTRA_STRENGTH = "miui_flashlight_strength";
    static final String USE_STRENGTH_API = "miui_flashlight_is_can_use_strength_level";
    static final String SAVED_STRENGTH = "mi_flashlight_strength";
    private static final String CONTEXT = "Landroid/content/Context;";
    private static final String INTENT = "Landroid/content/Intent;";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String STRING = "Ljava/lang/String;";
    private static final String BROADCAST_RECEIVER = "Landroid/content/BroadcastReceiver;";
    private static final String RUNNABLE = "Ljava/lang/Runnable;";
    private static final String APP_INFO = "Landroid/content/pm/ApplicationInfo;";
    private static final String CALLBACK = "Landroid/hardware/camera2/CameraManager$TorchCallback;";
    private static final String CAMERA = "Landroid/hardware/camera2/CameraManager;";
    private static final String MODE = CAMERA + "->setTorchMode(Ljava/lang/String;Z)V";
    private static final String STRENGTH = CAMERA + "->turnOnTorchWithStrengthLevel(Ljava/lang/String;I)V";
    private static final String GLOBAL = "Landroid/provider/Settings$Global;->";
    private static final String GET = GLOBAL + "getFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)F";
    private static final String GET_NO_DEFAULT = GLOBAL + "getFloat(Landroid/content/ContentResolver;Ljava/lang/String;)F";
    private static final String MAX_KEY = "Landroid/hardware/camera2/CameraCharacteristics;->FLASH_INFO_STRENGTH_MAXIMUM_LEVEL:Landroid/hardware/camera2/CameraCharacteristics$Key;";
    private static final String CREATE_APP_CONTEXT = CONTEXT
            + "->createApplicationContext(Landroid/content/pm/ApplicationInfo;I)Landroid/content/Context;";
    private static final String CAMERA_ID_LIST = CAMERA + "->getCameraIdList()[Ljava/lang/String;";

    record Entry(DexMethod method, List<DexMethod> callers) {}
    record Range(DexMethod init, DexField maximum, DexMethod lookup, DexField manager) {}
    record Panel(Entry receiver, Range range, String callback) {}
    record Host(DexMethod tile, String callback, Entry factory) {}

    private final TorchDex dex;
    private final Consumer<String> report;

    FlashlightTargets(TorchDex dex, Consumer<String> report) {
        this.dex = dex;
        this.report = report;
    }

    @Override
    public void close() {
        dex.close();
    }

    private <T> T unique(String role, List<T> candidates) {
        if (candidates.size() == 1) return candidates.get(0);
        report.accept(role + ": " + candidates.size() + " matches; skipping");
        return null;
    }

    private Entry entry(TorchDex.MethodInfo method, Predicate<TorchDex.ClassInfo> scope) {
        return new Entry(method.method, dex.callers(method.method, scope));
    }

    boolean hasPanelCommands() {
        return dex.containsString(EXTRA_STRENGTH) && dex.containsString(CAMERA_ID);
    }

    Panel panel() {
        List<TorchDex.MethodInfo> operations = dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(ClassMatcher.create().superClass(typeName(BROADCAST_RECEIVER)))
                        .returnType("void", StringMatchType.Equals, false)
                        .paramTypes(typeName(CONTEXT), typeName(INTENT))
                        .usingEqStrings(CAMERA_ID, EXTRA_STRENGTH, USE_STRENGTH_API)
                        .addInvoke(INTENT + "->getIntExtra(Ljava/lang/String;I)I"),
                (c, m) -> BROADCAST_RECEIVER.equals(c.superClass)
                        && signature(m, "V", CONTEXT, INTENT)
                        && literal(m, CAMERA_ID) && literal(m, EXTRA_STRENGTH)
                        && literal(m, USE_STRENGTH_API)
                        && calls(m, INTENT + "->getIntExtra(Ljava/lang/String;I)I")
                        && switchesCamera(c, m));
        List<Entry> commands = new ArrayList<>();
        for (TorchDex.MethodInfo operation : operations) {
            Entry command = entry(operation, c -> operation.owner.equals(c.descriptor));
            if (onReceive(operation.method) || command.callers().stream().anyMatch(FlashlightTargets::onReceive)) {
                commands.add(command);
            }
        }
        Entry receiver = unique("flashlight command", commands);
        TorchDex.MethodInfo read = unique("saved flashlight brightness reader", dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(ClassMatcher.create().addFieldForType(typeName(CONTEXT)))
                        .returnType("float", StringMatchType.Equals, false)
                        .paramTypes()
                        .usingEqStrings(SAVED_STRENGTH),
                (c, m) -> holds(c, CONTEXT) && signature(m, "F") && readsSavedStrength(m)));
        String manager = read == null ? null : read.owner;
        TorchDex.MethodInfo callback = unique("panel torch callback", dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(ClassMatcher.create().superClass(typeName(CALLBACK)))
                        .name("onTorchModeUnavailable", StringMatchType.Equals, false)
                        .returnType("void", StringMatchType.Equals, false)
                        .paramTypes(typeName(STRING)),
                (c, m) -> CALLBACK.equals(c.superClass)
                        && m.name.equals("onTorchModeUnavailable") && signature(m, "V", STRING)
                        && (m.invokesOwner(manager)
                                || literal(m, "Not rear camera torch, ignore this callback, "))));
        return new Panel(receiver, read == null ? null : range(read),
                callback == null ? null : callback.owner);
    }

    private static boolean onReceive(DexMethod method) {
        return method.getName().equals("onReceive")
                && method.toString().endsWith("->onReceive(" + CONTEXT + INTENT + ")V");
    }

    private static boolean signature(TorchDex.MethodInfo method, String result, String... params) {
        return method.signature(result, params);
    }

    private static boolean literal(TorchDex.MethodInfo method, String text) {
        return method.hasString(text);
    }

    private static boolean calls(TorchDex.MethodInfo method, String descriptor) {
        return method.invokes(descriptor);
    }

    private static boolean reads(TorchDex.MethodInfo method, String descriptor) {
        return method.readsField(descriptor);
    }

    private static boolean readsSavedStrength(TorchDex.MethodInfo method) {
        return literal(method, SAVED_STRENGTH) && (callsWith(method, GET, SAVED_STRENGTH, null)
                || callsWith(method, GET_NO_DEFAULT, SAVED_STRENGTH));
    }

    private static boolean switchesCamera(TorchDex.ClassInfo receiver, TorchDex.MethodInfo operation) {
        if (calls(operation, MODE) && calls(operation, STRENGTH)) return true;
        // Compilers can extract the Camera2 calls into helpers. Follow only statically resolved
        // calls in this receiver; a virtual override or a neighbouring method is not evidence.
        var helpers = new HashMap<String, TorchDex.MethodInfo>();
        for (TorchDex.MethodInfo method : receiver.directMethods()) {
            if (!method.name.startsWith("<") && !method.descriptor.equals(operation.descriptor)) {
                helpers.put(method.descriptor, method);
            }
        }
        var pending = new ArrayDeque<TorchDex.MethodInfo>();
        pending.add(operation);
        boolean binary = false, strength = false;
        while (!pending.isEmpty()) {
            for (String call : pending.removeFirst().invokes) {
                if (CAMERA.equals(ownerOfMethod(call))) {
                    binary |= MODE.equals(call);
                    strength |= STRENGTH.equals(call);
                    if (binary && strength) return true;
                } else {
                    TorchDex.MethodInfo helper = helpers.remove(call);
                    if (helper != null) pending.addLast(helper);
                }
            }
        }
        return false;
    }

    private Range range(TorchDex.MethodInfo read) {
        String manager = read.owner;
        Predicate<TorchDex.ClassInfo> own = c -> manager.equals(c.descriptor);
        DexField max = unique("maximum used to normalize saved brightness", instanceFieldsOfType(
                read.instanceReads(), manager, "I"));
        if (max == null) return null;
        String maxDescriptor = max.toString();
        TorchDex.MethodInfo init = unique("brightness manager constructor", dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(typeName(manager), StringMatchType.Equals, false)
                        .name("<init>", StringMatchType.Equals, false)
                        .addUsingField(maxDescriptor, UsingType.Write),
                (c, m) -> own.test(c) && m.name.equals("<init>") && m.paramTypes.contains(CONTEXT)
                        && m.writesInstanceField(maxDescriptor)));
        if (init == null) return null;
        List<TorchDex.MethodInfo> setters = dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(typeName(manager), StringMatchType.Equals, false)
                        .returnType("void", StringMatchType.Equals, false)
                        .addUsingField(maxDescriptor, UsingType.Write),
                (c, m) -> own.test(c) && m.returnType.equals("V")
                        && !m.name.startsWith("<") && m.paramTypes.contains("I")
                        && m.writesInstanceField(maxDescriptor));
        Set<String> setterDescriptors = new LinkedHashSet<>();
        for (TorchDex.MethodInfo setter : setters) setterDescriptors.add(setter.descriptor);
        TorchDex.MethodInfo lookup = unique("camera maximum lookup", dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(ClassMatcher.create().addFieldForType(typeName(manager)))
                        .returnType(typeName(OBJECT), StringMatchType.Equals, false)
                        .paramTypes(typeName(OBJECT))
                        .addInvoke(CAMERA_ID_LIST)
                        .addUsingField(MAX_KEY, UsingType.Read),
                (c, m) -> holds(c, manager) && signature(m, OBJECT, OBJECT)
                        && !m.isStatic()
                        && calls(m, CAMERA_ID_LIST)
                        && reads(m, MAX_KEY)
                        && (m.writesInstanceField(maxDescriptor) || m.invokesAny(setterDescriptors))));
        if (lookup == null) return null;
        DexField capture = unique("captured brightness manager",
                instanceFieldsOfType(lookup.instanceReads(), lookup.owner, manager));
        return capture == null ? null : new Range(init.method, max, lookup.method, capture);
    }

    private static List<DexField> instanceFieldsOfType(List<TorchDex.FieldUse> uses,
                                                       String owner, String type) {
        Set<String> seen = new LinkedHashSet<>();
        List<DexField> fields = new ArrayList<>();
        for (TorchDex.FieldUse use : uses) {
            if (owner.equals(use.owner) && type.equals(use.type) && seen.add(use.descriptor)) {
                fields.add(new DexField(use.descriptor));
            }
        }
        return fields;
    }

    Host host() {
        TorchDex.MethodInfo tile = unique("Control Center flashlight toggle", dex.findMethods(
                () -> MethodMatcher.create()
                        .returnType("void", StringMatchType.Equals, false)
                        .paramTypes()
                        .usingEqStrings(SAVED_STRENGTH)
                        .addInvoke(MODE)
                        .addInvoke(STRENGTH),
                (c, m) -> (c.hasInterface(RUNNABLE) || holds(c, CAMERA))
                        && signature(m, "V") && readsSavedStrength(m)
                        && calls(m, MODE) && calls(m, STRENGTH)));
        TorchDex.MethodInfo factory = unique("plug-in context factory", dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(ClassMatcher.create().addFieldForType(typeName(APP_INFO)))
                        .paramTypes()
                        .addInvoke(CREATE_APP_CONTEXT),
                (c, m) -> holds(c, APP_INFO) && m.paramTypes.isEmpty()
                        && m.returnType.startsWith("L")
                        && calls(m, CREATE_APP_CONTEXT)
                        && m.invokesReturning("Ljava/lang/ClassLoader;")));
        Entry factoryEntry = factory == null ? null : entry(factory, c -> holds(c, factory.owner));
        TorchDex.MethodInfo callback = unique("SystemUI torch callback", dex.findMethods(
                () -> MethodMatcher.create()
                        .declaredClass(ClassMatcher.create().superClass(typeName(CALLBACK)))
                        .name("onTorchModeChanged", StringMatchType.Equals, false)
                        .returnType("void", StringMatchType.Equals, false)
                        .paramTypes(typeName(STRING), "boolean")
                        .usingEqStrings("flashlight_enabled", "flashlight_available"),
                (c, m) -> CALLBACK.equals(c.superClass)
                        && m.name.equals("onTorchModeChanged") && signature(m, "V", STRING, "Z")
                        && literal(m, "flashlight_enabled") && literal(m, "flashlight_available")));
        return new Host(tile == null ? null : tile.method, callback == null ? null : callback.owner,
                factoryEntry);
    }

    List<DexMethod> binaryCameraCallers() {
        return dex.findMethods(
                () -> MethodMatcher.create()
                        .returnType("void", StringMatchType.Equals, false)
                        .addInvoke(MODE),
                (c, m) -> (holds(c, CAMERA) || c.hasInterface(RUNNABLE))
                        && m.returnType.equals("V") && !m.name.startsWith("<")
                        && calls(m, MODE)).stream().map(method -> method.method)
                .collect(Collectors.toList());
    }
}
