/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Process;
import java.util.regex.Pattern;

/**
 * Banana Native, the engine inside Hokkaido, plays a Switch 2 game from a pack it prepares per title. Until the player
 * builds the whole shader set, it builds missing shaders during play, which can black out new scenes. This reads only
 * whether the pack has its full library, and opens Banana Native's own launcher, where the player builds it.
 * Banana's launcher ignores another app's intent extras unless the player turns on its ADB control, so the
 * launcher opens bare: no title, path or command is passed to it.
 */
final class BananaShaders {
    private BananaShaders() {}

    static final String STATUS = "shaders.status", OPEN = "shaders.open", CAPABILITY = "shaders";
    static final String PKG = "dev.lichii.android";
    static final String LAUNCHER = "dev.nxnative.android.MainActivity";
    private static final Pattern TITLE = Pattern.compile("[0-9A-F]{16}");

    enum State {
        /** No prepared Banana pack for the title: never started in Banana Native, or another engine plays it. */
        NONE("none"),
        /** Prepared, without the full shader library: missing shaders are built during play. */
        PARTIAL("partial"),
        /** The full shader library is in the pack. */
        FULL("full");
        final String wire;
        State(String wire) { this.wire = wire; }
    }

    static boolean validTitle(String title) { return title != null && TITLE.matcher(title).matches(); }

    /** Hokkaido installed and enabled for this user, with Banana Native's launcher in it. */
    static boolean available(Context context) {
        PackageManager pm = context.getPackageManager();
        try {
            ApplicationInfo app = pm.getApplicationInfo(PKG, 0);
            if (!app.enabled) return false;
            pm.getActivityInfo(new ComponentName(PKG, LAUNCHER), 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** The packs folder Banana Native uses by default, in the global mount namespace. */
    static String pack(String title) {
        if (!validTitle(title)) throw new IllegalArgumentException("Invalid title ID");
        return SavePath.LOWER + "/" + PKG + "/files/packs/" + title;
    }

    /**
     * One line, `none`, `partial` or `full`. A pack is Banana's when it has its `pack.tsv`. The full library is
     * `shaders/v-<version>/dmsh_vk.lib`; the one built during play sits deeper, under `shaders/layer/lib/v-<version>/`,
     * and never counts. Banana reads only the full library of its own shader version, which Foldcade can't ask it for.
     * Its newest play-time folder names the version it last played with, so after an update an older full library
     * is `partial`. With no play-time folder yet, any full library counts.
     */
    static String statusScript(String title) {
        String d = pack(title);
        return "d=" + d + "; "
            + "if [ -L \"$d\" ] || [ ! -d \"$d\" ] || [ -L \"$d/pack.tsv\" ] || [ ! -f \"$d/pack.tsv\" ]; then echo none; exit 0; fi; "
            + "v=$(ls -td \"$d\"/shaders/layer/lib/v-*/ 2>/dev/null | head -n 1); v=${v%/}; v=${v##*/}; "
            + "for f in \"$d\"/shaders/v-*/dmsh_vk.lib; do "
            + "if [ -n \"$v\" ] && [ \"$f\" != \"$d/shaders/$v/dmsh_vk.lib\" ]; then continue; fi; "
            + "if [ -f \"$f\" ] && [ ! -L \"$f\" ] && [ -s \"$f\" ]; then echo full; exit 0; fi; done; "
            + "echo partial";
    }

    static State parse(String output) throws Failure {
        String[] lines = output == null ? new String[0] : output.trim().split("\\n");
        String last = lines.length == 0 ? "" : lines[lines.length - 1].trim();
        for (State state : State.values()) if (state.wire.equals(last)) return state;
        throw new Failure("failed", "Unreadable shader status");
    }

    static boolean started(String output) {
        return output != null && output.contains("Starting:") && !output.contains("Error");
    }

    /** Validated before any root command: the title for status; for open, a display that exists now. */
    static String title(String arg, Bundle extras) throws Failure {
        if (!validTitle(arg) || (extras != null && !extras.isEmpty())) throw new Failure("bad_request", "Invalid title ID");
        return arg;
    }

    static int display(Context context, String arg, Bundle extras) throws Failure {
        Object value = extras == null ? null : extras.get("display");
        if (arg != null || extras == null || extras.size() != 1 || !(value instanceof Integer) || (Integer) value < 0)
            throw new Failure("bad_request", "display must be a display ID");
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        if (manager == null || manager.getDisplay((Integer) value) == null) throw new Failure("bad_request", "Unknown display");
        return (Integer) value;
    }

    static Bundle status(RootRunner root, String title) throws Failure {
        RootRunner.Result result = root.run(Commands.bananaShaders(title));
        if (result.code() != 0) throw new Failure("failed", "Cannot read the pack");
        Bundle reply = new Bundle();
        reply.putBoolean("ok", true);
        reply.putString("state", parse(result.out()).wire);
        return reply;
    }

    static Bundle open(RootRunner root, int display) throws Failure {
        // Android allocates 100,000 UIDs per user. UserHandle.getIdentifier() is hidden.
        RootRunner.Result result = root.run(Commands.bananaLauncher(Process.myUid() / 100_000, display));
        if (result.code() != 0 || !started(result.out())) throw new Failure("failed", "Banana Native didn't open");
        Bundle reply = new Bundle();
        reply.putBoolean("ok", true);
        return reply;
    }
}
