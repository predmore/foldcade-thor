/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.List;
import java.util.Locale;

/** The only shell command factory. Package arguments must pass both app policy and shell syntax checks. */
public final class Commands {
    private Commands() {}
    public enum Fan {
        QUIET("quiet"), BALANCED("balanced"), PERFORMANCE("performance"), DEFAULT("default");
        public final String wire;
        Fan(String wire) { this.wire = wire; }
        public static Fan parse(String v) {
            for (Fan f : values()) if (f.wire.equals(v)) return f;
            return null;
        }
        public static Fan request(String v) { Fan f = parse(v); return f == DEFAULT ? null : f; }
    }
    public enum Lights {
        OFF("off"), CHARGE("charge"), BREATHE("breathe"), USB("usb");
        public final String wire;
        Lights(String wire) { this.wire = wire; }
        public static Lights parse(String v) {
            for (Lights m : values()) if (m.wire.equals(v)) return m;
            return null;
        }
    }
    public enum Panel {
        TOP("top"), BOTTOM("bottom");
        final String wire;
        Panel(String wire) { this.wire = wire; }
        public static Panel parse(String v) {
            for (Panel p : values()) if (p.wire.equals(v)) return p;
            return null;
        }
    }
    public enum Screens {
        DUAL("dual"), TOP("top"), BOTTOM("bottom");
        public final String wire;
        Screens(String wire) { this.wire = wire; }
        public static Screens parse(String v) {
            for (Screens s : values()) if (s.wire.equals(v)) return s;
            return null;
        }
    }
    public static final class Command {
        final String shell;
        final long timeoutMs;
        private Command(String shell) { this(shell, 10_000); }
        private Command(String shell, long timeoutMs) { this.shell = shell; this.timeoutMs = timeoutMs; }
        @Override public String toString() { return shell; }
        @Override public boolean equals(Object o) { return o instanceof Command && shell.equals(((Command) o).shell); }
        @Override public int hashCode() { return shell.hashCode(); }
    }
    static Command gameNativeStat(int uid) {
        return gameNativeFiles(uid, "pluvia.db pluvia.db-wal",
            "stat -Lc \"%s:%y\" /proc/self/fd/0 <&3 || exit 1; ");
    }

    // Only these three files, with a fixed, app-owned destination. Check the open
    // descriptor's owner too, so a substituted symlink cannot expose another app's data.
    static Command gameNativeCopy(int uid) {
        return gameNativeFiles(uid, "pluvia.db pluvia.db-wal pluvia.db-shm",
            "cat <&3 > /data/user/0/" + BuildConfig.APPLICATION_ID + "/cache/gamenative/\"$f\" || exit 1; ");
    }

