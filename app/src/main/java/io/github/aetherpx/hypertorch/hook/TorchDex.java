package io.github.aetherpx.hypertorch.hook;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.FieldData;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.UsingFieldData;
import org.luckypray.dexkit.wrap.DexField;
import org.luckypray.dexkit.wrap.DexMethod;

import java.io.Closeable;
import java.io.IOException;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * Only the base/split APKs of the selected package; never enumerate or initialize live host classes.
 *
 * <p>DexKit owns the native DEX handles. All data exposed by this class is copied into detached
 * snapshots ({@link DexMethod}/{@link DexField}) while the bridge is open, so callers may close this
 * object as soon as target discovery finishes. Use try-with-resources around {@link FlashlightTargets}.
 */
final class TorchDex implements Closeable {
    private static final int ACC_PRIVATE = 0x2;
    private static final int ACC_STATIC = 0x8;
    private static final int ACC_CONSTRUCTOR = 0x10000;
    private static final String LIBRARY_PATH_PROPERTY = "dexkit.library.path";

    private static boolean nativeLoaded;

    static synchronized void ensureNative() {
        if (nativeLoaded) return;
        String path = System.getProperty(LIBRARY_PATH_PROPERTY);
        if (path != null && !path.isEmpty()) {
            System.load(path);
        } else {
            System.loadLibrary("dexkit");
        }
        nativeLoaded = true;
    }

    private final List<DexKitBridge> bridges = new ArrayList<>();
    private final Map<DexKitBridge, Map<String, ClassInfo>> classes = new IdentityHashMap<>();
    private boolean closed;

