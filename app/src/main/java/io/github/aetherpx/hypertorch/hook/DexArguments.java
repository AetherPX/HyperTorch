package io.github.aetherpx.hypertorch.hook;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.VariableRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.util.InstructionOffsetMap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Constants that reach an actual invoke argument on every incoming path to that call. */
final class DexArguments {
    private final List<Instruction> code = new ArrayList<>();
    private final InstructionOffsetMap offsets;
    private final List<Map<Integer, Object>> incoming;
    private final ArrayDeque<Integer> pending = new ArrayDeque<>();

    // Compare trailing single-word arguments: Strings or raw 32-bit literals; null ignores a slot.
    static boolean callsWith(Method method, String callee, Object... arguments) {
        if (!TorchDex.calls(method, callee)) return false;
        var flow = new DexArguments(method.getImplementation(), Arrays.asList(arguments));
        for (int i = 0; i < flow.code.size(); i++) {
            var instruction = flow.code.get(i);
            var facts = flow.incoming.get(i);
            if (facts != null && instruction instanceof ReferenceInstruction ref
                    && ref.getReference() instanceof MethodReference target && callee.equals(target.toString())
                    && matches(instruction, facts, arguments)) return true;
        }
        return false;
    }

    private DexArguments(MethodImplementation body, List<Object> wanted) {
        body.getInstructions().forEach(code::add);
        offsets = new InstructionOffsetMap(code);
        incoming = new ArrayList<>(Collections.nCopies(code.size(), null));
        var tries = body.getTryBlocks();
        merge(0, Map.of());
        while (!pending.isEmpty()) {
            int index = pending.removeFirst();
            Instruction instruction = code.get(index);
            Opcode op = instruction.getOpcode();
            int address = offsets.getInstructionCodeOffset(index);
            Map<Integer, Object> before = incoming.get(index);
            if (op.canThrow()) {
                // A failing instruction has not written its destination yet.
                for (var block : tries) {
                    int start = block.getStartCodeAddress();
                    if (address >= start && address - start < block.getCodeUnitCount()) {
                        for (var handler : block.getExceptionHandlers()) {
                            merge(offsets.getInstructionIndexAtCodeOffset(handler.getHandlerCodeAddress()), before);
                        }
                    }
                }
            }
            var after = transfer(instruction, before, wanted);
            if (op.canContinue() && index + 1 < code.size()) merge(index + 1, after);
            if (instruction instanceof OffsetInstruction jump && op != Opcode.FILL_ARRAY_DATA) {
                int target = offsets.getInstructionIndexAtCodeOffset(address + jump.getCodeOffset());
                if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                    for (var arm : ((SwitchPayload) code.get(target)).getSwitchElements()) {
                        merge(offsets.getInstructionIndexAtCodeOffset(address + arm.getOffset()), after);
                    }
                } else {
                    merge(target, after);
                }
            }
        }
    }

    private void merge(int index, Map<Integer, Object> values) {
        var known = incoming.get(index);
        if (known != null) {
            if (values.entrySet().containsAll(known.entrySet())) return;
            var common = new HashMap<>(known);
            common.entrySet().retainAll(values.entrySet());
            values = common;
        }
        incoming.set(index, values);
        pending.addLast(index);
    }

    private static Map<Integer, Object> transfer(Instruction instruction, Map<Integer, Object> before, List<Object> wanted) {
        Opcode op = instruction.getOpcode();
        if (!op.setsRegister()) return before;
        int dest = ((OneRegisterInstruction) instruction).getRegisterA();
        Object value = switch (op) {
            case CONST, CONST_HIGH16, CONST_16, CONST_4 -> ((NarrowLiteralInstruction) instruction).getNarrowLiteral();
            case CONST_STRING, CONST_STRING_JUMBO -> ((StringReference) ((ReferenceInstruction) instruction).getReference()).getString();
            case MOVE, MOVE_FROM16, MOVE_16, MOVE_OBJECT, MOVE_OBJECT_FROM16, MOVE_OBJECT_16 ->
                    before.get(((TwoRegisterInstruction) instruction).getRegisterB());
            case CHECK_CAST -> before.get(dest);
            default -> null;
        };
        if (!wanted.contains(value)) value = null;
        if (Objects.equals(value, before.get(dest)) && !(op.setsWideRegister() && before.containsKey(dest + 1))) return before;
        var after = new HashMap<>(before);
        if (value != null) after.put(dest, value);
        else after.remove(dest);
        if (op.setsWideRegister()) after.remove(dest + 1);
        return after;
    }

    private static boolean matches(Instruction instruction, Map<Integer, Object> facts, Object[] arguments) {
        if (!(instruction instanceof VariableRegisterInstruction invoke)) return false;
        int first = invoke.getRegisterCount() - arguments.length;
        if (first < 0) return false;
        for (int i = 0; i < arguments.length; i++) {
            if (arguments[i] != null && !arguments[i].equals(facts.get(register(invoke, first + i)))) return false;
        }
        return true;
    }

    private static int register(VariableRegisterInstruction invoke, int index) {
        if (invoke instanceof RegisterRangeInstruction range) return range.getStartRegister() + index;
        var args = (FiveRegisterInstruction) invoke;
        return switch (index) {
            case 0 -> args.getRegisterC();
            case 1 -> args.getRegisterD();
            case 2 -> args.getRegisterE();
            case 3 -> args.getRegisterF();
            case 4 -> args.getRegisterG();
            default -> throw new IllegalArgumentException("Invalid invoke argument " + index);
        };
    }
}
