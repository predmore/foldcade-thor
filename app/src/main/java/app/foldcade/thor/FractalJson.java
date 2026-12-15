/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Validate the whole document, retaining source offsets only for the three editable members. */
final class FractalJson implements SettingFixes.Config {
    private static final String SETTINGS = "emulationSettings";
    private static final String VISIBLE = "isPadVisible";
    private static final String SECOND = "isPadOnSecondScreen";
    // Low two bits encode visibility. The second screen defaults to true when omitted.
    private static final int HIDDEN = 1, OMITTED = 2, NO_SETTINGS = 3, FIRST_SCREEN = 4;
    private final byte[] data;
    private final String text;
    private int pos, root, count, settingsCount;
    private Member settings, visible, second;

    private record Member(int start, int value, int end, int before, int after) {}

    private FractalJson(byte[] data, String text) { this.data = data; this.text = text; }

    static FractalJson parse(byte[] data, String text) {
        FractalJson json = new FractalJson(data, text);
        try {
            json.root = json.space();
            json.count = json.object(0, false);
            return json.space() == text.length() ? json : null;
        } catch (IllegalArgumentException invalid) { return null; }
    }

    public byte[] data() { return data; }

    public int value() {
        if (settings == null) return NO_SETTINGS;
        int pad = visible == null ? OMITTED : text.charAt(visible.value) == 'f' ? HIDDEN : 0;
        return pad | (second != null && text.charAt(second.value) == 'f' ? FIRST_SCREEN : 0);
    }

    static boolean validInverse(int value) { return value >= HIDDEN && value <= (FIRST_SCREEN | OMITTED); }

    public byte[] edit(int target) {
        if (target == value()) return data;
        if (target != 0) return restore(target, 0);
        if (settings == null)
            return insert(root, count, SETTINGS, "{\"isPadVisible\":true}").bounded();
        FractalJson json = (value() & FIRST_SCREEN) == 0 ? this : remove(second);
        if (json.visible == null)
            json = json.insert(json.settings.value, json.settingsCount, VISIBLE, "true");
        else if (json.text.charAt(json.visible.value) == 'f')
            json = json.replace(json.visible.value, json.visible.end, "true");
        return json.bounded();
    }

    public byte[] restore(int inverse, int target) {
        if (settings == null) return data;
        FractalJson json = this;
        int pad = inverse & 3;
        if (visible != null && text.charAt(visible.value) == 't') {
            if (pad == NO_SETTINGS && settingsCount == 1) return remove(settings).data;
            if (pad == HIDDEN) json = replace(visible.value, visible.end, "false");
            else if (pad != 0) json = remove(visible);
        }
        if ((inverse & FIRST_SCREEN) != 0 && second == null)
            json = json.insert(json.settings.value, json.settingsCount, SECOND, "false");
        return json.bounded();
    }

    private byte[] bounded() { return data.length <= SettingFixes.LIMIT ? data : null; }

    private FractalJson insert(int open, int members, String name, String literal) {
        return replace(open + 1, open + 1, "\"" + name + "\":" + literal + (members == 0 ? "" : ","));
    }

    private FractalJson remove(Member m) {
        // Remove just the member and one comma, leaving surrounding whitespace intact.
        if (m.after >= 0) return replace(m.start, m.after + 1, text.substring(m.end, m.after));
        if (m.before >= 0) return replace(m.before, m.end, text.substring(m.before + 1, m.start));
        return replace(m.start, m.end, "");
    }

    private FractalJson replace(int start, int end, String replacement) {
        String result = text.substring(0, start) + replacement + text.substring(end);
        return parse(result.getBytes(StandardCharsets.UTF_8), result);
    }

    private int space() {
        while (pos < text.length() && " \t\n\r".indexOf(text.charAt(pos)) >= 0) pos++;
        return pos;
    }

    private boolean take(char c) {
        if (pos >= text.length() || text.charAt(pos) != c) return false;
        pos++;
        return true;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }

    private int object(int depth, boolean emulation) {
        require(take('{'));
        space();
        if (take('}')) return 0;
        Set<String> names = new HashSet<>();
        int before = -1;
        do {
            int start = space();
            String key = string();
            require(names.add(key));
            space();
            require(take(':'));
            int value = space();
            boolean parent = depth == 0 && SETTINGS.equals(key);
            boolean flag = emulation && (VISIBLE.equals(key) || SECOND.equals(key));
            if (parent) settingsCount = object(depth + 1, true);
            else if (flag) require(literal("true") || literal("false"));
            else readValue(depth + 1);
            int end = pos;
            space();
            int after = take(',') ? pos - 1 : -1;
            if (parent || flag) {
                Member member = new Member(start, value, end, before, after);
                if (parent) settings = member;
                else if (VISIBLE.equals(key)) visible = member;
                else second = member;
            }
            before = after;
        } while (before >= 0);
        require(take('}'));
        return names.size();
    }

    private boolean literal(String token) {
        if (!text.startsWith(token, pos)) return false;
        pos += token.length();
        return true;
    }

    private void readValue(int depth) {
        require(depth <= 64 && pos < text.length());
        switch (text.charAt(pos)) {
            case '{' -> object(depth, false);
            case '[' -> {
                pos++;
                space();
                if (take(']')) return;
                do { space(); readValue(depth + 1); space(); } while (take(','));
                require(take(']'));
            }
            case '"' -> string();
            case 't', 'f', 'n' -> require(literal("true") || literal("false") || literal("null"));
            default -> {
                take('-');
                if (!take('0')) digits();
                if (take('.')) digits();
                if (take('e') || take('E')) {
                    if (!take('+')) take('-');
                    digits();
                }
            }
        }
    }

    private void digits() {
        int start = pos;
        while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') pos++;
        require(pos > start);
    }

    private String string() {
        require(take('"'));
        StringBuilder decoded = new StringBuilder();
        while (!take('"')) {
            require(pos < text.length());
            char c = text.charAt(pos++);
            require(c >= 0x20);
            if (c == '\\') {
                require(pos < text.length());
                char escape = text.charAt(pos++);
                if (escape == 'u') {
                    require(pos + 4 <= text.length());
                    c = 0;
                    for (int i = 0; i < 4; i++) {
                        char digit = text.charAt(pos++);
                        require(digit < 128 && Character.digit(digit, 16) >= 0);
                        c = (char) (16 * c + Character.digit(digit, 16));
                    }
                } else {
                    int index = "\"\\/bfnrt".indexOf(escape);
                    require(index >= 0);
                    c = "\"\\/\b\f\n\r\t".charAt(index);
                }
            }
            boolean pending = decoded.length() > 0 && Character.isHighSurrogate(decoded.charAt(decoded.length() - 1));
            require(pending == Character.isLowSurrogate(c));
            decoded.append(c);
        }
        require(decoded.length() == 0 || !Character.isHighSurrogate(decoded.charAt(decoded.length() - 1)));
        return decoded.toString();
    }
}
