/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Only for the external settings files marked in SaveRules. Never fall back to raw bytes. */
final class SaveSettings {
    private static final Pattern SECRET = Pattern.compile("token|passw|secret|cookie|session|api_?key|username",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern PRIVATE = Pattern.compile("(?i)\\[\\s*(?:Cheevos|Achievements|RetroAchievements)\\s*]");
    static byte[] read(InputStream in, String source) throws IOException {
        byte[] bytes = in.readNBytes(1024 * 1024 + 1);
        if (bytes.length > 1024 * 1024) throw new IOException("Unsupported save entry");
        return filter(bytes, source.endsWith(".json") || source.endsWith(".yml"));
    }

    static byte[] filter(byte[] bytes, boolean structured) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        if (text.indexOf(0) >= 0) throw new IOException("Unsupported settings encoding");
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
