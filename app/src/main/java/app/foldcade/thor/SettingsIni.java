/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static app.foldcade.thor.SettingFixes.*;

/** Offsets refer to the original UTF-8 text. Missing keys already have the desired default. */
record SettingsIni(Fix fix, byte[] data, String text, List<Field> fields, int value,
                   boolean customDirectory, boolean autoOverrides, boolean localOverrides) implements Config {
    record Field(int start, int end, int index) {}
    private static final List<String> CARDS = List.of("PerGameTitle", "None", "Shared", "PerGame",
        "NonPersistent", "PerGameFileTitle");
    private static final List<String> SLOTS = List.of("8", "0", "1", "2", "3", "4", "5", "6", "7",
        "9", "10", "11", "12", "13", "14", "255", "0xFF", "0xff");
    private static final Pattern SECTION = Pattern.compile("\\[([^]\\r\\n]+)]\\s*(?:[;#].*)?");
    private static final Pattern LITERAL = Pattern.compile("([^\\s;#]+)\\s*(?:[;#].*)?");
    static List<String> values(Fix fix) { return fix == DUCK ? CARDS : SLOTS; }

    static boolean alternate(Fix fix, int value) {
        return fix == DUCK && value == CARDS.indexOf("PerGameFileTitle");
    }

    static SettingsIni parse(Fix fix, byte[] data, String text, String overrideSection) {
        Set<String> sections = new HashSet<>(), seen = new HashSet<>();
        List<Field> fields = new ArrayList<>();
        String section = "";
        int value = 0;
        boolean directory = false, auto = true, local = false, custom = false;
        for (int pos = text.startsWith("\ufeff") ? 1 : 0; pos < text.length();) {
            int start = pos, newline = text.indexOf('\n', pos);
            int end = newline < 0 ? text.length() : newline;
            pos = end + 1;
            if (end > start && text.charAt(end - 1) == '\r') end--;
            String line = text.substring(start, end);
            if (line.indexOf('\r') >= 0) return null;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith(";")) continue;
            if (trimmed.startsWith("#")) {
                if (fix == RETRO && trimmed.startsWith("#include")) return null;
                continue;
            }
            if (trimmed.startsWith("[")) {
                Matcher m = SECTION.matcher(trimmed);
                if (fix == RETRO || !m.matches()) return null;
                section = m.group(1).trim().toLowerCase(Locale.ROOT);
                if (overrideSection != null && !section.equalsIgnoreCase(overrideSection)) continue;
                if (section.isEmpty() || !sections.add(section)) return null;
                continue;
            }
            // Game INIs can contain patch instructions and repeated controller bindings.
            if (overrideSection != null && !section.equalsIgnoreCase(overrideSection)) continue;
            int equals = line.indexOf('=');
            if (equals < 1 || (fix != RETRO && section.isEmpty())) return null;
            String key = line.substring(0, equals).trim();
            if (key.isEmpty() || !seen.add(section + "\0" + key.toLowerCase(Locale.ROOT))) return null;
            int from = equals + 1;
            while (from < line.length() && Character.isWhitespace(line.charAt(from))) from++;
            String raw = line.substring(from);
            if (fix == DOLPHIN && (key.equalsIgnoreCase("GCIFolderAPath") || key.equalsIgnoreCase("MemcardAPath"))
                    && !raw.isBlank()) return null;
            if (fix == DOLPHIN && section.equals("core") && key.equalsIgnoreCase("MemoryCardSize")) {
                // Non-default sizes add a suffix to the raw card names our probes check.
                Matcher size = LITERAL.matcher(raw);
                if (!size.matches() || !size.group(1).equals("-1")) return null;
            }
            if (fix == DUCK && section.equals("memorycards") && !raw.isBlank()) {
                if (key.equalsIgnoreCase("Directory")) directory = true;
                if (key.equalsIgnoreCase("Card1Path")) directory = true;
            }
            if (fix == RETRO && key.equalsIgnoreCase("auto_overrides_enable")) {
                if (!raw.trim().equals("\"true\"") && !raw.trim().equals("\"false\"")) return null;
                auto = raw.trim().equals("\"true\"");
            }
            if (fix == RETRO && key.equalsIgnoreCase("rgui_config_directory")) {
                local = raw.trim().equals("\"default\"");
                custom = !local && !raw.trim().matches("\"(?:/storage/emulated/0|/sdcard)/RetroArch/config/?\"");
            }
            int index = -1;
            for (int i = 0; i < fix.keys().size(); i++) {
                String name = fix.keys().get(i);
                int dot = name.indexOf('.');
                if (dot < 0 ? key.equalsIgnoreCase(name) : section.equalsIgnoreCase(name.substring(0, dot))
                        && key.equalsIgnoreCase(name.substring(dot + 1))) index = i;
            }
            if (index < 0) continue;
            Matcher m = LITERAL.matcher(raw);
            if (!m.matches()) return null;
            String literal = m.group(1);
            if (fix == RETRO) {
                if (!literal.equals("\"true\"") && !literal.equals("\"false\"")) return null;
                if (literal.equals("\"true\"") != (index == 0)) value |= 1 << index;
            } else {
                value = values(fix).indexOf(literal);
                if (value < 0) return null;
            }
            fields.add(new Field(start + from, start + from + literal.length(), index));
        }
        if (auto && custom) return null;
        return new SettingsIni(fix, data, text, fields, value, directory, auto, local);
    }

    boolean override() { return !fields.isEmpty(); }

    @Override public byte[] restore(int inverse, int target) {
        // Each set bit is a non-default flag. Keep flags the player changed after setup.
        return fix == RETRO ? edit(value | inverse) : Config.super.restore(inverse, target);
    }

    public byte[] edit(int target) {
        if (target == value || (target == 0 && fix.right(this))) return data;
        StringBuilder result = new StringBuilder(text);
        for (int i = fields.size() - 1; i >= 0; i--) {
            Field field = fields.get(i);
            String replacement;
            if (fix == RETRO) {
                int bit = 1 << field.index;
                if (((value ^ target) & bit) == 0) continue;
                replacement = ((target & bit) == 0) == (field.index == 0) ? "\"true\"" : "\"false\"";
            } else replacement = values(fix).get(target);
            result.replace(field.start, field.end, replacement);
        }
        byte[] bytes = result.toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= LIMIT ? bytes : null;
    }
}
