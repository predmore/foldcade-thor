/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SaveRules.*;
import android.content.Context;
import android.content.pm.PackageManager;
import java.util.*;
import java.util.stream.Stream;

/** Canonical document IDs. Only the relative part below a rule's base enters its matcher. */
record SavePath(String root, String path) {
    static final String HOKKAIDO = "hokkaido", ANDROID = "android-data", DATA = "primary:Android/data";
    static final String APPDATA = "appdata", PRIVATE_ID = "appdata:";
    static final String TEMP_PREFIX = ".foldcade-";
    static final String LOWER = "/data/media/0/Android/data";
    private static final Set<String> DENIED = Set.of("gpu_drivers", "cache", "code_cache", "lib", "cheats",
        "patches", "load", "textures", "resources", "shared_prefs", "databases");

    static Rule rule(String pkg) {
        return rule(ANDROID, pkg);
    }
    private static Rule rule(String root, String pkg) {
        for (Rule r : APPDATA.equals(root) ? PRIVATE : ALL) if (r.packages().contains(pkg)) return r;
        throw new SecurityException("Unknown save package");
    }
    static SavePath base(String pkg) {
        if (DUAL_SCREEN.packages().contains(pkg) || AZAHAR.contains(pkg) || M64.packages().contains(pkg)) return privateBase(pkg);
        return LEGACY.equals(pkg) ? parse(HOKKAIDO) : parse(DATA + "/" + pkg + "/" + rule(pkg).base());
    }
    static SavePath privateBase(String pkg) {
        return parse(PRIVATE_ID + pkg + "/" + rule(APPDATA, pkg).base());
    }
    static String tree(String root) {
        if (APPDATA.equals(root)) return PRIVATE_ID;
        if (ANDROID.equals(root)) return DATA;
        if (HOKKAIDO.equals(root)) return HOKKAIDO;
        throw new SecurityException("Unknown save root");
    }
    static SavePath parse(String id) {
        if (HOKKAIDO.equals(id)) return new SavePath(HOKKAIDO, "");
        if (id != null && id.startsWith(HOKKAIDO + ":")) return new SavePath(HOKKAIDO, id.substring(HOKKAIDO.length() + 1));
        if (id != null && id.startsWith(PRIVATE_ID)) return new SavePath(APPDATA, id.substring(PRIVATE_ID.length()));
        if (DATA.equals(id)) return new SavePath(ANDROID, "");
        if (id != null && id.startsWith(DATA + "/") && id.length() > DATA.length() + 1)
            return new SavePath(ANDROID, id.substring(DATA.length() + 1));
        throw new SecurityException("Unknown save root");
    }
    SavePath {
        tree(root);
        if (!path.isEmpty()) {
            for (String part : path.split("/", -1)) checkName(part);
            String pkg = packageOf(root, path);
            if (ANDROID.equals(root) && LEGACY.equals(pkg)) throw new SecurityException("Legacy tree only");
            Rule rule = rule(root, pkg, path);
            String prefix = prefix(root, pkg, path);
            if (!under(prefix, path)) {
                if (!under(path, prefix)) throw new SecurityException("Outside save base");
                String rel = path.substring(prefix.isEmpty() ? 0 : prefix.length() + 1);
                if (APPDATA.equals(root) && rule != M64) {
                    if (!rel.equals(privateFile(rule, pkg))) throw new SecurityException("Outside private settings");
                } else if (!rel.equals(MARKERS.get(pkg))) validate(rule, pkg, rel);
            }
        }
    }
    private static void validate(Rule rule, String pkg, String rel) {
        // A unit's contents belong to the game. Only reserve names through the unit itself.
        String[] parts = rel.split("/");
        // AE 246 strips only slashes from the header. checkName still applies to every segment.
        if (rule == M64 && !pkg.equals("org.mupen64plusae.v3.alpha") && parts.length >= 2
                && segment("{n64Game}", parts[1]) && parts[1].matches(".*[*?|<>\":].*"))
            throw new SecurityException("Invalid FZ header");
        int depth = parts.length;
        for (Unit unit : rule.units()) {
            if (match(unit.pattern(), rel) == Match.BELOW) {
                depth = unit.pattern().split("/").length;
                break;
            }
        }
        for (int i = 0; i < depth; i++) {
            String part = parts[i];
            String lower = part.toLowerCase(Locale.ROOT);
            if (lower.startsWith("shader") || lower.startsWith("log") || DENIED.contains(lower))
                throw new SecurityException("Reserved path");
        }
        if (!visible(rule, rel)) throw new SecurityException("Outside save tree");
    }
    boolean marker() { return rel().equals(MARKERS.get(pkg())); }
    static void checkName(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")
                || name.contains("\\") || name.startsWith(TEMP_PREFIX) || name.codePoints().anyMatch(Character::isISOControl)
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(name))
            throw new SecurityException("Invalid save name");
    }
    private static String packageOf(String root, String path) {
        return HOKKAIDO.equals(root) ? LEGACY : path.split("/", 2)[0];
    }
    private static Rule rule(String root, String pkg, String path) {
        Rule rule = rule(root, pkg);
        return rule == M64 && under(path, pkg + "/shared_prefs") ? M64_PREFS : rule;
    }
    private static String prefix(String root, String pkg, String path) {
        return HOKKAIDO.equals(root) ? "" : pkg + "/" + rule(root, pkg, path).base();
    }
    String pkg() { return packageOf(root, path); }
    Rule rule() { return rule(root, pkg(), path); }
    boolean appdata() { return APPDATA.equals(root); }
    private static String privateFile(Rule rule, String pkg) {
        return rule.settings().get(0).replace("{pkg}", pkg);
    }
    boolean installed(Context context) {
        if (appdata() && android.os.Process.myUid() >= 100000) return false;
        try { return context.getPackageManager().getApplicationInfo(pkg(), 0).enabled; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }
    String rel() {
        if (legacy()) return path;
        if (path.isEmpty()) return "";
        String prefix = prefix(root, pkg(), path);
        return path.length() <= prefix.length() ? "" : path.substring(prefix.length() + 1);
    }
    long maxFile() { return legacy() ? Long.MAX_VALUE : rule().maxFile(); }
    boolean legacy() { return HOKKAIDO.equals(root); }
    String absolute() { return (appdata() ? "/data/data" : LOWER) + (legacy() ? "/" + LEGACY + "/files" : "") + (path.isEmpty() ? "" : "/" + path); }
    String id() { return appdata() ? PRIVATE_ID + path : legacy() ? root + ":" + path : DATA + (path.isEmpty() ? "" : "/" + path); }
    String name() { return path.isEmpty() ? root : path.substring(path.lastIndexOf('/') + 1); }
    SavePath child(String name) {
        checkName(name);
        return new SavePath(root, path.isEmpty() ? name : path + "/" + name);
    }
    SavePath parent() { return new SavePath(root, path.substring(0, Math.max(0, path.lastIndexOf('/')))); }
    private static boolean under(String child, String parent) {
        return parent.isEmpty() || child.equals(parent) || child.startsWith(parent + "/");
    }
    boolean descendantOf(SavePath other) {
        return root.equals(other.root) && !path.equals(other.path) && under(path, other.path);
    }

    static boolean validTitle(String name) { return name.matches("[a-fA-F0-9]{16}"); }
    private static boolean segment(String token, String name) {
        return switch (token) {
            case "*" -> true;
            case "{hex8}" -> name.matches("[a-fA-F0-9]{8}");
            case "{swapTitle}" -> name.matches("04[0-9A-F]{11}000");
            case "{hex16}" -> validTitle(name);
            case "{hex32}" -> name.matches("[a-fA-F0-9]{32}");
            case "{dec8}" -> name.matches("[0-9]{8}");
            // Flycast getVmuPath replaces invalid characters in the 10-byte IP.BIN product number.
            case "{vmuA1}" -> name.matches("[^ /\\\\:*?|<>\"]{1,10}_vmu_save_A1[.]bin")
                && name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 10 + "_vmu_save_A1.bin".length();
            case "{n64Save}" -> name.matches(".+[.](eep|sra|fla|mpk)");
            // FZ f3c381bc and AE 33bf7021 use CountryCode.toString(), e.g. 0x58 maps to (E).
            // Keep bare letters for older folders.
            case "{n64Game}" -> name.matches("(?:.* (?:[(](?:Unknown|Demo|Beta|JU|JK|[GUFIJKSAE])[)]|[A-Z]) )?[a-fA-F0-9]{32}");
            case "{reg}" -> name.matches("USA|EUR|JAP");
            case "{uuid}" -> name.matches("[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
            default -> token.startsWith("*.") ? name.toLowerCase(Locale.ROOT).endsWith(token.substring(1)) : name.equals(token);
        };
    }
    private enum Match { NONE, ANCESTOR, EXACT, BELOW }
    private static Match match(String pattern, String rel) {
        if (rel.isEmpty()) return Match.ANCESTOR;
        String[] tokens = pattern.split("/"), names = rel.split("/");
        for (int i = 0; i < Math.min(tokens.length, names.length); i++)
            if (!segment(tokens[i], names[i])) return Match.NONE;
        return names.length == tokens.length ? Match.EXACT : names.length < tokens.length ? Match.ANCESTOR : Match.BELOW;
    }
    private static boolean exact(List<String> patterns, String rel) {
        return patterns.stream().anyMatch(p -> match(p, rel) == Match.EXACT);
    }
    private static boolean visible(Rule r, String rel) {
        for (String tree : r.trees()) if (match(tree, rel) != Match.NONE) return true;
        for (Unit u : r.units()) {
            Match m = match(u.pattern(), rel);
            if (m != Match.NONE && (m != Match.BELOW || u.kind() != Kind.FILE)) return true;
        }
        return Stream.of(r.files(), r.settings(), r.createOnly(), r.creatable()).flatMap(List::stream)
            .anyMatch(p -> match(p, rel) == Match.EXACT || match(p, rel) == Match.ANCESTOR);
    }
    private Unit spec() {
        if (rel().isEmpty()) return null;
        for (Unit u : rule().units()) {
            Match m = match(u.pattern(), rel());
            if (m == Match.EXACT || m == Match.BELOW) return u;
        }
        return null;
    }
    SavePath unit() {
        Unit u = spec();
        if (u == null) return null;
        int depth = u.pattern().split("/").length;
        return parse(base(pkg()).id() + (legacy() ? "" : "/") +
            String.join("/", Arrays.copyOf(rel().split("/"), depth)));
    }
    boolean profile() { return rule() == SWITCH && exact(List.of(PROFILE, USER), rel()); }
    SavePath title() { return !rel().isEmpty() && (rule() == SWITCH || rule() == SWAP2) ? unit() : null; }
    boolean settings() { return !rel().isEmpty() && (appdata() ? rule() != M64 : exact(rule().settings(), rel())); }
    boolean createOnly() { return !rel().isEmpty() && exact(rule().createOnly(), rel()); }
    boolean presenceOnly() { return INSTALLED.equals(rel()) && rule().files().contains(INSTALLED); }
    boolean readable() {
        if (rel().isEmpty() || presenceOnly()) return false;
        return writable() || createOnly() || settings() || exact(rule().files(), rel())
            || rule().trees().stream().anyMatch(t -> match(t, rel()) == Match.BELOW);
    }
    boolean permits(boolean directory) {
        if (rel().isEmpty()) return directory;
        if (presenceOnly()) return !directory;
        Unit u = spec();
        if (u != null && match(u.pattern(), rel()) == Match.EXACT)
            return u.kind() == Kind.EITHER || u.kind() == (directory ? Kind.DIRECTORY : Kind.FILE);
        return directory ? !(settings() || createOnly() || exact(rule().files(), rel())) : readable();
    }
    boolean writable() { return spec() != null; }
    void requireWritable() { if (!writable()) throw new SecurityException("Read-only save path"); }
    boolean creatableFolder() { return !rel().isEmpty() && exact(rule().creatable(), rel()); }
    boolean acceptsFolders() {
        if (pkg().isEmpty() || !under(path, prefix(root, pkg(), path))) return false;
        if (writable()) return permits(true);
        return Stream.of(rule().creatable().stream(), rule().createOnly().stream(), rule().units().stream().map(Unit::pattern))
            .flatMap(s -> s).anyMatch(p -> match(p, rel()) == Match.ANCESTOR &&
                p.split("/").length == (rel().isEmpty() ? 1 : rel().split("/").length + 1));
    }
    SavePath staging() { return writable() ? unit().parent() : parent(); }
}
