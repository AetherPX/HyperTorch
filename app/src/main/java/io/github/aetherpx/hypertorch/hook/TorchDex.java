package io.github.aetherpx.hypertorch.hook;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.dexbacked.ZipDexContainer;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;

import java.io.File;
import java.io.IOException;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Only the base/split APKs of the selected package; never enumerate or initialize live host classes. */
final class TorchDex {
    private static final Pattern CLASSES = Pattern.compile("classes(?:[2-9]|[1-9][0-9]+)?\\.dex");
    private final List<DexBackedDexFile> dexFiles = new ArrayList<>();

    TorchDex(List<String> paths) throws IOException {
        for (String path : new LinkedHashSet<>(paths)) {
            // dexlib handles both classic multidex and DEX 041 containers. Ignore assets and resources.
            var apk = new ZipDexContainer(new File(path), null, false) {
                @Override protected boolean isDex(ZipFile zip, ZipEntry entry) {
                    return CLASSES.matcher(entry.getName()).matches();
                }
            };
            for (String name : apk.getDexEntryNames()) {
                dexFiles.add(apk.getEntry(name).getDexFile());
            }
        }
    }

    private static boolean containsString(DexBackedDexFile dex, String text) {
        // dexlib's sorted string table is indexed but does not implement RandomAccess. A JDK
        // Collections.binarySearch would decode thousands of strings by walking its iterator.
        List<String> strings = dex.getStringSection();
        int low = 0, high = strings.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int order = strings.get(mid).compareTo(text);
            if (order == 0) return true;
            if (order < 0) low = mid + 1;
            else high = mid - 1;
        }
        return false;
    }

    boolean containsString(String text) {
        return dexFiles.stream().anyMatch(dex -> containsString(dex, text));
    }

    List<Method> find(String dexString, Predicate<ClassDef> owner, Predicate<Method> method) {
        List<Method> matches = new ArrayList<>();
        for (var dex : dexFiles) {
            if (!containsString(dex, dexString)) continue;
            for (var type : dex.getClasses()) {
                if (!owner.test(type)) continue;
                for (var candidate : type.getMethods()) {
                    if (method.test(candidate)) matches.add(candidate);
                }
            }
        }
        return matches;
    }

    static boolean holds(ClassDef type, String fieldType) {
        for (var field : type.getInstanceFields()) {
            if (fieldType.equals(field.getType())) return true;
        }
        return false;
    }

    static boolean signature(MethodReference method, String result, String... params) {
        return method.getReturnType().equals(result) && method.getParameterTypes().equals(List.of(params));
    }

    private static Stream<? extends Instruction> code(Method method) {
        var body = method.getImplementation();
        return body == null ? Stream.empty() : StreamSupport.stream(body.getInstructions().spliterator(), false);
    }

    static <T extends Reference> Stream<T> refs(Method method, Opcode opcode, Class<T> kind) {
        return code(method).filter(i -> i instanceof ReferenceInstruction && (opcode == null || i.getOpcode() == opcode))
                .map(i -> ((ReferenceInstruction) i).getReference()).filter(kind::isInstance).map(kind::cast);
    }

    static boolean literal(Method method, String text) {
        return refs(method, null, StringReference.class).anyMatch(s -> text.equals(s.getString()));
    }

    /** Verify that the 0.5f constant supplies the writer's float argument, rather than just occurring nearby. */
    static boolean passesHalf(Method method, String writer) {
        var body = method.getImplementation();
        if (body == null) return false;
        int constant = -1;
        for (Instruction i : body.getInstructions()) {
            if (constant >= 0 && i instanceof ReferenceInstruction call && writer.equals(call.getReference().toString())) {
                if (i instanceof RegisterRangeInstruction range
                        && range.getStartRegister() + range.getRegisterCount() - 1 == constant) return true;
                // save(float) uses two registers (including this), Settings.Global.putFloat uses three.
                if (i instanceof FiveRegisterInstruction invoke
                        && (invoke.getRegisterCount() == 2 && invoke.getRegisterD() == constant
                            || invoke.getRegisterCount() == 3 && invoke.getRegisterE() == constant)) return true;
            }
            constant = i instanceof NarrowLiteralInstruction value && i instanceof OneRegisterInstruction register
                    && value.getNarrowLiteral() == Float.floatToIntBits(0.5f) ? register.getRegisterA() : -1;
        }
        return false;
    }

    static boolean calls(Method method, String descriptor) {
        return refs(method, null, MethodReference.class).anyMatch(m -> descriptor.equals(m.toString()));
    }

    static boolean calls(Method method, MethodReference callee) {
        return refs(method, null, MethodReference.class).anyMatch(callee::equals);
    }

    /** Include real forwarding methods (e.g. listener -> synthetic bridge -> click), not nearby overloads. */
    List<Method> callers(Method target, Predicate<ClassDef> scope) {
        Set<Method> found = new LinkedHashSet<>();
        List<Method> frontier = List.of(target);
        while (!frontier.isEmpty()) {
            List<Method> next = new ArrayList<>();
            for (Method callee : frontier) {
                for (Method caller : find(callee.getDefiningClass(), scope, m -> !m.getName().startsWith("<") && calls(m, callee))) {
                    if (!target.equals(caller) && found.add(caller)) next.add(caller);
                }
            }
            frontier = next;
        }
        return new ArrayList<>(found);
    }

    static Class<?> owner(String descriptor, ClassLoader loader) throws ClassNotFoundException {
        var type = Class.forName(descriptor.substring(1, descriptor.length() - 1).replace('/', '.'), false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException("Different defining loader: " + type.getName());
        return type;
    }

    private static MethodType proto(MethodReference ref, ClassLoader loader) {
        return MethodType.fromMethodDescriptorString("(" + String.join("", ref.getParameterTypes()) + ")" + ref.getReturnType(), loader);
    }

    static java.lang.reflect.Method bind(MethodReference ref, ClassLoader loader) throws ReflectiveOperationException {
        MethodType type = proto(ref, loader);
        Class<?> owner = owner(ref.getDefiningClass(), loader);
        var method = owner.getDeclaredMethod(ref.getName(), type.parameterArray());
        if (method.getReturnType() == type.returnType()) return method;
        // Reflection may have picked a covariant implementation instead of the DEX bridge.
        for (var other : owner.getDeclaredMethods()) {
            if (other.getName().equals(ref.getName()) && other.getReturnType() == type.returnType()
                    && Arrays.equals(other.getParameterTypes(), type.parameterArray())) return other;
        }
        throw new NoSuchMethodException(ref.toString());
    }

    static Constructor<?> constructor(MethodReference ref, ClassLoader loader) throws ReflectiveOperationException {
        return owner(ref.getDefiningClass(), loader).getDeclaredConstructor(proto(ref, loader).parameterArray());
    }

    static Field field(FieldReference ref, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> type = MethodType.fromMethodDescriptorString("()" + ref.getType(), loader).returnType();
        // DEX allows several differently typed fields named "a" in the same class.
        for (Field field : owner(ref.getDefiningClass(), loader).getDeclaredFields()) {
            if (field.getName().equals(ref.getName()) && field.getType() == type) {
                field.setAccessible(true);
                return field;
            }
        }
        throw new NoSuchFieldException(ref.toString());
    }
}
