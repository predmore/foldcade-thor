/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import java.util.ArrayList;
import java.util.List;

import static app.foldcade.thor.SettingFixes.*;
import static app.foldcade.thor.SaveSession.Op.*;

/** Validated on the device executor, before any root work. */
record EmulatorSettings(Context context, Fix fix, AppAccess app, PackageInfo info, String caller,
                        String method, boolean closeIdle, boolean again, boolean hostChecked) {
    static void advertise(Context context, Bundle state, List<String> capabilities) {
        if (Process.myUid() >= 100000) return;
        boolean installed = false;
        List<String> ids = new ArrayList<>();
        for (Fix fix : ALL) for (String pkg : fix.packages()) {
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(pkg, 0);
                if (info.applicationInfo == null || !info.applicationInfo.enabled) continue;
                installed = true;
                if (info.getLongVersionCode() >= fix.minVersionCode()) {
                    ids.add(fix.id());
                    break;
                }
            } catch (PackageManager.NameNotFoundException ignored) { }
        }
        if (installed) capabilities.add("settings");
        state.putStringArray("settingFixes", ids.toArray(new String[0]));
    }

    static EmulatorSettings validate(Context context, String method, String id, Bundle extras, String caller)
            throws Failure {
        if (Process.myUid() >= 100000) throw new Failure("unsupported", "Settings require Android user 0");
        String pkg = extras == null ? null : extras.getString("package");
        Fix fix = find(id, pkg);
        if (fix == null) throw new Failure("bad_request", "Unknown fix or emulator");
        for (String key : extras.keySet()) {
            if ("package".equals(key) || ("closeIdle".equals(key) && !method.equals("settings.status"))
                    || (("again".equals(key) || ("hostChecked".equals(key) && fix.hostProbe()))
                        && method.equals("settings.apply"))) continue;
            throw new Failure("bad_request", "Unknown setting argument");
        }
        AppAccess app = AppAccess.validate(context, "app.status", pkg, null, caller);
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(pkg, 0);
            if (info.applicationInfo == null || !info.applicationInfo.enabled || info.applicationInfo.uid != app.uid())
                throw new Failure("bad_request", "Emulator unavailable");
            return new EmulatorSettings(context, fix, app, info, caller, method,
                DeviceController.bool(extras, "closeIdle", false), DeviceController.bool(extras, "again", false),
                DeviceController.bool(extras, "hostChecked", false));
        } catch (PackageManager.NameNotFoundException e) { throw new Failure("bad_request", "Emulator unavailable"); }
    }

    private Snapshot worker(SaveSession saves, SaveSession.Op op, int inverse, String expected) throws Exception {
        Operation operation = new Operation(fix, app.pkg(), app.uid(), inverse, expected, again);
        return saves.run(context, new SaveSession.Request(op, SavePath.parse(SavePath.DATA), operation.encode())).snapshot();
    }

    private SettingJournal.Action decide(String prior, Snapshot snapshot) {
        SettingJournal.Action action = SettingJournal.decide(method, prior, snapshot.state(), again);
        if (action == SettingJournal.Action.APPLY && !fix.allowed(again, hostChecked, snapshot.stranded()))
            return SettingJournal.Action.NONE;
        if (action == SettingJournal.Action.RESTORE || action == SettingJournal.Action.ACKNOWLEDGE)
            return snapshot.beforeHash().equals(snapshot.afterHash())
                ? SettingJournal.Action.ACKNOWLEDGE : SettingJournal.Action.RESTORE;
        return action;
    }

    Bundle run(RootRunner root, SaveSession saves, boolean debugCheck) throws Failure {
        try {
            java.io.File storage = context.getNoBackupFilesDir();
            if (BuildConfig.DEBUG && debugCheck) storage = new java.io.File(storage, "debug-check");
            SettingJournal journal = new SettingJournal(storage, app.pkg(), fix, info.firstInstallTime);
            boolean running = app.apply(root);
            boolean restore = method.equals("settings.restore") && journal.canRestore("");
            int inverse = restore ? journal.inverse() : Operation.APPLY;
            Snapshot snapshot = info.getLongVersionCode() < fix.minVersionCode() ? Snapshot.unavailable("unknown")
                : worker(saves, FIX_READ, inverse, "");
            String prior = journal.observe(snapshot);
            // A removed driver is the player's choice too, remembered before the restore it leads to.
            if (fix == DRIVER && "removed".equals(snapshot.state())) journal.rememberPlayerChoice();
            if (fix == DRIVER && !restore) snapshot = journal.playerDriver(snapshot);
            SettingJournal.Action action = decide(prior, snapshot);
            switch (action) {
                case KEEP -> journal.finish("kept");
                case ACKNOWLEDGE -> journal.finish("restored");
                case APPLY, RESTORE -> {
                    if (debugCheck && !app.pkg().equals("com.explusalpha.GbcEmu"))
                        throw new Failure("failed", "Debug check only edits GBC.emu");
                    if (action == SettingJournal.Action.RESTORE && !restore)
                        throw new Failure("failed", "Restore value unavailable");
                    if (running) {
                        if (fix.launch() || !closeIdle) throw new Failure("busy", "Emulator is running");
                        AppAccess stop = AppAccess.validate(context, "app.stop", app.pkg(), null, caller);
                        worker(saves, FIX_READ, inverse, "idle");
                        running = stop.apply(root);
                        String beforeClose = snapshot.beforeHash();
                        snapshot = worker(saves, FIX_READ, inverse, "");
                        if (fix != EX && !beforeClose.equals(snapshot.beforeHash()))
                            throw new Failure("busy", "Settings changed while closing");
                        if (decide(journal.observe(snapshot), snapshot) != action)
                            throw new Failure("busy", "Settings changed while closing");
                    }
                    PackageInfo current = context.getPackageManager().getPackageInfo(app.pkg(), 0);
                    if (current.firstInstallTime != info.firstInstallTime || current.lastUpdateTime != info.lastUpdateTime)
                        throw new Failure("busy", "Emulator installation changed");
                    boolean hadOriginal = journal.hasOriginal();
                    journal.prepare(fix, snapshot, inverse);
                    try {
                        Snapshot result = worker(saves, FIX_WRITE, inverse, snapshot.beforeHash());
                        if (!snapshot.afterHash().equals(result.beforeHash())) throw new java.io.IOException("Hash mismatch");
                        snapshot = result;
                    } catch (IllegalStateException rejected) {
                        // A definite pre-publish refusal can be retried. A lost reply stays prepared.
                        if (!rejected.getMessage().startsWith("committed:"))
                            journal.rejected(prior, hadOriginal);
                        throw rejected;
                    }
                    journal.finish(restore ? "restored" : "applied");
                }
                case NONE -> { }
            }
            Bundle reply = new Bundle();
            reply.putBoolean("ok", true);
            reply.putString("state", snapshot.state());
            if (!snapshot.detail().isEmpty()) reply.putString("detail", snapshot.detail());
            reply.putBoolean("running", running);
            reply.putString("phase", journal.phase(snapshot.beforeHash()));
            boolean canRestore = journal.canRestore(snapshot.beforeHash());
            if (fix == ANALYTICS && canRestore)
                canRestore = fix.parse(snapshot.bytes()) instanceof LaunchIni ini && ini.declined();
            reply.putBoolean("canRestore", canRestore);
            reply.putBoolean("stranded", snapshot.stranded());
            reply.putLong("version", info.getLongVersionCode());
            return reply;
        } catch (Failure e) { throw e; }
        catch (Exception e) {
            if (e instanceof IllegalStateException && String.valueOf(e.getMessage()).startsWith("busy:"))
                throw new Failure("busy", e.getMessage());
            android.util.Log.w("FoldcadeThor", "Settings operation failed", e);
            throw new Failure("failed", "Settings operation failed");
        }
    }
}
