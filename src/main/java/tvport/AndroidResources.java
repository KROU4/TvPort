package tvport;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

final class AndroidResources {
    private static final int MAX_XML = 16 * 1024 * 1024;
    private static final int MAX_TABLE = 128 * 1024 * 1024;
    private static final int MAX_ITEMS = 1_000_000;
    private static final int MAX_XML_ITEMS = 100_000;
    private static final int MAX_XML_ATTRIBUTES = 1024;
    private static final int MAX_RESOURCE_NAME = 1024;
    private static final long MAX_STRING_BUDGET = 64L * 1024 * 1024;
    private static final int MAX_DEPTH = 128;
    private static final int NONE = -1;
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    record Node(String tag, Map<String, String> attrs, List<Node> children) {
        Node {
            attrs = Map.copyOf(attrs);
            children = List.copyOf(children);
        }
    }

    private record Chunk(int type, int header, ByteBuffer bytes) {}
    private static final class Budget {
        private long bytes;
        private int items;

        void addBytes(long count) throws IOException {
            if (count < 0 || count > MAX_STRING_BUDGET - bytes) throw invalid();
            bytes += count;
        }

        void addString(String value) throws IOException {
            if (value != null) addBytes(2L * value.length());
        }

        void addItems(int count) throws IOException {
            if (count < 0 || count > MAX_ITEMS - items) throw invalid();
            items += count;
        }
    }
    private record Builder(String tag, Map<String, String> attrs, List<Node> children) {
        Node build() { return new Node(tag, attrs, children); }
    }
    private final Map<Integer, String> strings = new LinkedHashMap<>();
    private final Map<Integer, String> names = new LinkedHashMap<>();
    private final Map<Integer, Integer> references = new HashMap<>();
    private final Budget budget = new Budget();

    Map<Integer, String> strings() { return Collections.unmodifiableMap(strings); }
    Map<Integer, String> names() { return Collections.unmodifiableMap(names); }

    static AndroidResources parse(byte[] arsc) throws IOException {
        var result = new AndroidResources();
        if (arsc == null) return result;
        if (arsc.length > MAX_TABLE) throw invalid();
        Chunk table = chunk(buffer(arsc), 0);
        if (table.type != 2 || table.header < 12 || table.bytes.limit() != arsc.length) throw invalid();
        String[] global = null;
        for (int offset = table.header; offset < table.bytes.limit();) {
            Chunk part = chunk(table.bytes, offset);
            if (part.type == 1) global = pool(part, result.budget);
            if (part.type == 0x0200) {
                if (global == null) throw invalid();
                result.readPackage(part, global);
            }
            offset += part.bytes.limit();
        }
        for (int id : result.references.keySet()) {
            int target = id;
            for (int depth = 0; depth < 32; depth++) {
                String value = result.strings.get(target);
                if (value != null) {
                    result.putString(id, value, false);
                    break;
                }
                Integer next = result.references.get(target);
                if (next == null || next == target) break;
                target = next;
            }
        }
        result.references.clear();
        return result;
    }

    private void readPackage(Chunk pkg, String[] global) throws IOException {
        if (pkg.header < 284) throw invalid();
        ByteBuffer data = pkg.bytes;
        int packageId = i32(data, 8);
        int typeOffset = pkg.header >= 288 ? i32(data, 284) : 0;
        if (packageId < 1 || packageId > 255 || typeOffset < 0 || typeOffset > 254) throw invalid();
        String[] types = pool(chunk(data, i32(data, 268)), budget);
        String[] keys = pool(chunk(data, i32(data, 276)), budget);
        for (int offset = pkg.header; offset < data.limit();) {
            Chunk part = chunk(data, offset);
            if (part.type == 0x0201) readType(part, global, types, keys, packageId, typeOffset);
            offset += part.bytes.limit();
        }
    }

