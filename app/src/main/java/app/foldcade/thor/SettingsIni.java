/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static app.foldcade.thor.SettingFixes.*;

/** Offsets refer to the original UTF-8 text. Missing keys already have the desired default. */
record SettingsIni(Fix fix, byte[] data, String text, List<Field> fields, int value,
                   boolean customDirectory, boolean autoOverrides, String retroDirectory, boolean cardOverride) implements Config {
    record Field(int start, int end, int index) {}
    private static final List<String> CARDS = List.of("PerGameTitle", "None", "Shared", "PerGame",
        "NonPersistent", "PerGameFileTitle");
    private static final List<String> SLOTS = List.of("8", "0", "1", "2", "3", "4", "5", "6", "7",
        "9", "10", "11", "12", "13", "14", "255", "0xFF", "0xff");
    private static final Pattern SECTION = Pattern.compile("\\[([^]\\r\\n]+)]\\s*(?:[;#].*)?");
    private static final Pattern LITERAL = Pattern.compile("([^\\s;#]+)\\s*(?:[;#].*)?");
    private static final Pattern CFG_VALUE = Pattern.compile("(?:\"([^\"]*)\"|([^\\s\"#]+))\\s*(?:[;#].*)?");
    static List<String> values(Fix fix) { return fix == DUCK ? CARDS : SLOTS; }

    static boolean alternate(Fix fix, int value) {
        return fix == DUCK && value == CARDS.indexOf("PerGameFileTitle");
    }

    static Config parse(Fix fix, byte[] data, String text, String overrideSection) {
        if (fix == FLYCAST && (text.startsWith("\ufeff") || text.indexOf('\r') >= 0)) return null;
        Set<String> sections = new HashSet<>(), seen = new HashSet<>();
        List<Field> fields = new ArrayList<>();
        String section = "";
        int value = 0, insertion = -1;
        boolean directory = false, auto = true, cardOverride = false;
        String retroDirectory = null;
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
                if (fix == FLYCAST && m.group(1).trim().equalsIgnoreCase("config")
                        && !m.group(1).equals("config")) return null;
                if (fix == ANALYTICS && m.group(1).trim().equalsIgnoreCase("Analytics")) {
                    if (newline < 0 || !m.group(1).equals("Analytics")) return null;
                    insertion = pos;
                }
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
            if (fix == FLYCAST) {
                // Flycast strips at most one space after '=' and treats inline comments as data.
                String literal = line.substring(equals + 1);
                if (literal.startsWith(" ")) literal = literal.substring(1);
                if (section.equals("config") && key.equalsIgnoreCase("Dreamcast.VMUPath")
                        && !literal.isEmpty() && !literal.equals("\"\"")) return null;
                for (String name : fix.keys()) {
                    if (key.equalsIgnoreCase(name)) cardOverride = true;
                    if (section.equals("config") && name.equalsIgnoreCase("config." + key)
                            && (!name.equals("config." + key) || !(literal.equals("yes") || literal.equals("no"))))
                        return null;
                }
            }
            if (fix == DOLPHIN && (key.equalsIgnoreCase("GCIFolderAPath") || key.equalsIgnoreCase("MemcardAPath"))
                    && !raw.isBlank()) {
                if (overrideSection == null) return null;
                cardOverride = true;
            }
            if (fix == DOLPHIN && section.equals("core") && key.equalsIgnoreCase("MemoryCardSize")) {
                // Non-default sizes add a suffix to the raw card names our probes check.
                Matcher size = LITERAL.matcher(raw);
                if (!size.matches() || !size.group(1).equals("-1")) {
                    if (overrideSection == null) return null;
                    cardOverride = true;
                }
            }
            if (fix == DUCK && section.equals("memorycards") && !raw.isBlank()) {
                if (key.equalsIgnoreCase("Directory")) directory = true;
                if (key.equalsIgnoreCase("Card1Path")) directory = true;
            }
            if (fix == RETRO && key.equalsIgnoreCase("auto_overrides_enable")) {
                Matcher token = LITERAL.matcher(raw);
                if (!token.matches()) return null;
                auto = token.group(1).equals("\"true\"");
                if (!auto && !token.group(1).equals("\"false\"")) return null;
            }
            if (fix == RETRO && key.equalsIgnoreCase("rgui_config_directory")) {
                Matcher token = CFG_VALUE.matcher(raw);
                if (!token.matches()) return null;
                String path = token.group(1) != null ? token.group(1) : token.group(2);
                retroDirectory = path.isEmpty() ? "default" : path;
            }
            int index = -1;
            for (int i = 0; i < fix.keys().size(); i++) {
                String name = fix.keys().get(i);
                int dot = name.indexOf('.');
                if (dot < 0 ? key.equalsIgnoreCase(name) : section.equalsIgnoreCase(name.substring(0, dot))
                        && key.equalsIgnoreCase(name.substring(dot + 1))) index = i;
            }
            if (index < 0) continue;
            if (fix == DRIVER && index == 0) {
                // Empty (the system's driver) or Foldcade's own file. Any other value is the player's choice.
                if (!key.equals("driver_path") || !raw.isEmpty() && !raw.equals(GpuDrivers.HOKKAIDO_TURNIP.selection()))
                    return null;
                fields.add(new Field(start + from, start + from + raw.length(), index));
                continue;
            }
            Matcher m = LITERAL.matcher(raw);
            if (!m.matches()) return null;
            String literal = m.group(1);
            if (fix.launch()) {
                boolean qt = fix == EDEN || fix == HOKKAIDO || fix == DRIVER;
                if (!literal.equals(qt ? "true" : "True") && !literal.equals(qt ? "false" : "False")) return null;
                if (!fix.keys().get(index).endsWith("." + key)) return null;
            } else if (fix == FLYCAST) {
                if (literal.equals("yes") != (index == 0)) value |= 1 << index;
            } else if (fix == RETRO) {
                if (!literal.equals("\"true\"") && !literal.equals("\"false\"")) return null;
                if (literal.equals("\"true\"") != (index == 0)) value |= 1 << index;
            } else {
                value = values(fix).indexOf(literal);
                if (value < 0) return null;
            }
            fields.add(new Field(start + from, start + from + literal.length(), index));
        }
        if (fix.launch()) return LaunchIni.parse(fix, data, text, fields, insertion, !sections.isEmpty());
        if (auto && retroDirectory != null && !knownDirectory(retroDirectory)) return null;
        return new SettingsIni(fix, data, text, fields, value, directory, auto, retroDirectory, cardOverride);
    }

    private static boolean knownDirectory(String path) {
        for (String pkg : RETRO.packages()) if (!retroFolders(pkg, path).isEmpty()) return true;
        return false;
    }

    // Android chooses its default by testing storage as the emulator. Root cannot repeat
    // that test, so check every built-in candidate when the key is absent.
    static List<String> retroFolders(String pkg, String path) {
        String files = SavePath.LOWER + "/" + pkg + "/files";
        if ("default".equals(path)) return List.of(files);
        List<String> defaults = List.of("/data/media/0/RetroArch/config",
            "/data/media/0/Android/media/" + pkg + "/RetroArch/config", files + "/config",
            "/data/data/" + pkg + "/config");
        if (path == null) return defaults;
        String normalized = path.replaceFirst("^/(?:storage/emulated/0|sdcard)/", "/data/media/0/")
            .replaceFirst("^/data/user/0/", "/data/data/").replaceFirst("/$", "");
        if (files.equals(normalized)) return List.of(files);
        for (String folder : defaults) if (folder.equals(normalized)) return List.of(folder);
        return List.of();
    }

    @Override public boolean shadowed() { return cardOverride; }

    boolean override() { return cardOverride || !fields.isEmpty(); }

    @Override public byte[] restore(int inverse, int target) {
        // Each set bit is a non-default flag. Keep flags the player changed after setup.
        return fix == RETRO || fix == FLYCAST ? edit(value | inverse) : Config.super.restore(inverse, target);
    }

    public byte[] edit(int target) {
        if (target == value || (target == 0 && fix.right(this))) return data;
        StringBuilder result = new StringBuilder(text);
        for (int i = fields.size() - 1; i >= 0; i--) {
            Field field = fields.get(i);
            String replacement;
            if (fix == RETRO || fix == FLYCAST) {
                int bit = 1 << field.index;
                if (((value ^ target) & bit) == 0) continue;
                boolean enabled = ((target & bit) == 0) == (field.index == 0);
                if (fix == FLYCAST) replacement = enabled ? "yes" : "no";
                else replacement = enabled ? "\"true\"" : "\"false\"";
            } else replacement = values(fix).get(target);
            result.replace(field.start, field.end, replacement);
        }
        byte[] bytes = result.toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= LIMIT ? bytes : null;
    }
}
