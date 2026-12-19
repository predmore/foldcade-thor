/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.Commands.*;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** The single process-wide owner of root, capability cache and game recovery. */
final class DeviceController {
    private static DeviceController instance;
    static synchronized DeviceController get(Context context) {
        if (instance == null) instance = new DeviceController(context.getApplicationContext());
        return instance;
    }
    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "thor-device"));
    final RootSession root = new RootSession();
    final SaveSession saves = new SaveSession();
    private final GameNativeLibrary library = new GameNativeLibrary();
    private GameOverrides games;
    private boolean initialized, rootProbed;
    private boolean fanCap, lightsCap, brightnessCap, screensCap;
    private int bottomId = -1;
    private Bundle cached;
    private DeviceController(Context context) { this.context = context; }
    <T> Future<T> submit(Callable<T> action) { return executor.submit(action); }
    private GameOverrides games() throws Failure {
        if (games == null) games = new GameOverrides(root, new FileOverrideStore(context.getNoBackupFilesDir()));
        return games;
    }
    static Bundle error(String code, String message) {
        Bundle b = new Bundle(); b.putBoolean("ok", false); b.putString("error", code); b.putString("message", message); return b;
    }
    private Bundle emptyState() {
        Bundle b = new Bundle(); b.putBoolean("ok", true); b.putInt("protocol", 1);
        b.putString("device", "ayn-thor"); b.putString("root", root.state());
        b.putStringArray("saveRoots", new String[0]);
        b.putStringArray("settingFixes", new String[0]);
        b.putStringArray("savePackages", new String[0]);
        b.putStringArray("capabilities", new String[0]); return b;
    }
    static boolean canStopIdle(SaveBusy state) {
        return state != null && !state.activity() && !state.game() && !state.open() && !state.running() && !state.journal();
    }

    static boolean bool(Bundle b, String key, boolean fallback) throws Failure {
        if (b == null || !b.containsKey(key)) return fallback;
        Object value = b.get(key);
        if (!(value instanceof Boolean)) throw new Failure("bad_request", key + " must be a boolean");
        return (Boolean) value;
    }
    private static float level(Bundle b) throws Failure {
        Object v = b == null ? null : b.get("level");
        if (!(v instanceof Float) || !Float.isFinite((Float) v)) throw new Failure("bad_request", "level must be a finite float");
        return clamp((Float) v);
    }
    // The queued task owns the file even if the waiting binder thread is interrupted.
    Future<Bundle> submitInstall(AppInstall install) {
        try {
            return submit(() -> {
                try (install) {
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return install.run(root);
                } catch (Failure e) { return error(e.code, e.getMessage()); }
            });
        } catch (RuntimeException e) {
            install.close();
            throw e;
        }
    }
    Future<Bundle> submitDriver(GpuDrivers.Install install) {
        try {
            return submit(() -> {
                try (install) {
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return install.run(saves);
                } catch (Failure e) { return error(e.code, e.getMessage()); }
            });
        } catch (RuntimeException e) {
            install.close();
            throw e;
        }
    }
    Bundle handle(String method, String arg, Bundle extras) {
        return handle(method, arg, extras, null);
    }
    Bundle handle(String method, String arg, Bundle extras, String caller) {
        try {
            if (method == null) throw new Failure("bad_request", "Missing method");
            // Parse every argument before any probe or root command.
            Fan fan = null; Lights lights = null; Panel panel = null; Screens screens = null; float brightness = 0;
            switch (method) {
                case "firmware.status", "firmware.install" -> {
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return HokkaidoFirmware.handle(context, saves, method, arg, extras);
                }
                case BananaShaders.STATUS -> {
                    String title = BananaShaders.title(arg, extras);
                    if (!BananaShaders.available(context)) throw new Failure("unsupported", "Banana Native unavailable");
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return BananaShaders.status(root, title);
                }
                case BananaShaders.OPEN -> {
                    int display = BananaShaders.display(context, arg, extras);
                    if (!BananaShaders.available(context)) throw new Failure("unsupported", "Banana Native unavailable");
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return BananaShaders.open(root, display);
                }
                case GameNativeLibrary.METHOD -> {
                    if (arg != null || (extras != null && !extras.isEmpty()))
                        throw new Failure("bad_request", "Library takes no arguments");
                    int uid = GameNativeLibrary.uid(context);
                    if (uid < 0) throw new Failure("unsupported", "GameNative unavailable");
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return library.read(context.getCacheDir(), root, uid);
                }
                case "settings.status", "settings.apply", "settings.restore" -> {
                    EmulatorSettings settings = EmulatorSettings.validate(context, method, arg, extras, caller);
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return settings.run(root, saves, false);
                }
                case CheevosSignIn.STATUS, CheevosSignIn.APPLY -> {
                    CheevosSignIn signIn = CheevosSignIn.validate(context, method, arg, extras, caller);
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return signIn.run(root, saves);
                }
                case "app.stopIdle" -> {
                    if (arg == null || !SaveRules.POKE_PREFS.packages().contains(arg))
                        throw new Failure("bad_request", "Unsupported player");
                    AppAccess app = AppAccess.validate(context, "app.stop", arg, null, caller);
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    // The game can be paused underneath Home. A process check alone cannot
                    // distinguish that from a cached process left behind by Close game.
                    SaveBusy busy;
                    try {
                        busy = saves.run(context, new SaveSession.Request(SaveSession.Op.STATUS, SavePath.base(arg), "")).busy();
                    } catch (java.io.IOException e) {
                        throw new Failure("busy", "Cannot check the game");
                    }
                    if (!canStopIdle(busy)) throw new Failure("busy", "Game is still open");
                    // Only Android's background kill is allowed here. Never force-stop a new foreground task.
                    execute(killCached(app.user(), app.pkg()));
                    // am kill can return before the process exits. Only repeat the observation.
                    AppAccess status = AppAccess.validate(context, "app.status", arg, null, caller);
                    long deadline = android.os.SystemClock.elapsedRealtime() + 1000;
                    Bundle reply = status.run(root);
                    while (reply.getBoolean("running") && android.os.SystemClock.elapsedRealtime() < deadline) {
                        android.os.SystemClock.sleep(75);
                        reply = status.run(root);
                    }
                    return reply;
                }
                case "app.grant", "app.status", "app.stop" -> {
                    AppAccess app = AppAccess.validate(context, method, arg, extras, caller);
                    if (!rootProbed) probeRoot(false);
                    requireRoot();
                    return app.run(root);
                }
                case "state" -> { return state(bool(extras, "refresh", false)); }
                case "fan.set" -> { fan = Fan.request(arg); if (fan == null) throw new Failure("bad_request", "Unknown fan tier"); }
                case "lights.set" -> { lights = Lights.parse(arg); if (lights == null) throw new Failure("bad_request", "Unknown lights mode"); }
                case "brightness.set" -> { panel = Panel.parse(arg); if (panel == null) throw new Failure("bad_request", "Unknown panel"); brightness = level(extras); }
                case "screens.set" -> { screens = Screens.parse(arg); if (screens == null) throw new Failure("bad_request", "Unknown screen mode"); }
                case "game.begin" -> {
                    Object value = extras == null ? null : extras.get("fan");
                    fan = value instanceof String ? Fan.request((String) value) : null;
                    if (fan == null) throw new Failure("bad_request", "Unknown game fan tier");
                }
                case "game.end" -> {
                    if (games().active() == null) {
                        // A fresh process has no cached state; probe once rather than report root as denied.
                        Bundle b = initialized && cached != null ? new Bundle(cached) : state(false);
                        b.putBoolean("restored", false); return b;
                    }
                }
                default -> throw new Failure("bad_request", "Unknown method");
            }
            // A host can retain discovery across provider process death. Rebuild state lazily
            // for a valid authenticated action too, so an abandoned override can still heal.
            if (!initialized) state(false);
            requireRoot();
            switch (method) {
                case "fan.set" -> { require(fanCap); games().setFan(fan); }
                case "lights.set" -> {
                    require(lightsCap);
                    RootRunner.Result r = root.run(Commands.lights(lights));
                    // stickfx refuses a lit effect while every stick colour is black; say so, so the host can explain it.
                    if (r.code() != 0 && Parsers.needsColor(r.out())) throw new Failure("needs_color", "Every stick LED colour is black");
                    if (r.code() != 0) throw new Failure("failed", "Command failed: " + Commands.lights(lights));
                    verifyLights(lights);
                }
                case "brightness.set" -> {
                    require(brightnessCap);
                    execute(brightnessSet(panel == Panel.TOP ? Display.DEFAULT_DISPLAY : bottomId, brightness));
                    Bundle b = new Bundle(); b.putBoolean("ok", true); b.putFloat("level", brightness); return b;
                }
                case "screens.set" -> {
                    require(screensCap);
                    for (Command command : Commands.screens(screens)) execute(command);
                    RootRunner.Result actual = root.run(SCREEN_STATUS);
                    if (actual.code() != 0 || Parsers.screens(actual.out()) != screens) throw new Failure("failed", "Screen read-back did not match");
                }
                case "game.begin" -> { require(fanCap); games().begin(fan); }
                case "game.end" -> {
                    boolean restored = games().end(); Bundle b = state(false); b.putBoolean("restored", restored); return b;
                }
            }
            return state(false);
        } catch (Failure e) { return error(e.code, e.getMessage()); }
        catch (RuntimeException e) { Log.e("FoldcadeThor", "Device operation failed", e); return error("internal", "Device operation failed"); }
    }
    private void probeRoot(boolean refresh) {
        root.probe(refresh);
        rootProbed = true;
    }
    private void requireRoot() throws Failure {
        if (!"granted".equals(root.state())) throw new Failure("no_root", "Open Foldcade Thor or refresh its state after granting root");
    }
    private static void require(boolean available) throws Failure {
        if (!available) throw new Failure("unsupported", "The required thor-features module is unavailable");
    }
    private void execute(Command command) throws Failure {
        if (root.run(command).code() != 0) throw new Failure("failed", "Command failed: " + command);
    }
    private void verifyLights(Lights wanted) throws Failure {
        RootRunner.Result r = root.run(LIGHTS_GET);
        if (r.code() != 0 || Parsers.lights(r.out()) != wanted) throw new Failure("failed", "Lights read-back did not match");
    }
    private Float brightness(int id) {
        RootRunner.Result r = root.run(brightnessGet(id)); return r.code() == 0 ? Parsers.brightness(r.out()) : null;
    }
    private int bottomDisplay() {
        RootRunner.Result r = root.run(DISPLAYS);
        Integer id = (r.code() == 0 || r.code() == 1) ? Parsers.bottomDisplay(r.out()) : null;
        if (id != null && id != Display.DEFAULT_DISPLAY) return id;
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        if (manager != null) for (Display display : manager.getDisplays()) {
            if (display.getDisplayId() != Display.DEFAULT_DISPLAY) return display.getDisplayId();
        }
        return -1;
    }
    private Bundle state(boolean refresh) throws Failure {
        boolean probing = !initialized || refresh;
        if (refresh) saves.close();
        // The first state build always probes: an app call may have cached a denial from before root was granted.
        if (probing || !rootProbed) probeRoot(refresh);
        initialized = true;
        Bundle b = emptyState();
        if (!"granted".equals(root.state())) { cached = new Bundle(b); return b; }
        games();
        if (probing) {
            bottomId = bottomDisplay();
            fanCap = lightsCap = screensCap = true;
            brightnessCap = bottomId >= 0 && root.run(BRIGHTNESS_MODULE).code() == 0;
        }
        List<String> caps = new ArrayList<>();
        caps.add("apps");
        caps.add("install");
        if (GameNativeLibrary.uid(context) >= 0) caps.add(GameNativeLibrary.METHOD);
        EmulatorSettings.advertise(context, b, caps);
        CheevosSignIn.advertise(context, b, caps);
        SaveSession.Available available = saves.available(context);
        if (available.hokkaidoInstalled()) caps.add("firmware.hokkaido");
        if (BananaShaders.available(context)) caps.add(BananaShaders.CAPABILITY);
        String[] roots = available.roots();
        b.putStringArray("savePackages", available.packages());
        if (roots.length > 0) caps.add("saves");
        b.putStringArray("saveRoots", roots);
        if (fanCap) {
            RootRunner.Result r = root.run(FAN_GET); Fan value = r.code() == 0 ? Parsers.fan(r.out()) : null;
            if (value != null) {
                caps.add("fan"); caps.add("gameFan"); b.putString("fan", value.wire);
                GameOverrides.Override active = games().active();
                b.putString("fanBaseline", active == null ? value.wire : active.baseline().wire);
                if (active != null) b.putString("fanGame", active.tier().wire);
            } else if (probing) fanCap = false;
        }
        if (lightsCap) {
            RootRunner.Result r = root.run(LIGHTS_GET); Lights value = r.code() == 0 ? Parsers.lights(r.out()) : null;
            if (value != null) { caps.add("lights"); b.putString("lights", value.wire); }
            else if (probing) lightsCap = false;
        }
        if (brightnessCap) {
            Float top = brightness(Display.DEFAULT_DISPLAY), bottom = brightness(bottomId);
            if (top != null && bottom != null) { caps.add("brightness"); b.putFloat("brightnessTop", top); b.putFloat("brightnessBottom", bottom); }
            else if (probing) brightnessCap = false;
        }
        if (screensCap) {
            RootRunner.Result r = root.run(SCREEN_STATUS); Screens value = r.code() == 0 ? Parsers.screens(r.out()) : null;
            if (value != null) { caps.add("screens"); b.putString("screens", value.wire); }
            else if (probing) screensCap = false;
        }
        if (!"granted".equals(root.state())) b = emptyState();
        else b.putStringArray("capabilities", caps.toArray(new String[0]));
        cached = new Bundle(b); return b;
    }

    /** UI-only debug smoke hook; accepts no intents, caller strings, shell or external commands. */
    String smoke() {
        if (!BuildConfig.DEBUG) return "Unavailable";
        Bundle before = handle("state", null, null);
        if (!"granted".equals(before.getString("root"))) return "Root is required";
        List<String> result = new ArrayList<>();
        try {
            check(handle("fan.set", "quiet", null));
            Bundle game = new Bundle(); game.putString("fan", "performance");
            check(handle("game.begin", null, game));
            Bundle during = check(handle("state", null, null));
            if (!"quiet".equals(during.getString("fanBaseline"))) throw new IllegalStateException("Wrong baseline");
            check(handle("game.end", null, null));
            if (check(handle("game.end", null, null)).getBoolean("restored")) throw new IllegalStateException("End was not idempotent");
            result.add("Fan and game recovery passed");
            Bundle breathe = handle("lights.set", "breathe", null);
            check(handle("lights.set", "off", null));
            result.add(breathe.getBoolean("ok") ? "Lights passed" : "Lights off passed; breathe refused by CLI (see QA log)");
            for (String mode : new String[]{"bottom", "top", "dual"}) check(handle("screens.set", mode, null));
            result.add("Panel order and read-back passed");
            for (String panel : new String[]{"top", "bottom"}) {
                Bundle level = new Bundle(); level.putFloat("level", panel.equals("top") ? .30f : .20f);
                check(handle("brightness.set", panel, level));
                Bundle actual = check(handle("state", null, null));
                float bottom = panel.equals("top") ? before.getFloat("brightnessBottom") : .20f;
                if (Math.abs(actual.getFloat("brightnessTop") - .30f) > .01f || Math.abs(actual.getFloat("brightnessBottom") - bottom) > .01f) {
                    throw new IllegalStateException("Brightness independence/read-back failed");
                }
            }
            result.add("Independent brightness passed");
        } catch (Exception e) { result.add("FAILED: " + e.getMessage()); }
        finally {
            handle("game.end", null, null);
            try {
                Fan old = Fan.parse(before.getString("fan")); if (old != null) games().writeFan(old);
                Lights lights = Lights.parse(before.getString("lights")); if (lights != null) execute(Commands.lights(lights));
                for (Command c : Commands.screens(Screens.DUAL)) execute(c);
                if (before.containsKey("brightnessTop")) execute(brightnessSet(Display.DEFAULT_DISPLAY, before.getFloat("brightnessTop")));
                if (before.containsKey("brightnessBottom")) execute(brightnessSet(bottomId, before.getFloat("brightnessBottom")));
                result.add("Original fan, lights and brightness restored; both panels lit");
            } catch (Exception e) { result.add("RESTORE FAILED: " + e.getMessage()); }
        }
        String report = String.join("\n", result); Log.i("FoldcadeThorQA", report); return report;
    }
    String smokeSettings(String method) {
        if (!BuildConfig.DEBUG) return "Unavailable";
        String caller = "app.foldcade.debug";
        if (!CallerAuth.allowed(context, caller, null)) return "Install signed debug Foldcade first";
        List<String> lines = new ArrayList<>();
        Bundle state = handle("state", null, null);
        lines.add("Fixes " + java.util.Arrays.toString(state.getStringArray("settingFixes")));
        for (SettingFixes.Fix fix : SettingFixes.ALL) for (String pkg : fix.packages()) {
            boolean gbc = pkg.equals("com.explusalpha.GbcEmu");
            if (!gbc && !method.equals("settings.status")) continue;
            Bundle extras = new Bundle();
            extras.putString("package", pkg);
            String action = method;
            if (gbc && !method.equals("settings.status")) {
                extras.putBoolean("closeIdle", true);
                if (method.equals("settings.apply")) extras.putBoolean("again", true);
            } else if (pkg.endsWith(".GbaEmu") || fix != SettingFixes.EX) {
                // Only record kept for these. The debug write guard refuses every other edit.
                action = "settings.apply";
            }
            Bundle result;
            try {
                EmulatorSettings settings = EmulatorSettings.validate(context, action, fix.id(), extras, caller);
                requireRoot();
                result = settings.run(root, saves, true);
            } catch (Failure e) {
                if (e.code.equals("bad_request")) continue;
                result = error(e.code, e.getMessage());
            }
            lines.add(pkg + " " + action + " " + result);
        }
        String report = String.join("\n", lines);
        Log.i("FoldcadeThorQA", report);
        return report;
    }

    /** Debug only: the real calls, as signed debug Foldcade, with a fixed fake account. */
    String smokeCheevos(String method) {
        if (!BuildConfig.DEBUG) return "Unavailable";
        String caller = "app.foldcade.debug";
        if (!CallerAuth.allowed(context, caller, null)) return "Install signed debug Foldcade first";
        Bundle state = handle("state", null, null);
        String[] packages = state.getStringArray("cheevosPackages");
        List<String> lines = new ArrayList<>();
        lines.add("Sign-in " + java.util.Arrays.toString(packages));
        if (packages != null) for (String pkg : packages) {
            // As Foldcade would ask: the account and token only to sign in.
            Bundle extras = null;
            if (method.equals(CheevosSignIn.APPLY)) {
                extras = new Bundle();
                extras.putString("user", "FoldcadeQA");
                extras.putString("token", "FoldcadeQaToken0");
            }
            Bundle reply = handle(method, pkg, extras, caller);
            lines.add(pkg + " " + method.substring("cheevos.".length()) + " " + (reply.getBoolean("ok")
                ? reply.getString("state") + " " + reply.getString("user", "") + " changed=" + reply.getBoolean("changed")
                    + " running=" + reply.getBoolean("running")
                : reply.getString("error") + " " + reply.getString("message")));
        }
        String report = String.join("\n", lines);
        Log.i("FoldcadeThorQA", report);
        return report;
    }

    String smokeApps() {
        if (!BuildConfig.DEBUG) return "Unavailable";
        String caller = "app.foldcade.debug", target = "com.thorfeatures.stickcal";
        if (!CallerAuth.allowed(context, caller, null)) return "Install signed debug Foldcade first";
        String report;
        try {
            Bundle before = check(handle("app.status", target, null, caller));
            if (!before.getBoolean("running")) throw new IllegalStateException("Open StickCal first");
            Bundle after = check(handle("app.stop", target, null, caller));
            Bundle extras = new Bundle();
            extras.putString("package", caller);
            for (int i = 0; i < 2; i++) {
                Bundle files = check(handle("app.grant", "files", extras, caller));
                if (!files.getBoolean("granted")) throw new IllegalStateException("Files grant failed");
            }
            report = "StickCal running: true → " + after.getBoolean("running") + "\nDebug Foldcade files: granted twice";
        } catch (Exception e) { report = "FAILED: " + e.getMessage(); }
        Log.i("FoldcadeThorQA", report);
        return report;
    }

    private static Bundle check(Bundle result) {
        if (!result.getBoolean("ok")) throw new IllegalStateException(result.getString("error") + ": " + result.getString("message"));
        return result;
    }
}