    private void readType(Chunk type, String[] global, String[] types, String[] keys,
                          int packageId, int typeOffset) throws IOException {
        if (type.header < 24) throw invalid();
        ByteBuffer data = type.bytes;
        int typeId = data.get(8) & 255;
        int flags = data.get(9) & 255;
        int count = i32(data, 12);
        int start = i32(data, 16);
        int configSize = i32(data, 20);
        if (typeId == 0 || typeId + typeOffset > 255 || count < 0 || count > 65536 ||
                configSize < 4 || configSize > type.header - 20 || start < type.header ||
                start > data.limit()) throw invalid();
        boolean defaults = true;
        for (int i = 24; i < 20 + configSize; i++) {
            if (data.get(i) != 0) { defaults = false; break; }
        }
        boolean sparse = (flags & 1) != 0;
        boolean shortOffsets = (flags & 2) != 0;
        int width = sparse || !shortOffsets ? 4 : 2;
        if (count > (start - type.header) / width) throw invalid();
        budget.addItems(count);
        String typeName = at(types, typeId - 1);
        if (typeName == null || typeName.length() >= MAX_RESOURCE_NAME) throw invalid();
        for (int i = 0; i < count; i++) {
            int slot = type.header + i * width;
            int index = sparse ? u16(data, slot) : i;
            int relative = sparse ? u16(data, slot + 2) * 4 :
                    shortOffsets ? u16(data, slot) * 4 : i32(data, slot);
            if (!sparse && (shortOffsets ? relative == 0xffff * 4 : relative == NONE)) continue;
            if (relative < 0 || relative > data.limit() - start - 8) throw invalid();
            int entry = start + relative;
            int size = u16(data, entry);
            int entryFlags = u16(data, entry + 2);
            boolean compact = (entryFlags & 8) != 0;
            int id = packageId << 24 | (typeId + typeOffset) << 16 | index;
            int key = compact ? size : i32(data, entry + 4);
            String keyName = at(keys, key);
            if (keyName == null || keyName.length() > MAX_RESOURCE_NAME - typeName.length() - 1) throw invalid();
            if (!names.containsKey(id)) {
                budget.addBytes(2L * (typeName.length() + 1 + keyName.length()));
                names.put(id, typeName + "/" + keyName);
            }
            if ((entryFlags & 1) != 0) continue; // Complex map values are not scalar strings.
            int valueType;
            int value;
            if (compact) {
                valueType = entryFlags >>> 8;
                value = i32(data, entry + 4);
            } else {
                if (size < 8 || size > data.limit() - entry - 8) throw invalid();
                int valueOffset = entry + size;
                if (u16(data, valueOffset) < 8) throw invalid();
                valueType = data.get(valueOffset + 3) & 255;
                value = i32(data, valueOffset + 4);
            }
            if (valueType == 3) {
                String text = at(global, value);
                if (text == null) throw invalid();
                if (defaults) {
                    putString(id, text, true);
                    references.remove(id);
                } else if (text.startsWith("res/")) {
                    // A file resource can have only a qualified configuration (e.g. layout-v21).
                    putString(id, text, false);
                }
            } else if (defaults && valueType == 1) {
                references.put(id, value);
                strings.remove(id);
            } else if (defaults && (valueType >= 4 && valueType <= 6 || valueType >= 0x10 && valueType <= 0x12 ||
                    valueType >= 0x1c && valueType <= 0x1f)) {
                String scalar = typed(global, valueType, value, null);
                if (scalar != null) {
                    putString(id, scalar, true);
                    references.remove(id);
                }
            }
        }
    }

    private void putString(int id, String value, boolean replace) throws IOException {
        if (!replace && strings.containsKey(id)) return;
        budget.addBytes(2L * value.length());
        strings.put(id, value);
    }

