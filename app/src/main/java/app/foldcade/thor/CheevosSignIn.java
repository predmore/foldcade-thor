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
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * cheevos.status, cheevos.apply and cheevos.restore. Validated on the device executor before any root work.
 * The token arrives only on apply, goes only to the root worker's private pipe, and is never returned or logged.
 */
record CheevosSignIn(Context context, Cheevos.Target target, AppAccess app, PackageInfo info, String method,
                     String user, String token) {
    static final String STATUS = "cheevos.status", APPLY = "cheevos.apply", RESTORE = "cheevos.restore";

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
        if (method.equals(APPLY)) {
            if (extras == null || extras.size() != 2 || !(extras.get("user") instanceof String u)
                    || !(extras.get("token") instanceof String t)) throw new Failure("bad_request", "Expected user and token");
            if (!Cheevos.validUser(u)) throw new Failure("bad_request", "Invalid username");
            if (!Cheevos.validToken(t)) throw new Failure("bad_request", "Invalid token");
            user = u;
            token = t;
        } else if (extras != null && !extras.isEmpty()) throw new Failure("bad_request", "Unknown sign-in argument");
        AppAccess app = AppAccess.validate(context, "app.status", pkg, null, caller);
        PackageInfo info = installed(context, pkg);
        if (info == null || info.applicationInfo.uid != app.uid()) throw new Failure("bad_request", "Emulator unavailable");
        if (info.getLongVersionCode() < target.minVersionCode()) throw new Failure("unsupported", "Emulator version unknown");
        return new CheevosSignIn(context, target, app, info, method, user, token);
    }

    // ---- Worker requests: the private pipe only ----

    enum Mode { STATUS, PLAN, APPLY, RESTORE }

    record Wire(Mode mode, Cheevos.Target target, String pkg, int uid, String user, String token,
                Map<String, String> expect, List<Cheevos.FilePlan> plan) {
        String encode() {
            try {
                JSONObject json = new JSONObject().put("mode", mode.name()).put("target", target.id())
                    .put("pkg", pkg).put("uid", uid);
                if (user != null) json.put("user", user);
                if (token != null) json.put("token", token);
                if (expect != null) json.put("expect", new JSONObject(expect));
                if (plan != null) json.put("plan", Cheevos.encode(plan));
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
                boolean credentials = mode == Mode.PLAN || mode == Mode.APPLY;
                if (credentials != (token != null) || (user != null && !Cheevos.validUser(user))
                        || (token != null && !Cheevos.validToken(token)) || (mode != Mode.STATUS && user == null))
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
                if ((mode == Mode.APPLY || mode == Mode.RESTORE) != (expect != null)) throw new SecurityException();
                List<Cheevos.FilePlan> plan = json.has("plan") ? Cheevos.decode(target, json.getJSONArray("plan")) : null;
                if ((mode == Mode.RESTORE) && plan == null || (mode == Mode.PLAN || mode == Mode.APPLY) && plan != null)
                    throw new SecurityException();
                return new Wire(mode, target, pkg, uid, user, token, expect, plan);
            } catch (SecurityException e) {
                throw new SecurityException("Invalid sign-in request");
            } catch (Exception e) {
                throw new SecurityException("Invalid sign-in request");
            }
        }
    }

    /** What the worker saw: never file contents or a token. */
    record Seen(String state, String user, boolean token, Map<String, String> hashes, List<Cheevos.FilePlan> plan,
                boolean restorable) {
        byte[] encode() {
            try {
                JSONObject json = new JSONObject().put("state", state).put("user", user).put("token", token)
                    .put("hashes", new JSONObject(hashes)).put("restorable", restorable);
                if (plan != null) json.put("plan", Cheevos.encode(plan));
                return json.toString().getBytes(StandardCharsets.UTF_8);
            } catch (JSONException impossible) { throw new AssertionError(impossible); }
        }

        static Seen decode(Cheevos.Target target, byte[] bytes) throws Exception {
            JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            Map<String, String> hashes = new HashMap<>();
            JSONObject seen = json.getJSONObject("hashes");
            for (Cheevos.Spec spec : target.files()) if (seen.has(spec.id())) hashes.put(spec.id(), seen.getString(spec.id()));
            List<Cheevos.FilePlan> plan = json.has("plan") ? Cheevos.decode(target, json.getJSONArray("plan")) : null;
            return new Seen(json.getString("state"), json.getString("user"), json.getBoolean("token"), hashes, plan,
                json.getBoolean("restorable"));
        }
    }

    // ---- Journal: what Foldcade changed, per package and install, in private no-backup storage ----

    static final class Journal {
        private final File file;
        String user;
        List<Cheevos.FilePlan> plan = List.of();

        Journal(File root, String pkg, long install, Cheevos.Target target) {
            File installs = new File(root, "cheevos/" + pkg);
            File[] siblings = installs.listFiles();
            if (siblings != null) for (File sibling : siblings) {
                if (sibling.getName().matches("[0-9]{1,18}") && Long.parseLong(sibling.getName()) != install) discard(sibling);
            }
            file = new File(installs, install + "/journal.json");
            try {
                if (file.exists()) {
                    JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                    user = json.getString("user");
                    plan = Cheevos.decode(target, json.getJSONArray("plan"));
                    if (!Cheevos.validUser(user)) throw new Cheevos.Invalid();
                }
            } catch (Exception unreadable) {
                // A damaged record can't undo anything safely. Never guess.
                user = null;
                plan = List.of();
            }
        }

        private static void discard(File dir) {
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            dir.delete();
        }

        boolean has() { return user != null && !plan.isEmpty(); }

        void save(String user, List<Cheevos.FilePlan> plan) throws Exception {
            this.user = user;
            this.plan = plan;
            if (plan.isEmpty()) {
                Files.deleteIfExists(file.toPath());
                return;
            }
            JSONObject json = new JSONObject().put("user", user).put("plan", Cheevos.encode(plan));
            SettingJournal.write(file, json.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    // ---- The call ----

    private Seen worker(SaveSession saves, Mode mode, String user, String token, Map<String, String> expect,
                        List<Cheevos.FilePlan> plan) throws Exception {
        Wire wire = new Wire(mode, target, app.pkg(), app.uid(), user, token, expect, plan);
        SettingFixes.Snapshot snapshot = saves.run(context, new SaveSession.Request(SaveSession.Op.CHEEVOS,
            SavePath.parse(SavePath.DATA), wire.encode())).snapshot();
        return Seen.decode(target, snapshot.bytes());
    }

    Bundle run(RootRunner root, SaveSession saves) throws Failure {
        try {
            Journal journal = new Journal(context.getNoBackupFilesDir(), app.pkg(), info.firstInstallTime, target);
            boolean running = app.apply(root);
            Seen seen = worker(saves, Mode.STATUS, journal.user, null, null, journal.has() ? journal.plan : null);
            boolean changed = false;
            if (method.equals(APPLY) && Cheevos.Account.SIGNED_OUT.equals(seen.state)
                    || method.equals(APPLY) && Cheevos.Account.SIGNED_IN.equals(seen.state) && seen.user.equalsIgnoreCase(user)) {
                Seen preview = worker(saves, Mode.PLAN, user, token, null, null);
                if (preview.plan != null && !preview.plan.isEmpty()) {
                    if (running) throw new Failure("busy", "Emulator is running");
                    requireSameInstall();
                    String priorUser = journal.user;
                    List<Cheevos.FilePlan> prior = journal.plan;
                    // Older plans only carry over for the same account. Another one means the player chose in between.
                    List<Cheevos.FilePlan> base = user.equalsIgnoreCase(String.valueOf(priorUser)) ? prior : List.of();
                    journal.save(user, Cheevos.merge(base, preview.plan));
                    try {
                        seen = worker(saves, Mode.APPLY, user, token, preview.hashes, null);
                    } catch (IllegalStateException rejected) {
                        // A definite refusal before publishing changed nothing. A lost reply keeps the record.
                        if (!String.valueOf(rejected.getMessage()).startsWith("committed:")) {
                            if (priorUser == null) journal.save(user, List.of());
                            else journal.save(priorUser, prior);
                        }
                        throw rejected;
                    }
                    changed = true;
                    // What a restore would now undo, as Foldcade reads it back.
                    seen = worker(saves, Mode.STATUS, journal.user, null, null, journal.plan);
                }
            } else if (method.equals(RESTORE) && journal.has() && seen.restorable) {
                if (running) throw new Failure("busy", "Emulator is running");
                requireSameInstall();
                seen = worker(saves, Mode.RESTORE, journal.user, null, seen.hashes, journal.plan);
                journal.save(journal.user, List.of());
                changed = true;
            }
            Bundle reply = new Bundle();
            reply.putBoolean("ok", true);
            reply.putString("state", seen.state);
            if (Cheevos.Account.SIGNED_IN.equals(seen.state)) reply.putString("user", seen.user);
            reply.putBoolean("running", running);
            reply.putBoolean("changed", changed);
            reply.putBoolean("canRestore", journal.has() && seen.restorable);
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
