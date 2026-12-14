import java.util.*;
import java.util.stream.Collectors;

/** 模型接口使用的 JSON 值读写。 */
final class Json {
    private final String input;
    private int pos;

    Json(String input) {
        this.input = input;
    }

    static String encode(Object obj) {
        if (obj instanceof Map<?,?> map)
            return map.entrySet().stream().map(e -> encode(e.getKey())+":"+encode(e.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
        if (obj instanceof List<?> list)
            return list.stream().map(Json::encode).collect(Collectors.joining(",", "[", "]"));
        if (obj instanceof String s) {
            var out = new StringBuilder("\"");
            for (char c : s.toCharArray()) {
                if (c == '"' || c == '\\') out.append('\\').append(c);
                else if (c < 32) out.append(String.format("\\u%04x",(int)c));
                else out.append(c);
            }
            return out.append('"').toString();
        }
        return String.valueOf(obj);
    }

    private char next() {
        while (Character.isWhitespace(input.charAt(pos))) pos++;
        return input.charAt(pos++);
    }

    Object read(int depth) {
        if (depth > 64) throw new IllegalArgumentException();
        char ch = next();
        if (ch == '"') {
            var result = new StringBuilder();
            while ((ch = input.charAt(pos++)) != '"') {
                if (ch == '\\') {
                    ch = input.charAt(pos++);
                    if (ch == 'u') {
                        ch = (char) Integer.parseInt(input.substring(pos,pos+4),16);
                        pos += 4;
                    } else ch = "\"\\/\b\f\n\r\t".charAt("\"\\/bfnrt".indexOf(ch));
                }
                result.append(ch);
            }
            return result.toString();
        }
        if (ch == '{' || ch == '[') {
            boolean object = ch == '{';
            char end = object ? '}' : ']';
            var map = new HashMap<String,Object>();
            var array = new ArrayList<>();
            if (next() != end) {
                pos--;
                do {
                    if (object) {
                        String name = (String)read(depth+1);
                        if (next() != ':') throw new IllegalArgumentException();
                        map.put(name, read(depth+1));
                    } else array.add(read(depth+1));
                } while ((ch = next()) == ',');
                if (ch != end) throw new IllegalArgumentException();
            }
            return object ? map : array;
        }
        int start = pos-1;
        while (pos < input.length() && ",]} \n\r\t".indexOf(input.charAt(pos)) < 0) pos++;
        String value = input.substring(start,pos);
        return switch (value) {
            case "null" -> null;
            case "true","false" -> Boolean.valueOf(value);
            default -> Double.valueOf(value);
        };
    }
}
