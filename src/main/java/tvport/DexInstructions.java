package tvport;

import java.io.IOException;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class DexInstructions {
    record Result(List<List<Object>> code, List<Map<String, Object>> handlers) {}
    private static final int MAX_PAYLOAD_ITEMS = 8192;
    private record Instruction(int pc, int width, List<Object> ir) {}
    private record Target(long pc) {}
    private record Switch(int pc, int offset, int kind) {}
    private record ArrayData(int pc, int offset) {}

    private final NativeCompiler compiler;
    private final DexFile dex;
    private final DexFile.Method method;
    private final short[] words;
    private final List<Instruction> instructions = new ArrayList<>();
    private final Map<Integer, Integer> indices = new HashMap<>();
    private final Map<Integer, Integer> payloads = new HashMap<>();

    static Result decode(NativeCompiler compiler, DexFile dex, DexFile.Method method)
            throws IOException {
        return new DexInstructions(compiler, dex, method).decode();
    }

    private DexInstructions(NativeCompiler compiler, DexFile dex, DexFile.Method method) {
        this.compiler = compiler;
        this.dex = dex;
        this.method = method;
        this.words = method.code();
    }

    private Result decode() throws IOException {
        for (int pc = 0; pc < words.length;) {
            int word = u16(pc);
            int opcode = word & 255;
            if (opcode == 0 && word != 0) {
                int width = payloadWidth(pc);
                payloads.put(pc, word);
                pc += width;
                continue;
            }
            int width = width(opcode);
            bounds(pc, width);
            List<Object> ir = instruction(pc, opcode, word);
            indices.put(pc, instructions.size());
            instructions.add(new Instruction(pc, width, ir));
            pc += width;
        }
        check(!instructions.isEmpty() && instructions.get(0).pc == 0, "Missing first instruction");
        List<List<Object>> result = new ArrayList<>(instructions.size());
        for (Instruction instruction : instructions) {
            List<Object> row = new ArrayList<>(instruction.ir.size());
            for (Object operand : instruction.ir) {
                if (operand instanceof Target target) row.add(index(target.pc));
                else if (operand instanceof Switch table) row.add(switchTargets(table));
                else if (operand instanceof ArrayData data) row.add(arrayData(data.pc, data.offset));
                else row.add(operand);
            }
            result.add(row);
        }
        validateFlow(result);
        List<Map<String, Object>> handlers = new ArrayList<>();
        for (DexFile.TryHandler handler : dex.exceptionHandlers(method)) {
            // Every method reference is checked before packaging, including platform calls.
            // These compatibility guards cannot catch a missing method in the portable runtime.
            check("Ljava/lang/NoSuchMethodError;".equals(handler.type()), "Unsupported exception handler type");
            int end = handler.end() == words.length ? result.size() : index(handler.end());
            handlers.add(Map.of("start", index(handler.start()), "end", end,
                    "target", index(handler.target()), "type", handler.type()));
        }
        return new Result(result, handlers);
    }

    private void validateFlow(List<List<Object>> result) {
        var visited = new HashSet<Integer>();
        var pending = new ArrayDeque<Integer>();
        pending.add(0);
        while (!pending.isEmpty()) {
            int index = pending.remove();
            if (!visited.add(index)) continue;
            List<Object> row = result.get(index);
            int opcode = (Integer) row.getFirst();
            if (opcode >= 110 && opcode <= 114) {
                compiler.reachableInvocation(method, (String) row.get(1), opcode);
            }
            if (opcode == 14 || opcode == 15) continue;
            if (opcode == 40) {
                pending.add((Integer) row.get(1));
                continue;
            }
            if (opcode >= 50 && opcode <= 61) pending.add((Integer) row.getLast());
            if (opcode == 43 && row.getLast() instanceof Map<?, ?> cases) {
                for (Object target : cases.values()) pending.add((Integer) target);
            }
            Instruction instruction = instructions.get(index);
            Integer next = indices.get(instruction.pc + instruction.width);
            check(next != null, "Instruction falls through into a payload or beyond its method");
            pending.add(next);
        }
    }

    private int width(int opcode) {
        return switch (opcode) {
            case 0, 1, 4, 7, 10, 11, 12, 14, 15, 16, 17, 18, 33, 40,
                    123, 124, 127, 130, 135, 141, 142, 143 -> 1;
            case 2, 5, 8, 19, 21, 26, 31, 32, 34, 35, 41, 45, 46 -> 2;
            case 3, 6, 9, 20, 27, 36, 37, 38, 42, 43, 44 -> 3;
            default -> {
                if ((opcode >= 50 && opcode <= 61) || (opcode >= 68 && opcode <= 109)
                        || (opcode >= 144 && opcode <= 175) || (opcode >= 208 && opcode <= 226)) yield 2;
                if ((opcode >= 110 && opcode <= 114) || (opcode >= 116 && opcode <= 120)) yield 3;
                if (opcode >= 176 && opcode <= 207) yield 1;
                throw unsupportedOpcode(opcode);
            }
        };
    }

    private List<Object> instruction(int pc, int opcode, int word) throws IOException {
        int a = (word >>> 8) & 15;
        int b = word >>> 12;
        int aa = word >>> 8;
        switch (opcode) {
            case 0:
                return row(0);
            case 1, 7:
                return row(1, reg(a), reg(b));
            case 2, 8:
                return row(1, reg(aa), reg(u16(pc + 1)));
            case 3, 9:
                return row(1, reg(u16(pc + 1)), reg(u16(pc + 2)));
            case 10, 12:
                return row(10, reg(aa));
            case 14:
                check(method.proto().endsWith(")V"), "Invalid return-void");
                return row(14);
            case 15, 17:
                check(!method.proto().endsWith(")V"), "Invalid value return");
                return row(15, reg(aa));
            case 18:
                return row(18, reg(a), (b << 28) >> 28);
            case 19:
                return row(18, reg(aa), (int) words[pc + 1]);
            case 20:
                return row(18, reg(aa), signed32(pc + 1));
            case 21:
                return row(18, reg(aa), u16(pc + 1) << 16);
            case 26:
                return row(26, reg(aa), compiler.constantString(dex, u16(pc + 1)));
            case 27:
                return row(26, reg(aa), compiler.constantString(dex, signed32(pc + 1)));
            case 31:
                return row(31, reg(aa), testedType(u16(pc + 1)));
            case 32:
                return row(32, reg(a), reg(b), testedType(u16(pc + 1)));
            case 33:
                return row(33, reg(a), reg(b));
            case 34: {
                String type = objectType(u16(pc + 1));
                compiler.instantiate(type);
                return row(34, reg(aa), type);
            }
            case 35:
                return row(35, reg(a), reg(b), arrayType(u16(pc + 1)));
            case 36, 37:
                return row(36, arrayType(u16(pc + 1)), registers(pc, opcode == 37));
            case 38:
                return row(38, reg(aa), new ArrayData(pc, signed32(pc + 1)));
            case 40:
                return row(40, target(pc, (byte) aa));
            case 41:
                return row(40, target(pc, words[pc + 1]));
            case 42:
                return row(40, target(pc, signed32(pc + 1)));
            case 43, 44:
                return row(43, reg(aa), new Switch(pc, signed32(pc + 1), opcode == 43 ? 0x0100 : 0x0200));
            case 45, 46:
                return row(opcode, reg(aa), reg(u16(pc + 1) & 255), reg(u16(pc + 1) >>> 8));
            default:
                break;
        }
        if (opcode >= 50 && opcode <= 55) {
            return row(opcode, reg(a), reg(b), target(pc, words[pc + 1]));
        }
        if (opcode >= 56 && opcode <= 61) {
            return row(opcode, reg(aa), target(pc, words[pc + 1]));
        }
        if (opcode >= 68 && opcode <= 81) {
            check(opcode != 69 && opcode != 76, "Wide array operation");
            return row(opcode, reg(aa), reg(u16(pc + 1) & 255), reg(u16(pc + 1) >>> 8));
        }
        if (opcode >= 82 && opcode <= 109) {
            check(opcode != 83 && opcode != 90 && opcode != 97 && opcode != 104, "Wide field operation");
            boolean isStatic = opcode >= 96;
            String field = compiler.field(dex.field(u16(pc + 1)), isStatic);
            return isStatic ? row(opcode, reg(aa), field) : row(opcode, reg(a), reg(b), field);
        }
        if ((opcode >= 110 && opcode <= 114) || (opcode >= 116 && opcode <= 120)) {
            boolean range = opcode >= 116;
            int normalized = range ? opcode - 6 : opcode;
            List<Integer> arguments = registers(pc, range);
            String key = compiler.invoke(method, normalized, dex.reference(u16(pc + 1)), arguments);
            return row(normalized, key, arguments);
        }
        if (opcode == 123 || opcode == 124 || opcode == 127 || opcode == 130 || opcode == 135
                || (opcode >= 141 && opcode <= 143)) {
            return row(opcode, reg(a), reg(b));
        }
        if (opcode >= 144 && opcode <= 175) {
            check(binarySupported(opcode), "Wide binary operation");
            return row(opcode, reg(aa), reg(u16(pc + 1) & 255), reg(u16(pc + 1) >>> 8));
        }
        if (opcode >= 176 && opcode <= 207) {
            int normalized = opcode - 32;
            check(binarySupported(normalized), "Wide binary operation");
            return row(normalized, reg(a), reg(a), reg(b));
        }
        if (opcode >= 208 && opcode <= 215) {
            return row(opcode + 8, reg(a), reg(b), (int) words[pc + 1]);
        }
        if (opcode >= 216 && opcode <= 226) {
            int operands = u16(pc + 1);
            return row(opcode, reg(aa), reg(operands & 255), (int) (byte) (operands >>> 8));
        }
        throw unsupportedOpcode(opcode);
    }

    private static boolean binarySupported(int opcode) {
        return (opcode >= 144 && opcode <= 154) || (opcode >= 166 && opcode <= 170);
    }

    private List<Integer> registers(int pc, boolean range) {
        int word = u16(pc);
        int args = u16(pc + 2);
        int count = range ? word >>> 8 : word >>> 12;
        check(range || count <= 5, "Invalid invoke register list");
        List<Integer> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int register = range ? args + i : (i == 4 ? (word >>> 8) & 15 : (args >>> (i * 4)) & 15);
            result.add(reg(register));
        }
        return result;
    }

    private String objectType(int index) throws IOException {
        String type = dex.type(index);
        NativeCompiler.checkType(type, false);
        check(type.startsWith("L") || type.startsWith("["), "Expected reference type");
        return type;
    }

    private String arrayType(int index) throws IOException {
        String type = objectType(index);
        check(type.startsWith("["), "Expected array type");
        compiler.verifyReferenceType(type, false);
        return type;
    }

    private String testedType(int index) throws IOException {
        String type = objectType(index);
        compiler.verifyReferenceType(type, true);
        return type;
    }

    private int payloadWidth(int pc) {
        int kind = u16(pc);
        check(pc % 2 == 0, "Unaligned instruction payload");
        bounds(pc, 2);
        int count = u16(pc + 1);
        long width;
        if (kind == 0x0100 || kind == 0x0200) {
            check(count <= MAX_PAYLOAD_ITEMS, "Too many switch cases");
            width = kind == 0x0100 ? 4L + count * 2L : 2L + count * 4L;
        } else if (kind == 0x0300) {
            bounds(pc, 4);
            long size = Integer.toUnsignedLong(signed32(pc + 2));
            check(size <= MAX_PAYLOAD_ITEMS && (count == 1 || count == 2 || count == 4),
                    "Unsupported array data size or element width");
            width = 4L + (size * count + 1) / 2;
        } else {
            throw unsupportedOpcode(kind);
        }
        bounds(pc, width);
        return (int) width;
    }

    private Map<String, Integer> switchTargets(Switch table) {
        int pc = payloadAt(table.pc, table.offset, table.kind);
        int count = u16(pc + 1);
        compiler.reservePayloadItems(count);
        Map<String, Integer> result = new LinkedHashMap<>();
        int first = table.kind == 0x0100 ? signed32(pc + 2) : 0;
        int last = 0;
        for (int i = 0; i < count; i++) {
            int key;
            int offset;
            if (table.kind == 0x0100) {
                long caseKey = (long) first + i;
                check(caseKey <= Integer.MAX_VALUE, "Packed switch case overflow");
                key = (int) caseKey;
                offset = signed32(pc + 4 + 2 * i);
            } else {
                key = signed32(pc + 2 + 2 * i);
                check(i == 0 || last < key, "Unsorted sparse switch keys");
                offset = signed32(pc + 2 + 2 * count + 2 * i);
            }
            last = key;
            result.put(Integer.toString(key), index((long) table.pc + offset));
        }
        return result;
    }

    private List<Integer> arrayData(int source, int relative) {
        int pc = payloadAt(source, relative, 0x0300);
        int width = u16(pc + 1);
        int count = signed32(pc + 2);
        compiler.reservePayloadItems(count);
        List<Integer> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (width == 1) {
                int unit = u16(pc + 4 + i / 2);
                result.add((unit >>> ((i % 2) * 8)) & 255);
            } else if (width == 2) {
                result.add(u16(pc + 4 + i));
            } else {
                result.add(signed32(pc + 4 + 2 * i));
            }
        }
        return result;
    }

    private int payloadAt(int source, int relative, int kind) {
        long offset = (long) source + relative;
        check(offset >= 0 && offset < words.length, "Payload target out of bounds");
        int pc = (int) offset;
        check(Integer.valueOf(kind).equals(payloads.get(pc)), "Invalid payload target");
        payloadWidth(pc);
        return pc;
    }

    private int index(long pc) {
        check(pc >= 0 && pc < words.length, "Branch target out of bounds");
        Integer index = indices.get((int) pc);
        check(index != null, "Branch target is not an instruction boundary");
        return index;
    }

    private Target target(int pc, int relative) {
        return new Target((long) pc + relative);
    }

    private int reg(int register) {
        check(register >= 0 && register < method.registers(), "Invalid register " + register);
        return register;
    }

    private int u16(int pc) {
        bounds(pc, 1);
        return words[pc] & 65535;
    }

    private int signed32(int pc) {
        return u16(pc) | (u16(pc + 1) << 16);
    }

    private void bounds(int pc, long width) {
        check(pc >= 0 && width > 0 && pc <= words.length && width <= words.length - pc,
                "Invalid or truncated instruction");
    }

    private void check(boolean condition, String detail) {
        NativeCompiler.require(condition, detail + " in " + NativeCompiler.key(method));
    }

    private UnsupportedOperationException unsupportedOpcode(int opcode) {
        return NativeCompiler.unsupported("Unsupported opcode 0x" + Integer.toHexString(opcode)
                + " in " + NativeCompiler.key(method));
    }

    private static List<Object> row(Object... values) {
        return List.of(values);
    }
}
