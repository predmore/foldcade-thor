/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Settings format is determined by the validated document, never by caller input. */
final class SaveSettings {
    static final Pattern SECRET = Pattern.compile("token|passw|secret|cookie|session|api_?key|username|cheevos_|stream_?key|stream_url|webdav_url",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_PARAMETER = Pattern.compile("[?&#;]([\\w.-]+)=");
    private static final Pattern URL_USER_INFO = Pattern.compile("://[^/\\s?#]+@");
    private static final Pattern PRIVATE = Pattern.compile("(?i)\\[\\s*(?:Cheevos|Achievements|RetroAchievements)\\s*]");
    static byte[] read(InputStream in, SavePath path) throws IOException {
        if (!path.appdata()) return read(in, path.name());
        byte[] bytes = bounded(in);
        return switch (path.name()) {
            case "pokedaisy.xml" -> PreferenceFilter.filter(decode(bytes), false, true);
            case "data-folder.cfg" -> {
                // Only the two folder selections. Fail closed on an unfamiliar record.
                for (String line : decode(bytes).split("\n")) {
                    String text = line.trim();
                    if (!text.isEmpty() && !text.startsWith("#") && !text.matches("data_dir(_now)?\\s*=.*"))
                        throw new IOException("Unknown data folder setting");
                }
                yield bytes;
            }
            case "config", "memstick_dir.txt" -> bytes;
            default -> PreferenceFilter.filter(decode(bytes), path.rule() == SaveRules.M64_PREFS);
        };
    }

    private static byte[] bounded(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(SettingFixes.LIMIT + 1);
        if (bytes.length > SettingFixes.LIMIT) throw new IOException("Unsupported save entry");
        return bytes;
    }

    static byte[] read(InputStream in, String source) throws IOException {
        byte[] bytes = bounded(in);
        return filter(bytes, source.endsWith(".json") || source.endsWith(".yml"));
    }

    private static String decode(byte[] bytes) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        if (text.indexOf(0) >= 0) throw new IOException("Unsupported settings encoding");
        return text.startsWith("\ufeff") ? text.substring(1) : text;
    }

    private static boolean hasUrlCredential(String value) {
        if (URL_USER_INFO.matcher(value).find()) return true;
        Matcher parameter = URL_PARAMETER.matcher(value);
        while (parameter.find()) {
            if (SECRET.matcher(parameter.group(1)).find()) return true;
        }
        return false;
    }

    static byte[] filter(byte[] bytes, boolean structured) throws IOException {
        String text = decode(bytes);
        // Dropping a VFS remap line would make a custom save path look like the default.
        if (structured) {
            if (SECRET.matcher(text).find() || text.contains("\\u")) throw new IOException("Private settings");
            return bytes;
        }
        StringBuilder filtered = new StringBuilder();
        boolean skip = false;
        // Unicode separators inside a value belong to the same setting, including private ones.
        for (String line : text.split("\\r\\n|\\r|\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("[")) skip = PRIVATE.matcher(trimmed).lookingAt();
            if (skip) continue;
            int equals = line.indexOf('=');
            String name = equals < 0 ? trimmed : line.substring(0, equals).trim();
            if (name.length() >= 2 && (name.startsWith("\"") && name.endsWith("\"")
                    || name.startsWith("'") && name.endsWith("'"))) {
                name = name.substring(1, name.length() - 1);
            }
            if (SECRET.matcher(name).find()) continue;
            if (equals >= 0 && hasUrlCredential(line.substring(equals + 1))) continue;
            filtered.append(line).append('\n');
        }
        return filtered.toString().getBytes(StandardCharsets.UTF_8);
    }
}
