package tvport;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

public final class Converter {
    private static final long MAX_ARCHIVE = 512L * 1024 * 1024;
    private static final long MAX_ENTRY = 128L * 1024 * 1024;
    private static final long MAX_WEB = 256L * 1024 * 1024;
    private static final int MAX_MANIFEST = 8 * 1024 * 1024;
    private static final List<String> WEB_ROOTS =
            List.of("assets/www/", "assets/public/", "assets/web/", "assets/dist/", "assets/wwwroot/", "assets/app/", "assets/");
    private static final List<String> ENTRY_NAMES = List.of("index.html", "index.htm");

    private static final Pattern BRIDGE = insensitive(
            "(?:cordova(?:\\.js|\\s*\\.)|phonegap\\.js|Capacitor(?:\\s*\\.|NativeBridge)|AndroidBridge|webkit\\.messageHandlers|window\\.(?:Android|AndroidInterface)\\s*\\.|android\\.webkit|addJavascriptInterface)");
    private static final String CLIPBOARD_GUARD = "\\bif\\s*\\(\\s*window\\.AndroidBridge\\s*\\)\\s*\\{\\s*";
    private static final String CLIPBOARD_CALL = "(?:window\\.)?AndroidBridge\\.copy\\s*\\(\\s*(?<value>[\\w$]+)\\s*\\)\\s*;";
    private static final String CLIPBOARD_FALLBACK = "\\s*return\\s*;\\s*\\}(?=\\s*(?:try\\s*\\{\\s*)?navigator\\.clipboard\\.writeText\\s*\\(\\s*\\k<value>\\s*\\))";
    private static final Pattern OPTIONAL_CLIPBOARD = Pattern.compile(CLIPBOARD_GUARD + CLIPBOARD_CALL + CLIPBOARD_FALLBACK);
    private static final Pattern OPTIONAL_CLIPBOARD_TRY = Pattern.compile(CLIPBOARD_GUARD +
            "try\\s*\\{\\s*" + CLIPBOARD_CALL +
            "\\s*(?:(?!AndroidBridge\\b)[\\w$]+\\s*\\(\\s*true\\s*\\)\\s*;\\s*)?\\}\\s*" +
            "catch\\s*\\(\\s*[\\w$]+\\s*\\)\\s*\\{\\s*(?:(?!AndroidBridge\\b)[\\w$]+\\s*\\(\\s*false\\s*\\)\\s*;\\s*)?\\}" +
            CLIPBOARD_FALLBACK);
    private static final Pattern LOCAL_API = Pattern.compile("['\"`]/api/");
    private static final Pattern ROOT_CSS = insensitive("(url\\(\\s*[\"']?)/(?!/)([^\\s\"')]+)");
    private static final Pattern ANDROID_CSS = insensitive("(url\\(\\s*[\"']?)file:///android_asset/([^\\s\"')]+)");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\s+([^\\s=<>/\"']+)(?:\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+)))?");
    private static final Pattern TAG_NAME = Pattern.compile("</?([A-Za-z][A-Za-z0-9:-]*)");
    private static final Set<String> RAW_TEXT_TAGS = Set.of("script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes");
    private static final Set<String> URL_ATTRIBUTES = Set.of("src", "href", "poster", "action");
    private static final String ANDROID_ASSET = "file:///android_asset/";

    public record Result(Analysis analysis, Path outputPath) {}

    public static Analysis inspect(Path apk, String webRoot) throws IOException {
        return inspect(apk, webRoot, null);
    }

    public static Analysis inspect(Path apk, String webRoot, Path adapterDir) throws IOException {
        return read(apk, null, webRoot, adapterDir).analysis();
    }

    public static Result convert(Path apk, Path outputDir, String webRoot) throws IOException {
        return convert(apk, outputDir, webRoot, null);
    }

    public static Result convert(Path apk, Path outputDir, String webRoot, Path adapterDir) throws IOException {
        return read(apk, outputDir, webRoot, adapterDir);
    }

    private static Result read(Path apk, Path outputDir, String webRoot, Path adapterDir) throws IOException {
        if (webRoot != null && adapterDir != null) throw new IOException("Web root and adapter directory are mutually exclusive.");
        if (Files.size(apk) > MAX_ARCHIVE) throw new IOException("APK is too large (maximum 512 MB).");
        List<Integer> fileTypes = ZipMetadata.fileTypes(apk);
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            Map<String, ZipEntry> entries = validate(zip, fileTypes);
            ZipEntry manifestEntry = entries.get("AndroidManifest.xml");
            if (manifestEntry == null) throw new IOException("APK does not contain AndroidManifest.xml.");
            if (manifestEntry.getSize() > MAX_MANIFEST) throw new IOException("AndroidManifest.xml exceeds the permitted size.");
            var manifest = AndroidManifest.parse(bytes(zip, manifestEntry));
            String id = webId(manifest.packageName());
            Map<String, Asset> assets = new LinkedHashMap<>();
            String root;
            if (adapterDir != null) {
                root = "assets/"; // Explicit adapter is already rooted at its application directory.
                assets = adapterAssets(adapterDir);
                if (entryName(assets) == null) throw new IOException("Adapter directory does not contain index.html or index.htm.");
            } else {
                ZipEntry config = entries.get("assets/capacitor.config.json");
                if (webRoot == null && config != null && entries.containsKey("classes.dex")
                        && entries.containsKey("assets/capacitor.plugins.json")
                        && entries.containsKey("assets/public/index.html")) {
                    if (config.getSize() > 262144) throw new IOException("Capacitor configuration is too large.");
                    try {
                        String url = HostedApp.origin(bytes(zip, config));
                        if (url != null) {
                            Analysis analysis = new Analysis(manifest.packageName(), manifest.version(), manifest.title(),
                                    id, "Hosted", "Uses the HTTPS web client configured by the APK at "
                                    + URI.create(url).getHost() + ". Requires internet access. Android plugins are unavailable.");
                            return new Result(analysis, outputDir == null ? null : Ipk.write(analysis, HostedApp.files(url), outputDir));
                        }
                    } catch (UnsupportedOperationException ex) {
                        return unsupported(manifest, id, ex.getMessage(), outputDir);
                    }
                }
                root = selectRoot(webRoot, entries);
                if (root == null) {
                    if (manifest.launcher() == null || !entries.containsKey("classes.dex")) {
                        return unsupported(manifest, id, "No web entry point or executable Android launcher was found.", outputDir);
                    }
                    try {
                        NativePackage app = NativePackage.compile(manifest, entries, entry -> bytes(zip, entry));
                        Analysis analysis = new Analysis(manifest.packageName(), manifest.version(), app.title(), id,
                                "Native", app.details());
                        return new Result(analysis, outputDir == null ? null : Ipk.write(analysis, app.files(), outputDir));
                    } catch (UnsupportedOperationException ex) {
                        return unsupported(manifest, id, ex.getMessage(), outputDir);
                    }
                }
                for (var entry : entries.entrySet()) {
                    if (entry.getKey().startsWith(root)) {
                        ZipEntry source = entry.getValue();
                        assets.put(entry.getKey().substring(root.length()), new Asset(source.getSize(), () -> bytes(zip, source)));
                    }
                }
            }

            String main = entryName(assets);
            String location = adapterDir == null ? "Web root: " + root + ". " : "Local adapter: ";
            try {
                utf8(assets.get(main).read());
            } catch (CharacterCodingException e) {
                return unsupported(manifest, id, location + "HTML must be encoded in UTF-8.", outputDir);
            }
            validateWebSize(assets);
            Set<String> names = new HashSet<>();
            boolean optionalClipboard = false;
            for (var entry : assets.entrySet()) {
                String name = entry.getKey();
                if (!fitsPackagePath(id, name)) return unsupported(manifest, id, location +
                        "Some web resource names are incompatible with the webOS archive format.", outputDir);
                String lower = name.toLowerCase(Locale.ROOT);
                if (!names.add(lower)) throw new IOException("Conflicting web resource names.");
                if (lower.startsWith("appinfo.json/") || (lower.equals("appinfo.json") && !name.equals("appinfo.json"))) {
                    throw new IOException("Web resources conflict with IPK metadata.");
                }
                boolean js = lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs");
                if (!js && !lower.endsWith(".html") && !lower.endsWith(".htm")) continue;
                String text = decodeText(entry.getValue().read());
                String bridgeCheck = exemptClipboard(OPTIONAL_CLIPBOARD, text);
                bridgeCheck = exemptClipboard(OPTIONAL_CLIPBOARD_TRY, bridgeCheck);
                optionalClipboard |= !bridgeCheck.equals(text);
                if (BRIDGE.matcher(bridgeCheck).find()) return unsupported(manifest, id, location +
                        "Web application requires an Android bridge (Cordova, Capacitor or a native JavaScript interface).", outputDir);
                if (LOCAL_API.matcher(text).find()) return unsupported(manifest, id, location +
                        "Web application uses a local /api/ backend that is unavailable when launched from a file.", outputDir);
                if (!js) {
                    List<HtmlTag> tags = htmlTags(text);
                    WebLink base = webBase(tags, name, root);
                    for (HtmlTag tag : tags) {
                        if (!tag.name().equals("script")) continue;
                        HtmlAttribute src = tag.attribute("src");
                        if (src == null) continue;
                        WebLink link = resolveLink(src.value(), base, root);
                        if (!link.external() && (link.path() == null || !assets.containsKey(link.path()))) {
                            return unsupported(manifest, id, location +
                                    "Missing JavaScript resource " + src.value() + " required to launch the page.", outputDir);
                        }
                    }
                }
            }
            checkFileDirectoryConflicts(names, names);
            String details = adapterDir == null
                    ? "Found APK web resources: " + root + main + ". "
                    : "Uses explicitly selected local web adapter (" + main + "). ";
            details += "The installation package includes remote-control navigation.";
            if (optionalClipboard) details += " Optional Android clipboard bridge skipped; the browser clipboard fallback is available.";
            Analysis analysis = new Analysis(manifest.packageName(), manifest.version(), manifest.title(), id,
                    adapterDir == null ? "Web" : "Adapter", details);
            if (outputDir == null) return new Result(analysis, null);
            Map<String, byte[]> files = new LinkedHashMap<>();
            for (var entry : assets.entrySet()) files.put(entry.getKey(), entry.getValue().read());
            adaptWeb(files, root, main);
            return new Result(analysis, Ipk.write(analysis, files, outputDir));
        } catch (ZipException | CharacterCodingException e) {
            throw new IOException("APK is corrupt or uses an invalid archive format.", e);
        }
    }

