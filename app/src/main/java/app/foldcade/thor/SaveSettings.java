/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Settings format is determined by the validated document, never by caller input. */
final class SaveSettings {
    static final Pattern SECRET = Pattern.compile("token|passw|secret|cookie|session|api_?key|username|cheevos_|stream_?key|stream_url|webdav_url",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern PRIVATE = Pattern.compile("(?i)\\[\\s*(?:Cheevos|Achievements|RetroAchievements)\\s*]");
    static byte[] read(InputStream in, SavePath path) throws IOException {
        if (!path.appdata()) return read(in, path.name());
        byte[] bytes = bounded(in);
        return switch (path.name()) {
            case "config", "memstick_dir.txt" -> bytes;
            default -> PreferenceFilter.filter(decode(bytes));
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

    static byte[] filter(byte[] bytes, boolean structured) throws IOException {
        String text = decode(bytes);
        // Dropping a VFS remap line would make a custom save path look like the default.
        if (structured) {
            if (SECRET.matcher(text).find() || text.contains("\\u")) throw new IOException("Private settings");
            return bytes;
        }
        StringBuilder filtered = new StringBuilder();
        boolean skip = false;
        for (String line : text.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("[")) skip = PRIVATE.matcher(trimmed).lookingAt();
            if (!skip && !SECRET.matcher(line).find()) filtered.append(line).append('\n');
        }
        return filtered.toString().getBytes(StandardCharsets.UTF_8);
    }
}
