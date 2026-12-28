package tvport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;

/** Joins the reachable DEX program, its Android resources and the TV runtime. */
record NativePackage(String title, String details, Map<String, byte[]> files) {
    private static final Pattern DEX_NAME = Pattern.compile("classes(?:[2-9]|[1-9][0-9]+)?\\.dex");
    private static final Set<String> WIDGETS = Set.of("View", "LinearLayout", "FrameLayout",
            "RelativeLayout", "TextView", "Button", "EditText", "VideoView");
    private static final Set<String> ATTRIBUTES = Set.of("id", "layout_width", "layout_height", "layout_weight",
            "orientation", "background", "textColor", "textSize", "text", "hint", "gravity", "layout_gravity",
            "clickable", "enabled", "onClick", "visibility", "padding", "paddingLeft", "paddingTop",
            "paddingRight", "paddingBottom", "layout_margin", "layout_marginTop", "layout_marginBottom",
            "layout_marginLeft", "layout_marginRight", "typeface", "textAppearance");
    private static final Pattern DIMENSION = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?(?:dp|dip|sp|px)?");
    private static final Pattern COLOR = Pattern.compile("(?i)#[a-f0-9]{3,4}|#[a-f0-9]{6}|#[a-f0-9]{8}|"
            + "black|white|red|green|blue|yellow|cyan|magenta|gr[ae]y|darkgr[ae]y|lightgr[ae]y|"
            + "aqua|fuchsia|lime|maroon|navy|olive|purple|silver|teal|transparent");
    private static final Set<String> MEDIA_TYPES = Set.of(".mp4", ".m4v", ".webm", ".ogg", ".mp3", ".m4a", ".wav");
    private static final String HTML = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; img-src 'self' data:; media-src %s; base-uri 'none'; form-action 'none'">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Android Activity</title></head>
            <body><div id="app"></div><script src="program.js"></script><script src="runtime.js"></script></body></html>
            """;

    @FunctionalInterface
    interface Reader {
        byte[] read(ZipEntry entry) throws IOException;
    }

    static NativePackage compile(AndroidManifest.Manifest manifest, Map<String, ZipEntry> entries,
                                 Reader reader) throws IOException {
        var dex = new ArrayList<DexFile>();
        long total = 0;
        for (var entry : entries.values()) {
            if (!DEX_NAME.matcher(entry.getName()).matches()) continue;
            total += entry.getSize();
            if (dex.size() >= 32 || total > 128L * 1024 * 1024)
                throw new UnsupportedOperationException("The application exceeds the DEX translation limits.");
            dex.add(DexFile.parse(reader.read(entry)));
        }
        String owner = "L" + manifest.launcher().replace('.', '/') + ";";
        var program = new LinkedHashMap<>(NativeCompiler.compile(dex, owner));
        boolean usesLayout = Boolean.TRUE.equals(program.remove("usesLayout"));
        Map<String, byte[]> files = new LinkedHashMap<>();
        Map<String, String> media = new LinkedHashMap<>();
        var table = entries.get("resources.arsc");
        if (table != null && table.getSize() > 16L * 1024 * 1024)
            throw new UnsupportedOperationException("Resource table exceeds the native translation limit.");
        var resources = AndroidResources.parse(table == null ? null : reader.read(table));
        var names = resources.names();
        var values = resources.strings();
        if (names.size() > 32_768)
            throw new UnsupportedOperationException("Too many Android resources for the TV runtime.");
        var layouts = new LinkedHashMap<Integer, Object>();
        var symbols = new LinkedHashMap<String, Integer>();
        names.forEach((id, name) -> symbols.put(name, id));
        String title = manifest.title();
        long layoutBytes = 0;
        var handlers = new LinkedHashSet<String>();
        var limits = new LayoutLimits();
        for (var item : names.entrySet()) {
            int id = item.getKey();
            String value = values.get(id);
            if ("string/app_name".equals(item.getValue()) && title.equals(manifest.packageName())
                    && value != null && !value.isBlank() && value.length() <= 100) title = value;
            if (!usesLayout || !item.getValue().startsWith("layout/")) continue;
            var file = value == null ? null : entries.get(value);
            if (file == null || !value.startsWith("res/") || !value.endsWith(".xml"))
                throw new UnsupportedOperationException("Unresolved Android layout resource.");
            layoutBytes += file.getSize();
            if (layouts.size() >= 128 || layoutBytes > 4L * 1024 * 1024)
                throw new UnsupportedOperationException("Too many Android layouts for the TV runtime.");
            layouts.put(id, layout(AndroidResources.layout(reader.read(file)), handlers, symbols, values, limits, 1));
        }
        if (!handlers.isEmpty()) {
            // XML callbacks introduce extra call graph roots and may reference media of their own.
            program = new LinkedHashMap<>(NativeCompiler.compile(dex, owner, handlers));
            program.remove("usesLayout");
        }
        boolean usesMedia = Boolean.TRUE.equals(program.remove("usesMedia"));
        long mediaBytes = 0;
        if (usesMedia) {
            for (var item : names.entrySet()) {
                int id = item.getKey();
                String value = values.get(id);
                if (!item.getValue().startsWith("raw/") || value == null || !value.startsWith("res/")) continue;
                int dot = value.lastIndexOf('.');
                if (dot < 0) continue;
                String extension = value.substring(dot).toLowerCase(java.util.Locale.ROOT);
                if (!MEDIA_TYPES.contains(extension)) continue;
                var asset = entries.get(value);
                if (asset == null) throw new UnsupportedOperationException("Missing Android media resource.");
                mediaBytes += asset.getSize();
                if (mediaBytes > 192L * 1024 * 1024 || files.size() >= 512)
                    throw new UnsupportedOperationException("Media exceeds the native packaging limit.");
                String path = "media/" + Integer.toUnsignedString(id) + extension;
                files.put(path, reader.read(asset));
                media.put(item.getValue(), path);
                media.put(Integer.toUnsignedString(id), path);
            }
        }
        program.put("layouts", layouts);
        program.put("packageName", manifest.packageName());
        program.put("media", media);
        program.put("strings", values);
        program.put("names", names);
        var methods = (Map<?, ?>) program.get("methods");
        if (layouts.isEmpty() && usesLayout)
            throw new UnsupportedOperationException("The activity references a missing Android layout.");
        String data = Json.quote(Json.object(program)).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        files.put("index.html", HTML.formatted(usesMedia ? "'self' https:" : "'none'").getBytes(StandardCharsets.UTF_8));
        files.put("program.js", ("window.tvportProgram=JSON.parse(" + data + ");\n").getBytes(StandardCharsets.UTF_8));
        try (var runtime = NativePackage.class.getResourceAsStream("/tvport/runtime.js")) {
            if (runtime == null) throw new IOException("Missing TV runtime in the TvPort installation.");
            files.put("runtime.js", runtime.readAllBytes());
        }
        String details = "Translated " + methods.size() + " DEX methods from " + manifest.launcher()
                + " for the webOS compatibility runtime. Android system settings and hardware controls are unavailable.";
        return new NativePackage(title, details, files);
    }

    private static final class LayoutLimits {
        int views;
        int remaining = 2_000_000;

        void charge(String value) {
            if (value.length() > 65_536 || (remaining -= value.length()) < 0)
                throw new UnsupportedOperationException("Android layout text exceeds the TV runtime limit.");
        }
    }

    private static Map<String, Object> layout(AndroidResources.Node node, Set<String> handlers,
                                              Map<String, Integer> symbols, Map<Integer, String> values,
                                              LayoutLimits limits, int depth) {
        if (++limits.views >= 1024 || depth >= 64)
            throw new UnsupportedOperationException("Android layouts exceed the TV view or nesting limit.");
        String tag = node.tag().replaceFirst("^android\\.(?:widget|view)\\.", "");
        if (!WIDGETS.contains(tag))
            throw new UnsupportedOperationException("Unsupported Android layout widget: " + node.tag());
        var attrs = new LinkedHashMap<String, String>();
        node.attrs().forEach((key, raw) -> {
            limits.charge(raw);
            if (!ATTRIBUTES.contains(key))
                throw new UnsupportedOperationException("Unsupported Android layout attribute: " + key);
            // Platform font hints are approximated by the TV's default font.
            if (key.equals("typeface") || key.equals("textAppearance")) return;
            String value = raw;
            if (raw.startsWith("@") && !raw.equals("@android:id/content")) {
                String name = raw.substring(raw.startsWith("@+") ? 2 : 1);
                Integer ref = symbols.get(name);
                if (ref == null) {
                    try {
                        ref = name.startsWith("0x") ? Integer.parseUnsignedInt(name.substring(2), 16)
                                : Integer.parseUnsignedInt(name);
                    } catch (NumberFormatException ex) {
                        throw new UnsupportedOperationException("Unknown Android resource: " + raw);
                    }
                }
                value = key.equals("id") ? "@" + Integer.toUnsignedString(ref) : values.get(ref);
            }
            if (value == null || raw.startsWith("?") && !key.equals("text") && !key.equals("hint"))
                throw new UnsupportedOperationException("Unresolved Android layout attribute: " + key);
            if (raw.startsWith("@")) limits.charge(value);
            boolean supported = switch (key) {
                case "layout_width", "layout_height" -> DIMENSION.matcher(value).matches()
                        || Set.of("wrap_content", "fill_parent", "match_parent").contains(value);
                case "background", "textColor" -> COLOR.matcher(value).matches();
                case "enabled", "clickable" -> Set.of("true", "false", "1", "0").contains(value);
                case "orientation" -> Set.of("horizontal", "vertical", "0", "1").contains(value);
                case "layout_weight" -> value.matches("[0-9]+(?:\\.[0-9]+)?");
                case "visibility" -> Set.of("visible", "gone", "invisible", "0", "4", "8").contains(value);
                default -> !(key.startsWith("layout_margin") || key.startsWith("padding") || key.equals("textSize"))
                        || DIMENSION.matcher(value).matches();
            };
            if (!supported) throw new UnsupportedOperationException("Unsupported Android layout value for " + key);
            // Retain references for text so a resolved string starting with '@' remains literal.
            attrs.put(key, key.equals("text") || key.equals("hint") ? raw : value);
        });
        String handler = attrs.get("onClick");
        if (handler != null) {
            if (!handler.matches("[a-zA-Z_$][a-zA-Z0-9_$]{0,255}"))
                throw new UnsupportedOperationException("Invalid Android XML click handler.");
            handlers.add(handler);
            if (handlers.size() > 256)
                throw new UnsupportedOperationException("Too many XML click handlers.");
        }
        return Map.of("tag", tag, "attrs", attrs,
                "children", node.children().stream()
                        .map(child -> layout(child, handlers, symbols, values, limits, depth + 1)).toList());
    }
}