    TorchDex(List<String> paths) throws IOException {
        ensureNative();
        try {
            for (String path : new LinkedHashSet<>(paths)) {
                try {
                    DexKitBridge bridge = DexKitBridge.create(path);
                    if (!bridge.isValid()) {
                        throw new IOException("Cannot read DEX from " + path);
                    }
                    bridges.add(bridge);
                } catch (IllegalStateException error) {
                    throw new IOException("Cannot read DEX from " + path, error);
                }
            }
        } catch (IOException | RuntimeException | LinkageError error) {
            close();
            throw error;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        classes.clear();
        for (DexKitBridge bridge : bridges) {
            try {
                bridge.close();
            } catch (RuntimeException ignored) {
                // Release the remaining bridges as well.
            }
        }
        bridges.clear();
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("TorchDex is closed");
    }

    /**
     * Mirrors the old DEX-wide string prefilter closely enough for the panel capability probe:
     * DexKit can query strings referenced by method code (const-string), not arbitrary pool entries.
     */
    boolean containsString(String text) {
        checkOpen();
        for (DexKitBridge bridge : bridges) {
            FindMethod query = FindMethod.create().matcher(MethodMatcher.create()
                    .usingEqStrings(text));
            if (!bridge.findMethod(query).isEmpty()) return true;
        }
        return false;
    }

    /**
     * Runs a DexKit native method query on every APK and verifies the result with a Java predicate.
     * Both predicate arguments are fully detached snapshots; the returned methods remain valid after
     * {@link #close()}.
     */
    List<MethodInfo> findMethods(Supplier<MethodMatcher> matcher, BiPredicate<ClassInfo, MethodInfo> filter) {
        checkOpen();
        List<MethodInfo> matches = new ArrayList<>();
        for (DexKitBridge bridge : bridges) {
            Map<String, ClassInfo> cache = classes.computeIfAbsent(bridge, ignored -> new HashMap<>());
            FindMethod query = FindMethod.create().matcher(matcher.get());
            for (MethodData data : bridge.findMethod(query)) {
                ClassData declared = data.getDeclaredClass();
                if (declared == null) continue;
                ClassInfo owner = classInfo(cache, declared);
                MethodInfo method = snapshot(data);
                if (filter.test(owner, method)) matches.add(method);
            }
        }
        return matches;
    }

    private ClassInfo classInfo(Map<String, ClassInfo> cache, ClassData data) {
        String descriptor = data.getDescriptor();
        ClassInfo cached = cache.get(descriptor);
        if (cached != null) return cached;
        ClassInfo snapshot = snapshot(data);
        cache.put(descriptor, snapshot);
        return snapshot;
    }

    private ClassInfo snapshot(ClassData data) {
        ClassData superType = data.getSuperClass();
        String superClass = superType == null ? null : superType.getDescriptor();
        List<String> interfaces = new ArrayList<>();
        for (ClassData iface : data.getInterfaces()) interfaces.add(iface.getDescriptor());
        List<FieldInfo> fields = new ArrayList<>();
        for (FieldData field : data.getFields()) {
            fields.add(new FieldInfo(field.getDescriptor(), field.getAccessFlags()));
        }
        List<MethodInfo> methods = new ArrayList<>();
        for (MethodData method : data.getMethods()) methods.add(snapshot(method));
        return new ClassInfo(data.getDescriptor(), superClass, interfaces, fields, methods);
    }

    private MethodInfo snapshot(MethodData data) {
        String descriptor = data.getDescriptor();
        List<String> strings = new ArrayList<>(data.getUsingStrings());
        List<String> invokes = new ArrayList<>();
        for (MethodData invoke : data.getInvokes()) invokes.add(invoke.getDescriptor());
        List<FieldUse> reads = new ArrayList<>();
        List<FieldUse> writes = new ArrayList<>();
        for (UsingFieldData use : data.getUsingFields()) {
            FieldData field = use.getField();
            FieldUse ref = new FieldUse(field.getDescriptor(), (field.getAccessFlags() & ACC_STATIC) != 0);
            if (use.getUsingType().isRead()) reads.add(ref);
            if (use.getUsingType().isWrite()) writes.add(ref);
        }
        return new MethodInfo(new DexMethod(descriptor), data.getAccessFlags(), strings, invokes, reads, writes);
    }

    static boolean holds(ClassInfo type, String fieldType) {
        return type.hasInstanceField(fieldType);
    }

    /** Include real forwarding methods (e.g. listener -> synthetic bridge -> click), not nearby overloads. */
    List<DexMethod> callers(DexMethod target, java.util.function.Predicate<ClassInfo> scope) {
        Set<DexMethod> found = new LinkedHashSet<>();
        List<DexMethod> frontier = List.of(target);
        while (!frontier.isEmpty()) {
            List<DexMethod> next = new ArrayList<>();
            for (DexMethod callee : frontier) {
                String descriptor = callee.toString();
                List<MethodInfo> callers = findMethods(() -> MethodMatcher.create().addInvoke(descriptor),
                        (type, method) -> scope.test(type) && !method.name.startsWith("<")
                                && method.invokes(descriptor));
                for (MethodInfo caller : callers) {
                    DexMethod method = caller.method;
                    if (!target.equals(method) && found.add(method)) next.add(method);
                }
            }
            frontier = next;
        }
        return new ArrayList<>(found);
    }

    static String typeName(String descriptor) {
        if (descriptor.charAt(0) == '[') return typeName(descriptor.substring(1)) + "[]";
        if (descriptor.length() == 1) {
            return switch (descriptor.charAt(0)) {
                case 'V' -> "void";
                case 'Z' -> "boolean";
                case 'B' -> "byte";
                case 'C' -> "char";
                case 'S' -> "short";
                case 'I' -> "int";
                case 'J' -> "long";
                case 'F' -> "float";
                case 'D' -> "double";
                default -> throw new IllegalArgumentException("Unknown descriptor " + descriptor);
            };
        }
        if (descriptor.charAt(0) != 'L' || descriptor.charAt(descriptor.length() - 1) != ';') {
            throw new IllegalArgumentException("Unknown descriptor " + descriptor);
        }
        return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
    }

    static String ownerOfMethod(String methodDescriptor) {
        int arrow = methodDescriptor.indexOf("->");
        return arrow < 0 ? "" : methodDescriptor.substring(0, arrow);
    }

    static final class FieldUse {
        final String descriptor;
        final boolean isStatic;
        final String owner;
        final String type;

        FieldUse(String descriptor, boolean isStatic) {
            this.descriptor = descriptor;
            this.isStatic = isStatic;
            int arrow = descriptor.indexOf("->");
            int colon = descriptor.indexOf(':', arrow + 2);
            this.owner = descriptor.substring(0, arrow);
            this.type = descriptor.substring(colon + 1);
        }
    }

    static final class FieldInfo {
        final String descriptor;
        final String type;
        final boolean isStatic;

        FieldInfo(String descriptor, int accessFlags) {
            this.descriptor = descriptor;
            int colon = descriptor.indexOf(':');
            this.type = descriptor.substring(colon + 1);
            this.isStatic = (accessFlags & ACC_STATIC) != 0;
        }
    }

    static final class ClassInfo {
        final String descriptor;
        final String superClass;
        final Set<String> interfaces;
        final List<FieldInfo> fields;
        final List<MethodInfo> methods;

        ClassInfo(String descriptor, String superClass, List<String> interfaces,
                  List<FieldInfo> fields, List<MethodInfo> methods) {
            this.descriptor = descriptor;
            this.superClass = superClass;
            this.interfaces = Collections.unmodifiableSet(new LinkedHashSet<>(interfaces));
            this.fields = List.copyOf(fields);
            this.methods = List.copyOf(methods);
        }

        boolean hasInterface(String interfaceDescriptor) {
            return interfaces.contains(interfaceDescriptor);
        }

        /** The DEX instance-field check used by the original locator (static fields do not count). */
        boolean hasInstanceField(String fieldType) {
            for (FieldInfo field : fields) {
                if (!field.isStatic && field.type.equals(fieldType)) return true;
            }
            return false;
        }

        List<MethodInfo> directMethods() {
            List<MethodInfo> direct = new ArrayList<>();
            for (MethodInfo method : methods) {
                if ((method.accessFlags & (ACC_PRIVATE | ACC_STATIC | ACC_CONSTRUCTOR)) != 0) {
                    direct.add(method);
                }
            }
            return direct;
        }
    }

    static final class MethodInfo {
        final DexMethod method;
        final String descriptor;
        final String owner;
        final String name;
        final String returnType;
        final List<String> paramTypes;
        final int accessFlags;
        final List<String> strings;
        final List<String> invokes;
        final List<FieldUse> reads;
        final List<FieldUse> writes;

        MethodInfo(DexMethod method, int accessFlags, List<String> strings, List<String> invokes,
                   List<FieldUse> reads, List<FieldUse> writes) {
            this.method = method;
            this.descriptor = method.toString();
            this.owner = ownerOfMethod(descriptor);
            int arrow = descriptor.indexOf("->");
            int open = descriptor.indexOf('(', arrow + 2);
            int close = descriptor.indexOf(')', open + 1);
            this.name = descriptor.substring(arrow + 2, open);
            this.returnType = descriptor.substring(close + 1);
            this.paramTypes = List.copyOf(parseParamTypes(descriptor.substring(open + 1, close)));
            this.accessFlags = accessFlags;
            this.strings = List.copyOf(strings);
            this.invokes = List.copyOf(invokes);
            this.reads = List.copyOf(reads);
            this.writes = List.copyOf(writes);
        }

        private static List<String> parseParamTypes(String params) {
            List<String> types = new ArrayList<>();
            int index = 0;
            while (index < params.length()) {
                int start = index;
                while (params.charAt(index) == '[') index++;
                if (params.charAt(index) == 'L') {
                    index = params.indexOf(';', index) + 1;
                } else {
                    index++;
                }
                types.add(params.substring(start, index));
            }
            return types;
        }

        boolean signature(String result, String... params) {
            return returnType.equals(result) && paramTypes.equals(List.of(params));
        }

        boolean isStatic() {
            return (accessFlags & ACC_STATIC) != 0;
        }

        boolean hasString(String text) {
            return strings.contains(text);
        }

        boolean invokes(String methodDescriptor) {
            return invokes.contains(methodDescriptor);
        }

        boolean invokesAny(Iterable<String> methodDescriptors) {
            for (String descriptor : methodDescriptors) {
                if (invokes.contains(descriptor)) return true;
            }
            return false;
        }

        boolean invokesOwner(String ownerDescriptor) {
            if (ownerDescriptor == null) return false;
            String prefix = ownerDescriptor + "->";
            for (String invoke : invokes) {
                if (invoke.startsWith(prefix)) return true;
            }
            return false;
        }

        boolean invokesReturning(String returnDescriptor) {
            for (String invoke : invokes) {
                int close = invoke.indexOf(')');
                if (close >= 0 && invoke.substring(close + 1).equals(returnDescriptor)) return true;
            }
            return false;
        }

        boolean readsField(String fieldDescriptor) {
            for (FieldUse use : reads) {
                if (use.descriptor.equals(fieldDescriptor)) return true;
            }
            return false;
        }

        boolean writesField(String fieldDescriptor) {
            for (FieldUse use : writes) {
                if (use.descriptor.equals(fieldDescriptor)) return true;
            }
            return false;
        }

        boolean writesInstanceField(String fieldDescriptor) {
            for (FieldUse use : writes) {
                if (!use.isStatic && use.descriptor.equals(fieldDescriptor)) return true;
            }
            return false;
        }

        List<FieldUse> instanceReads() {
            List<FieldUse> result = new ArrayList<>();
            for (FieldUse use : reads) {
                if (!use.isStatic) result.add(use);
            }
            return result;
        }

        List<FieldUse> instanceWrites() {
            List<FieldUse> result = new ArrayList<>();
            for (FieldUse use : writes) {
                if (!use.isStatic) result.add(use);
            }
            return result;
        }
    }

    static Class<?> owner(String descriptor, ClassLoader loader) throws ClassNotFoundException {
        var type = Class.forName(descriptor.substring(1, descriptor.length() - 1).replace('/', '.'), false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException("Different defining loader: " + type.getName());
        return type;
    }

    private static String proto(String methodDescriptor) {
        int open = methodDescriptor.indexOf('(');
        if (open < 0) throw new IllegalArgumentException("Not a method descriptor: " + methodDescriptor);
        return methodDescriptor.substring(open);
    }

    static java.lang.reflect.Method bind(DexMethod ref, ClassLoader loader) throws ReflectiveOperationException {
        String descriptor = ref.toString();
        String ownerDescriptor = ownerOfMethod(descriptor);
        MethodType type = MethodType.fromMethodDescriptorString(proto(descriptor), loader);
        Class<?> owner = owner(ownerDescriptor, loader);
        var method = owner.getDeclaredMethod(ref.getName(), type.parameterArray());
        if (method.getReturnType() == type.returnType()) return method;
        // Reflection may have picked a covariant implementation instead of the DEX bridge.
        for (var other : owner.getDeclaredMethods()) {
            if (other.getName().equals(ref.getName()) && other.getReturnType() == type.returnType()
                    && Arrays.equals(other.getParameterTypes(), type.parameterArray())) return other;
        }
        throw new NoSuchMethodException(descriptor);
    }

    static Constructor<?> constructor(DexMethod ref, ClassLoader loader) throws ReflectiveOperationException {
        String descriptor = ref.toString();
        Class<?> owner = owner(ownerOfMethod(descriptor), loader);
        return owner.getDeclaredConstructor(MethodType.fromMethodDescriptorString(proto(descriptor), loader).parameterArray());
    }

    static Field field(DexField ref, ClassLoader loader) throws ReflectiveOperationException {
        String descriptor = ref.toString();
        String ownerDescriptor = ownerOfMethod(descriptor);
        String fieldDescriptor = descriptor.substring(descriptor.indexOf(':') + 1);
        Class<?> type = MethodType.fromMethodDescriptorString("()" + fieldDescriptor, loader).returnType();
        // DEX allows several differently typed fields named "a" in the same class.
        for (Field field : owner(ownerDescriptor, loader).getDeclaredFields()) {
            if (field.getName().equals(ref.getName()) && field.getType() == type) {
                field.setAccessible(true);
                return field;
            }
        }
        throw new NoSuchFieldException(descriptor);
    }
}