    private static Result unsupported(AndroidManifest.Manifest manifest, String id, String details, Path outputDir) {
        if (outputDir != null) throw new UnsupportedOperationException(details);
        return new Result(new Analysis(manifest.packageName(), manifest.version(), manifest.title(), id, "Unsupported", details), null);
    }

    @FunctionalInterface
    private interface ReadBytes { byte[] read() throws IOException; }
    private record Asset(long size, ReadBytes source) {
        byte[] read() throws IOException { return source.read(); }
    }

    private static String entryName(Map<String, ?> entries) {
        for (String name : ENTRY_NAMES) if (entries.containsKey(name)) return name;
        return null;
    }

    private static String selectRoot(String webRoot, Map<String, ZipEntry> entries) throws IOException {
        if (webRoot != null) {
            String root = webRoot.endsWith("/") ? webRoot.substring(0, webRoot.length() - 1) : webRoot;
            validatePath(root);
            if (!root.equals("assets") && !root.startsWith("assets/")) throw new IOException("Web root must be inside assets/.");
            root += "/";
            for (String main : ENTRY_NAMES) if (entries.containsKey(root + main)) return root;
            throw new IOException("Directory " + root + " does not contain index.html or index.htm.");
        }
        for (String root : WEB_ROOTS) for (String main : ENTRY_NAMES) if (entries.containsKey(root + main)) return root;
        return null;
    }

