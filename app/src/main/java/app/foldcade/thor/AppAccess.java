/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.Commands.*;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Process;
import java.util.Arrays;
import java.util.regex.Pattern;

/** A single validated request, executed on the device executor. */
/** [uid] is the package's uid in the plugin's own user; process checks count only that user's copy. */
record AppAccess(int user, String pkg, int uid, Grant grant, boolean stop) {
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+");
    static boolean validName(String pkg) {
        return pkg != null && pkg.length() <= 255 && PACKAGE.matcher(pkg).matches();
    }

    static AppAccess validate(Context context, String method, String arg, Bundle extras, String caller) throws Failure {
        boolean granting = "app.grant".equals(method);
        Grant grant = granting ? Grant.parse(arg) : null;
        if (granting && grant == null) throw new Failure("bad_request", "Unknown grant");
        String pkg = granting ? (extras == null ? null : extras.getString("package")) : arg;
        if (caller == null || !validName(pkg)) throw new Failure("bad_request", "Invalid package");
        PackageManager pm = context.getPackageManager();
        PackageInfo info;
        try {
            info = pm.getPackageInfo(pkg, grant == Grant.FILES ? PackageManager.GET_PERMISSIONS : 0);
        } catch (PackageManager.NameNotFoundException e) {
            throw new Failure("bad_request", "Package is not installed");
        }
        boolean stop = "app.stop".equals(method);
        String home = null;
        if (stop) {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (resolved != null && resolved.activityInfo != null) home = resolved.activityInfo.packageName;
        }
        ApplicationInfo app = info.applicationInfo;
        boolean files = info.requestedPermissions != null && Arrays.asList(info.requestedPermissions)
            .contains(Manifest.permission.MANAGE_EXTERNAL_STORAGE);
        if (app == null || !pkg.equals(info.packageName) || !allowed(pkg, caller, context.getPackageName(),
                grant, stop, home, app.enabled, app.flags, files)) {
            throw new Failure("bad_request", "Package is not eligible for this action");
        }
        // Android allocates 100,000 UIDs per user. UserHandle.getIdentifier() is hidden.
        return new AppAccess(Process.myUid() / 100_000, pkg, app.uid, grant, stop);
    }

    static boolean allowed(String pkg, String caller, String plugin, Grant grant, boolean stop,
                           String home, boolean enabled, int flags, boolean files) {
        if (pkg.equals(plugin)) return false;
        if (grant != null && grant != Grant.FILES) return pkg.equals(caller);
        if ((flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) return false;
        if (grant == Grant.FILES) return enabled && files;
        if (pkg.equals(caller)) return false;
        return !stop || (home != null && !pkg.equals(home) && !pkg.equals("com.topjohnwu.magisk"));
    }

    Bundle run(RootRunner root) throws Failure {
        Bundle reply = new Bundle();
        reply.putBoolean("ok", true);
        reply.putBoolean(grant == null ? "running" : "granted", apply(root));
        if (grant == null && !stop && (SaveRules.DUAL_SCREEN.packages().contains(pkg) || SaveRules.POKE_PREFS.packages().contains(pkg))) {
            // Android can hide another package's app-op from the launcher.
            reply.putBoolean("files", allowedMode(execute(root, appOpGet(user, pkg, Grant.FILES)), Grant.FILES));
        }
        return reply;
    }

    boolean apply(RootRunner root) throws Failure {
        if (grant != null) {
            Command get = appOpGet(user, pkg, grant);
            if (allowedMode(execute(root, get), grant)) return true;
            execute(root, appOpAllow(user, pkg, grant));
            return allowedMode(execute(root, get), grant);
        }
        if (stop) execute(root, forceStop(user, pkg));
        boolean running = running(execute(root, PROCESSES), pkg, uid);
        if (stop && running) throw new Failure("failed", "App is still running");
        return running;
    }

    private static String execute(RootRunner root, Command command) throws Failure {
        RootRunner.Result result = root.run(command);
        if (result.code() != 0) throw new Failure("failed", "Command failed: " + command);
        return result.out();
    }

    /** `ps -A -o UID,NAME`: another user's or profile's copy of the package never counts. */
    static boolean running(String output, String pkg, int uid) throws Failure {
        String[] lines = output.trim().split("\\n");
        if (lines.length < 2 || !lines[0].trim().matches("UID\\s+NAME")) throw new Failure("failed", "Invalid process list");
        for (int i = 1; i < lines.length; i++) {
            String[] fields = lines[i].trim().split("\\s+", 2);
            if (fields.length < 2 || !fields[0].equals(Integer.toString(uid))) continue;
            String name = fields[1].trim();
            if (name.equals(pkg) || name.startsWith(pkg + ":")) return true;
        }
        return false;
    }

    static boolean allowedMode(String output, Grant grant) throws Failure {
        Boolean allowed = null;
        for (String raw : output.split("\\n")) {
            String line = raw.trim();
            boolean uid = line.startsWith("Uid mode: ");
            if (uid) line = line.substring("Uid mode: ".length());
            if (line.equals("No operations.")) allowed = false;
            if (!line.startsWith(grant.op + ": ")) continue;
            String mode = line.substring(grant.op.length() + 2).split(";", 2)[0].trim();
            if (uid && !mode.equals("default")) return mode.equals("allow");
            allowed = mode.equals("allow");
        }
        if (allowed == null) throw new Failure("failed", "Invalid appops response");
        return allowed;
    }
}
