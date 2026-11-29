package ru.safeai.attestation;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small bounded parser for the local protocol: duplicate keys and malformed UTF-8 are rejected. */
final class StrictJson {
    private final String text;
    private int pos;

    private StrictJson(byte[] input) throws Exception {
        if (input.length > 131072) throw bad();
        text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(input)).toString();
    }

    static Map<?, ?> object(byte[] input) throws Exception {
        var p = new StrictJson(input);
        Object result = p.value(0);
        p.ws();
        if (p.pos != p.text.length() || !(result instanceof Map<?, ?> map)) throw bad();
        return map;
    }

    private Object value(int depth) {
        ws();
        if (depth > 16 || pos == text.length()) throw bad();
        char c = text.charAt(pos);
        if (c == '"') return string();
        if (c == '{') {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            if (take('}')) return map;
            do {
                ws();
                String key = string();
                if (map.containsKey(key) || !take(':')) throw bad();
                map.put(key, value(depth + 1));
            } while (take(','));
            if (!take('}')) throw bad();
            return map;
        }
        if (c == '[') {
            pos++;
            List<Object> items = new ArrayList<>();
            if (take(']')) return items;
            do { items.add(value(depth + 1)); } while (take(','));
            if (!take(']')) throw bad();
            return items;
        }
        for (String literal : List.of("true", "false", "null")) {
            if (text.startsWith(literal, pos)) {
                pos += literal.length();
                return switch (literal) { case "true" -> true; case "false" -> false; default -> null; };
            }
        }
        int start = pos;
        if (c == '-') pos++;
        if (pos == text.length()) throw bad();
        if (text.charAt(pos) == '0') pos++;
        else {
            if (!digit() || text.charAt(pos) == '0') throw bad();
            while (digit()) pos++;
        }
        boolean fractional = false;
        if (pos < text.length() && text.charAt(pos) == '.') {
            fractional = true;
            pos++;
            if (!digit()) throw bad();
            while (digit()) pos++;
        }
        if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
            fractional = true;
            pos++;
            if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) pos++;
            if (!digit()) throw bad();
            while (digit()) pos++;
        }
        String number = text.substring(start, pos);
        return fractional ? new java.math.BigDecimal(number) : Long.valueOf(number);
    }

    private boolean digit() {
        return pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9';
    }

    private String string() {
        if (pos == text.length() || text.charAt(pos++) != '"') throw bad();
        var b = new StringBuilder();
        while (pos < text.length()) {
            char c = text.charAt(pos++);
            if (c == '"') {
                // Reject unpaired UTF-16 surrogates, including ones introduced by escapes.
                for (int i = 0; i < b.length(); i++) {
                    char u = b.charAt(i);
                    if (Character.isHighSurrogate(u)) {
                        if (++i >= b.length() || !Character.isLowSurrogate(b.charAt(i))) throw bad();
                    } else if (Character.isLowSurrogate(u)) throw bad();
                }
                return b.toString();
            }
            if (c < 32) throw bad();
            if (c == '\\') {
                if (pos == text.length()) throw bad();
                c = switch (text.charAt(pos++)) {
                    case '"' -> '"'; case '\\' -> '\\'; case '/' -> '/'; case 'b' -> '\b';
                    case 'f' -> '\f'; case 'n' -> '\n'; case 'r' -> '\r'; case 't' -> '\t';
                    case 'u' -> unicode(); default -> throw bad();
                };
            }
            b.append(c);
        }
        throw bad();
    }

    private char unicode() {
        if (pos + 4 > text.length()) throw bad();
        String hex = text.substring(pos, pos + 4);
        if (!hex.matches("[0-9a-fA-F]{4}")) throw bad();
        pos += 4;
        return (char) Integer.parseInt(hex, 16);
    }

    private void ws() {
        while (pos < text.length() && " \t\r\n".indexOf(text.charAt(pos)) >= 0) pos++;
    }

    private boolean take(char c) {
        ws();
        if (pos < text.length() && text.charAt(pos) == c) { pos++; return true; }
        return false;
    }

    private static IllegalArgumentException bad() { return new IllegalArgumentException("Invalid JSON"); }
}
