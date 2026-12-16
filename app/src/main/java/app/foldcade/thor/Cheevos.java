/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import org.json.JSONException;
import org.json.JSONObject;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * RetroAchievements sign-in: the complete list of files and keys, and the pure edit on their bytes.
 * Foldcade supplies only a validated username and token. Every folder, file, section and key is fixed here.
 * A token never appears in the journal, a reply or an exception message. The journal keeps its SHA-256 instead.
 * There's no undo: signing out of Foldcade leaves each emulator signed in, and each has its own sign-out.
 */
final class Cheevos {
    // RetroAchievements accepts 2-20 letters and digits (isValidUsername). Tokens are 16 letters and
    // digits today (HasConnectToken), and RetroArch holds at most 31.
    static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9]{2,20}");
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9]{16,31}");
    static final int LIMIT = SettingFixes.LIMIT;
    static final int RAW_LIMIT = 256;
    private static final String BOM = "\ufeff";

    enum Role { USER, TOKEN, ENABLE }
    enum Format { CFG, INI, RAW }
    /** Where a target's files live. */
    enum Root {
        /** The package's own Android/data files folder. */
        FILES,
        /** PPSSPP's stock shared Memory Stick, PSP/SYSTEM. */
        PSP,
        /** ARMSX2's data folder: its systemDir preference, or the files folder when unset. */
        ARMSX2
    }
    record Key(Role role, String name, String on) {}

    /**
     * One file, relative to the target's root. A created file takes the owner, group, mode and label of
     * [template], a sibling the emulator wrote itself. A file with [write] false is only read at sign-in.
     */
    record Spec(String id, String path, Format format, String section, List<Key> keys,
                boolean create, boolean write, String template) {}

    record Target(String id, List<String> packages, long minVersionCode, Root root, List<Spec> files) {
        Spec spec(String id) {
            for (Spec spec : files) if (spec.id.equals(id)) return spec;
            return null;
        }
    }

    private static Key user(String name) { return new Key(Role.USER, name, null); }
    private static Key token(String name) { return new Key(Role.TOKEN, name, null); }
    private static Key enable(String name, String on) { return new Key(Role.ENABLE, name, on); }

    // configuration.c: cheevos_enable, cheevos_username, cheevos_token. Hardcore defaults on.
    static final Target RETROARCH = new Target("retroarch",
        List.of("com.retroarch.aarch64", "com.retroarch", "com.retroarch.ra32"), 1763607214, Root.FILES,
        List.of(new Spec("cfg", "retroarch.cfg", Format.CFG, null, List.of(
            user("cheevos_username"), token("cheevos_token"), enable("cheevos_enable", "true")), false, true, null)));
    // Config.cpp keeps AchievementsUserName in the INI. NativeSaveSecret keeps the token, alone, in
    // ppsspp_retroachievements.dat beside it, and AchievementsToken in the INI is never saved. Hardcore defaults on.
    static final Target PPSSPP = new Target("ppsspp", List.of("org.ppsspp.ppsspp"), 120040000, Root.PSP, List.of(
        new Spec("dat", "ppsspp_retroachievements.dat", Format.RAW, null, List.of(token("")), true, true, "ppsspp.ini"),
        new Spec("ini", "ppsspp.ini", Format.INI, "Achievements", List.of(
            user("AchievementsUserName"), enable("AchievementsEnable", "True")), false, true, null)));
    // AchievementSettings.cpp. Hardcore defaults on.
    static final Target DOLPHIN = new Target("dolphin", List.of("org.dolphinemu.dolphinemu"), 43134, Root.FILES, List.of(
        new Spec("ini", "Config/RetroAchievements.ini", Format.INI, "Achievements", List.of(
            user("Username"), token("ApiToken"), enable("Enabled", "True")), false, true, null)));
    // option.cpp. Hardcore defaults off.
    static final Target FLYCAST = new Target("flycast", List.of("com.flycast.emulator"), 3302, Root.FILES, List.of(
        new Spec("ini", "emu.cfg", Format.INI, "achievements", List.of(
            user("UserName"), token("Token"), enable("Enabled", "yes")), false, true, null)));
    // native-lib.cpp: the secrets layer is <DataRoot>/achievements.ini, and its Username is copied into
    // PCSX2-Android.ini at every start. Achievements start on for Android; hardcore defaults off.
    static final Target ARMSX2 = new Target("armsx2", List.of("com.armsx2", "com.armsx2.nightly"), 1891, Root.ARMSX2,
        List.of(new Spec("secrets", "achievements.ini", Format.INI, "Achievements", List.of(
                user("Username"), token("Token")), true, true, "PCSX2-Android.ini"),
            new Spec("base", "PCSX2-Android.ini", Format.INI, "Achievements", List.of(user("Username")),
                false, false, null)));
    static final List<Target> ALL = List.of(RETROARCH, PPSSPP, DOLPHIN, FLYCAST, ARMSX2);

    static Target find(String pkg) {
        for (Target target : ALL) if (pkg != null && target.packages.contains(pkg)) return target;
        return null;
    }

    static Target byId(String id) {
        for (Target target : ALL) if (target.id.equals(id)) return target;
        return null;
    }

    static boolean validUser(String value) { return value != null && USERNAME.matcher(value).matches(); }
    static boolean validToken(String value) { return value != null && TOKEN.matcher(value).matches(); }

    static String sha(String value) {
        return "#" + SettingFixes.hash(value.getBytes(StandardCharsets.UTF_8));
    }

    // ---- ARMSX2's data folder ----

    static final String SHARED = "/data/media/0";

    /**
     * The physical folder ARMSX2 uses, or null when it can't be known. Only the default external files
     * folder or a plain folder in shared storage is accepted.
     */
    static String armsRoot(byte[] prefs, String pkg) {
        if (prefs.length > LIMIT) return null;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(prefs)).toString();
        } catch (CharacterCodingException e) { return null; }
        if (text.contains("<!DOCTYPE") || text.contains("<![CDATA[") || text.indexOf('<') < 0) return null;
        String[] found = new String[1];
        boolean[] duplicate = new boolean[1];
        try {
            SAXParserFactory.newInstance().newSAXParser().parse(new InputSource(new StringReader(text)), new DefaultHandler() {
                int depth;
                StringBuilder value;
                @Override public void startElement(String uri, String local, String name, Attributes attributes)
                        throws SAXException {
                    depth++;
                    if (depth == 1 && !name.equals("map")) throw new SAXException();
                    if (depth == 2 && "systemDir".equals(attributes.getValue("name"))) {
                        if (!name.equals("string") || value != null || found[0] != null) duplicate[0] = true;
                        value = new StringBuilder();
                    }
                }
                @Override public void characters(char[] ch, int start, int length) {
                    if (value != null && depth == 2) value.append(ch, start, length);
                }
                @Override public void endElement(String uri, String local, String name) {
                    if (depth == 2 && value != null) {
                        found[0] = value.toString();
                        value = null;
                    }
                    depth--;
                }
            });
        } catch (Exception invalid) { return null; }
        if (duplicate[0]) return null;
        String files = SavePath.LOWER + "/" + pkg + "/files";
        String path = found[0];
        if (path == null || path.isEmpty()) return files;
        String prefix = "/storage/emulated/0/";
        if (!path.startsWith(prefix)) return null;
        String relative = path.substring(prefix.length());
        if (relative.endsWith("/")) relative = relative.substring(0, relative.length() - 1);
        if (relative.isEmpty()) return null;
        for (String part : relative.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.length() > 255
                    || part.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) return null;
        }
        String physical = SHARED + "/" + relative;
        if (physical.equals(files)) return files;
        // Another app's private folder is never ARMSX2's to share.
        if (relative.equals("Android") || relative.startsWith("Android/")) return null;
        return physical;
    }

    // ---- Line model. An edit never moves bytes it doesn't own. ----

    static final class Line {
        String text, eol;
        Line(String text, String eol) { this.text = text; this.eol = eol; }
    }

    static final class Doc {
        final boolean bom;
        final List<Line> lines;
        final String nl;
        Doc(boolean bom, List<Line> lines, String nl) { this.bom = bom; this.lines = lines; this.nl = nl; }

        static Doc parse(byte[] data) {
            if (data.length > LIMIT) return null;
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            } catch (CharacterCodingException e) { return null; }
            if (text.indexOf(0) >= 0) return null;
            boolean bom = text.startsWith(BOM);
            if (bom) text = text.substring(1);
            List<Line> lines = new ArrayList<>();
            int pos = 0;
            while (pos < text.length()) {
                int newline = text.indexOf('\n', pos);
                int end = newline < 0 ? text.length() : newline;
                String eol = newline < 0 ? "" : "\n";
                if (newline >= 0 && end > pos && text.charAt(end - 1) == '\r') { end--; eol = "\r\n"; }
                String line = text.substring(pos, end);
                if (line.indexOf('\r') >= 0) return null;
                lines.add(new Line(line, eol));
                pos = newline < 0 ? text.length() : newline + 1;
            }
            return new Doc(bom, lines, text.contains("\r\n") ? "\r\n" : "\n");
        }

        byte[] bytes() {
            StringBuilder out = new StringBuilder(bom ? BOM : "");
            for (Line line : lines) out.append(line.text).append(line.eol);
            return out.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    /** A key line, with the span of its raw value in the line. */
    record Hit(int line, int start, int end) {}

    /** The section's header line and the next header (or EOF). Both are -1 for a missing section. */
    record Scope(int header, int end) {}

    /** A layout Foldcade doesn't edit. Carries no message, so nothing from a file can leak. */
    static final class Invalid extends Exception {
        Invalid() { super("unsupported layout", null, false, false); }
    }

    private static String header(String trimmed) {
        if (!trimmed.startsWith("[")) return null;
        int close = trimmed.indexOf(']');
        return close < 0 ? null : trimmed.substring(1, close).trim();
    }

    private static boolean comment(String trimmed) {
        return trimmed.isEmpty() || trimmed.startsWith(";") || trimmed.startsWith("#");
    }

    static Scope scope(Doc doc, Spec spec) throws Invalid {
        if (spec.format == Format.CFG) return new Scope(-1, doc.lines.size());
        int header = -1, end = -1;
        for (int i = 0; i < doc.lines.size(); i++) {
            String trimmed = doc.lines.get(i).text.trim();
            if (comment(trimmed)) continue;
            String name = header(trimmed);
            if (name == null) {
                if (trimmed.startsWith("[")) throw new Invalid();
                continue;
            }
            if (header >= 0 && end < 0) end = i;
            if (!name.equalsIgnoreCase(spec.section)) continue;
            // A second or differently cased section could be the one the emulator reads.
            if (header >= 0 || !name.equals(spec.section)) throw new Invalid();
            header = i;
        }
        if (header < 0) return new Scope(-1, -1);
        return new Scope(header, end < 0 ? doc.lines.size() : end);
    }

    static Hit find(Doc doc, Spec spec, Scope scope, String name) throws Invalid {
        if (scope.end < 0) return null;
        Hit hit = null;
        for (int i = scope.header + 1; i < scope.end; i++) {
            String text = doc.lines.get(i).text, trimmed = text.trim();
            if (comment(trimmed)) {
                if (spec.format == Format.CFG && trimmed.startsWith("#include")) throw new Invalid();
                continue;
            }
            int equals = text.indexOf('=');
            if (equals < 0) {
                if (spec.format == Format.CFG && header(trimmed) != null) throw new Invalid();
                continue;
            }
            String key = text.substring(0, equals).trim();
            if (!key.equalsIgnoreCase(name)) continue;
            if (hit != null || !key.equals(name)) throw new Invalid();
            int start = equals + 1;
            while (start < text.length() && (text.charAt(start) == ' ' || text.charAt(start) == '\t')) start++;
            int end = text.length();
            while (end > start && Character.isWhitespace(text.charAt(end - 1))) end--;
            String raw = text.substring(start, end);
            if (spec.format == Format.CFG && !raw.matches("\"[^\"]*\"|[^\\s\"#]*")) throw new Invalid();
            hit = new Hit(i, start, end);
        }
        return hit;
    }

    static String raw(Doc doc, Hit hit) { return doc.lines.get(hit.line).text.substring(hit.start, hit.end); }

    static String value(String raw) {
        return raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"") ? raw.substring(1, raw.length() - 1) : raw;
    }

    private static String literal(Spec spec, String value) {
        return spec.format == Format.CFG ? "\"" + value + "\"" : value;
    }

    static boolean truthy(String value) {
        return value.equalsIgnoreCase("true") || value.equalsIgnoreCase("yes") || value.equals("1");
    }

    // ---- What the emulator holds ----

    /** Each file's bytes as root read them, or null when it doesn't exist. */
    record Files(Map<String, byte[]> bytes) {
        byte[] get(String id) { return bytes.get(id); }
    }

    /**
     * What the emulator holds. [user] is the name it has, even without a token. [state] is SIGNED_IN only with
     * both a name and a token: an emulator that signed out keeps its name (PPSSPP does) but has no credentials.
     */
    record Account(String state, String user, boolean token) {
        static final String SIGNED_OUT = "signedOut", SIGNED_IN = "signedIn", MISSING = "missing", UNKNOWN = "unknown";
    }

    static Account account(Target target, Files files) { return account(target, files, Map.of()); }

    /**
     * The first username found, in file order, as the emulator resolves it. A token without a name is
     * the player's unless [ours], Foldcade's journal, proves Foldcade wrote it: then nobody can tell whose it is.
     */
    static Account account(Target target, Files files, Map<String, String> ours) {
        String user = "";
        boolean token = false, stray = false;
        try {
            for (Spec spec : target.files) {
                byte[] data = files.get(spec.id);
                if (data == null) {
                    if (!spec.create) return new Account(Account.MISSING, "", false);
                    continue;
                }
                if (spec.format == Format.RAW) {
                    if (data.length > RAW_LIMIT) return new Account(Account.UNKNOWN, "", false);
                    if (data.length > 0) {
                        token = true;
                        stray |= !wrote(ours, spec.id, "", new String(data, StandardCharsets.UTF_8));
                    }
                    continue;
                }
                Doc doc = Doc.parse(data);
                if (doc == null) return new Account(Account.UNKNOWN, "", false);
                Scope scope = scope(doc, spec);
                for (Key key : spec.keys) {
                    Hit hit = find(doc, spec, scope, key.name);
                    String value = hit == null ? "" : value(raw(doc, hit));
                    if (key.role == Role.USER && user.isEmpty()) user = value;
                    if (key.role == Role.TOKEN && !value.isEmpty()) {
                        token = true;
                        stray |= !wrote(ours, spec.id, key.name, value);
                    }
                }
            }
        } catch (Invalid e) { return new Account(Account.UNKNOWN, "", false); }
        if (!user.isEmpty() && !validUser(user)) return new Account(Account.UNKNOWN, "", false);
        if (user.isEmpty()) return new Account(stray ? Account.UNKNOWN : Account.SIGNED_OUT, "", token);
        return new Account(token ? Account.SIGNED_IN : Account.SIGNED_OUT, user, token);
    }

    /** A token is there that [ours] doesn't prove Foldcade wrote. */
    private static boolean playersOwnToken(Target target, Files files, Map<String, String> ours) throws Invalid {
        for (Spec spec : target.files) {
            byte[] data = files.get(spec.id);
            if (data == null || !spec.write) continue;
            if (spec.format == Format.RAW) {
                if (data.length > 0 && !wrote(ours, spec.id, "", new String(data, StandardCharsets.UTF_8))) return true;
                continue;
            }
            Doc doc = Doc.parse(data);
            if (doc == null) throw new Invalid();
            Scope scope = scope(doc, spec);
            for (Key key : spec.keys) {
                if (key.role != Role.TOKEN) continue;
                Hit hit = find(doc, spec, scope, key.name);
                String value = hit == null ? "" : value(raw(doc, hit));
                if (!value.isEmpty() && !wrote(ours, spec.id, key.name, value)) return true;
            }
        }
        return false;
    }

    // ---- The journal: the hash of each token Foldcade wrote, by file and key. Never a token. ----

    /** Where [ours] keeps [file]'s [key]. PPSSPP's token file has no key name. */
    static String slot(String file, String key) { return file + "/" + key; }

    /** Foldcade's journal says it wrote [value] to [file]'s [key]. */
    private static boolean wrote(Map<String, String> ours, String file, String key, String value) {
        String recorded = ours == null ? null : ours.get(slot(file, key));
        if (recorded == null) return false;
        // Two hashes while a replacement is in flight: the old token stays Foldcade's until the new one is in.
        String hash = sha(value);
        for (String one : recorded.split(" ")) if (one.equals(hash)) return true;
        return false;
    }

    /** New bytes for each file that changes, and the hash of each token written, by [slot]. */
    record Result(Map<String, byte[]> files, Map<String, String> written) {
        boolean changes() { return !files.isEmpty(); }
    }

    /** Only an emulator with no account, or with this same one, is ever signed in. */
    static boolean eligible(Account account, String user) {
        return eligible(account.state, account.user, user);
    }

    static boolean eligible(String state, String named, String user) {
        return (state.equals(Account.SIGNED_OUT) || state.equals(Account.SIGNED_IN))
            && (named.isEmpty() || named.equalsIgnoreCase(user));
    }

    static Result apply(Target target, Files files, String user, String token) throws Invalid {
        return apply(target, files, user, token, Map.of());
    }

    /**
     * Fills in what's missing. A token is written only where there is none, or where [ours], Foldcade's journal,
     * proves Foldcade wrote the one there. A token the player got any other way is theirs and stays.
     */
    static Result apply(Target target, Files files, String user, String token, Map<String, String> ours) throws Invalid {
        if (!validUser(user) || !validToken(token) || !eligible(account(target, files, ours), user)) throw new Invalid();
        // Signed in already with a token of the player's own: it's theirs, so nothing is changed, not even the switch.
        if (playersOwnToken(target, files, ours)) return new Result(Map.of(), Map.of());
        Map<String, byte[]> changed = new LinkedHashMap<>();
        Map<String, String> written = new LinkedHashMap<>();
        for (Spec spec : target.files) {
            if (!spec.write) continue;
            byte[] data = files.get(spec.id);
            if (spec.format == Format.RAW) {
                if (data != null && data.length > 0) {
                    if (data.length > RAW_LIMIT) throw new Invalid();
                    String current = new String(data, StandardCharsets.UTF_8);
                    if (token.equals(current) || !wrote(ours, spec.id, "", current)) continue;
                }
                changed.put(spec.id, token.getBytes(StandardCharsets.UTF_8));
                written.put(slot(spec.id, ""), sha(token));
                continue;
            }
            Doc doc = Doc.parse(data == null ? new byte[0] : data);
            if (doc == null) throw new Invalid();
            Scope scope = scope(doc, spec);
            boolean edited = false;
            for (Key key : spec.keys) {
                Hit hit = find(doc, spec, scope, key.name);
                String current = hit == null ? "" : value(raw(doc, hit));
                String wanted = switch (key.role) {
                    case USER -> current.isEmpty() ? user : null;
                    // Foldcade's own earlier token is replaced. Any other stays.
                    case TOKEN -> current.isEmpty() || !token.equals(current) && wrote(ours, spec.id, key.name, current)
                        ? token : null;
                    case ENABLE -> truthy(current) ? null : key.on;
                };
                if (wanted == null) continue;
                edited = true;
                if (key.role == Role.TOKEN) written.put(slot(spec.id, key.name), sha(wanted));
                if (hit != null) {
                    Line line = doc.lines.get(hit.line);
                    line.text = line.text.substring(0, hit.start) + literal(spec, wanted) + line.text.substring(hit.end);
                    continue;
                }
                if (scope.end < 0) {
                    // Append the section. A file without a final newline gets one first.
                    if (!doc.lines.isEmpty() && doc.lines.get(doc.lines.size() - 1).eol.isEmpty())
                        doc.lines.get(doc.lines.size() - 1).eol = doc.nl;
                    doc.lines.add(new Line("[" + spec.section + "]", doc.nl));
                    scope = new Scope(doc.lines.size() - 1, doc.lines.size());
                }
                // After the section's last key or comment, so blank separators stay below it.
                int at = scope.end;
                while (at > scope.header + 1 && doc.lines.get(at - 1).text.isBlank()) at--;
                if (at > 0 && doc.lines.get(at - 1).eol.isEmpty()) doc.lines.get(at - 1).eol = doc.nl;
                doc.lines.add(at, new Line(key.name + " = " + literal(spec, wanted), doc.nl));
                scope = new Scope(scope.header, scope.end + 1);
            }
            if (!edited) continue;
            byte[] bytes = doc.bytes();
            if (bytes.length > LIMIT) throw new Invalid();
            changed.put(spec.id, bytes);
        }
        return new Result(changed, written);
    }

    /** Strict: only this target's token slots, each with a SHA-256. Anything else refuses the whole journal. */
    static Map<String, String> decode(Target target, JSONObject json) throws Invalid {
        Map<String, String> slots = new HashMap<>();
        for (Spec spec : target.files) {
            if (!spec.write) continue;
            for (Key key : spec.keys) if (key.role == Role.TOKEN) slots.put(slot(spec.id, key.name), "");
        }
        Map<String, String> ours = new LinkedHashMap<>();
        try {
            for (Iterator<String> names = json.keys(); names.hasNext(); ) {
                String name = names.next(), hash = json.getString(name);
                String[] hashes = hash.split(" ", -1);
                if (!slots.containsKey(name) || hashes.length > 4) throw new Invalid();
                for (String one : hashes) if (!HASH.matcher(one).matches()) throw new Invalid();
                ours.put(name, hash);
            }
        } catch (JSONException e) { throw new Invalid(); }
        return ours;
    }

    private static final Pattern HASH = Pattern.compile("#[A-Za-z0-9+/]{43}=");
}
