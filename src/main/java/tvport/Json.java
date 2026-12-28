package tvport;

import java.util.Map;

final class Json {
    private Json() {}

    static String object(Map<String, ?> fields) {
        var result = new StringBuilder();
        append(result, fields);
        return result.toString();
    }

    private static void append(StringBuilder result, Object value) {
        if (result.length() > 16 * 1024 * 1024)
            throw new UnsupportedOperationException("The generated application exceeds the program size limit.");
        if (value instanceof Map<?, ?> fields) {
            result.append('{');
            boolean first = true;
            for (var field : fields.entrySet()) {
                if (!first) result.append(',');
                first = false;
                result.append(quote(field.getKey().toString())).append(':');
                append(result, field.getValue());
            }
            result.append('}');
        } else if (value instanceof Iterable<?> values) {
            result.append('[');
            boolean first = true;
            for (var item : values) {
                if (!first) result.append(',');
                first = false;
                append(result, item);
            }
            result.append(']');
        } else if (value != null && value.getClass().isArray()) {
            result.append('[');
            int length = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < length; i++) {
                if (i > 0) result.append(',');
                append(result, java.lang.reflect.Array.get(value, i));
            }
            result.append(']');
        } else if (value instanceof String string) result.append(quote(string));
        else if (value == null || value instanceof Number || value instanceof Boolean) result.append(value);
        else throw new IllegalArgumentException("Unsupported JSON field type");
    }

    static String quote(String value) {
        var result = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (character < 0x20 || Character.isSurrogate(character))
                        result.append(String.format("\\u%04x", (int) character));
                    else result.append(character);
                }
            }
        }
        return result.append('"').toString();
    }
}
