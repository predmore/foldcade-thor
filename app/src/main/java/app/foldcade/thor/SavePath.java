/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.content.pm.PackageManager;
import java.util.List;
import java.util.Map;

record SavePath(String root, String path) {
    private static final String SAVES = "nand/user/save";
    /**
     * [gameProcess] and [emulationActivity] say a game is running even when Hokkaido's
     * last-exit record doesn't: Banana Native plays in its own process, and Hokkaido's own
     * engine (yuzu) plays inside the main process while its emulation activity exists.
     */
    record Root(String pkg, List<String> files, String gameProcess, String emulationActivity) {
        String base() { return "/data/media/0/Android/data/" + pkg + "/files"; }
        boolean installed(Context context) {
            try { return context.getPackageManager().getApplicationInfo(pkg, 0).enabled; }
            catch (PackageManager.NameNotFoundException e) { return false; }
        }
    }
    static final Map<String, Root> ROOTS = Map.of("hokkaido", new Root("dev.lichii.android",
        List.of("config/config.ini", "keys/prod.keys", "nand/system/save/8000000000000010/su/avators/profiles.dat"),
        "dev.lichii.android:game", "dev.lichii.android/org.yuzu.yuzu_emu.activities.EmulationActivity"));

    static String[] available(Context context) {
        return ROOTS.keySet().stream().filter(id -> ROOTS.get(id).installed(context)).toArray(String[]::new);
    }
    static SavePath parse(String id) {
        int colon = id.indexOf(':');
        return colon < 0 ? new SavePath(id, "") : new SavePath(id.substring(0, colon), id.substring(colon + 1));
    }
    SavePath {
        Root spec = ROOTS.get(root);
        if (spec == null) throw new SecurityException("Unknown save root");
        if (!path.isEmpty()) {
            for (String part : path.split("/", -1)) checkName(part);
            if (!under(path, SAVES) && !under(SAVES, path)
                    && spec.files.stream().noneMatch(file -> under(file, path)))
                throw new SecurityException("Outside save tree");
        }
    }
    /** The worker's own temporary names, hidden so a leftover never joins a save. */
    static final String TEMP_PREFIX = ".foldcade-";

    static void checkName(String name) {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")
                || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(name))
            throw new SecurityException("Invalid save name");
    }
    private static boolean under(String child, String parent) {
        return child.equals(parent) || child.startsWith(parent + "/");
    }
    String id() { return root + ":" + path; }
    String name() { return path.isEmpty() ? root : path.substring(path.lastIndexOf('/') + 1); }
    SavePath child(String name) {
        checkName(name);
        return new SavePath(root, path.isEmpty() ? name : path + "/" + name);
    }
    SavePath parent() { return new SavePath(root, path.substring(0, Math.max(0, path.lastIndexOf('/')))); }
    boolean descendantOf(SavePath other) {
        return root.equals(other.root) && !path.equals(other.path) && (other.path.isEmpty() || under(path, other.path));
    }
    boolean readable() { return path.startsWith(SAVES + "/") || ROOTS.get(root).files.contains(path); }
    boolean profile() {
        return path.matches(SAVES + "/([a-fA-F0-9]{16}/[a-fA-F0-9]{32}|account/(?:[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}))");
    }
    SavePath title() {
        String[] parts = path.split("/", 7);
        if (parts.length < 6 || !path.startsWith(SAVES + "/")) return null;
        SavePath profile = new SavePath(root, SAVES + "/" + parts[3] + "/" + parts[4]);
        return profile.profile() && validTitle(parts[5]) ? profile.child(parts[5]) : null;
    }
    static boolean validTitle(String name) { return name.matches("[a-fA-F0-9]{16}"); }
    boolean writable() { return title() != null; }
    void requireWritable() { if (!writable()) throw new SecurityException("Read-only save path"); }
    /** The user partition, saves, storage, account or profile folder: a restore on a fresh install may create one, and nothing else here. */
    boolean creatableFolder() {
        return path.equals("nand/user") || path.equals(SAVES)
            || path.matches(SAVES + "/(?:[a-fA-F0-9]{16}|account)") || profile();
    }
    /** Where new folders may be created: the save root, a storage id or account folder, a profile, or within a title. */
    boolean acceptsFolders() { return path.equals("nand") || creatableFolder() || writable(); }
    /**
     * The folder that holds a write's temporary copy: the profile above a title, so no title tree
     * ever contains one, or the parent of a creatable folder. Same filesystem, so rename stays atomic.
     */
    SavePath staging() { return writable() ? title().parent() : parent(); }
}