    static Node layout(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length > MAX_XML) throw invalid();
        ByteBuffer data = buffer(bytes);
        return bytes.length >= 8 && u16(data, 0) == 3 ? binaryLayout(data) : textLayout(bytes);
    }

    private static Node binaryLayout(ByteBuffer data) throws IOException {
        Chunk xml = chunk(data, 0);
        if (xml.bytes.limit() != data.limit()) throw invalid();
        ArrayDeque<Builder> stack = new ArrayDeque<>();
        Node root = null;
        String[] strings = null;
        int items = 0;
        Budget budget = new Budget();
        for (int offset = xml.header; offset < data.limit();) {
            Chunk part = chunk(data, offset);
            ByteBuffer node = part.bytes;
            if (part.type == 1) strings = pool(part, budget);
            if (part.type == 0x0102) {
                if (strings == null || part.header < 16 || node.limit() - part.header < 20 ||
                        stack.size() >= MAX_DEPTH || ++items > MAX_XML_ITEMS) throw invalid();
                int ext = part.header;
                String tag = at(strings, i32(node, ext + 4));
                budget.addString(tag);
                budget.addString(at(strings, i32(node, ext)));
                int start = u16(node, ext + 8);
                int width = u16(node, ext + 10);
                int count = u16(node, ext + 12);
                if (tag == null || start < 20 || start > node.limit() - ext || width < 20 ||
                        count > MAX_XML_ATTRIBUTES || count > (node.limit() - ext - start) / width ||
                        (items += count) > MAX_XML_ITEMS) throw invalid();
                Map<String, String> attrs = new LinkedHashMap<>();
                for (int i = 0; i < count; i++) {
                    int attr = ext + start + i * width;
                    String name = at(strings, i32(node, attr + 4));
                    String namespace = at(strings, i32(node, attr));
                    String raw = at(strings, i32(node, attr + 8));
                    if (name == null || u16(node, attr + 12) < 8) throw invalid();
                    budget.addString(name);
                    budget.addString(namespace);
                    budget.addString(raw);
                    String value = typed(strings, node.get(attr + 15) & 255, i32(node, attr + 16), raw);
                    if (value != raw) budget.addString(value);
                    if (value != null) putAttribute(attrs, namespace, name, value);
                }
                stack.push(new Builder(tag, attrs, new ArrayList<>()));
            } else if (part.type == 0x0103) {
                if (strings == null || stack.isEmpty() || part.header < 16 || node.limit() - part.header < 8) throw invalid();
                String tag = at(strings, i32(node, part.header + 4));
                budget.addString(tag);
                budget.addString(at(strings, i32(node, part.header)));
                Node complete = stack.pop().build();
                if (!complete.tag.equals(tag)) throw invalid();
                if (stack.isEmpty()) {
                    if (root != null) throw invalid();
                    root = complete;
                } else stack.peek().children.add(complete);
            } else if (part.type == 0x0100 || part.type == 0x0101) {
                if (strings == null || part.header < 16 || node.limit() - part.header < 8 ||
                        ++items > MAX_XML_ITEMS) throw invalid();
                budget.addString(at(strings, i32(node, part.header)));
                budget.addString(at(strings, i32(node, part.header + 4)));
            }
            offset += node.limit();
        }
        if (!stack.isEmpty() || root == null) throw invalid();
        return root;
    }

    private static String typed(String[] strings, int type, int data, String raw) throws IOException {
        if (type == 1 || type == 7) return "@" + Integer.toUnsignedString(data);
        if (raw != null) return normalizeRef(raw);
        return switch (type) {
            case 2, 8 -> "?" + Integer.toUnsignedString(data);
            case 3 -> at(strings, data);
            case 4 -> Float.toString(Float.intBitsToFloat(data));
            case 5, 6 -> complex(type, data);
            case 0x10 -> Integer.toString(data);
            case 0x11 -> "0x" + Integer.toHexString(data);
            case 0x12 -> data == 0 ? "false" : "true";
            case 0x1c, 0x1d, 0x1e, 0x1f -> String.format("#%08x", data);
            default -> null;
        };
    }

    private static String complex(int type, int data) {
        double[] scale = {1.0 / 256, 1.0 / 32768, 1.0 / 8388608, 1.0 / 2147483648.0};
        double value = (data & 0xffffff00) * scale[(data >>> 4) & 3];
        String[] units = type == 5 ? new String[]{"px", "dp", "sp", "pt", "in", "mm"} : new String[]{"%", "%p"};
        int unit = data & 15;
        return unit < units.length ? Double.toString(type == 6 ? value * 100 : value) + units[unit] : null;
    }

    private static String normalizeRef(String value) {
        if (value.length() <= 11 && value.startsWith("@0x")) {
            try { return "@" + Integer.toUnsignedString(Integer.parseUnsignedInt(value.substring(3), 16)); }
            catch (NumberFormatException ignored) { return value; }
        }
        return value;
    }

    private static Node textLayout(byte[] bytes) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler() {
                @Override public void error(SAXParseException e) throws SAXException { throw e; }
                @Override public void fatalError(SAXParseException e) throws SAXException { throw e; }
            });
            Element root = builder.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
            if (root == null) throw invalid();
            return textNode(root, 1, new int[1], new Budget());
        } catch (ParserConfigurationException | SAXException | IllegalArgumentException e) {
            throw new IOException("Android XML is corrupt.", e);
        }
    }

    private static Node textNode(Element element, int depth, int[] count, Budget budget) throws IOException {
        if (depth > MAX_DEPTH || ++count[0] > MAX_XML_ITEMS) throw invalid();
        budget.addString(element.getLocalName());
        budget.addString(element.getNamespaceURI());
        Map<String, String> attrs = new LinkedHashMap<>();
        var attributes = element.getAttributes();
        if (attributes.getLength() > MAX_XML_ATTRIBUTES ||
                (count[0] += attributes.getLength()) > MAX_XML_ITEMS) throw invalid();
        for (int i = 0; i < attributes.getLength(); i++) {
            var attr = attributes.item(i);
            budget.addString(attr.getLocalName());
            budget.addString(attr.getNamespaceURI());
            budget.addString(attr.getNodeValue());
            if (!XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attr.getNamespaceURI())) {
                putAttribute(attrs, attr.getNamespaceURI(), attr.getLocalName(), normalizeRef(attr.getNodeValue()));
            }
        }
        List<Node> children = new ArrayList<>();
        for (var child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element nested) children.add(textNode(nested, depth + 1, count, budget));
        }
        return new Node(element.getLocalName(), attrs, children);
    }

    private static void putAttribute(Map<String, String> attrs, String namespace, String name, String value) {
        if (ANDROID_NS.equals(namespace)) attrs.put(name, value);
        else attrs.putIfAbsent(name, value);
    }

    private static String[] pool(Chunk pool, Budget budget) throws IOException {
        ByteBuffer data = pool.bytes;
        if (pool.type != 1 || pool.header < 28) throw invalid();
        int count = i32(data, 8);
        int stylesCount = i32(data, 12);
        int start = i32(data, 20);
        int styles = i32(data, 24);
        int end = styles == 0 ? data.limit() : styles;
        if (count < 0 || count > MAX_ITEMS || stylesCount < 0 || start < pool.header || start > end ||
                end > data.limit() || (long) count + stylesCount > (start - pool.header) / 4) throw invalid();
        budget.addItems(count);
        budget.addItems(stylesCount);
        boolean utf8 = (i32(data, 16) & 0x100) != 0;
        String[] values = new String[count];
        Map<Integer, String> decoded = new HashMap<>();
        for (int i = 0; i < count; i++) {
            int relative = i32(data, pool.header + i * 4);
            if (relative < 0 || relative >= end - start) throw invalid();
            if (decoded.containsKey(relative)) { values[i] = decoded.get(relative); continue; }
            ByteBuffer value = data.slice(start + relative, end - start - relative).order(ByteOrder.LITTLE_ENDIAN);
            int bytes;
            if (utf8) { length8(value); bytes = length8(value); }
            else {
                int units = length16(value);
                if (units > (value.remaining() - 2) / 2) throw invalid();
                bytes = units * 2;
            }
            int terminator = utf8 ? 1 : 2;
            if (bytes > value.remaining() - terminator || value.get(value.position() + bytes) != 0 ||
                    !utf8 && value.get(value.position() + bytes + 1) != 0) throw invalid();
            budget.addBytes(bytes * (utf8 ? 2L : 1L));
            ByteBuffer encoded = value.slice(value.position(), bytes);
            String text;
            try {
                text = (utf8 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16LE).newDecoder()
                        .decode(encoded.duplicate()).toString();
            } catch (CharacterCodingException e) {
                if (!utf8) throw e;
                // Android's string pools may encode supplementary characters as surrogate pairs.
                text = Charset.forName("CESU-8").newDecoder().decode(encoded).toString();
            }
            decoded.put(relative, text);
            values[i] = text;
        }
        return values;
    }

    private static int length8(ByteBuffer data) throws IOException {
        if (!data.hasRemaining()) throw invalid();
        int first = data.get() & 255;
        if ((first & 128) == 0) return first;
        if (!data.hasRemaining()) throw invalid();
        return (first & 127) << 8 | data.get() & 255;
    }

    private static int length16(ByteBuffer data) throws IOException {
        if (data.remaining() < 2) throw invalid();
        int first = Short.toUnsignedInt(data.getShort());
        if ((first & 32768) == 0) return first;
        if (data.remaining() < 2) throw invalid();
        return (first & 32767) << 16 | Short.toUnsignedInt(data.getShort());
    }

    private static String at(String[] pool, int index) throws IOException {
        if (index == NONE) return null;
        if (index < 0 || index >= pool.length) throw invalid();
        return pool[index];
    }

    private static Chunk chunk(ByteBuffer data, int offset) throws IOException {
        int type = u16(data, offset);
        int header = u16(data, offset + 2);
        int size = i32(data, offset + 4);
        if (header < 8 || size < header || size > data.limit() - offset) throw invalid();
        return new Chunk(type, header, data.slice(offset, size).order(ByteOrder.LITTLE_ENDIAN));
    }

    private static ByteBuffer buffer(byte[] data) { return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN); }
    private static int u16(ByteBuffer data, int offset) throws IOException {
        if (offset < 0 || offset > data.limit() - 2) throw invalid();
        return Short.toUnsignedInt(data.getShort(offset));
    }
    private static int i32(ByteBuffer data, int offset) throws IOException {
        if (offset < 0 || offset > data.limit() - 4) throw invalid();
        return data.getInt(offset);
    }
    private static IOException invalid() { return new IOException("Android resources are corrupt or exceed their limits."); }
}