    private static Command gameNativeFiles(int uid, String files, String action) {
        if (uid < 10000 || uid >= 100000) throw new IllegalArgumentException("Invalid GameNative uid");
        // As in SaveSession, use the global mount namespace. Android hides other
        // packages' data directories in the plugin's own namespace, even from uid 0.
        return new Command("su -t 0 -c 'cd /data/data/app.gamenative/databases || exit 1; "
            + "for f in " + files + "; do "
            + "if [ \"$f\" != pluvia.db ] && [ ! -e \"$f\" ]; then continue; fi; "
            + "[ -f \"$f\" ] && [ ! -L \"$f\" ] || exit 1; "
            + "exec 3<\"$f\" || exit 1; "
            + "[ \"$(stat -Lc %u /proc/self/fd/0 <&3)\" = " + uid + " ] || exit 1; "
            + action
            + "exec 3<&-; done'");
    }
    enum Grant {
        USAGE("usage", "GET_USAGE_STATS"), SETTINGS("settings", "WRITE_SETTINGS"),
        FILES("files", "MANAGE_EXTERNAL_STORAGE");
        final String wire, op;
        Grant(String wire, String op) { this.wire = wire; this.op = op; }
        static Grant parse(String arg) {
            for (Grant grant : values()) if (grant.wire.equals(arg)) return grant;
            return null;
        }
    }
    static final Command PROCESSES = new Command("ps -A -o UID,NAME");
    private static String target(int user, String pkg, boolean uid) {
        if (user < 0 || !AppAccess.validName(pkg)) throw new IllegalArgumentException("Invalid app target");
        return " --user " + user + (uid ? " --uid " : " ") + pkg;
    }
    static Command appOpGet(int user, String pkg, Grant grant) {
        return new Command("appops get" + target(user, pkg, false) + " " + grant.op);
    }
    static Command appOpAllow(int user, String pkg, Grant grant) {
        return new Command("appops set" + target(user, pkg, grant == Grant.FILES) + " " + grant.op + " allow");
    }
    static Command install(int user, String caller, long size, String path) {
        if (user < 0 || !AppAccess.validName(caller) || !CallerPolicy.PINS.containsKey(caller)
                || size <= 0 || size > AppInstall.MAX_BYTES
                || !path.matches("/data/user/" + user + "/app[.]foldcade[.]thor([.]debug)?/cache/install-[0-9]+[.]apk")) {
            throw new IllegalArgumentException("Invalid install request");
        }
        // Give PackageManager a pipe. Its SELinux domain cannot open the private cache file.
        return new Command("/system/bin/cat " + path + " | /system/bin/pm install -r -i " + caller
            + " --user " + user + " -S " + size, 180_000);
    }
    /** Read-only: whether Banana Native's pack for a validated title has its full shader library. */
    static Command bananaShaders(String title) {
        // As in SaveSession, use the global mount namespace, where the pack's lower path is reachable.
        return new Command("su -t 0 -c '" + BananaShaders.statusScript(title) + "'");
    }
    /** Banana Native's launcher, bare, on a display that exists. No extras: Banana ignores them from other apps. */
    static Command bananaLauncher(int user, int display) {
        if (user < 0 || display < 0) throw new IllegalArgumentException("Invalid launcher target");
        return new Command("am start --user " + user + " --display " + display + " -n "
            + BananaShaders.PKG + "/" + BananaShaders.LAUNCHER);
    }
    static Command killCached(int user, String pkg) {
        return new Command("am kill" + target(user, pkg, false));
    }
    static Command forceStop(int user, String pkg) {
        return new Command("am force-stop" + target(user, pkg, false));
    }
    public static final Command ID = new Command("id -u");
    public static final Command FAN_GET = new Command("/system/bin/fanctl get");
    public static final Command LIGHTS_GET = new Command("/system/bin/stickfx get");
    public static final Command SCREEN_STATUS = new Command("/system/bin/screenblank status");
    public static final Command DISPLAYS = new Command("/system/bin/screenmove status");
    public static final Command APPWATCH_STATUS = new Command("/system/bin/appwatch status");
    public static final Command APPWATCH_STOP = new Command("/system/bin/appwatch stop");
    public static final Command APPWATCH_START = new Command("/system/bin/appwatch start");
    public static final Command BRIGHTNESS_MODULE = new Command(
        "test -d /data/adb/modules/thor-screenbright && test ! -e /data/adb/modules/thor-screenbright/disable && test ! -e /data/adb/modules/thor-screenbright/remove");
    public static Command fan(Fan v) { return new Command("/system/bin/fanctl " + java.util.Objects.requireNonNull(v).wire); }
    public static Command lights(Lights v) { return new Command("/system/bin/stickfx " + java.util.Objects.requireNonNull(v).wire); }
    public static Command panel(Panel p, boolean lit) {
        return new Command("/system/bin/screenblank " + (lit ? "on " : "off ") + java.util.Objects.requireNonNull(p).wire);
    }
    /** Unblank the destination before blanking the other panel. Never move an app. */
    public static List<Command> screens(Screens mode) {
        return switch (mode) {
            case DUAL -> List.of(panel(Panel.TOP, true), panel(Panel.BOTTOM, true));
            case TOP -> List.of(panel(Panel.TOP, true), panel(Panel.BOTTOM, false));
            case BOTTOM -> List.of(panel(Panel.BOTTOM, true), panel(Panel.TOP, false));
        };
    }
    private static int display(int id) {
        if (id < 0) throw new IllegalArgumentException("Invalid display ID");
        return id;
    }
    public static Command brightnessGet(int id) { return new Command("cmd display get-brightness --id " + display(id)); }
    public static float clamp(float level) {
        if (!Float.isFinite(level)) throw new IllegalArgumentException("Brightness must be finite");
        return Math.max(0.01f, Math.min(1f, level));
    }
    public static Command brightnessSet(int id, float level) {
        return new Command("cmd display set-brightness " + String.format(Locale.ROOT, "%.8f", clamp(level)) + " --id " + display(id));
    }
}
