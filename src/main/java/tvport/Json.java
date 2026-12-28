package tvport;

import java.util.Map;

final class Json {
    private Json() {}

    static String object(Map<String, ?> fields) {
        var result = new StringBuilder("{");
        for (var field : fields.entrySet()) {
            if (result.length() > 1) result.append(',');
            result.append(quote(field.getKey())).append(':');
            Object value = field.getValue();
            if (value instanceof String string) result.append(quote(string));
            else if (value instanceof Number || value instanceof Boolean) result.append(value);
            else if (value instanceof String[] strings) {
                result.append('[');
                for (int i = 0; i < strings.length; i++) {
                    if (i > 0) result.append(',');
                    result.append(quote(strings[i]));
                }
                result.append(']');
            } else if (value == null) result.append("null");
            else throw new IllegalArgumentException("Unsupported JSON field type");
        }
        return result.append('}').toString();
    }

    private static String quote(String value) {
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
