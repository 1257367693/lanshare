package com.lanshare.app;

import java.util.LinkedHashMap;
import java.util.Map;

/** 极简 JSON 工具：服务端只产出扁平对象，解析也只处理扁平对象，够用且零依赖。 */
final class Json {

    private Json() {
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.toString();
    }

    /** obj("k1", v1, "k2", v2 ...)；值支持 String / Number / Boolean / null。 */
    static String obj(Object... kv) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) b.append(',');
            b.append('"').append(esc(String.valueOf(kv[i]))).append("\":");
            Object v = kv[i + 1];
            if (v == null) {
                b.append("null");
            } else if (v instanceof Number || v instanceof Boolean) {
                b.append(v.toString());
            } else if (v instanceof Raw) {
                b.append(((Raw) v).text);
            } else {
                b.append('"').append(esc(v.toString())).append('"');
            }
        }
        return b.append('}').toString();
    }

    /** 原样嵌入的片段（数组 / 嵌套对象）。 */
    static final class Raw {
        final String text;

        Raw(String t) {
            this.text = t;
        }
    }

    static Raw raw(String s) {
        return new Raw(s);
    }

    static String arr(String... jsonItems) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < jsonItems.length; i++) {
            if (i > 0) b.append(',');
            b.append("\"").append(esc(jsonItems[i])).append('"');
        }
        return b.append(']').toString();
    }

    /** 解析扁平 JSON 对象为字符串映射（数字/布尔转成字符串）。 */
    static Map<String, String> parse(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        if (s == null) return out;
        int i = 0, n = s.length();
        while (i < n && s.charAt(i) != '{') i++;
        i++;
        while (i < n) {
            while (i < n && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == ',')) i++;
            if (i >= n || s.charAt(i) == '}') break;
            if (s.charAt(i) != '"') break;
            StringBuilder key = new StringBuilder();
            i = readString(s, i, key);
            while (i < n && s.charAt(i) != ':') i++;
            i++;
            while (i < n && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= n) break;
            String val;
            char c = s.charAt(i);
            if (c == '"') {
                StringBuilder v = new StringBuilder();
                i = readString(s, i, v);
                val = v.toString();
            } else if (c == '{' || c == '[') {
                val = "";
                char open = c, close = (c == '{') ? '}' : ']';
                int depth = 0;
                int start = i;
                while (i < n) {
                    char d = s.charAt(i);
                    if (d == '"') {
                        StringBuilder tmp = new StringBuilder();
                        i = readString(s, i, tmp);
                        continue;
                    }
                    if (d == open) depth++;
                    else if (d == close) {
                        depth--;
                        if (depth == 0) { i++; break; }
                    }
                    i++;
                }
                val = s.substring(start, Math.min(i, n));
                i = Math.max(i, start);
            } else {
                int start = i;
                while (i < n && ",}]".indexOf(s.charAt(i)) < 0) i++;
                val = s.substring(start, i).trim();
            }
            out.put(key.toString(), val);
        }
        return out;
    }

    private static int readString(String s, int i, StringBuilder out) {
        i++; // 跳过起始引号
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) {
                char e = s.charAt(i + 1);
                switch (e) {
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'u':
                        if (i + 5 < n) {
                            try {
                                out.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        break;
                    default: out.append(e);
                }
                i += 2;
                continue;
            }
            if (c == '"') return i + 1;
            out.append(c);
            i++;
        }
        return i;
    }
}
