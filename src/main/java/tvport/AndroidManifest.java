package tvport;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

final class AndroidManifest {
    private static final long MISSING = 0xffffffffL;
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final int MAX_MANIFEST = 8 * 1024 * 1024;

    record Manifest(String packageName, String version, String title, String launcher) {}

    static Manifest parse(byte[] data) throws IOException {
        if (data.length > MAX_MANIFEST) throw invalid();
        ByteBuffer bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        Manifest manifest = data.length >= 8 && u16(bytes, 0) == 3 ? parseBinary(bytes) : parseXml(data);
        String launcher = launcher(AndroidResources.layout(data), manifest.packageName());
        return new Manifest(manifest.packageName(), manifest.version(), manifest.title(), launcher);
    }

    private static String launcher(AndroidResources.Node root, String pkg) {
        for (var application : root.children()) {
            if (!"application".equals(application.tag()) || disabled(application)) continue;
            Map<String, AndroidResources.Node> activities = new HashMap<>();
            for (var component : application.children()) {
                if ("activity".equals(component.tag())) {
                    String name = className(pkg, component.attrs().get("name"));
                    if (name != null) activities.put(name, component);
                }
            }
            for (var component : application.children()) {
                boolean alias = "activity-alias".equals(component.tag());
                if (!(alias || "activity".equals(component.tag())) || disabled(component)) continue;
                String target = className(pkg, component.attrs().get(alias ? "targetActivity" : "name"));
                if (target == null || alias && activities.containsKey(target) && disabled(activities.get(target))) continue;
                for (var filter : component.children()) {
                    if (!"intent-filter".equals(filter.tag())) continue;
                    boolean main = false;
                    boolean launcher = false;
                    for (var intent : filter.children()) {
                        String name = intent.attrs().get("name");
                        main |= "action".equals(intent.tag()) && "android.intent.action.MAIN".equals(name);
                        launcher |= "category".equals(intent.tag()) && ("android.intent.category.LAUNCHER".equals(name) ||
                                "android.intent.category.LEANBACK_LAUNCHER".equals(name));
                    }
                    if (main && launcher) return target;
                }
            }
        }
        return null;
    }

    private static boolean disabled(AndroidResources.Node node) {
        String flag = node.attrs().get("enabled");
        return "false".equalsIgnoreCase(flag) || "0".equals(flag);
    }

    private static String className(String pkg, String name) {
        if (name == null || name.isBlank() || name.startsWith("@")) return null;
        if (name.startsWith(".")) return pkg + name;
        return name.indexOf('.') < 0 ? pkg + "." + name : name;
    }

