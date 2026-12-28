package tvport;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

final class Ipk {
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private static final Pattern VERSION = Pattern.compile("^\\s*([0-9]{1,9})(?:\\.([0-9]{1,9}))?(?:\\.([0-9]{1,9}))?");

    private Ipk() {}

    static Path write(Analysis analysis, Map<String, byte[]> source, Path destinationDirectory) throws IOException {
        String id = analysis.appId();
        String version = version(analysis.version());
        var files = new LinkedHashMap<>(source);
        String icon = icon(files, "icon.png", 80);
        String largeIcon = icon(files, "largeIcon.png", 130);
        files.put("appinfo.json", json(Map.ofEntries(
                Map.entry("id", id), Map.entry("version", version), Map.entry("vendor", "Local TvPort"),
                Map.entry("type", "web"), Map.entry("main", files.containsKey("index.html") ? "index.html" : "index.htm"),
                Map.entry("title", analysis.title()), Map.entry("icon", icon), Map.entry("largeIcon", largeIcon),
                Map.entry("resolution", "1920x1080"), Map.entry("disableBackHistoryAPI", analysis.mode().equals("Adapter"))
        )));
        byte[] packageInfo = json(Map.of("id", id, "version", version, "app", id,
                "services", new String[0], "package_format_version", 2));
        long installedSize = files.values().stream().mapToLong(bytes -> bytes.length).sum() + packageInfo.length;
        String controlText = """
                Package: %s
                Version: %s
                Architecture: all
                Installed-Size: %d
                webOS-Package-Format-Version: 2
                webOS-Packager-Version: %s
                Maintainer: Local TvPort
                Description: TvPort web application
                Section: misc
                Priority: optional
                """.formatted(id, version, installedSize, Main.VERSION);
        var data = new LinkedHashMap<String, byte[]>();
        data.put("./usr/palm/packages/" + id + "/packageinfo.json", packageInfo);
        files.forEach((name, bytes) -> data.put("./usr/palm/applications/" + id + "/" + name, bytes));

        Path destination = destinationDirectory.toAbsolutePath().normalize();
        Files.createDirectories(destination);
        Path temporary = Files.createTempFile(destination, ".tvport-", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temporary)) {
                output.write(ascii("!<arch>\n"));
                byte[] format = ascii("2.0\n");
                arHeader(output, "debian-binary", format.length);
                output.write(format);
                writeTarMember(output, "control.tar.gz", Map.of("./control", utf8(controlText)), destination);
                writeTarMember(output, "data.tar.gz", data, destination);
            }
            String base = id + "_" + version + "_all";
            for (int attempt = 0; attempt <= 10_000; attempt++) {
                String suffix = attempt == 0 ? "" : "_" + attempt;
                Path target = destination.resolve(base + suffix + ".ipk");
                try {
                    publish(temporary, target);
                    return target;
                } catch (FileAlreadyExistsException ignored) {
                    // Pick another name without modifying an existing package.
                }
            }
            throw new IOException("Unable to find an unused IPK filename.");
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void publish(Path source, Path target) throws IOException {
        try {
            Files.createLink(target, source);
            return;
        } catch (FileAlreadyExistsException ex) {
            throw ex;
        } catch (UnsupportedOperationException | IOException ignored) {
            // Some filesystems (including FAT) do not support hard links.
        }
        OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try (output) {
            Files.copy(source, output);
        } catch (IOException ex) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException cleanupError) {
                ex.addSuppressed(cleanupError);
            }
            throw ex;
        }
    }

    private static String version(String input) {
        var match = VERSION.matcher(input);
        if (!match.find()) return "1.0.0";
        String[] parts = new String[3];
        for (int i = 1; i <= 3; i++)
            parts[i - 1] = match.group(i) == null ? "0" : Integer.toString(Integer.parseInt(match.group(i)));
        return String.join(".", parts);
    }

    private static String icon(Map<String, byte[]> files, String name, int size) throws IOException {
        byte[] existing = files.get(name);
        if (existing != null && isPng(existing, size)) return name;
        String candidate = name;
        for (int n = 0; collides(files, candidate); n++)
            candidate = "tvport-" + n + "-" + name;
        files.put(candidate, createPng(size));
        return candidate;
    }

    private static boolean collides(Map<String, byte[]> files, String candidate) {
        String lower = candidate.toLowerCase(Locale.ROOT);
        return files.keySet().stream().map(path -> path.toLowerCase(Locale.ROOT))
                .anyMatch(path -> path.equals(lower) || path.startsWith(lower + "/"));
    }

    private static boolean isPng(byte[] bytes, int size) {
        if (bytes.length < 33 || !Arrays.equals(bytes, 0, 8, PNG_SIGNATURE, 0, 8)) return false;
        ByteBuffer header = ByteBuffer.wrap(bytes);
        if (header.getInt(8) != 13 || header.getInt(12) != 0x49484452
                || header.getInt(16) != size || header.getInt(20) != size) return false;
        if (!validPngChunks(bytes)) return false;
        try {
            var image = ImageIO.read(new ByteArrayInputStream(bytes));
            return image != null && image.getWidth() == size && image.getHeight() == size;
        } catch (IOException | RuntimeException ex) {
            return false;
        }
    }

    private static boolean validPngChunks(byte[] bytes) {
        ByteBuffer data = ByteBuffer.wrap(bytes);
        boolean hasImageData = false;
        int offset = PNG_SIGNATURE.length;
        while (offset <= bytes.length - 12) {
            int length = data.getInt(offset);
            int type = data.getInt(offset + 4);
            if (length < 0 || length > bytes.length - offset - 12) return false;
            var crc = new CRC32();
            crc.update(bytes, offset + 4, length + 4);
            if (crc.getValue() != Integer.toUnsignedLong(data.getInt(offset + length + 8))) return false;
            if (type == 0x49444154) hasImageData = true; // IDAT
            offset += length + 12;
            if (type == 0x49454e44) return length == 0 && hasImageData && offset == bytes.length; // IEND
        }
        return false;
    }

    private static void writeTarMember(OutputStream output, String name, Map<String, byte[]> files, Path destination)
            throws IOException {
        Path temporary = Files.createTempFile(destination, ".tvport-", ".tar.gz");
        try {
            try (var gzip = new GZIPOutputStream(Files.newOutputStream(temporary))) {
                var directories = new HashSet<String>();
                for (var file : files.entrySet()) {
                    String path = file.getKey();
                    for (int slash = path.indexOf('/', 2); slash >= 0; slash = path.indexOf('/', slash + 1)) {
                        String directory = path.substring(0, slash + 1);
                        if (directories.add(directory)) tarEntry(gzip, directory, new byte[0], true);
                    }
                    tarEntry(gzip, path, file.getValue(), false);
                }
                gzip.write(new byte[1024]);
            }
            long length = Files.size(temporary);
            arHeader(output, name, length);
            Files.copy(temporary, output);
            if (length % 2 != 0) output.write('\n');
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void arHeader(OutputStream output, String name, long length) throws IOException {
        String header = String.format(Locale.ROOT, "%-16s%-12d%-6d%-6d%-8s%-10d\u0060\n",
                name, 0, 0, 0, "100644", length);
        if (header.length() != 60) throw new IOException("IPK archive member is too large.");
        output.write(ascii(header));
    }

    private static void tarEntry(OutputStream output, String path, byte[] contents, boolean directory) throws IOException {
        byte[] header = new byte[512];
        byte[] name = utf8(path);
        byte[] prefix = new byte[0];
        if (name.length > 100) {
            for (int slash = path.lastIndexOf('/', path.length() - 2); slash > 0;
                 slash = path.lastIndexOf('/', slash - 1)) {
                byte[] candidateName = utf8(path.substring(slash + 1));
                byte[] candidatePrefix = utf8(path.substring(0, slash));
                if (candidateName.length <= 100 && candidatePrefix.length <= 155) {
                    name = candidateName;
                    prefix = candidatePrefix;
                    break;
                }
            }
        }
        if (name.length > 100) throw new IOException("Path exceeds the USTAR filename limit: " + path);
        System.arraycopy(name, 0, header, 0, name.length);
        System.arraycopy(prefix, 0, header, 345, prefix.length);
        octal(header, 100, 8, directory ? 0755 : 0644);
        octal(header, 108, 8, 0);
        octal(header, 116, 8, 0);
        octal(header, 124, 12, contents.length);
        octal(header, 136, 12, 0);
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = (byte) (directory ? '5' : '0');
        System.arraycopy(ascii("ustar\0" + "00"), 0, header, 257, 8);
        long checksum = 0;
        for (byte value : header) checksum += Byte.toUnsignedInt(value);
        octal(header, 148, 7, checksum);
        output.write(header);
        output.write(contents);
        int padding = (512 - contents.length % 512) % 512;
        if (padding != 0) output.write(new byte[padding]);
    }

    private static void octal(byte[] header, int offset, int width, long value) throws IOException {
        String digits = Long.toOctalString(value);
        if (digits.length() >= width) throw new IOException("USTAR numeric field overflow.");
        byte[] bytes = ascii("0".repeat(width - 1 - digits.length()) + digits);
        System.arraycopy(bytes, 0, header, offset, bytes.length);
        header[offset + width - 1] = 0;
    }

    private static byte[] createPng(int size) throws IOException {
        var png = new ByteArrayOutputStream();
        png.write(PNG_SIGNATURE);
        byte[] header = ByteBuffer.allocate(13).putInt(size).putInt(size)
                .put((byte) 8).put((byte) 2).array();
        pngChunk(png, "IHDR", header);
        var compressed = new ByteArrayOutputStream();
        try (var zlib = new DeflaterOutputStream(compressed)) {
            byte[] row = new byte[size * 3 + 1];
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    double u = (double) x / size, v = (double) y / size;
                    boolean frame = u > .17 && u < .83 && v > .23 && v < .73
                            && (u < .21 || u > .79 || v < .27 || v > .69);
                    boolean foot = v > .76 && v < .80 && u > .36 && u < .64;
                    boolean play = u > .43 && u < .64 && Math.abs(v - .48) < (0.64 - u) * .68;
                    int p = x * 3 + 1;
                    row[p] = (byte) (frame || foot || play ? 238 : 14 + u * 21);
                    row[p + 1] = (byte) (frame || foot || play ? 248 : 28 + v * 31);
                    row[p + 2] = (byte) (frame || foot || play ? 252 : 57 + u * 35);
                }
                zlib.write(row);
            }
        }
        pngChunk(png, "IDAT", compressed.toByteArray());
        pngChunk(png, "IEND", new byte[0]);
        return png.toByteArray();
    }

    private static void pngChunk(OutputStream output, String type, byte[] contents) throws IOException {
        var stream = new DataOutputStream(output);
        byte[] tag = ascii(type);
        stream.writeInt(contents.length);
        stream.write(tag);
        stream.write(contents);
        var crc = new CRC32();
        crc.update(tag);
        crc.update(contents);
        stream.writeInt((int) crc.getValue());
    }

    private static byte[] json(Map<String, ?> fields) {
        return utf8(Json.object(fields));
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
