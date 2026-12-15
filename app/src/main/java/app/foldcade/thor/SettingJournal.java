/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONException;
import org.json.JSONObject;

/** Only touched on the device executor. Uninstalling the plugin removes these private backups. */
final class SettingJournal {
    enum Action { NONE, KEEP, APPLY, RESTORE, ACKNOWLEDGE }
    static Action decide(String method, String phase, String state, boolean again) {
        if (!state.equals("right") && !state.equals("wrong")) return Action.NONE;
        if (method.equals("settings.restore") && phase.equals("applied"))
            return state.equals("right") ? Action.RESTORE : Action.ACKNOWLEDGE;
        if (!method.equals("settings.apply")) return Action.NONE;
        boolean first = phase.equals("none") || phase.equals("failed");
        if (state.equals("right")) return first ? Action.KEEP : Action.NONE;
        return first || again ? Action.APPLY : Action.NONE;
    }

    private final File folder, original, journal;
    private final JSONObject record;
    SettingJournal(File root, String pkg, SettingFixes.Fix fix, long install) throws IOException, JSONException {
        folder = new File(root, "settings-fixes/" + pkg + "/" + fix.id() + "/" + install);
        original = new File(folder, "original");
        journal = new File(folder, "journal.json");
        record = journal.exists()
            ? new JSONObject(new String(Files.readAllBytes(journal.toPath()), StandardCharsets.UTF_8))
            : new JSONObject();
    }

    // A lost reply must never cause another silent apply, even if the player has since
    // changed the value back. An interrupted restore is safe to retry explicitly.
    static String recover(String phase, boolean restoring, String expected, String actual) {
        if (!phase.equals("prepared")) return phase;
        if (restoring && !expected.isEmpty() && expected.equals(actual)) return "restored";
        return "applied";
    }

    String phase(String currentHash) {
        return recover(record.optString("phase", "none"), record.optBoolean("restoring"),
            record.optString("afterHash"), currentHash);
    }

    boolean canRestore(String currentHash) { return phase(currentHash).equals("applied") && original.isFile(); }

    int inverse(SettingFixes.Fix fix) throws Exception {
        byte[] first = Files.readAllBytes(original.toPath());
        ExConfig config = fix.parse(first);
        if (config == null || !SettingFixes.hash(first).equals(record.getString("originalHash")))
            throw new IOException("Invalid settings backup");
        return config.value();
    }

    void rejected(String prior, boolean hadOriginal) throws Exception {
        // A rejected first attempt must not become the original for a later successful apply.
        if (!hadOriginal) record.remove("originalHash");
        finish(prior.equals("none") ? "failed" : prior);
    }

    boolean hasOriginal() { return record.has("originalHash"); }

    void prepare(SettingFixes.Fix fix, SettingFixes.Snapshot snapshot, int inverse) throws Exception {
        if (!hasOriginal()) {
            write(original, snapshot.bytes());
            record.put("originalHash", snapshot.beforeHash());
        } else if (inverse == SettingFixes.Operation.APPLY) {
            int slot = record.optInt("slot", 0);
            write(new File(folder, "again-" + slot), snapshot.bytes());
            record.put("slot", (slot + 1) % 3);
        }
        record.put("restoring", inverse != SettingFixes.Operation.APPLY);
        record.put("before", fix.parse(snapshot.bytes()).value());
        record.put("after", inverse == SettingFixes.Operation.APPLY ? fix.target() : inverse);
        record.put("beforeHash", snapshot.beforeHash());
        record.put("afterHash", snapshot.afterHash());
        finish("prepared");
    }

    void finish(String phase) throws Exception {
        record.put("phase", phase);
        write(journal, record.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void write(File file, byte[] bytes) throws Exception {
        File dir = file.getParentFile();
        Files.createDirectories(dir.toPath());
        File temp = File.createTempFile("pending-", ".tmp", dir);
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                Os.fchmod(out.getFD(), 0600);
                out.write(bytes);
                out.getFD().sync();
            }
            Os.rename(temp.getPath(), file.getPath());
            FileDescriptor fd = Os.open(dir.getPath(), OsConstants.O_NOFOLLOW | OsConstants.O_RDONLY, 0);
            try { Os.fsync(fd); } finally { Os.close(fd); }
        } finally { temp.delete(); }
    }
}
