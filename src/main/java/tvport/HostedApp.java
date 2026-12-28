package tvport;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Builds a launcher for a URL explicitly declared in a Capacitor configuration. */
final class HostedApp {
    private static final int MAX_CONFIG_BYTES = 256 * 1024;
    private static final int MAX_JSON_DEPTH = 32;
    private static final Set<String> RESERVED_SUFFIXES = Set.of("localhost", "local", "internal", "intranet",
            "home", "lan", "corp", "private", "test", "example", "invalid", "onion", "alt", "arpa");
    private static final String HTML = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; base-uri 'none'; form-action 'none'">
            <meta name="referrer" content="no-referrer">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Hosted application</title></head>
            <body><h1>Hosted application</h1><p>Opening the configured website.</p>
            <p><a href="%s" rel="noreferrer">Open the website</a></p>
            <script src="launch.js"></script></body></html>
            """;

    private HostedApp() {}

    static String origin(byte[] config) throws IOException {
        if (config == null) return null;
        if (config.length > MAX_CONFIG_BYTES) throw new IOException("Capacitor configuration exceeds the size limit.");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(config)).toString();
        var parsed = new Parser(text).parse();
        if (!(parsed instanceof Map<?, ?> root)) throw new IOException("Invalid Capacitor configuration.");
        if (!root.containsKey("server")) return null;
        if (!(root.get("server") instanceof Map<?, ?> server)) throw new IOException("Invalid Capacitor server configuration.");
        if (!server.containsKey("url")) return null;
        if (!(server.get("url") instanceof String url)) throw unsupportedUrl();
        return validate(url);
    }

    static Map<String, byte[]> files(String url) {
        String safe = validate(url);
        Map<String, byte[]> files = new LinkedHashMap<>();
        String href = safe.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
        files.put("index.html", HTML.formatted(href).getBytes(StandardCharsets.UTF_8));
        files.put("launch.js", ("window.location.replace(" + Json.quote(safe) + ");\n").getBytes(StandardCharsets.UTF_8));
        return files;
    }

    private static String validate(String url) {
        if (url == null || url.length() > 4096 || url.indexOf('\\') >= 0
                || url.codePoints().anyMatch(c -> c <= 0x20 || (c >= 0x7f && c <= 0x9f)
                        || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE))) throw unsupportedUrl();
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException exception) {
            throw unsupportedUrl();
        }
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || (uri.getPort() != -1 && uri.getPort() != 443))
            throw unsupportedUrl();
        // Match the exact authority so alternate port or host representations cannot change the destination.
        if (!uri.getRawAuthority().equals(host + (uri.getPort() == 443 ? ":443" : ""))) throw unsupportedUrl();
        String[] labels = host.toLowerCase(Locale.ROOT).split("\\.", -1);
        String suffix = labels[labels.length - 1];
        if (labels.length < 2 || host.length() > 253 || RESERVED_SUFFIXES.contains(suffix)
                || !suffix.matches("(?:[a-z]{2,63}|xn--[a-z0-9][a-z0-9-]*[a-z0-9])")) throw unsupportedUrl();
        for (String label : labels) {
            if (!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) throw unsupportedUrl();
        }
        return uri.toASCIIString();
    }

    private static UnsupportedOperationException unsupportedUrl() {
        return new UnsupportedOperationException("Capacitor server.url must declare a public HTTPS domain without credentials, query or fragment.");
    }

    /** A bounded JSON reader that rejects duplicate member names even when they use escaped spelling. */
    private static final class Parser {
        private final String text;
        private int position;

        Parser(String text) { this.text = text; }

        Object parse() throws IOException {
            Object value = value(0);
            whitespace();
            if (position != text.length()) throw invalid();
            return value;
        }

        private Object value(int depth) throws IOException {
            if (depth > MAX_JSON_DEPTH) throw invalid();
            whitespace();
            if (position == text.length()) throw invalid();
            return switch (text.charAt(position)) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object(int depth) throws IOException {
            var result = new HashMap<String, Object>();
            expect('{');
            if (take('}')) return result;
            do {
                whitespace();
                String key = string();
                if (result.containsKey(key)) throw invalid();
                expect(':');
                result.put(key, value(depth + 1));
            } while (take(','));
            expect('}');
            return result;
        }

        private ArrayList<Object> array(int depth) throws IOException {
            var result = new ArrayList<Object>();
            expect('[');
            if (take(']')) return result;
            do {
                result.add(value(depth + 1));
            } while (take(','));
            expect(']');
            return result;
        }

        private String string() throws IOException {
            expect('"');
            var result = new StringBuilder();
            while (position < text.length()) {
                char character = text.charAt(position++);
                if (character == '"') return result.toString();
                if (character < 0x20) throw invalid();
                if (character == '\\') {
                    if (position == text.length()) throw invalid();
                    character = switch (text.charAt(position++)) {
                        case '"' -> '"';
                        case '\\' -> '\\';
                        case '/' -> '/';
                        case 'b' -> '\b';
                        case 'f' -> '\f';
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'u' -> unicode();
                        default -> throw invalid();
                    };
                }
                result.append(character);
            }
            throw invalid();
        }

        private char unicode() throws IOException {
            int code = 0;
            for (int i = 0; i < 4; i++) {
                if (position == text.length()) throw invalid();
                char ch = text.charAt(position++);
                int digit = "0123456789abcdef".indexOf(Character.toLowerCase(ch));
                if (digit < 0 || ch > 127) throw invalid();
                code = code * 16 + digit;
            }
            return (char) code;
        }

        private Object literal(String spelling, Object value) throws IOException {
            if (!text.startsWith(spelling, position)) throw invalid();
            position += spelling.length();
            return value;
        }

        private Object number() throws IOException {
            consume('-');
            if (!consume('0')) digits();
            if (consume('.')) digits();
            if (consume('e') || consume('E')) {
                if (!consume('+')) consume('-');
                digits();
            }
            // The caller only inspects strings; a distinct non-string value preserves the JSON type.
            return Boolean.FALSE;
        }

        private void digits() throws IOException {
            int start = position;
            while (position < text.length() && text.charAt(position) >= '0' && text.charAt(position) <= '9') position++;
            if (position == start) throw invalid();
        }

        private void whitespace() {
            while (position < text.length() && " \t\r\n".indexOf(text.charAt(position)) >= 0) position++;
        }

        private boolean consume(char expected) {
            if (position == text.length() || text.charAt(position) != expected) return false;
            position++;
            return true;
        }

        private boolean take(char expected) {
            whitespace();
            return consume(expected);
        }

        private void expect(char expected) throws IOException {
            if (!take(expected)) throw invalid();
        }

        private IOException invalid() { return new IOException("Invalid Capacitor JSON configuration."); }
    }
}
