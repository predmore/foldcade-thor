/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * cheevos.status and cheevos.apply. Validated on the device executor before any root work. There's no restore:
 * signing out of Foldcade leaves each emulator signed in.
 * The token arrives only on apply, goes only to the root worker's private pipe, and is never returned or logged.
 */
record CheevosSignIn(Context context, Cheevos.Target target, AppAccess app, PackageInfo info, String method,
                     String user, String token) {
    static final String STATUS = "cheevos.status", APPLY = "cheevos.apply";

    static void advertise(Context context, Bundle state, List<String> capabilities) {
        if (Process.myUid() >= 100000) return;
        List<String> packages = new ArrayList<>();
        for (Cheevos.Target target : Cheevos.ALL) for (String pkg : target.packages()) {
            PackageInfo info = installed(context, pkg);
            if (info != null && info.getLongVersionCode() >= target.minVersionCode()) packages.add(pkg);
        }
        if (packages.isEmpty()) return;
        capabilities.add("cheevos");
        state.putStringArray("cheevosPackages", packages.toArray(new String[0]));
    }

    private static PackageInfo installed(Context context, String pkg) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(pkg, 0);
            return info.applicationInfo != null && info.applicationInfo.enabled ? info : null;
        } catch (PackageManager.NameNotFoundException e) { return null; }
    }

    static CheevosSignIn validate(Context context, String method, String pkg, Bundle extras, String caller) throws Failure {
        if (Process.myUid() >= 100000) throw new Failure("unsupported", "Sign-in requires Android user 0");
        Cheevos.Target target = Cheevos.find(pkg);
        if (target == null) throw new Failure("bad_request", "Unknown emulator");
        String user = null, token = null;
        int count = extras == null ? 0 : extras.size();
        if (method.equals(APPLY)) {
            if (count != 2 || !(extras.get("user") instanceof String u)
                    || !(extras.get("token") instanceof String t)) throw new Failure("bad_request", "Expected user and token");
            if (!Cheevos.validUser(u)) throw new Failure("bad_request", "Invalid username");
            if (!Cheevos.validToken(t)) throw new Failure("bad_request", "Invalid token");
            user = u;
            token = t;
        } else if (count > 0) throw new Failure("bad_request", "Expected no extras");
        AppAccess app = AppAccess.validate(context, "app.status", pkg, null, caller);
        PackageInfo info = installed(context, pkg);
        if (info == null || info.applicationInfo.uid != app.uid()) throw new Failure("bad_request", "Emulator unavailable");
        if (info.getLongVersionCode() < target.minVersionCode()) throw new Failure("unsupported", "Emulator version unknown");
        return new CheevosSignIn(context, target, app, info, method, user, token);
    }

    // ---- Worker requests: the private pipe only ----

    enum Mode { STATUS, PLAN, APPLY }

    /** [ours] is Foldcade's journal: only proof of which tokens Foldcade wrote, by Cheevos.slot. */
    record Wire(Mode mode, Cheevos.Target target, String pkg, int uid, String user, String token,
                Map<String, String> expect, Map<String, String> ours) {
        String encode() {
            try {
                JSONObject json = new JSONObject().put("mode", mode.name()).put("target", target.id())
                    .put("pkg", pkg).put("uid", uid).put("ours", new JSONObject(ours));
                if (user != null) json.put("user", user);
                if (token != null) json.put("token", token);
                if (expect != null) json.put("expect", new JSONObject(expect));
                return json.toString();
            } catch (JSONException impossible) { throw new AssertionError(impossible); }
        }

        /** Throws a SecurityException without a message: the request can hold a token. */
        static Wire decode(String arg) {
            try {
                JSONObject json = new JSONObject(arg);
                Mode mode = Mode.valueOf(json.getString("mode"));
                Cheevos.Target target = Cheevos.byId(json.getString("target"));
                String pkg = json.getString("pkg");
                int uid = json.getInt("uid");
                String user = json.has("user") ? json.getString("user") : null;
                String token = json.has("token") ? json.getString("token") : null;
                if (target == null || !target.packages().contains(pkg) || uid < 10000 || uid >= 100000)
                    throw new SecurityException();
                // Only a sign-in carries an account, and always with its token.
                boolean credentials = mode != Mode.STATUS;
                if (credentials != (token != null) || credentials != (user != null)
                        || (user != null && !Cheevos.validUser(user)) || (token != null && !Cheevos.validToken(token)))
                    throw new SecurityException();
                Map<String, String> expect = null;
                if (json.has("expect")) {
                    JSONObject hashes = json.getJSONObject("expect");
                    expect = new HashMap<>();
                    for (Cheevos.Spec spec : target.files()) {
                        String hash = hashes.getString(spec.id());
                        if (!hash.isEmpty() && !hash.matches("[a-zA-Z0-9+/]{43}=")) throw new SecurityException();
                        expect.put(spec.id(), hash);
                    }
                    if (hashes.length() != target.files().size()) throw new SecurityException();
                }
                if ((mode == Mode.APPLY) != (expect != null)) throw new SecurityException();
                Map<String, String> ours = Cheevos.decode(target, json.getJSONObject("ours"));
                return new Wire(mode, target, pkg, uid, user, token, expect, ours);
            } catch (Exception e) {
                throw new SecurityException("Invalid sign-in request");
            }
        }
    }

    /**
     * What the worker saw: never file contents or a token. [hashes] are the files' own, for the apply that follows.
     * From a PLAN, [changes] says whether a sign-in writes anything, and [written] holds each token's hash it would.
     */
    record Seen(String state, String user, boolean token, Map<String, String> hashes, boolean changes,
                Map<String, String> written) {
        byte[] encode() {
            try {
                return new JSONObject().put("state", state).put("user", user).put("token", token)
                    .put("hashes", new JSONObject(hashes)).put("changes", changes).put("written", new JSONObject(written))
                    .toString().getBytes(StandardCharsets.UTF_8);
            } catch (JSONException impossible) { throw new AssertionError(impossible); }
        }

        static Seen decode(Cheevos.Target target, byte[] bytes) throws Exception {
            JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            Map<String, String> hashes = new HashMap<>();
            JSONObject seen = json.getJSONObject("hashes");
            for (Cheevos.Spec spec : target.files()) if (seen.has(spec.id())) hashes.put(spec.id(), seen.getString(spec.id()));
            return new Seen(json.getString("state"), json.getString("user"), json.getBoolean("token"), hashes,
                json.getBoolean("changes"), Cheevos.decode(target, json.getJSONObject("written")));
        }
    }

    // ---- Journal: the hash of each token Foldcade wrote, per package and install, in private no-backup storage ----

    static final class Journal {
        private final File file;
        Map<String, String> ours = Map.of();

        Journal(File root, String pkg, long install, Cheevos.Target target) {
            File installs = new File(root, "cheevos/" + pkg);
            File[] siblings = installs.listFiles();
            if (siblings != null) for (File sibling : siblings) {
                if (sibling.getName().matches("[0-9]{1,18}") && Long.parseLong(sibling.getName()) != install) discard(sibling);
            }
            file = new File(installs, install + "/journal.json");
            try {
                if (file.exists()) ours = Cheevos.decode(target,
                    new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)));
            } catch (Exception unreadable) {
                // Without proof, every token there counts as the player's own, and is never replaced.
                ours = Map.of();
            }
        }

        private static void discard(File dir) {
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            dir.delete();
        }

        void save(Map<String, String> ours) throws Exception {
            this.ours = ours;
            if (ours.isEmpty()) {
                Files.deleteIfExists(file.toPath());
                return;
            }
            SettingJournal.write(file, new JSONObject(ours).toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    // ---- The call ----

    private Seen worker(SaveSession saves, Mode mode, Map<String, String> expect, Map<String, String> ours) throws Exception {
        boolean credentials = mode != Mode.STATUS;
        Wire wire = new Wire(mode, target, app.pkg(), app.uid(), credentials ? user : null, credentials ? token : null,
            expect, ours);
        SettingFixes.Snapshot snapshot = saves.run(context, new SaveSession.Request(SaveSession.Op.CHEEVOS,
            SavePath.parse(SavePath.DATA), wire.encode())).snapshot();
        return Seen.decode(target, snapshot.bytes());
    }

    Bundle run(RootRunner root, SaveSession saves) throws Failure {
        try {
            Journal journal = new Journal(context.getNoBackupFilesDir(), app.pkg(), info.firstInstallTime, target);
            boolean running = app.apply(root);
            Seen seen = worker(saves, Mode.STATUS, null, journal.ours);
            boolean changed = false;
            if (method.equals(APPLY) && Cheevos.eligible(seen.state, seen.user, user)) {
                Map<String, String> prior = journal.ours;
                Seen preview = worker(saves, Mode.PLAN, null, prior);
                if (preview.changes) {
                    if (running) throw new Failure("busy", "Emulator is running");
                    requireSameInstall();
                    // Recorded before the write, so a lost reply still leaves the token provably Foldcade's.
                    // While a token Foldcade wrote is being replaced, both hashes count, so a write that never
                    // lands can't turn the old token into the player's. The next line settles on the new one.
                    Map<String, String> next = new LinkedHashMap<>(prior);
                    next.putAll(preview.written);
                    Map<String, String> pending = new LinkedHashMap<>(next);
                    for (Map.Entry<String, String> written : preview.written.entrySet()) {
                        String old = prior.get(written.getKey());
                        if (old == null) continue;
                        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(java.util.Arrays.asList(old.split(" ")));
                        all.remove(written.getValue());
                        java.util.List<String> kept = new java.util.ArrayList<>(all);
                        // Earlier interrupted writes can stack up; the newest three old ones are plenty.
                        if (kept.size() > 3) kept = kept.subList(kept.size() - 3, kept.size());
                        kept.add(written.getValue());
                        pending.put(written.getKey(), String.join(" ", kept));
                    }
                    journal.save(pending);
                    try {
                        worker(saves, Mode.APPLY, preview.hashes, prior);
                    } catch (IllegalStateException rejected) {
                        // A definite refusal before publishing changed nothing.
                        if (!String.valueOf(rejected.getMessage()).startsWith("committed:")) journal.save(prior);
                        throw rejected;
                    }
                    journal.save(next);
                    changed = true;
                    seen = worker(saves, Mode.STATUS, null, journal.ours);
                }
            }
            Bundle reply = new Bundle();
            reply.putBoolean("ok", true);
            reply.putString("state", seen.state);
            // The name the emulator holds, even signed out: it never signs in another account over it.
            if (!seen.user.isEmpty()) reply.putString("user", seen.user);
            reply.putBoolean("changed", changed);
            reply.putLong("version", info.getLongVersionCode());
            return reply;
        } catch (Failure e) { throw e; }
        catch (Exception e) {
            String message = String.valueOf(e.getMessage());
            if (e instanceof IllegalStateException && message.startsWith("busy:")) throw new Failure("busy", message);
            if (e instanceof IllegalStateException && message.equals("fuse")) throw new Failure("unsupported", "FUSE-BPF unavailable");
            // Only the class: no message or trace from a path that saw a token.
            android.util.Log.w("FoldcadeThor", "Sign-in operation failed: " + e.getClass().getSimpleName());
            throw new Failure("failed", "Sign-in operation failed");
        }
    }

    private void requireSameInstall() throws Exception {
        PackageInfo current = context.getPackageManager().getPackageInfo(app.pkg(), 0);
        if (current.firstInstallTime != info.firstInstallTime || current.lastUpdateTime != info.lastUpdateTime)
            throw new Failure("busy", "Emulator installation changed");
    }
}
