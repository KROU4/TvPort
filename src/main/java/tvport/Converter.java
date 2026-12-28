package tvport;

import java.io.IOException;
import java.io.InputStream;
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
    private static final Pattern ROOT_SCRIPT = insensitive("<script\\b[^>]*?\\ssrc\\s*=\\s*(?:[\"']/(?!/)([^\"']+)[\"']|/(?!/)([^\\s>]+))");
    private static final Pattern UNQUOTED_ROOT_SCRIPT = insensitive("(<script\\b[^>]*?\\ssrc\\s*=\\s*)/(?!/)([^\\s>]+)");

    private static final Pattern ABSOLUTE_ATTRIBUTE = insensitive("(\\b(?:src|href|poster|action)\\s*=\\s*[\"'])/(?!/)([^\"']+)");
    private static final Pattern ROOT_CSS = insensitive("(url\\(\\s*[\"']?)/(?!/)([^\\s\"')]+)");
    private static final Pattern ANDROID_ATTRIBUTE = insensitive("(\\b(?:src|href|poster|action)\\s*=\\s*[\"'])file:///android_asset/([^\"']*)");
    private static final Pattern ANDROID_CSS = insensitive("(url\\(\\s*[\"']?)file:///android_asset/([^\\s\"')]+)");
    private static final Pattern ANDROID_BASE = insensitive("(<base\\b[^>]*\\bhref\\s*=\\s*[\"'])file:///android_asset/([^\"']*)(?=[\"'])");
    private static final Pattern ROOT_BASE = insensitive("(<base\\b[^>]*\\bhref\\s*=\\s*[\"'])/([\"'])");
    private static final Pattern HEAD = insensitive("<head\\b[^>]*>");
    private static final Pattern HTML = insensitive("<html\\b[^>]*>");
    private static final Pattern DOCTYPE = insensitive("^\\uFEFF?\\s*<!doctype\\b[^>]*>");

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
                root = selectRoot(webRoot, entries);
                if (root == null) return unsupported(manifest, id,
                        "APK does not contain a supported web application. Native Android code cannot run on webOS.", outputDir);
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
                boolean js = lower.endsWith(".js");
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
                    Matcher scripts = ROOT_SCRIPT.matcher(text);
                    while (scripts.find()) {
                        String path = withoutSuffix(scripts.group(1) != null ? scripts.group(1) : scripts.group(2));
                        if (!assets.containsKey(path)) return unsupported(manifest, id, location +
                                "Missing JavaScript resource /" + path + " required to launch the page.", outputDir);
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
            String relative = "../".repeat((int) name.chars().filter(ch -> ch == '/').count());
            Function<MatchResult, String> rootLink = match -> {
                String path = match.group(2);
                return files.containsKey(withoutSuffix(path)) ? match.group(1) + relative + path : match.group();
            };
            Function<MatchResult, String> androidLink = match -> {
                String path = "assets/" + match.group(2);
                if (!path.startsWith(root)) return match.group();
                String local = path.substring(root.length());
                return files.containsKey(withoutSuffix(local)) ? match.group(1) + relative + local : match.group();
            };
            if (html) {
                text = replace(ANDROID_BASE, text, match -> ("assets/" + match.group(2)).equals(root)
                        ? match.group(1) + (relative.isEmpty() ? "./" : relative) : match.group());
                text = replace(ANDROID_ATTRIBUTE, text, androidLink);
                text = replace(ABSOLUTE_ATTRIBUTE, text, rootLink);
                text = replace(UNQUOTED_ROOT_SCRIPT, text, rootLink);
                text = ROOT_BASE.matcher(text).replaceAll("$1./$2");
            }
            text = replace(ANDROID_CSS, text, androidLink);
            text = replace(ROOT_CSS, text, rootLink);
            if (name.equals(main)) text = injectRemote(text);
            if (!text.equals(original)) entry.setValue(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String injectRemote(String text) {
        Matcher head = HEAD.matcher(text);
        if (head.find()) return insert(text, head.end(), REMOTE_SCRIPT);
        Matcher html = HTML.matcher(text);
        if (html.find()) return insert(text, html.end(), "<head>" + REMOTE_SCRIPT + "</head>");
        Matcher doctype = DOCTYPE.matcher(text);
        return insert(text, doctype.find() ? doctype.end() : 0, REMOTE_SCRIPT);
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
