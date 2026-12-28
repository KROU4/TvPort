package tvport;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class DexFile {
    record Method(int index, String owner, String name, String proto, int access,
                  int registers, int ins, short[] code) {}
    record Field(String owner, String name, String type) {}
    record DeclaredField(Field field, int access, Object value) {}
    record TryHandler(int start, int end, int target, String type) {}
    private record CatchTarget(int address, String type) {}

    private record Table(int count, int offset, int width) {}
    private record EncodedMethod(int index, int access, int codeOffset) {}
    private static final class ClassInfo {
        final String superclass;
        final int typeIndex;
        final int access;
        final int dataOffset;
        final int interfacesOffset;
        final int valuesOffset;
        List<EncodedMethod> methods;
        List<DeclaredField> declaredFields;

        ClassInfo(String superclass, int typeIndex, int access, int dataOffset, int interfacesOffset, int valuesOffset) {
            this.superclass = superclass;
            this.typeIndex = typeIndex;
            this.access = access;
            this.dataOffset = dataOffset;
            this.interfacesOffset = interfacesOffset;
            this.valuesOffset = valuesOffset;
        }
    }

    private static final int HEADER_SIZE = 112;
    private static final int MAX_DESCRIPTOR_UNITS = 1_000_000;
    private static final int MAX_METADATA_UNITS = 8_000_000;
    private static final long NO_INDEX = 0xffffffffL;
    private final ByteBuffer bytes;
    private final int dataOffset;
    private final int dataEnd;
    private final Table strings;
    private final Table types;
    private final Table protos;
    private final Table fields;
    private final Table methods;
    private final Map<String, ClassInfo> classes = new LinkedHashMap<>();

    static DexFile parse(byte[] data) throws IOException {
        return new DexFile(data);
    }

    private DexFile(byte[] data) throws IOException {
        bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        range(0, HEADER_SIZE, bytes.limit());
        if (data[0] != 'd' || data[1] != 'e' || data[2] != 'x' || data[3] != '\n'
                || data[4] != '0' || data[7] != 0
                || !((data[5] == '3' && data[6] >= '5' && data[6] <= '9')
                     || (data[5] == '4' && data[6] == '0'))) {
            throw invalid("Unsupported DEX magic or version");
        }
        if (uint(32) != bytes.limit() || uint(36) != HEADER_SIZE || uint(40) != 0x12345678L) {
            throw invalid("Invalid header or unsupported byte order");
        }
        int dataSize = integer(uint(104));
        dataOffset = integer(uint(108));
        if (dataSize != 0 && (dataOffset < HEADER_SIZE || dataOffset % 4 != 0)) {
            throw invalid("Invalid data section");
        }
        range(dataOffset, dataSize, bytes.limit());
        dataEnd = dataOffset + dataSize;
        if (dataSize == 0 && dataOffset != 0) throw invalid("Invalid empty data section");

        strings = table(56, 4);
        types = table(64, 4);
        protos = table(72, 12);
        fields = table(80, 8);
        methods = table(88, 8);
        Table definitions = table(96, 32);
        if (types.count > 65536 || protos.count > 65536 || definitions.count > types.count) {
            throw invalid("Too many types, prototypes or class definitions");
        }
        int previousEnd = HEADER_SIZE;
        for (Table table : List.of(strings, types, protos, fields, methods, definitions)) {
            if (table.count == 0) continue;
            if (table.offset < previousEnd) throw invalid("Overlapping or unordered ID tables");
            previousEnd = table.offset + table.count * table.width;
        }
        if (dataSize != 0 && dataOffset < previousEnd) throw invalid("Overlapping data section");

        long classText = 0;
        for (int i = 0; i < definitions.count; i++) {
            int offset = item(definitions, i);
            int typeIndex = integer(uint(offset));
            int access = integer(uint(offset + 4));
            String owner = type(typeIndex);
            long superIndex = uint(offset + 8);
            String superclass = superIndex == NO_INDEX ? null : type(integer(superIndex));
            classText += owner.length() + (superclass == null ? 0 : superclass.length());
            if (classText > 4L * MAX_METADATA_UNITS) {
                throw new UnsupportedOperationException("Too much DEX class descriptor data");
            }
            int classData = integer(uint(offset + 24));
            int interfaces = integer(uint(offset + 12));
            int values = integer(uint(offset + 28));
            if (classData != 0) dataRange(classData, 4);
            if (interfaces != 0) dataRange(interfaces, 4);
            if (values != 0) dataRange(values, 1);
            if (classes.putIfAbsent(owner, new ClassInfo(superclass, typeIndex, access, classData, interfaces, values)) != null) {
                throw invalid("Duplicate class definition");
            }
        }
    }

    Set<String> classes() {
        return Collections.unmodifiableSet(classes.keySet());
    }

    String superclass(String descriptor) {
        ClassInfo info = classes.get(descriptor);
        return info == null ? null : info.superclass;
    }

    boolean isInterface(String descriptor) {
        ClassInfo info = classes.get(descriptor);
        return info != null && (info.access & 0x200) != 0;
    }

    List<String> interfaces(String descriptor) throws IOException {
        ClassInfo info = classes.get(descriptor);
        if (info == null || info.interfacesOffset == 0) return List.of();
        int offset = info.interfacesOffset;
        if (offset % 4 != 0) throw invalid("Unaligned interface list");
        int count = integer(uint(offset));
        if (count > types.count) throw invalid("Invalid interface count");
        dataRange(offset + 4, 2L * count);
        List<String> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) result.add(type(ushort(offset + 4 + 2 * i)));
        return List.copyOf(result);
    }

    Method reference(int index) throws IOException {
        return readMethod(index, null);
    }

    boolean hasExceptionHandlers(Method method) throws IOException {
        ClassInfo info = classes.get(method.owner);
        if (info != null) {
            for (EncodedMethod encoded : classMethods(info)) {
                if (encoded.index == method.index && encoded.codeOffset != 0) {
                    return ushort(encoded.codeOffset + 6) != 0;
                }
            }
        }
        return false;
    }

    List<TryHandler> exceptionHandlers(Method method) throws IOException {
        ClassInfo info = classes.get(method.owner);
        if (info == null) return List.of();
        int offset = 0;
        for (EncodedMethod encoded : classMethods(info)) {
            if (encoded.index == method.index) {
                offset = encoded.codeOffset;
                break;
            }
        }
        if (offset == 0) return List.of();
        int tries = ushort(offset + 6);
        if (tries == 0) return List.of();
        if (tries > 1024) throw new UnsupportedOperationException("Too many exception regions");
        int size = integer(uint(offset + 12));
        long start = (long) offset + 16 + size * 2L + ((size & 1) != 0 ? 2 : 0);
        if (start > Integer.MAX_VALUE) throw invalid("Invalid exception region offset");
        int tryOffset = (int) start;
        dataRange(tryOffset, 8L * tries + 1);
        int handlerOffset = tryOffset + 8 * tries;
        Cursor cursor = new Cursor(handlerOffset);
        int handlerCount = cursor.uleb();
        if (handlerCount > 1024) throw new UnsupportedOperationException("Too many catch handlers");
        Map<Integer, List<CatchTarget>> targets = new HashMap<>();
        for (int i = 0; i < handlerCount; i++) {
            int relative = cursor.position - handlerOffset;
            int count = cursor.sleb();
            if (count < -128 || count > 128) throw new UnsupportedOperationException("Too many catch targets");
            List<CatchTarget> entries = new ArrayList<>();
            for (int j = 0; j < Math.abs(count); j++) {
                String type = type(cursor.uleb());
                int address = cursor.uleb();
                if (address >= size) throw invalid("Invalid catch target");
                entries.add(new CatchTarget(address, type));
            }
            if (count <= 0) {
                int address = cursor.uleb();
                if (address >= size) throw invalid("Invalid catch-all target");
                entries.add(new CatchTarget(address, null));
            }
            targets.put(relative, entries);
        }
        List<TryHandler> result = new ArrayList<>();
        int previousEnd = 0;
        for (int i = 0; i < tries; i++) {
            int position = tryOffset + 8 * i;
            int first = integer(uint(position));
            int count = ushort(position + 4);
            List<CatchTarget> entries = targets.get(ushort(position + 6));
            if (entries == null || first < previousEnd || count == 0 || count > size - first) {
                throw invalid("Invalid try item");
            }
            previousEnd = first + count;
            if ((long) result.size() + entries.size() > 4096) {
                throw new UnsupportedOperationException("Too many exception handler entries");
            }
            for (CatchTarget target : entries) result.add(new TryHandler(first, previousEnd, target.address, target.type));
        }
        return result;
    }

    List<DeclaredField> declaredFields(String descriptor) throws IOException {
        ClassInfo info = classes.get(descriptor);
        if (info == null || info.dataOffset == 0) return List.of();
        synchronized (info) {
            if (info.declaredFields != null) return info.declaredFields;
            Cursor cursor = new Cursor(info.dataOffset);
            int staticCount = cursor.uleb();
            int instanceCount = cursor.uleb();
            cursor.uleb();
            cursor.uleb();
            long total = (long) staticCount + instanceCount;
            if (total > fields.count || 2 * total > dataEnd - cursor.position) {
                throw invalid("Invalid class field count");
            }
            Cursor values = info.valuesOffset == 0 ? null : new Cursor(info.valuesOffset);
            int valueCount = values == null ? 0 : values.uleb();
            if (valueCount > staticCount) throw invalid("Too many static initial values");
            List<DeclaredField> result = new ArrayList<>((int) total);
            readFields(info, cursor, staticCount, result, values, valueCount);
            readFields(info, cursor, instanceCount, result, null, 0);
            info.declaredFields = List.copyOf(result);
            return info.declaredFields;
        }
    }

    private void readFields(ClassInfo info, Cursor cursor, int count, List<DeclaredField> result,
                            Cursor values, int valueCount) throws IOException {
        int index = 0;
        for (int i = 0; i < count; i++) {
            index = nextIndex(cursor, index, i, fields);
            if (ushort(item(fields, index)) != info.typeIndex) throw invalid("Field owner mismatch");
            int access = cursor.uleb();
            Object value = i < valueCount ? readValue(values) : null;
            result.add(new DeclaredField(field(index), access, value));
        }
    }

    private Object readValue(Cursor values) throws IOException {
        int header = values.next();
        int type = header & 31;
        int width = (header >>> 5) + 1;
        if (type == 0x1e && width == 1) return null;
        if (type == 0x1f && width <= 2) return width == 2 ? 1 : 0;
        if (type != 0 && type != 2 && type != 3 && type != 4 && type != 0x10 && type != 0x17) {
            throw new UnsupportedOperationException("Unsupported static encoded value type: " + type);
        }
        int maxWidth = type == 0 ? 1 : (type == 2 || type == 3 ? 2 : 4);
        if (width > maxWidth) throw invalid("Invalid static value width");
        int value = 0;
        for (int i = 0; i < width; i++) value |= values.next() << (8 * i);
        if (type == 0x17) return string(value);
        if (type == 0x10) return value << (8 * (4 - width));
        if (type != 3 && width < 4) {
            int shift = 8 * (4 - width);
            value = (value << shift) >> shift;
        }
        return value;
    }

    List<Method> declared(String descriptor) throws IOException {
        ClassInfo info = classes.get(descriptor);
        if (info == null) return List.of();
        List<EncodedMethod> encoded = classMethods(info);
        List<Method> result = new ArrayList<>(encoded.size());
        for (EncodedMethod method : encoded) result.add(readMethod(method.index, method));
        return List.copyOf(result);
    }

    List<Method> declarations(String descriptor) throws IOException {
        ClassInfo info = classes.get(descriptor);
        if (info == null) return List.of();
        List<Method> result = new ArrayList<>();
        long text = 0;
        for (EncodedMethod method : classMethods(info)) {
            Method prototype = reference(method.index);
            text += (long) prototype.owner.length() + prototype.name.length() + prototype.proto.length();
            if (text > MAX_METADATA_UNITS) {
                throw new UnsupportedOperationException("Too much class method metadata");
            }
            result.add(new Method(prototype.index, prototype.owner, prototype.name, prototype.proto,
                    method.access, 0, 0, null));
        }
        return List.copyOf(result);
    }

    void checkMemberLimit(String descriptor, int limit) throws IOException {
        ClassInfo info = classes.get(descriptor);
        if (info == null || info.dataOffset == 0) return;
        Cursor cursor = new Cursor(info.dataOffset);
        long fieldCount = (long) cursor.uleb() + cursor.uleb();
        long methodCount = (long) cursor.uleb() + cursor.uleb();
        if (fieldCount > limit || methodCount > limit) {
            throw new UnsupportedOperationException("Too many members in " + descriptor);
        }
    }

    int codeWordCount(Method method) throws IOException {
        ClassInfo info = classes.get(method.owner);
        if (info != null) {
            for (EncodedMethod encoded : classMethods(info)) {
                if (encoded.index == method.index && encoded.codeOffset != 0) {
                    return integer(uint(encoded.codeOffset + 12));
                }
            }
        }
        return 0;
    }

    Method method(int index) throws IOException {
        int position = item(methods, index);
        String owner = type(ushort(position));
        ClassInfo info = classes.get(owner);
        if (info != null) {
            for (EncodedMethod method : classMethods(info)) {
                if (method.index == index) return readMethod(index, method);
            }
        }
        return readMethod(index, null);
    }

    Field field(int index) throws IOException {
        int position = item(fields, index);
        return new Field(type(ushort(position)), string(integer(uint(position + 4)), 65535),
                type(ushort(position + 2)));
    }

    String type(int index) throws IOException {
        return string(integer(uint(item(types, index))), 65535);
    }

    String string(int index) throws IOException {
        return string(index, Integer.MAX_VALUE);
    }

    String string(int index, int limit) throws IOException {
        int offset = integer(uint(item(strings, index)));
        Cursor cursor = new Cursor(offset);
        int length = cursor.uleb();
        if (length > limit) throw new UnsupportedOperationException("DEX string exceeds reader limit");
        if (length >= dataEnd - cursor.position) throw invalid("Invalid string length");
        StringBuilder value = new StringBuilder(Math.min(length, 256));
        for (int i = 0; i < length; i++) {
            int a = cursor.next();
            if (a == 0) throw invalid("Premature string terminator");
            if (a < 0x80) {
                value.append((char) a);
            } else if ((a & 0xe0) == 0xc0) {
                int decoded = ((a & 0x1f) << 6) | cursor.continuation();
                if (decoded != 0 && decoded < 0x80) throw invalid("Overlong MUTF-8 sequence");
                value.append((char) decoded);
            } else if ((a & 0xf0) == 0xe0) {
                int decoded = ((a & 0xf) << 12) | (cursor.continuation() << 6) | cursor.continuation();
                if (decoded < 0x800) throw invalid("Overlong MUTF-8 sequence");
                value.append((char) decoded);
            } else {
                throw invalid("Invalid MUTF-8 leading byte");
            }
        }
        if (cursor.next() != 0) throw invalid("Missing string terminator");
        return value.toString();
    }

    private String proto(int index) throws IOException {
        int position = item(protos, index);
        String returnType = type(integer(uint(position + 4)));
        int parameters = integer(uint(position + 8));
        StringBuilder result = new StringBuilder("(");
        if (parameters != 0) {
            if (parameters % 4 != 0) throw invalid("Unaligned type list");
            dataRange(parameters, 4);
            int count = integer(uint(parameters));
            if (count > 65535) throw invalid("Too many prototype parameters");
            dataRange(parameters + 4, 2L * count);
            for (int i = 0; i < count; i++) {
                String parameter = type(ushort(parameters + 4 + 2 * i));
                if ((long) result.length() + parameter.length() > MAX_DESCRIPTOR_UNITS) {
                    throw invalid("Prototype descriptor too long");
                }
                result.append(parameter);
            }
        }
        if ((long) result.length() + returnType.length() + 1 > MAX_DESCRIPTOR_UNITS) {
            throw invalid("Prototype descriptor too long");
        }
        return result.append(')').append(returnType).toString();
    }

    private List<EncodedMethod> classMethods(ClassInfo info) throws IOException {
        synchronized (info) {
            if (info.methods != null) return info.methods;
            if (info.dataOffset == 0) {
                info.methods = List.of();
                return info.methods;
            }
            Cursor cursor = new Cursor(info.dataOffset);
            int staticFields = cursor.uleb();
            int instanceFields = cursor.uleb();
            int directMethods = cursor.uleb();
            int virtualMethods = cursor.uleb();
            long fieldCount = (long) staticFields + instanceFields;
            long methodCount = (long) directMethods + virtualMethods;
            if (fieldCount > fields.count || methodCount > methods.count
                    || 2 * fieldCount + 3 * methodCount > dataEnd - cursor.position) {
                throw invalid("Invalid class member count");
            }
            skipFields(info, cursor, staticFields);
            skipFields(info, cursor, instanceFields);
            List<EncodedMethod> result = new ArrayList<>((int) methodCount);
            readMethods(info, cursor, directMethods, result);
            readMethods(info, cursor, virtualMethods, result);
            info.methods = List.copyOf(result);
            return info.methods;
        }
    }

    private void skipFields(ClassInfo info, Cursor cursor, int count) throws IOException {
        int index = 0;
        for (int i = 0; i < count; i++) {
            index = nextIndex(cursor, index, i, fields);
            if (ushort(item(fields, index)) != info.typeIndex) throw invalid("Field owner mismatch");
            cursor.uleb(); // Access flags.
        }
    }

    private void readMethods(ClassInfo info, Cursor cursor, int count, List<EncodedMethod> result)
            throws IOException {
        int index = 0;
        for (int i = 0; i < count; i++) {
            index = nextIndex(cursor, index, i, methods);
            if (ushort(item(methods, index)) != info.typeIndex) throw invalid("Method owner mismatch");
            int access = cursor.uleb();
            int codeOffset = cursor.uleb();
            if (codeOffset != 0) {
                if (codeOffset % 4 != 0) throw invalid("Unaligned code item");
                dataRange(codeOffset, 16);
            }
            result.add(new EncodedMethod(index, access, codeOffset));
        }
    }

    private static int nextIndex(Cursor cursor, int previous, int ordinal, Table table) throws IOException {
        int delta = cursor.uleb();
        long index = (long) previous + delta;
        if (index >= table.count || (ordinal != 0 && delta == 0)) {
            throw invalid("Invalid member index delta");
        }
        return (int) index;
    }

    private Method readMethod(int index, EncodedMethod encoded) throws IOException {
        int position = item(methods, index);
        String owner = type(ushort(position));
        String prototype = proto(ushort(position + 2));
        String name = string(integer(uint(position + 4)), 65535);
        int access = encoded == null ? 0 : encoded.access;
        int codeOffset = encoded == null ? 0 : encoded.codeOffset;
        if (codeOffset == 0) return new Method(index, owner, name, prototype, access, 0, 0, null);

        int registers = ushort(codeOffset);
        int ins = ushort(codeOffset + 2);
        int tries = ushort(codeOffset + 6);
        int size = integer(uint(codeOffset + 12));
        if (ins > registers) throw invalid("Invalid code registers");
        long instructionBytes = 2L * size;
        long bodySize = 16 + instructionBytes;
        if (tries != 0) bodySize += (size % 2 == 0 ? 0 : 2) + 8L * tries;
        dataRange(codeOffset, bodySize);

        short[] code = new short[size];
        for (int i = 0; i < size; i++) code[i] = bytes.getShort(codeOffset + 16 + 2 * i);
        return new Method(index, owner, name, prototype, access, registers, ins, code);
    }

    private Table table(int headerOffset, int width) throws IOException {
        int count = integer(uint(headerOffset));
        int offset = integer(uint(headerOffset + 4));
        if (count == 0) {
            if (offset != 0) throw invalid("Nonzero offset for an empty table");
        } else {
            if (offset < HEADER_SIZE || offset % 4 != 0) throw invalid("Invalid ID table offset");
            range(offset, (long) count * width, bytes.limit());
        }
        return new Table(count, offset, width);
    }

    private static int item(Table table, int index) throws IOException {
        if (index < 0 || index >= table.count) throw invalid("ID index out of bounds");
        return table.offset + index * table.width;
    }

    private int ushort(int offset) {
        return Short.toUnsignedInt(bytes.getShort(offset));
    }

    private long uint(int offset) {
        return Integer.toUnsignedLong(bytes.getInt(offset));
    }

    private static int integer(long number) throws IOException {
        if (number > Integer.MAX_VALUE) throw invalid("Integer out of bounds");
        return (int) number;
    }

    private static void range(int offset, long size, int end) throws IOException {
        if (offset < 0 || size < 0 || offset > end || size > end - offset) {
            throw invalid("Out-of-bounds DEX range");
        }
    }

    private void dataRange(int offset, long size) throws IOException {
        if (offset < dataOffset) throw invalid("Invalid data offset");
        range(offset, size, dataEnd);
    }

    private final class Cursor {
        private int position;

        Cursor(int position) throws IOException {
            dataRange(position, 1);
            this.position = position;
        }

        int next() throws IOException {
            dataRange(position, 1);
            return Byte.toUnsignedInt(bytes.get(position++));
        }

        int continuation() throws IOException {
            int value = next();
            if ((value & 0xc0) != 0x80) throw invalid("Invalid MUTF-8 continuation");
            return value & 0x3f;
        }

        int uleb() throws IOException {
            long result = 0;
            for (int i = 0; i < 5; i++) {
                int value = next();
                result |= (long) (value & 0x7f) << (7 * i);
                if ((value & 0x80) == 0) return integer(result);
            }
            throw invalid("Invalid ULEB128");
        }

        int sleb() throws IOException {
            long result = 0;
            for (int i = 0; i < 5; i++) {
                int value = next();
                int shift = 7 * i;
                result |= (long) (value & 0x7f) << shift;
                if ((value & 0x80) == 0) {
                    if ((value & 0x40) != 0) result |= -1L << (shift + 7);
                    if (result < Integer.MIN_VALUE || result > Integer.MAX_VALUE) {
                        throw invalid("SLEB128 out of bounds");
                    }
                    return (int) result;
                }
            }
            throw invalid("Invalid SLEB128");
        }
    }

    private static IOException invalid(String detail) {
        return new IOException("Malformed DEX: " + detail);
    }
}