    private static Manifest parseXml(byte[] data) throws IOException {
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
            var root = builder.parse(new ByteArrayInputStream(data)).getDocumentElement();
            if (root == null || !"manifest".equals(root.getLocalName())) throw invalid();
            String title = null;
            for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element element && "application".equals(element.getLocalName())) {
                    title = attribute(element, ANDROID_NS, "label");
                    break;
                }
            }
            return create(attribute(root, null, "package"), attribute(root, ANDROID_NS, "versionName"),
                    attribute(root, ANDROID_NS, "versionCode"), title);
        } catch (ParserConfigurationException | SAXException | IllegalArgumentException e) {
            throw new IOException("AndroidManifest.xml is corrupt.", e);
        }
    }

    private static String attribute(Element e, String namespace, String name) {
        return e.hasAttributeNS(namespace, name) ? e.getAttributeNS(namespace, name) : null;
    }

    private static Manifest parseBinary(ByteBuffer bytes) throws IOException {
        int length = checkedInt(u32(bytes, 4));
        int offset = u16(bytes, 2);
        if (length != bytes.limit() || offset < 8 || offset > length) throw invalid();
        String[] pool = null;
        String packageName = null, version = null, versionCode = null, title = null;
        boolean found = false;
        while (offset < length) {
            if (length - offset < 8) throw invalid();
            int type = u16(bytes, offset);
            int header = u16(bytes, offset + 2);
            int size = checkedInt(u32(bytes, offset + 4));
            if (header < 8 || size < header || size > length - offset) throw invalid();
            ByteBuffer chunk = slice(bytes, offset, size);
            if (type == 1) {
                pool = parsePool(chunk, header);
            } else if (type == 0x0102) {
                if (pool == null || header < 16 || size - header < 20) throw invalid();
                ByteBuffer span = slice(chunk, header, size - header);
                String node = get(pool, u32(span, 4));
                int attributeOffset = u16(span, 8);
                int attributeSize = u16(span, 10);
                int count = u16(span, 12);
                if (attributeOffset < 20 || attributeOffset > span.limit() || attributeSize < 20 ||
                        count > (span.limit() - attributeOffset) / attributeSize) throw invalid();
                if ("manifest".equals(node)) found = true;
                for (int i = 0; i < count; i++) {
                    int item = attributeOffset + i * attributeSize;
                    String name = get(pool, u32(span, item + 4));
                    String ns = get(pool, u32(span, item));
                    String raw = get(pool, u32(span, item + 8));
                    int typeId = span.get(item + 15) & 0xff;
                    long value = u32(span, item + 16);
                    String text = raw != null ? raw : switch (typeId) {
                        case 3 -> get(pool, value);
                        case 0x10, 0x11 -> Long.toString(value);
                        default -> null;
                    };
                    if ("manifest".equals(node) && "package".equals(name) && ns == null) packageName = text;
                    if ("manifest".equals(node) && ANDROID_NS.equals(ns)) {
                        if ("versionName".equals(name)) version = text;
                        if ("versionCode".equals(name)) versionCode = text;
                    }
                    if ("application".equals(node) && ANDROID_NS.equals(ns) && "label".equals(name)) title = text;
                }
            }
            offset += size;
        }
        if (!found) throw invalid();
        return create(packageName, version, versionCode, title);
    }

    private static String[] parsePool(ByteBuffer chunk, int header) throws IOException {
        if (header < 28) throw invalid();
        int count = checkedInt(u32(chunk, 8));
        int start = checkedInt(u32(chunk, 20));
        int styles = checkedInt(u32(chunk, 24));
        int end = styles == 0 ? chunk.limit() : styles;
        if (count > 200_000 || start < header || start > end || end > chunk.limit() ||
                count > (start - header) / 4) throw invalid();
        boolean utf8 = (u32(chunk, 16) & 0x100) != 0;
        String[] pool = new String[count];
        Map<Integer, String> decoded = new HashMap<>();
        long decodedLength = 0;
        for (int i = 0; i < count; i++) {
            int relative = checkedInt(u32(chunk, header + i * 4));
            if (relative >= end - start) throw invalid();
            if (decoded.containsKey(relative)) {
                pool[i] = decoded.get(relative);
                continue;
            }
            ByteBuffer encoded = slice(chunk, start + relative, end - start - relative);
            String text;
            if (utf8) {
                readLength8(encoded);
                int length = readLength8(encoded);
                if (length >= encoded.remaining() || encoded.get(encoded.position() + length) != 0) throw invalid();
                decodedLength += length;
                if (decodedLength > MAX_MANIFEST * 2L) throw invalid();
                text = StandardCharsets.UTF_8.newDecoder().decode(slice(encoded, encoded.position(), length)).toString();
            } else {
                int units = readLength16(encoded);
                if (encoded.remaining() < 2 || units > (encoded.remaining() - 2) / 2 ||
                        u16(encoded, encoded.position() + units * 2) != 0) throw invalid();
                decodedLength += units * 2L;
                if (decodedLength > MAX_MANIFEST * 2L) throw invalid();
                text = StandardCharsets.UTF_16LE.newDecoder().decode(slice(encoded, encoded.position(), units * 2)).toString();
            }
            pool[i] = text;
            decoded.put(relative, text);
        }
        return pool;
    }

    private static int readLength8(ByteBuffer bytes) throws IOException {
        if (!bytes.hasRemaining()) throw invalid();
        int value = bytes.get() & 0xff;
        if ((value & 0x80) == 0) return value;
        if (!bytes.hasRemaining()) throw invalid();
        return ((value & 0x7f) << 8) | (bytes.get() & 0xff);
    }

    private static int readLength16(ByteBuffer bytes) throws IOException {
        int value = u16(bytes, bytes.position());
        bytes.position(bytes.position() + 2);
        if ((value & 0x8000) == 0) return value;
        int result = ((value & 0x7fff) << 16) | u16(bytes, bytes.position());
        bytes.position(bytes.position() + 2);
        return result;
    }

    private static String get(String[] pool, long index) throws IOException {
        if (index == MISSING) return null;
        if (index >= pool.length) throw invalid();
        return pool[(int) index];
    }

    private static Manifest create(String pkg, String version, String versionCode, String title) throws IOException {
        if (pkg == null || pkg.length() > 220 || !pkg.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")) {
            throw new IOException("Invalid Android package name.");
        }
        return new Manifest(pkg, version == null || version.isBlank() ? (versionCode == null ? "1.0.0" : versionCode) : version,
                title == null || title.isBlank() || title.startsWith("@") ? pkg : title, null);
    }

    private static ByteBuffer slice(ByteBuffer bytes, int offset, int length) {
        return bytes.slice(offset, length).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int u16(ByteBuffer bytes, int offset) throws IOException {
        if (offset < 0 || bytes.limit() - offset < 2) throw invalid();
        return Short.toUnsignedInt(bytes.getShort(offset));
    }

    private static long u32(ByteBuffer bytes, int offset) throws IOException {
        if (offset < 0 || bytes.limit() - offset < 4) throw invalid();
        return Integer.toUnsignedLong(bytes.getInt(offset));
    }

    private static int checkedInt(long value) throws IOException {
        if (value > Integer.MAX_VALUE) throw invalid();
        return (int) value;
    }

    private static IOException invalid() {
        return new IOException("AndroidManifest.xml is corrupt.");
    }
}