    private static Map<String, ZipEntry> validate(ZipFile zip, List<Integer> fileTypes) throws IOException {
        if (zip.size() > ZipMetadata.MAX_ENTRIES || zip.size() != fileTypes.size()) throw new IOException("Invalid APK entry count.");
        Set<String> paths = new HashSet<>();
        Map<String, ZipEntry> files = new LinkedHashMap<>();
        long total = 0;
        int index = 0;
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String path = entry.getName();
            boolean folder = entry.isDirectory();
            if (folder) path = path.substring(0, path.length() - 1);
            validatePath(path);
            if (!paths.add(path)) throw new IOException("APK contains duplicate paths.");
            int kind = fileTypes.get(index++);
            if ((kind != 0 && kind != 0x8000 && kind != 0x4000) ||
                    (kind == 0x4000 && !folder) || (kind == 0x8000 && folder)) {
                throw new IOException("APK contains an invalid file type.");
            }
            long size = entry.getSize();
            if (size < 0 || size > MAX_ENTRY || (total += size) > MAX_ARCHIVE) {
                throw new IOException("Uncompressed APK exceeds the permitted size.");
            }
            if (!folder) files.put(path, entry);
        }
        checkFileDirectoryConflicts(paths, files.keySet());
        return files;
    }

    private static void checkFileDirectoryConflicts(Set<String> paths, Set<String> files) throws IOException {
        for (String path : paths) {
            for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
                if (files.contains(path.substring(0, slash))) throw new IOException("File and directory paths conflict.");
            }
        }
    }

    static void validatePath(String path) throws IOException {
        if (path.isEmpty() || path.length() > 1024 || path.contains("\\") || path.contains(":") ||
                path.codePoints().anyMatch(Character::isISOControl)) throw new IOException("Unsafe archive path.");
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new IOException("Unsafe archive path.");
        }
    }

    private static byte[] bytes(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream input = zip.getInputStream(entry)) {
            byte[] data = boundedRead(input, entry.getSize());
            CRC32 crc = new CRC32();
            crc.update(data);
            if (crc.getValue() != entry.getCrc()) throw new IOException("APK entry checksum mismatch.");
            return data;
        }
    }

    private static byte[] boundedRead(InputStream source, long size) throws IOException {
        if (size < 0 || size > MAX_ENTRY) throw new IOException("File exceeds the permitted size.");
        byte[] data = new byte[(int) size];
        if (source.readNBytes(data, 0, data.length) != data.length || source.read() != -1) throw new IOException("Actual file size differs from the declared size.");
        return data;
    }

    private static Map<String, Asset> adapterAssets(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        for (Path parent = root; parent != null; parent = parent.getParent()) {
            if (!safeAttributes(parent).isDirectory()) throw new IOException("Adapter path is not a directory.");
        }
        Map<String, Asset> files = new LinkedHashMap<>();
        long total = 0;
        int count = 0;
        try (var walk = Files.walk(root)) {
            var iterator = walk.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (++count > ZipMetadata.MAX_ENTRIES) throw new IOException("Adapter contains too many entries.");
                var attrs = safeAttributes(path);
                if (path.equals(root)) continue;
                String name = root.relativize(path).toString().replace(java.io.File.separatorChar, '/');
                validatePath(name);
                if (attrs.isDirectory()) continue;
                if (!attrs.isRegularFile()) throw new IOException("Adapter contains an invalid file type.");
                long size = attrs.size();
                if (size > MAX_ENTRY || (total += size) > MAX_WEB) throw new IOException("Adapter exceeds the permitted size.");
                files.put(name, new Asset(size, () -> {
                    for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
                        if (!safeAttributes(parent).isDirectory()) throw new IOException("Adapter path is not a directory.");
                    }
                    if (!safeAttributes(path).isRegularFile()) throw new IOException("Adapter file type changed.");
                    try (InputStream source = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                        return boundedRead(source, size);
                    }
                }));
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        return files;
    }

    private static BasicFileAttributes safeAttributes(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) throw new IOException("Adapter must not contain symbolic links or special files.");
        return attrs;
    }

    private static void validateWebSize(Map<String, Asset> assets) throws IOException {
        long total = 0;
        for (Asset asset : assets.values()) if ((total += asset.size()) > MAX_WEB) throw new IOException("Web resources exceed 256 MB.");
    }

    private static boolean fitsPackagePath(String id, String name) {
        String path = "./usr/palm/applications/" + id + "/" + name;
        if (path.length() > 255 || path.chars().anyMatch(c -> c > 127)) return false;
        if (path.length() <= 100) return true;
        for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
            if (slash <= 155 && path.length() - slash - 1 <= 100) return true;
        }
        return false;
    }

    private static String webId(String packageName) {
        String slug = packageName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.]", "-").replace('.', '-');
        if (slug.length() > 55) slug = slug.substring(0, 55);
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(packageName.getBytes(StandardCharsets.UTF_8)));
            return "local.tvport.web." + slug + ".p" + hash.substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Pattern insensitive(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    private static String utf8(byte[] data) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
    }

    private static String decodeText(byte[] data) {
        if (data.length >= 4 && data[0] == (byte) 0xff && data[1] == (byte) 0xfe && data[2] == 0 && data[3] == 0) {
            return new String(data, Charset.forName("UTF-32LE"));
        }
        if (data.length >= 4 && data[0] == 0 && data[1] == 0 && data[2] == (byte) 0xfe && data[3] == (byte) 0xff) {
            return new String(data, Charset.forName("UTF-32BE"));
        }
        if (data.length >= 2 && data[0] == (byte) 0xff && data[1] == (byte) 0xfe) return new String(data, StandardCharsets.UTF_16LE);
        if (data.length >= 2 && data[0] == (byte) 0xfe && data[1] == (byte) 0xff) return new String(data, StandardCharsets.UTF_16BE);
        return new String(data, StandardCharsets.UTF_8);
    }

    private static String exemptClipboard(Pattern pattern, String text) {
        return replace(pattern, text, match -> match.group().replace("AndroidBridge", "OptionalClipboardObject"));
    }

    private static String withoutSuffix(String path) {
        int end = path.length();
        int query = path.indexOf('?');
        int hash = path.indexOf('#');
        if (query >= 0) end = Math.min(end, query);
        if (hash >= 0) end = Math.min(end, hash);
        return path.substring(0, end);
    }

    private static String replace(Pattern pattern, String text, Function<MatchResult, String> replacement) {
        return pattern.matcher(text).replaceAll(match -> Matcher.quoteReplacement(replacement.apply(match)));
    }

    private record HtmlAttribute(String name, String value, int start, int end) {}

    private record HtmlTag(String name, int start, int end, List<HtmlAttribute> attributes) {
        HtmlAttribute attribute(String name) {
            for (HtmlAttribute attribute : attributes) if (attribute.name().equals(name)) return attribute;
            return null;
        }
    }

    private record WebLink(boolean external, String path, String suffix) {}

    /** Read actual start tags, skipping comments, closing tags and raw-text contents. */
    private static List<HtmlTag> htmlTags(String text) {
        List<HtmlTag> tags = new ArrayList<>();
        Matcher names = TAG_NAME.matcher(text);
        Matcher attributes = ATTRIBUTE.matcher(text);
        int position = 0;
        while ((position = text.indexOf('<', position)) >= 0) {
            if (text.startsWith("<!--", position)) {
                int end = text.indexOf("-->", position + 4);
                if (end < 0) break;
                position = end + 3;
                continue;
            }
            names.region(position, text.length());
            if (!names.lookingAt()) {
                position++;
                continue;
            }
            String name = names.group(1).toLowerCase(Locale.ROOT);
            int end = tagEnd(text, names.end());
            if (end < 0) break;
            boolean closing = text.charAt(position + 1) == '/';
            if (!closing) {
                List<HtmlAttribute> values = new ArrayList<>();
                attributes.region(names.end(), end - 1);
                while (attributes.find()) {
                    int group = attributes.group(2) != null ? 2 : attributes.group(3) != null ? 3 : 4;
                    if (attributes.group(group) != null) values.add(new HtmlAttribute(
                            attributes.group(1).toLowerCase(Locale.ROOT), attributes.group(group),
                            attributes.start(group), attributes.end(group)));
                }
                tags.add(new HtmlTag(name, position, end, values));
            }
            position = end;
            if (!closing && RAW_TEXT_TAGS.contains(name)) {
                Matcher close = insensitive("</" + name + "(?=[\\s>/])").matcher(text);
                close.region(position, text.length());
                if (!close.find()) break;
                position = close.start();
            }
        }
        return tags;
    }

    private static int tagEnd(String text, int start) {
        char quote = 0;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '>') {
                return i + 1;
            }
        }
        return -1;
    }

    private static WebLink webBase(List<HtmlTag> tags, String document, String root) {
        WebLink original = new WebLink(false, document, "");
        for (HtmlTag tag : tags) {
            if (!tag.name().equals("base")) continue;
            HtmlAttribute href = tag.attribute("href");
            if (href != null) return resolveLink(href.value(), original, root);
        }
        return original;
    }

    private static WebLink resolveLink(String value, WebLink base, String root) {
        String url = value.strip();
        String path = withoutSuffix(url);
        String suffix = url.substring(path.length());
        boolean android = path.regionMatches(true, 0, ANDROID_ASSET, 0, ANDROID_ASSET.length());
        if (!android && (path.startsWith("//") || path.matches("(?i)[a-z][a-z0-9+.-]*:.*"))) {
            if (path.regionMatches(true, 0, "file:", 0, 5)) return new WebLink(false, null, suffix);
            return new WebLink(true, null, suffix);
        }
        if (base.external()) {
            return android ? new WebLink(false, null, suffix) : new WebLink(true, null, suffix);
        }
        if (base.path() == null) return new WebLink(false, null, suffix);
        try {
            String encoded = android ? path.substring(ANDROID_ASSET.length()) : path;
            String decoded = new URI(encoded.replace(" ", "%20")).getPath();
            if (decoded == null || decoded.indexOf('\\') >= 0) return new WebLink(false, null, suffix);
            String candidate;
            if (android) {
                String full = normalizeLinkPath("assets/" + decoded);
                candidate = full != null && full.startsWith(root) ? full.substring(root.length()) : null;
            } else if (decoded.isEmpty()) {
                candidate = base.path();
            } else if (decoded.startsWith("/")) {
                candidate = normalizeLinkPath(decoded.substring(1));
            } else {
                candidate = normalizeLinkPath(directory(base.path()) + decoded);
            }
            return new WebLink(false, candidate, suffix);
        } catch (URISyntaxException e) {
            return new WebLink(false, null, suffix);
        }
    }

    private static String directory(String path) {
        return path.substring(0, path.lastIndexOf('/') + 1);
    }

    private static String normalizeLinkPath(String path) {
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) return null;
                parts.removeLast();
            } else {
                parts.add(part);
            }
        }
        String result = String.join("/", parts);
        if (!result.isEmpty() && (path.endsWith("/") || path.endsWith("/.") || path.endsWith("/.."))) result += "/";
        return result;
    }

    private static String relativeUrl(String fromDirectory, WebLink link) {
        String target = "../".repeat((int) fromDirectory.chars().filter(ch -> ch == '/').count()) + link.path();
        if (target.isEmpty()) target = "./";
        try {
            return new URI(null, null, target, null).toASCIIString() + link.suffix();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static boolean rootLink(String value) {
        String url = value.strip();
        return (url.startsWith("/") && !url.startsWith("//")) ||
                url.regionMatches(true, 0, ANDROID_ASSET, 0, ANDROID_ASSET.length());
    }

    private record HtmlEdit(int start, int end, String replacement) {}

    private static String rewriteHtmlLinks(String text, String name, String root, Map<String, byte[]> files) {
        List<HtmlTag> tags = htmlTags(text);
        WebLink base = webBase(tags, name, root);
        if (base.external() || base.path() == null) return text;
        List<HtmlEdit> edits = new ArrayList<>();
        boolean firstBase = true;
        for (HtmlTag tag : tags) {
            if (tag.name().equals("base")) {
                HtmlAttribute href = tag.attribute("href");
                if (firstBase && href != null) {
                    firstBase = false;
                    if (rootLink(href.value())) {
                        edits.add(new HtmlEdit(href.start(), href.end(), relativeUrl(directory(name), base)));
                    }
                }
                continue;
            }
            for (HtmlAttribute attribute : tag.attributes()) {
                if (!URL_ATTRIBUTES.contains(attribute.name()) || !rootLink(attribute.value())) continue;
                WebLink target = resolveLink(attribute.value(), base, root);
                if (target.path() != null && files.containsKey(target.path())) {
                    edits.add(new HtmlEdit(attribute.start(), attribute.end(), relativeUrl(directory(base.path()), target)));
                }
            }
        }
        StringBuilder rewritten = new StringBuilder(text);
        for (HtmlEdit edit : edits.reversed()) rewritten.replace(edit.start(), edit.end(), edit.replacement());
        return rewritten.toString();
    }

    private static void adaptWeb(Map<String, byte[]> files, String root, String main) {
        for (var entry : files.entrySet()) {
            String name = entry.getKey();
            String lower = name.toLowerCase(Locale.ROOT);
            boolean html = lower.endsWith(".html") || lower.endsWith(".htm");
            if (!html && !lower.endsWith(".css")) continue;
            String text;
            try {
                text = utf8(entry.getValue());
            } catch (CharacterCodingException e) {
                if (name.equals(main)) throw new UnsupportedOperationException("HTML must be encoded in UTF-8.");
                continue;
            }
            String original = text;
            WebLink base = html ? webBase(htmlTags(text), name, root) : new WebLink(false, name, "");
            if (html) text = rewriteHtmlLinks(text, name, root, files);
            if (!base.external() && base.path() != null) {
                Function<MatchResult, String> rootCss = match -> {
                    WebLink link = resolveLink("/" + match.group(2), base, root);
                    return link.path() != null && files.containsKey(link.path())
                            ? match.group(1) + relativeUrl(directory(base.path()), link) : match.group();
                };
                Function<MatchResult, String> androidCss = match -> {
                    WebLink link = resolveLink(ANDROID_ASSET + match.group(2), base, root);
                    return link.path() != null && files.containsKey(link.path())
                            ? match.group(1) + relativeUrl(directory(base.path()), link) : match.group();
                };
                text = replace(ANDROID_CSS, text, androidCss);
                text = replace(ROOT_CSS, text, rootCss);
            }
            if (name.equals(main)) text = injectRemote(text);
            if (!text.equals(original)) entry.setValue(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int skipPreamble(String text, int start, boolean allowDoctype) {
        int position = start;
        while (position < text.length()) {
            char ch = text.charAt(position);
            if (Character.isWhitespace(ch) || ch == '\uFEFF') {
                position++;
            } else if (text.startsWith("<!--", position)) {
                int end = text.indexOf("-->", position + 4);
                if (end < 0) break;
                position = end + 3;
            } else if (allowDoctype && text.regionMatches(true, position, "<!doctype", 0, 9)) {
                int end = tagEnd(text, position + 9);
                if (end < 0) break;
                position = end;
                allowDoctype = false;
            } else {
                break;
            }
        }
        return position;
    }

    private static String injectRemote(String text) {
        List<HtmlTag> tags = htmlTags(text);
        int position = skipPreamble(text, 0, true);
        HtmlTag html = tags.stream().filter(tag -> tag.name().equals("html") && tag.start() == position).findFirst().orElse(null);
        int headPosition = html == null ? position : skipPreamble(text, html.end(), false);
        HtmlTag head = tags.stream().filter(tag -> tag.name().equals("head") && tag.start() == headPosition).findFirst().orElse(null);
        if (head != null) return insert(text, head.end(), REMOTE_SCRIPT);
        if (html != null) return insert(text, html.end(), "<head>" + REMOTE_SCRIPT + "</head>");
        return insert(text, position, REMOTE_SCRIPT);
    }

    private static String insert(String text, int offset, String value) {
        return text.substring(0, offset) + value + text.substring(offset);
    }

    private static final String REMOTE_SCRIPT = """
            <script>
            (function(){
             function available(el){var r=el.getBoundingClientRect();return r.width>0&&r.height>0&&!el.disabled;}
             window.addEventListener('keydown', function(e){
               if(e.defaultPrevented||e.altKey||e.ctrlKey||e.metaKey)return;
               var k=e.keyCode, cur=document.activeElement;
               if(k!==37&&k!==38&&k!==39&&k!==40)return;
               if(cur&&/^(INPUT|TEXTAREA|SELECT)$/.test(cur.tagName))return;
               var all=Array.prototype.filter.call(document.querySelectorAll('a[href],button,input,select,textarea,[tabindex]:not([tabindex="-1"])'),available);
               if(!all.length)return;
               if(all.indexOf(cur)<0){all[0].focus();e.preventDefault();return;}
               var a=cur.getBoundingClientRect(), x=a.left+a.width/2,y=a.top+a.height/2,best=null,score=Infinity;
               all.forEach(function(el){if(el===cur)return;var r=el.getBoundingClientRect(),dx=r.left+r.width/2-x,dy=r.top+r.height/2-y;
                 var forward=k===37?-dx:k===39?dx:k===38?-dy:dy,side=k===37||k===39?Math.abs(dy):Math.abs(dx);
                 if(forward>0&&forward+side*2<score){score=forward+side*2;best=el;}
               });
               if(best){best.focus();e.preventDefault();}
             });
            })();
            </script>
            """;
}
