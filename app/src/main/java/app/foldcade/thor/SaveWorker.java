/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static android.system.OsConstants.*;
import static app.foldcade.thor.SaveSession.*;
import static app.foldcade.thor.SettingFixes.*;

import android.content.ComponentName;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import java.io.*;
import java.nio.file.Files;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.*;

/** Separate app_process entry point. No exported Android component or listening socket. */
public final class SaveWorker {
    public static void main(String[] args) throws Exception {
        if (Os.getuid() != 0) throw new SecurityException("Root required");
        DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(FileDescriptor.in)));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out)));
        while (true) {
            Request request;
            try { request = Request.receive(in); } catch (EOFException e) { return; }
            Reply result;
            SaveWorker worker = new SaveWorker(System.nanoTime() + (request.op().timeoutSeconds() - 10L) * 1_000_000_000L);
            try { result = worker.execute(request); }
            catch (Exception e) {
                out.writeUTF(worker.fixPublished ? "committed: settings verification failed" : missing(e) ? MISSING + request.path().id()
                    : e instanceof IllegalStateException ? e.getMessage() : "Save operation failed: " + e);
                out.flush();
                continue;
            }
            result.send(out);
            out.flush();
        }
    }

    // Walk one component at a time with O_NOFOLLOW. Pin the opened directory for every
    // subsequent lookup, even if another process renames or replaces its path.
    private static final class Dir implements AutoCloseable {
        final ParcelFileDescriptor fd;
        final String path;
        Dir(String name) throws Exception {
            FileDescriptor raw = Os.open(name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC, 0);
            try {
                if (!S_ISDIR(Os.fstat(raw).st_mode)) throw new IOException("Expected directory");
                fd = ParcelFileDescriptor.dup(raw);
            } finally { Os.close(raw); }
            path = "/proc/self/fd/" + fd.getFd();
        }
        static Dir walk(String absolute) throws Exception {
            Dir current = new Dir("/");
            try {
                for (String part : absolute.substring(1).split("/")) {
                    Dir next = new Dir(current.path + "/" + part);
                    current.close();
                    current = next;
                }
                return current;
            } catch (Exception e) { current.close(); throw e; }
        }
        @Override public void close() throws IOException { fd.close(); }
    }
    static void requireSafeEntry(boolean directory, boolean regular, long links) {
        if (!directory && (!regular || links != 1)) throw new SecurityException("Unsupported save entry");
    }
    private static StructStat stat(String name) throws Exception {
        try {
            StructStat s = Os.lstat(name);
            requireSafeEntry(S_ISDIR(s.st_mode), S_ISREG(s.st_mode), s.st_nlink);
            return s;
        } catch (ErrnoException e) {
            if (e.errno == ENOENT) return null;
            throw e;
        }
    }
    private static Entry entry(SavePath path, StructStat s) throws IOException {
        if (s == null) throw new FileNotFoundException(path.id());
        boolean dir = S_ISDIR(s.st_mode);
        if (!path.permits(dir)) throw new SecurityException("Not readable");
        return new Entry(path, dir, s.st_size, s.st_mtim.tv_sec * 1000 + s.st_mtim.tv_nsec / 1000000);
    }
    /**
     * The session gives up on a request after its timeout and kills the su client, but this process can
     * outlive it. A write never lands after the caller was told it failed: publishing stops 10 s before
     * the timeout, which leaves room for su and app_process to start a fresh worker.
     */
    static final String MISSING = "not_found: ";
    private final long deadline;
    private SaveWorker(long deadline) { this.deadline = deadline; }
    private boolean fixPublished;
    private SavePath base;
    private SaveBusy game;
    private String locks;
    // Swap2-Native 0.2.5-beta, GameActivity.saveDir and SaveStore. A picked
    // folder supersedes this one. Never follow it, or split a two-part save.
    static final String UNSUPPORTED_SWAP_SAVE = "unsupported: Swap2 save layout";

    private void checkSwapSave(SavePath title) throws Exception {
        boolean custom;
        Dir opened;
        try {
            opened = Dir.walk("/data/data/" + title.pkg() + "/shared_prefs");
        } catch (Exception e) {
            // Android makes shared_prefs on the first preferences write: none yet means the default folder.
            if (missing(e)) return;
            throw new IllegalStateException("busy: cannot verify save settings", e);
        }
        try (Dir prefs = opened) {
            String file = prefs.path + "/launcher.xml";
            StructStat entry = stat(file);
            if (stat(file + ".bak") != null || entry != null &&
                    (!S_ISREG(entry.st_mode) || entry.st_uid != Os.fstat(prefs.fd.getFileDescriptor()).st_uid))
                throw new IllegalStateException("busy: cannot verify default save");
            custom = entry != null && !PrefsXml.defaultSwapSave(configBytes(file), title.name());
        } catch (Exception e) {
            throw new IllegalStateException("busy: cannot verify save settings", e);
        }
        if (custom) throw new IllegalStateException(UNSUPPORTED_SWAP_SAVE);
    }

    private SaveBusy busy(SavePath title) throws Exception {
        boolean swap = title.rule() == SaveRules.SWAP2;
        if (swap) checkSwapSave(title);
        boolean journal = false, locked = false;
        try (Dir parent = Dir.walk(title.parent().absolute())) {
            String prefix = parent.path + "/" + title.name();
            for (String suffix : SaveBusy.JOURNALS) journal |= stat(prefix + suffix) != null;
            if (swap) {
                if (stat(prefix + "_device") != null) throw new IllegalStateException(UNSUPPORTED_SWAP_SAVE);
                for (String suffix : SaveBusy.JOURNALS) journal |= stat(prefix + "_device" + suffix) != null;
            }
            StructStat lock = stat(prefix + ".lock");
            if (lock != null) {
                if (locks == null) locks = text("/proc/locks");
                locked = SaveBusy.locked(locks, lock.st_ino);
            }
        }
        return game.withTitleState(locked, journal);
    }
    private static boolean missing(Exception e) {
        return e instanceof ErrnoException errno && errno.errno == ENOENT || e instanceof FileNotFoundException;
    }
    private static String text(String file) throws IOException {
        return new String(Files.readAllBytes(new File(file).toPath()), java.nio.charset.StandardCharsets.UTF_8);
    }
    private SaveBusy banana(String pkg) throws Exception {
        String log = "";
        try (Dir dir = Dir.walk("/data/data/" + pkg + "/files")) {
            String file = dir.path + "/last-exit.txt";
            if (stat(file) != null) {
                try (ParcelFileDescriptor fd = open(file, O_RDONLY);
                     InputStream input = new FileInputStream(fd.getFileDescriptor())) {
                    byte[] bytes = input.readNBytes(1024 * 1024 + 1);
                    if (bytes.length > 1024 * 1024) throw new IOException("Unsupported save entry");
                    log = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        } catch (Exception e) {
            if (!missing(e)) throw e; // A fresh install has no files folder yet: no game has run.
        }
        SaveBusy state = SaveBusy.game(log, pid -> new File("/proc/" + pid).exists());
        return !state.running() && processAlive(pkg + ":game") ? new SaveBusy(true, null, false, false) : state;
    }

    private void inspect(SavePath path) throws Exception {
        locks = null;
        String pkg = path.pkg();
        String dump = SaveSignals.activities();
        boolean playing = path.rule().activities().stream().anyMatch(name ->
            SaveBusy.activityOpen(dump, new ComponentName(pkg, name).flattenToShortString()));
        if (path.rule() == SaveRules.SWAP2) playing |= processAlive(pkg + ":game");
        if (path.rule() == SaveRules.M64) {
            playing |= mupenRunning(pkg, SaveWorker::processAlive);
        }
        int uid;
        try (Dir folder = Dir.walk((path.appdata() ? "/data/data" : SavePath.LOWER) + "/" + pkg)) {
            uid = Os.fstat(folder.fd.getFileDescriptor()).st_uid;
        }
        try (Dir folder = Dir.walk(base.absolute())) {
            for (String name : path.rule().locks()) {
                StructStat lock = stat(folder.path + "/" + name);
                if (lock != null) {
                    if (locks == null) locks = text("/proc/locks");
                    playing |= SaveBusy.locked(locks, lock.st_ino);
                }
            }
        }
        boolean open = SaveSignals.batteryInUse(path, uid);
        SaveBusy legacy = path.legacy() ? banana(pkg) : new SaveBusy(false, null, false, false);
        game = legacy.withSignals(playing, open, SaveBusy.anyActivity(dump, pkg));
    }
    private void checkWrite(SavePath path) throws Exception {
        inspect(path);
        (path.title() == null ? game : busy(path.title())).check(true);
    }
    private void checkDeadline() {
        if (System.nanoTime() > deadline) throw new IllegalStateException("busy: the save write took too long");
    }
    static boolean mupenRunning(String pkg, java.util.function.Predicate<String> alive) {
        // Older builds (including AE 246) used a shared process name.
        return alive.test(pkg + ":EmulationProcess") || alive.test("paulscode.android.mupen64plusae.GameActivity");
    }
    static boolean processAlive(String name) {
        File[] procs = new File("/proc").listFiles();
        if (procs == null) throw new IllegalStateException("busy: cannot inspect processes");
        byte[] wanted = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (File proc : procs) {
            if (!proc.getName().matches("[0-9]+")) continue;
            try (InputStream in = new FileInputStream(new File(proc, "cmdline"))) {
                byte[] head = in.readNBytes(wanted.length + 1);
                if (head.length >= wanted.length && Arrays.equals(Arrays.copyOf(head, wanted.length), wanted)
                        && (head.length == wanted.length || head[wanted.length] == 0)) return true;
            } catch (IOException ignored) { /* The process ended while we looked. */ }
        }
        return false;
    }
    private SaveBusy status(SavePath path, String title) throws Exception {
        if (path.title() != null) {
            try { return busy(path.title()); }
            catch (Exception e) { if (missing(e)) return game; throw e; }
        }
        if (title.isEmpty()) return game;
        SavePath saves = SavePath.parse(base.id() + (base.legacy() ? "" : "/") + SaveRules.NAND);
        boolean locked = false, journal = false;
        List<Entry> storages;
        try { storages = list(saves); }
        catch (Exception e) {
            if (!missing(e)) throw e;
            storages = List.of(); // Nothing saved yet, so nothing is locked or mid-commit.
        }
        for (Entry storage : storages) {
            if (!storage.directory()) continue;
            for (Entry profile : list(storage.path())) {
                if (!profile.directory() || !profile.path().profile()) continue;
                SaveBusy b = busy(profile.path().child(title));
                locked |= b.locked();
                journal |= b.journal();
            }
        }
        return game.withTitleState(locked, journal);
    }
    private List<Entry> list(SavePath dir) throws Exception {
        List<Entry> result = new ArrayList<>();
        try (Dir parent = Dir.walk(dir.absolute())) {
            if (dir.marker()) return List.of();
            String[] names = names(parent.path);
            for (String name : names) {
                if (name.startsWith(SavePath.TEMP_PREFIX)) continue;
                try {
                    SavePath child = dir.child(name);
                    StructStat s = stat(parent.path + "/" + name);
                    if (s != null) result.add(entry(child, s));
                } catch (SecurityException ignored) { /* Hidden or unsafe entry. */ }
            }
        }
        return result;
    }

    static String[] names(String directory) throws IOException {
        List<String> names = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(new File(directory).toPath())) {
            for (var child : stream) {
                if (names.size() >= ENTRY_LIMIT) throw new ScanLimit("Directory exceeds 10,000 entries");
                names.add(child.getFileName().toString());
            }
        }
        return names.toArray(new String[0]);
    }

    private Reply bases() {
        List<Entry> result = new ArrayList<>();
        for (SaveRules.Rule rule : SaveRules.ALL) for (String pkg : rule.packages()) {
            discover(result, SavePath.base(pkg));
        }
        for (SaveRules.Rule rule : SaveRules.PRIVATE) for (String pkg : rule.packages()) {
            discover(result, SavePath.privateBase(pkg));
        }
        return new Reply(result, null);
    }

    private static void discover(List<Entry> result, SavePath path) {
        try (Dir dir = Dir.walk(path.absolute())) {
            result.add(entry(path, Os.fstat(dir.fd.getFileDescriptor())));
        } catch (Exception ignored) { /* Missing or unsafe base. */ }
    }

    private static void checkPrefs(SettingFixes.Fix fix, String dest) throws Exception {
        if (fix.format() != SettingFixes.Format.PREFS_XML) return;
        try { Os.lstat(dest + ".bak"); }
        catch (ErrnoException e) {
            if (e.errno == ENOENT) return;
            throw e;
        }
        throw new IllegalStateException("busy: preferences recovery pending");
    }

    private static void requireStopped(String pkg, int uid) throws Exception {
        String ps = SaveAttributes.command("/system/bin/ps", "-A", "-o", "UID,NAME");
        if (AppAccess.running(ps, pkg, uid)) throw new IllegalStateException("busy: emulator running");
    }

    private static byte[] configBytes(String path) throws Exception {
        try (ParcelFileDescriptor fd = open(path, O_RDONLY);
             InputStream in = new FileInputStream(fd.getFileDescriptor())) {
            return in.readNBytes(SettingFixes.LIMIT + 1);
        }
    }

    private static boolean stranded(Fix fix, Config config, String pkg) throws Exception {
        for (String path : fix.probes(config)) {
            File card = new File(SavePath.LOWER + "/" + pkg + "/files", path);
            try (Dir dir = Dir.walk(card.getParent())) {
                StructStat entry = stat(dir.path + "/" + card.getName());
                if (entry != null && entry.st_size > 0) return true;
            } catch (ErrnoException e) { if (!missing(e)) throw e; }
        }
        return false;
    }

    // No game identifier is supplied by the caller. Any relevant override prevents global setup.
    static boolean shadowed(Operation op, Config config) throws Exception {
        if (op.inverse() != Operation.APPLY) return false;
        Fix fix = op.fix();
        String pkg = op.pkg();
        // A driver the player added means they've picked drivers themselves, even when the setting reads System.
        if (fix == DRIVER) return config.value() != fix.target() && driverFolder(GpuDrivers.forPackage(pkg)) != DriverFolder.CLEAN;
        if (!fix.external() || fix == FLYCAST || fix.launch()) return config.shadowed();
        String files = SavePath.LOWER + "/" + pkg + "/files";
        SettingsIni ini = (SettingsIni) config;
        if (!ini.autoOverrides()) return false;
        List<String> folders = fix == RETRO ? SettingsIni.retroFolders(pkg, ini.retroDirectory())
            : List.of(files + (fix == DUCK ? "/gamesettings" : "/GameSettings"));
        if (folders.isEmpty()) throw new IOException("Unsupported override directory");
        OverrideBudget budget = new OverrideBudget();
        for (String folder : folders) if (scanOverrides(folder, fix, budget)) return true;
        return false;
    }

    private static final int ENTRY_LIMIT = 10_000;
    static final class ScanLimit extends IOException {
        ScanLimit(String message) { super(message); }
    }

    static final class OverrideBudget {
        private int entries = ENTRY_LIMIT, remaining = 4 * LIMIT;

        void entry() throws ScanLimit {
            if (--entries < 0) throw new ScanLimit("Override scan exceeds 10,000 files and directories");
        }

        boolean check(Fix fix, byte[] bytes) throws IOException {
            if (bytes.length > LIMIT) throw new ScanLimit("Override file exceeds 1 MiB");
            if ((remaining -= bytes.length) < 0) throw new ScanLimit("Override scan exceeds 4 MiB");
            if (!(fix.parseOverride(bytes) instanceof SettingsIni ini)) throw new IOException("Invalid override");
            return ini.override();
        }
    }

    private static boolean scanOverrides(String folder, Fix fix, OverrideBudget budget) throws Exception {
        Dir root;
        try { root = Dir.walk(folder); }
        catch (ErrnoException e) { if (missing(e)) return false; throw e; }
        try (root) {
            if (fix != RETRO) return overrides(root.path, fix, budget, SaveWorker::configBytes);
            for (String core : names(root.path)) {
                String path = root.path + "/" + core;
                StructStat entry = stat(path);
                if (entry == null || !S_ISDIR(entry.st_mode)) continue;
                budget.entry();
                try (Dir dir = new Dir(path)) {
                    if (overrides(dir.path, fix, budget, SaveWorker::configBytes)) return true;
                }
            }
            return false;
        }
    }

    interface OverrideReader { byte[] read(String path) throws Exception; }

    static boolean overrides(String directory, Fix fix, OverrideBudget budget, OverrideReader reader) throws Exception {
        for (String name : names(directory)) {
            if (!name.toLowerCase(Locale.ROOT).endsWith(fix == RETRO ? ".cfg" : ".ini")) continue;
            budget.entry();
            if (budget.check(fix, reader.read(directory + "/" + name))) return true;
        }
        return false;
    }

    // Read only the built-in home. Never resolve or follow a path from preferences.
    private static boolean defaultFlycastHome(int uid) {
        try (Dir prefs = Dir.walk("/data/data/com.flycast.emulator/shared_prefs")) {
            String file = prefs.path + "/com.flycast.emulator_preferences.xml";
            StructStat entry = stat(file);
            return entry != null && S_ISREG(entry.st_mode) && entry.st_uid == uid
                && stat(file + ".bak") == null && PrefsXml.defaultFlycastHome(configBytes(file));
        } catch (Exception invalid) { return false; }
    }

    private static boolean stockMemoryStick(int uid) {
        try (Dir files = Dir.walk("/data/data/org.ppsspp.ppsspp/files")) {
            String file = files.path + "/memstick_dir.txt";
            StructStat entry = stat(file);
            return entry != null && S_ISREG(entry.st_mode) && entry.st_uid == uid
                && stockStick(new String(configBytes(file), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception invalid) { return false; }
    }

    private static boolean exclusiveStockStick(int uid) {
        if (!stockMemoryStick(uid)) return false;
        try {
            if (stat("/data/data/org.ppsspp.ppssppgold") != null) return false;
            String duo = "/data/data/org.ppsspp.ppssppduo";
            StructStat app = stat(duo);
            if (app == null) return true;
            try (Dir files = Dir.walk(duo + "/files")) {
                String file = files.path + "/memstick_dir.txt";
                StructStat entry = stat(file);
                return entry != null && S_ISREG(entry.st_mode) && entry.st_uid == app.st_uid
                    && separateDuoStick(new String(configBytes(file), java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception invalid) { return false; }
    }

    private Reply fix(Request request) throws Exception {
        SettingFixes.Operation op = SettingFixes.Operation.decode(request);
        String pkg = op.pkg();
        SettingFixes.Fix fix = op.fix();
        boolean write = request.op() == Op.FIX_WRITE;
        if (op.expected().equals("idle")) {
            SettingFixes.requireIdle(SaveSignals.activities(), pkg);
            return new Reply(List.of(), null);
        }
        // /data/data is the physical user-0 directory. /data/user/0 can be a symlink.
        if (fix == FLYCAST && !defaultFlycastHome(op.uid())) {
            if (write) throw new IllegalStateException("busy: Flycast home changed");
            return new Reply(List.of(), null, Snapshot.unavailable("unknown"));
        }
        // Gold and PPSSPP Duo rely on their own updates and can share the stock INI.
        if (fix == PSP && !exclusiveStockStick(op.uid())) {
            if (write) throw new IllegalStateException("busy: Memory Stick changed");
            return new Reply(List.of(), null, Snapshot.unavailable("unknown"));
        }
        File target = fix.path(pkg);
        if (write && fix.external() && !"true".equals(SaveAttributes.command(
                "/system/bin/getprop", "ro.fuse.bpf.is_running"))) throw new IllegalStateException("fuse");
        try (Dir parent = Dir.walk(target.getParent())) {
            String dest = parent.path + "/" + target.getName();
            checkPrefs(fix, dest);
            StructStat old = stat(dest);
            if (old == null) throw new FileNotFoundException();
            // SAF creates shared PSP files as MediaProvider, in the media_rw group.
            int owner = op.uid();
            if (fix == PSP) {
                StructStat folder = Os.fstat(parent.fd.getFileDescriptor());
                if (folder.st_gid != 1023 || old.st_gid != 1023 || folder.st_uid < 10000
                        || folder.st_uid >= 100000) throw new SecurityException();
                owner = folder.st_uid;
            }
            if (!S_ISREG(old.st_mode) || old.st_nlink != 1 || old.st_uid != owner
                    || Os.fstat(parent.fd.getFileDescriptor()).st_uid != owner) throw new SecurityException();
            try (ParcelFileDescriptor previous = open(dest, O_RDONLY)) {
                unchanged(dest, previous);
                if (Os.fstat(previous.getFileDescriptor()).st_uid != owner) throw new SecurityException();
                byte[] data;
                try (InputStream in = new FileInputStream(previous.getFileDescriptor())) {
                    data = in.readNBytes(SettingFixes.LIMIT + 1);
                }
                Config config = fix.parse(data);
                boolean apply = op.inverse() == Operation.APPLY;
                if (fix == DRIVER) {
                    String state;
                    try { state = driverState(op, config, data); }
                    catch (Exception e) {
                        if (write) throw e;
                        state = "unknown";
                    }
                    if (state != null) {
                        if (write) throw new IllegalStateException("busy: driver " + state);
                        return new Reply(List.of(), null, state.equals("removed")
                            ? new Snapshot(state, data, hash(data), hash(data)) : Snapshot.unavailable(state));
                    }
                }
                boolean right = config != null && fix.right(config);
                byte[] edited = null;
                boolean risk = false;
                if (config != null) {
                    try {
                        if (shadowed(op, config)) {
                            if (write) throw new IllegalStateException("busy: game override");
                            return new Reply(List.of(), null, Snapshot.unavailable("shadowed"));
                        }
                        risk = stranded(fix, config, pkg);
                    } catch (Exception e) {
                        if (write) throw e;
                        return new Reply(List.of(), null, e instanceof ScanLimit
                            ? Snapshot.scanLimit(e.getMessage()) : Snapshot.unavailable("unknown"));
                    }
                    if (write && apply && risk && !op.confirmed()) throw new IllegalStateException("busy: card in use");
                    edited = apply ? (right ? data : config.edit(fix.target()))
                        : config.restore(op.inverse(), fix.target());
                    if (edited != null && edited != data && fix.parse(edited) == null) edited = null;
                }
                if (!write) {
                    Snapshot result = edited == null ? Snapshot.unavailable("unknown")
                        : new Snapshot(right ? "right" : "wrong", data, hash(data), hash(edited), risk);
                    return new Reply(List.of(), null, result);
                }
                if (edited == null || Arrays.equals(data, edited) || !SettingFixes.hash(data).equals(op.expected()))
                    throw new IllegalStateException("busy: settings changed");
                if (fix == DRIVER && apply) requireSelectable(GpuDrivers.forPackage(pkg), op.uid());
                requireStopped(pkg, op.uid());
                publishFix(parent, previous, dest, data, edited, pkg, op);
                Config actual = fix.parse(configBytes(dest));
                if (actual == null || !Arrays.equals(edited, actual.data())) throw new IOException("Settings changed");
                String hash = SettingFixes.hash(edited);
                return new Reply(List.of(), null, new SettingFixes.Snapshot(
                    fix.right(actual) ? "right" : "wrong", edited, hash, hash, stranded(fix, actual, pkg)));
            }
        } catch (Exception e) {
            if (!write && missing(e)) return new Reply(List.of(), null, SettingFixes.Snapshot.unavailable("missing"));
            throw e;
        }
    }

    static void clearFixTemps(String parent) throws IOException {
        for (String name : names(parent)) {
            if (!name.matches("\\.foldcade-fix-[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\\.tmp")) continue;
            var file = new File(parent, name).toPath();
            if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file);
        }
    }

    private void publishFix(Dir parent, ParcelFileDescriptor previous, String dest, byte[] data,
                            byte[] edited, String pkg, SettingFixes.Operation op) throws Exception {
        SaveAttributes plan = SaveAttributes.plan(parent.fd, previous, false, true);
        plan.verify(previous);
        clearFixTemps(parent.path);
        String tmp = parent.path + "/.foldcade-fix-" + UUID.randomUUID() + ".tmp";
        try (ParcelFileDescriptor file = open(tmp, O_CREAT | O_EXCL | O_WRONLY)) {
            boolean moved = false;
            try {
                if (op.fix() == PSP) plan.inheritProject(file);
                plan.apply(file);
                try (FileOutputStream out = new FileOutputStream(file.getFileDescriptor())) {
                    out.write(edited);
                    Os.fsync(file.getFileDescriptor());
                }
                if (!Arrays.equals(configBytes(tmp), edited)) throw new IOException("Settings verification failed");
                requireStopped(pkg, op.uid());
                plan.verify(file);
                plan.verify(previous);
                if (!Arrays.equals(configBytes(dest), data)) throw new IllegalStateException("busy: settings changed");
                requireStopped(pkg, op.uid());
                Config config = op.fix().parse(data);
                if (shadowed(op, config) || (op.inverse() == Operation.APPLY && !op.confirmed()
                        && stranded(op.fix(), config, pkg))) throw new IllegalStateException("busy: settings changed");
                requireStopped(pkg, op.uid());
                if (op.fix() == FLYCAST && !defaultFlycastHome(op.uid()))
                    throw new IllegalStateException("busy: Flycast home changed");
                if (op.fix() == PSP && !exclusiveStockStick(op.uid()))
                    throw new IllegalStateException("busy: Memory Stick changed");
                if (op.fix() == DRIVER && op.inverse() == Operation.APPLY) requireSelectable(GpuDrivers.forPackage(pkg), op.uid());
                checkPrefs(op.fix(), dest);
                unchanged(tmp, file);
                unchanged(dest, previous);
                checkDeadline();
                Os.rename(tmp, dest);
                fixPublished = moved = true;
                Os.fsync(parent.fd.getFileDescriptor());
                unchanged(dest, file);
                plan.verify(file);
            } finally {
                if (!moved) Os.remove(tmp);
            }
        }
    }

    enum DriverFolder { CLEAN, MISSING, OTHERS }

    /** CLEAN: the folder holds Foldcade's file, if anything. Never follows a link or reads another file. */
    private static DriverFolder driverFolder(GpuDrivers.Driver driver) throws Exception {
        try (Dir dir = Dir.walk(driver.folder())) {
            return GpuDrivers.othersPresent(names(dir.path), driver) ? DriverFolder.OTHERS : DriverFolder.CLEAN;
        } catch (Exception e) {
            if (missing(e)) return DriverFolder.MISSING;
            throw e;
        }
    }

    /**
     * For an apply, why Foldcade must not select its driver, or null:
     * - "shadowed": the player has a driver of their own, picked in the setting or added to the folder.
     * - "removed": the setting names Foldcade's file, but the file is gone.
     * - "unknown": the folder isn't there to judge.
     */
    static String driverState(Operation op, Config config, byte[] data) throws Exception {
        if (op.inverse() != Operation.APPLY) return null;
        GpuDrivers.Driver driver = GpuDrivers.forPackage(op.pkg());
        if (config != null && config.value() == DRIVER.target()) return driverPresent(driver) ? null : "removed";
        if (config == null && GpuDrivers.playerSelection(new String(data, java.nio.charset.StandardCharsets.UTF_8), driver))
            return "shadowed";
        return switch (driverFolder(driver)) {
            case OTHERS -> "shadowed";
            case MISSING -> "unknown";
            case CLEAN -> null;
        };
    }

    /** Any entry under Foldcade's file name, whatever its bytes. */
    private static boolean driverPresent(GpuDrivers.Driver driver) throws Exception {
        try (Dir dir = Dir.walk(driver.folder())) {
            return stat(dir.path + "/" + driver.file()) != null;
        } catch (Exception e) {
            if (missing(e)) return false;
            throw e;
        }
    }

    /** Selecting needs Foldcade's verified file and no driver of the player's beside it. */
    private static void requireSelectable(GpuDrivers.Driver driver, int uid) throws Exception {
        if (driverFolder(driver) == DriverFolder.OTHERS) throw new IllegalStateException("busy: driver shadowed");
        if (!driverInPlace(driver, uid)) throw new IllegalStateException("busy: driver missing");
    }

    /** Foldcade's file is in place with the pinned bytes and the emulator's owner. Other files don't matter here. */
    private static boolean driverInPlace(GpuDrivers.Driver driver, int uid) throws Exception {
        try (Dir dir = Dir.walk(driver.folder())) {
            String file = dir.path + "/" + driver.file();
            StructStat entry = stat(file);
            if (entry == null || !S_ISREG(entry.st_mode) || entry.st_uid != uid || entry.st_size != driver.size()) return false;
            try (ParcelFileDescriptor fd = open(file, O_RDONLY)) {
                return driver.sha256().equals(sha256(fd, driver.size()));
            }
        } catch (Exception e) {
            if (missing(e)) return false;
            throw e;
        }
    }

    private static String sha256(ParcelFileDescriptor fd, long limit) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new DigestInputStream(new FileInputStream(fd.getFileDescriptor()), hash)) {
            transfer(in, null, limit);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : hash.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }

    /**
     * Create-once: the pinned bytes appear under their fixed name with link(2), which refuses any file
     * already there, so a driver the player put in the folder is never replaced. The same bytes already
     * in place count as done. Owner, group, mode, SELinux label and project ID follow the folder.
     */
    private Reply driver(GpuDrivers.Write write) throws Exception {
        GpuDrivers.Driver driver = write.driver();
        requireStopped(driver.pkg(), write.uid());
        if (!"true".equals(SaveAttributes.command("/system/bin/getprop", "ro.fuse.bpf.is_running")))
            throw new IllegalStateException("fuse");
        try (Dir parent = Dir.walk(driver.folder()); Dir cache = cache()) {
            if (Os.fstat(parent.fd.getFileDescriptor()).st_uid != write.uid()) throw new SecurityException();
            String dest = parent.path + "/" + driver.file();
            // First, so a publish interrupted between link and remove can't leave a second link that fails every retry.
            for (String name : names(parent.path)) {
                if (!GpuDrivers.temp(name)) continue;
                if (S_ISREG(Os.lstat(parent.path + "/" + name).st_mode)) Os.remove(parent.path + "/" + name);
            }
            if (stat(dest) != null) {
                if (driverInPlace(driver, write.uid())) return new Reply(List.of(), null);
                throw new IllegalStateException("busy: driver file differs");
            }
            String stage = cache.path + "/" + write.stage();
            String tmp = parent.path + "/" + GpuDrivers.TEMP_PREFIX + UUID.randomUUID() + ".tmp";
            try (ParcelFileDescriptor source = open(stage, O_RDONLY);
                 ParcelFileDescriptor file = open(tmp, O_CREAT | O_EXCL | O_WRONLY)) {
                SaveAttributes plan = SaveAttributes.plan(parent.fd, null, false, false);
                plan.inheritProject(file);
                plan.apply(file);
                try (InputStream in = new FileInputStream(source.getFileDescriptor());
                     FileOutputStream out = new FileOutputStream(file.getFileDescriptor())) {
                    transfer(in, out, driver.size());
                    Os.fsync(file.getFileDescriptor());
                }
                try (ParcelFileDescriptor check = open(tmp, O_RDONLY)) {
                    if (Os.fstat(check.getFileDescriptor()).st_size != driver.size()
                            || !driver.sha256().equals(sha256(check, driver.size())))
                        throw new IOException("Driver verification failed");
                }
                requireStopped(driver.pkg(), write.uid());
                plan.verify(file);
                unchanged(tmp, file);
                checkDeadline();
                Os.link(tmp, dest);
                Os.remove(tmp);
                Os.fsync(parent.fd.getFileDescriptor());
                verifyPublished(() -> {
                    unchanged(dest, file);
                    plan.verify(file);
                });
            } finally {
                // Gone already after a link. Otherwise the next write clears it.
                try { Os.remove(tmp); } catch (Exception ignored) { }
            }
        }
        return new Reply(List.of(), null);
    }

    private Reply firmware(HokkaidoFirmware.Request request) throws Exception {
        requireStopped(HokkaidoFirmware.PKG, request.uid());
        if (!"true".equals(SaveAttributes.command("/system/bin/getprop", "ro.fuse.bpf.is_running")))
            throw new IllegalStateException("fuse");
        String root = SavePath.LOWER + "/" + HokkaidoFirmware.PKG + "/files";
        try (Dir files = Dir.walk(root)) {
            return firmwareAt(files, request, request.item().parent);
        } catch (HokkaidoFirmware.InvalidFormat | java.util.zip.ZipException e) {
            throw new IllegalStateException(HokkaidoFirmware.INVALID, e);
        } catch (ErrnoException e) {
            // Hokkaido creates its own files directory on first start. Probe again next launch.
            if (request.stage().isEmpty() && missing(e)) return new Reply(List.of(), null);
            throw e;
        }
    }

    private void clearFirmwareTemps(Dir parent, HokkaidoFirmware item) throws Exception {
        for (String name : names(parent.path)) {
            if (!HokkaidoFirmware.temp(name)) continue;
            checkDeadline();
            String path = parent.path + "/" + name;
            if (item == HokkaidoFirmware.KEYS) {
                // A kill after link() can leave this extra name even when prod.keys is present.
                HokkaidoFirmware.removeRegular(new File(path).toPath());
            } else if (S_ISDIR(Os.lstat(path).st_mode)) {
                try (Dir dir = new Dir(path)) {
                    for (String child : names(dir.path)) {
                        checkDeadline();
                        HokkaidoFirmware.removeRegular(new File(dir.path, child).toPath());
                    }
                    if (names(dir.path).length == 0) {
                        unchanged(path, dir.fd);
                        Os.remove(path);
                    }
                }
            }
        }
    }

    private Reply firmwareAt(Dir parent, HokkaidoFirmware.Request request, String path) throws Exception {
        if (Os.fstat(parent.fd.getFileDescriptor()).st_uid != request.uid()) throw new SecurityException();
        boolean probe = request.stage().isEmpty();
        if (!path.isEmpty()) {
            String[] parts = path.split("/", 2);
            String child = parent.path + "/" + parts[0];
            if (stat(child) == null) {
                if (probe) return new Reply(List.of(), null, null, true);
                checkDeadline();
                Os.mkdir(child, 0700);
                try (Dir created = new Dir(child)) {
                    SaveAttributes plan = SaveAttributes.plan(parent.fd, null, true, false);
                    plan.inheritProject(created.fd);
                    plan.apply(created.fd);
                }
            }
            try (Dir next = new Dir(child)) {
                return firmwareAt(next, request, parts.length == 1 ? "" : parts[1]);
            }
        }
        HokkaidoFirmware item = request.item();
        clearFirmwareTemps(parent, item);
        String dest = parent.path + "/" + item.name;
        boolean needed;
        if (item == HokkaidoFirmware.KEYS) needed = item.needed(names(parent.path));
        else if (stat(dest) == null) needed = true;
        else try (Dir registered = new Dir(dest)) { needed = item.needed(names(registered.path)); }
        if (probe || !needed) return new Reply(List.of(), null, null, needed);

        String tmp = parent.path + "/.foldcade-" + UUID.randomUUID();
        try (Dir cache = cache(); ParcelFileDescriptor source = open(cache.path + "/" + request.stage(), O_RDONLY)) {
            if (Os.fstat(source.getFileDescriptor()).st_size > item.limit) throw new IOException();
            if (item == HokkaidoFirmware.KEYS) {
                byte[] bytes = HokkaidoFirmware.keys(new FileInputStream(source.getFileDescriptor()));
                try (ParcelFileDescriptor file = open(tmp, O_CREAT | O_EXCL | O_WRONLY)) {
                    try {
                        SaveAttributes plan = SaveAttributes.plan(parent.fd, null, false, false);
                        plan.inheritProject(file);
                        new FileOutputStream(file.getFileDescriptor()).write(bytes);
                        plan.apply(file);
                        Os.fsync(file.getFileDescriptor());
                        requireStopped(HokkaidoFirmware.PKG, request.uid());
                        unchanged(tmp, file);
                        checkDeadline();
                        Os.link(tmp, dest);
                    } finally { Os.remove(tmp); }
                }
            } else {
                try (var zip = new java.util.zip.ZipFile("/proc/self/fd/" + source.getFd())) {
                    publishFirmware(zip, request.uid(), parent, tmp, dest);
                }
            }
            Os.fsync(parent.fd.getFileDescriptor());
        }
        return new Reply(List.of(), null);
    }

    // rename(2) can replace an empty directory but never one with even a single entry.
    private void publishFirmware(java.util.zip.ZipFile zip, int uid, Dir parent, String tmp, String dest) throws Exception {
        var entries = HokkaidoFirmware.entries(zip);
        List<String> created = new ArrayList<>();
        boolean published = false;
        Os.mkdir(tmp, 0700);
        try (Dir dir = new Dir(tmp)) {
            try {
                SaveAttributes folder = SaveAttributes.plan(parent.fd, null, true, false);
                folder.inheritProject(dir.fd);
                SaveAttributes files = SaveAttributes.plan(parent.fd, null, false, false);
                for (var entry : entries) {
                    checkDeadline();
                    String path = dir.path + "/" + entry.getName();
                    try (InputStream in = zip.getInputStream(entry);
                         ParcelFileDescriptor file = open(path, O_CREAT | O_EXCL | O_WRONLY)) {
                        created.add(path);
                        files.inheritProject(file);
                        HokkaidoFirmware.copy(in, new FileOutputStream(file.getFileDescriptor()), entry.getSize(), entry.getCrc());
                        files.apply(file);
                        Os.fsync(file.getFileDescriptor());
                    }
                }
                requireStopped(HokkaidoFirmware.PKG, uid);
                folder.apply(dir.fd);
                Os.fsync(dir.fd.getFileDescriptor());
                unchanged(tmp, dir.fd);
                checkDeadline();
                Os.rename(tmp, dest);
                published = true;
            } finally {
                if (!published) {
                    for (String path : created) Os.remove(path);
                    unchanged(tmp, dir.fd);
                    Os.remove(tmp);
                }
            }
        }
    }

    private Reply execute(Request request) throws Exception {
        SavePath path = request.path();
        Op op = request.op();
        if (op == Op.BASES) return bases();
        if (op == Op.FIX_READ || op == Op.FIX_WRITE) return fix(request);
        if (op == Op.FIRMWARE) return firmware(HokkaidoFirmware.Request.decode(request.arg()));
        if (op == Op.DRIVER_WRITE) return driver(GpuDrivers.Write.decode(request.arg()));
        if (op == Op.CHEEVOS) return cheevos(CheevosSignIn.Wire.decode(request.arg()));
        if (path.pkg().isEmpty()) throw new SecurityException("Virtual root");
        base = SavePath.base(path.pkg());
        String arg = request.arg();
        boolean write = op != Op.LIST && op != Op.READ && op != Op.STAT && op != Op.STATUS;
        if (write || op == Op.STATUS) {
            try {
                if (!"true".equals(SaveAttributes.command("/system/bin/getprop", "ro.fuse.bpf.is_running")))
                    throw new IllegalStateException("fuse");
            } catch (IOException e) { throw new IllegalStateException("fuse", e); }
        }
        game = new SaveBusy(false, null, false, false);
        if (op == Op.STATUS) {
            inspect(path);
            return new Reply(List.of(), status(path, arg));
        }
        // PokeDaisy keeps the battery mapped. Refuse a snapshot or placement while any
        // of its processes can still flush it, even after the activity has disappeared.
        if (SaveRules.POKE_PREFS.packages().contains(path.pkg()) && (write || op == Op.READ)) {
            try (Dir owner = Dir.walk("/data/data/" + path.pkg())) {
                requireStopped(path.pkg(), Os.fstat(owner.fd.getFileDescriptor()).st_uid);
            }
        }
        if (write) checkWrite(path);
        else if (path.title() != null) busy(path.title()).check(false);
        if (op == Op.LIST) {
            if (!path.permits(true)) throw new IOException("Expected a folder");
            return new Reply(list(path), null);
        }
        try (Dir parent = Dir.walk(path.parent().absolute())) {
            String dest = parent.path + "/" + (path.path().isEmpty() ? "." : path.name());
            StructStat old = stat(dest);
            if (op == Op.STAT) return new Reply(List.of(entry(path, old)), null);
            // A create-only document has no empty, replaceable placeholder. Publish its first
            // bytes with link(2), which atomically refuses even a concurrent creation.
            if (path.createOnly() && write) {
                if (old != null) throw new IOException("Already exists");
                if (op == Op.COMMIT) {
                    try (Dir cache = cache()) { publish(parent, dest, false, cache.path + "/" + arg, path); }
                    Os.fsync(parent.fd.getFileDescriptor());
                }
                return new Reply(List.of(), null);
            }
            if (op == Op.CREATE || op == Op.MKDIR) {
                if (old != null) throw new IOException("Already exists");
                publish(parent, dest, op == Op.MKDIR, null, path);
            } else {
                Entry e = entry(path, old);
                switch (op) {
                    case DELETE -> discard(parent, dest, path);
                    case RENAME -> {
                        SavePath next = path.parent().child(arg);
                        next.requireWritable();
                        if (!next.permits(e.directory())) throw new SecurityException("Wrong unit type");
                        removable(dest, path);
                        checkWrite(next);
                        checkWrite(path);
                        String to = parent.path + "/" + arg;
                        if (stat(to) != null) throw new IOException("Already exists");
                        checkDeadline();
                        Os.rename(dest, to);
                    }
                    case READ, CHECK, COMMIT -> {
                        if (e.directory()) throw new IOException("Expected a file");
                        if (op == Op.CHECK) break;
                        try (Dir cache = cache()) {
                            String stage = cache.path + "/" + arg;
                            if (op == Op.COMMIT) publish(parent, dest, false, stage, path);
                            else if (path.settings()) settings(dest, stage, path);
                            else copy(dest, stage);
                        }
                    }
                    default -> throw new IllegalArgumentException();
                }
            }
            if (write) Os.fsync(parent.fd.getFileDescriptor());
        }
        return new Reply(List.of(), null);
    }

    /** Refuse the whole delete before touching anything, so a folder is never left half removed. */
    private static void removable(String path, SavePath scope) throws Exception {
        StructStat s = stat(path);
        if (s == null) throw new FileNotFoundException();
        if (!S_ISDIR(s.st_mode)) return;
        try (Dir dir = new Dir(path)) {
            String[] names = names(dir.path);
            for (String name : names) {
                SavePath.checkName(name);
                removable(dir.path + "/" + name, scope == null ? null : scope.child(name));
            }
        }
    }
    private static void remove(String path) throws Exception {
        StructStat s = stat(path);
        if (s == null) throw new FileNotFoundException();
        if (S_ISDIR(s.st_mode)) {
            try (Dir dir = new Dir(path)) {
                String[] names = names(dir.path);
                for (String name : names) {
                    SavePath.checkName(name);
                    remove(dir.path + "/" + name);
                }
            }
        }
        Os.remove(path);
    }

    private static ParcelFileDescriptor open(String name, int mode) throws Exception {
        FileDescriptor fd = Os.open(name, mode | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0600);
        try {
            StructStat s = Os.fstat(fd);
            if (!S_ISREG(s.st_mode) || s.st_nlink != 1) throw new SecurityException("Expected regular file");
            return ParcelFileDescriptor.dup(fd);
        } finally { Os.close(fd); }
    }
    private static Dir cache() throws Exception {
        return Dir.walk("/data/data/" + BuildConfig.APPLICATION_ID + "/cache");
    }
    /**
     * PokeDaisy may not have created files/ yet, as on a fresh install that only has preferences.
     * Its internal-storage marker lives there, so a missing folder means no marker. Any other
     * failure to look, and either marker that does exist, leaves the save location unconfirmed.
     */
    static boolean pokeLocationUnconfirmed(java.util.concurrent.Callable<Boolean> internalMarker,
            java.util.concurrent.Callable<Boolean> pendingBackup) throws Exception {
        boolean internal;
        try {
            internal = internalMarker.call();
        } catch (Exception e) {
            if (!missing(e)) throw e;
            internal = false;
        }
        return internal || pendingBackup.call();
    }
    private static void settings(String source, String destination, SavePath path) throws Exception {
        if (path.rule() == SaveRules.POKE_PREFS) {
            // AppStorage can permanently switch to internal storage. Android also restores a
            // pending preferences backup on next start. Neither permits assuming the default.
            if (pokeLocationUnconfirmed(() -> {
                    try (Dir files = Dir.walk("/data/data/" + path.pkg() + "/files")) {
                        return stat(files.path + "/storage-internal") != null;
                    }
                }, () -> stat(source + ".bak") != null))
                throw new IOException("Unconfirmed save location");
        }
        try (ParcelFileDescriptor input = open(source, O_RDONLY);
             InputStream in = new FileInputStream(input.getFileDescriptor());
             ParcelFileDescriptor output = open(destination, O_WRONLY);
             OutputStream out = new FileOutputStream(output.getFileDescriptor())) {
            out.write(SaveSettings.read(in, path));
        }
    }
    static void transfer(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[65536];
        long total = 0;
        int count;
        while ((count = in.read(buffer)) != -1) {
            if ((total += count) > limit) throw new IOException("Unsupported save entry");
            if (out != null) out.write(buffer, 0, count);
        }
    }
    private byte[] copy(String source, String destination) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (ParcelFileDescriptor input = open(source, O_RDONLY);
             DigestInputStream in = new DigestInputStream(new FileInputStream(input.getFileDescriptor()), hash)) {
            try (ParcelFileDescriptor output = destination == null ? null : open(destination, O_WRONLY);
                 FileOutputStream out = output == null ? null : new FileOutputStream(output.getFileDescriptor())) {
                transfer(in, out, base.maxFile());
                if (output != null) Os.fsync(output.getFileDescriptor());
            }
        }
        return hash.digest();
    }
    /** Banana clones a whole title on mount. Other emulators scan unit parents. Stay outside both. */
    private static final class Staging implements AutoCloseable {
        final Dir root;
        final Dir dir;
        final String path;
        Staging(SavePath path) throws Exception {
            root = Dir.walk(path.legacy() ? path.staging().absolute() : SavePath.base(path.pkg()).absolute());
            String hidden = root.path + "/.foldcade-staging";
            Dir opened = null;
            try {
                if (!path.legacy()) {
                    if (stat(hidden) == null) Os.mkdir(hidden, 0700);
                    opened = new Dir(hidden);
                    SaveAttributes.plan(root.fd, null, true, path.appdata()).apply(opened.fd);
                }
                dir = opened;
                this.path = dir == null ? root.path : dir.path;
                clearLeftovers(this.path);
            } catch (Exception e) {
                if (opened != null) opened.close();
                root.close();
                throw e;
            }
        }
        @Override public void close() throws IOException {
            try {
                if (dir != null) {
                    dir.close();
                    try { Os.remove(root.path + "/.foldcade-staging"); }
                    catch (ErrnoException ignored) { /* An interrupted operation may leave a temporary file. */ }
                }
            } finally { root.close(); }
        }
        void sync() throws Exception { Os.fsync((dir == null ? root : dir).fd.getFileDescriptor()); }
    }

    private static void unchanged(String path, ParcelFileDescriptor expected) throws Exception {
        StructStat actual = stat(path);
        if (expected == null ? actual != null : actual == null || actual.st_ino != Os.fstat(expected.getFileDescriptor()).st_ino)
            throw new IOException("Save entry changed");
    }
    // The caller must not retry a committed replacement if a diagnostic check fails.
    interface Verification { void run() throws Exception; }
    static void verifyPublished(Verification check) {
        try { check.run(); }
        catch (Exception failure) {
            java.util.logging.Logger.getLogger("FoldcadeThor").warning("Published save verification failed: " + failure);
        }
    }

    private void publish(Dir parent, String dest, boolean directory, String stage, SavePath path) throws Exception {
        try (ParcelFileDescriptor previous = stage == null || path.createOnly() ? null : open(dest, O_RDONLY);
             Staging staging = new Staging(path)) {
            String tmp = staging.path + "/" + SavePath.TEMP_PREFIX + UUID.randomUUID();
            if (directory) Os.mkdir(tmp, 0700);
            boolean moved = false;
            try (ParcelFileDescriptor file = directory ? new Dir(tmp).fd : open(tmp, O_CREAT | O_EXCL | O_WRONLY)) {
                SaveAttributes plan = SaveAttributes.plan(parent.fd, previous, directory, path.appdata());
                plan.apply(file);
                if (stage != null) {
                    byte[] hash = copy(stage, tmp);
                    if (stat(stage).st_size != stat(tmp).st_size || !Arrays.equals(hash, copy(tmp, null)))
                        throw new IOException("Save verification failed");
                }
                Os.fsync(file.getFileDescriptor());
                checkWrite(path);
                unchanged(tmp, file);
                unchanged(dest, previous);
                checkDeadline();
                if (path.createOnly()) {
                    Os.link(tmp, dest);
                    Os.remove(tmp);
                } else Os.rename(tmp, dest);
                moved = true;
                verifyPublished(() -> {
                    unchanged(dest, file);
                    plan.verify(file);
                });
                staging.sync();
            } finally {
                if (!moved) {
                    try { Os.remove(tmp); } catch (Exception ignored) { /* The next write clears it. */ }
                }
            }
        }
    }

    private void discard(Dir parent, String dest, SavePath path) throws Exception {
        removable(dest, path);
        try (Staging staging = new Staging(path)) {
            String aside = staging.path + "/" + SavePath.TEMP_PREFIX + UUID.randomUUID();
            checkWrite(path);
            checkDeadline();
            Os.rename(dest, aside);
            Os.fsync(parent.fd.getFileDescriptor());
            staging.sync();
            remove(aside);
        }
    }

    private static void clearLeftovers(String folder) throws Exception {
        for (String name : names(folder)) {
            if (!name.matches("\\.foldcade-[a-f0-9-]{36}")) continue;
            String leftover = folder + "/" + name;
            removable(leftover, null);
            remove(leftover);
        }
    }

    // ---- RetroAchievements sign-in (CheevosSignIn). Files and keys come only from Cheevos. ----

    /** A target's folder and whose files it holds. owner < 0 means MediaProvider's shared storage. */
    private record CheevosRoot(String path, boolean shared) {}

    private static CheevosRoot cheevosRoot(Cheevos.Target target, String pkg, int uid) throws Exception {
        String files = SavePath.LOWER + "/" + pkg + "/files";
        switch (target.root()) {
            case FILES -> {
                if (target == Cheevos.FLYCAST && !defaultFlycastHome(uid)) return null;
                return new CheevosRoot(files, false);
            }
            case PSP -> {
                if (new File("/data/data/org.ppsspp.ppssppgold").exists() || !stockMemoryStick(uid)) return null;
                return new CheevosRoot(Cheevos.SHARED + "/PSP/SYSTEM", true);
            }
            case ARMSX2 -> {
                byte[] prefs;
                try (Dir dir = Dir.walk("/data/data/" + pkg + "/shared_prefs")) {
                    String file = dir.path + "/ARMSX2.xml";
                    if (stat(file + ".bak") != null) return null;
                    StructStat entry = stat(file);
                    if (entry == null) return new CheevosRoot(files, false);
                    if (entry.st_uid != uid) return null;
                    prefs = configBytes(file);
                } catch (Exception e) {
                    if (missing(e)) return new CheevosRoot(files, false);
                    return null;
                }
                String root = Cheevos.armsRoot(prefs, pkg);
                if (root == null) return null;
                return new CheevosRoot(root, !root.equals(files));
            }
        }
        return null;
    }

    private static String folder(CheevosRoot root, Cheevos.Spec spec) {
        int slash = spec.path().lastIndexOf('/');
        return slash < 0 ? root.path() : root.path() + "/" + spec.path().substring(0, slash);
    }

    private static String name(Cheevos.Spec spec) { return spec.path().substring(spec.path().lastIndexOf('/') + 1); }

    /** The uid every file must belong to, after checking the folder. */
    private static int owner(CheevosRoot root, Dir parent, int uid) throws Exception {
        StructStat folder = Os.fstat(parent.fd.getFileDescriptor());
        if (!root.shared()) {
            if (folder.st_uid != uid) throw new SecurityException();
            return uid;
        }
        // SAF and MediaProvider create shared files as MediaProvider, in the media_rw group.
        if (folder.st_gid != 1023 || folder.st_uid < 10000 || folder.st_uid >= 100000) throw new SecurityException();
        return folder.st_uid;
    }

    private static void checkFile(CheevosRoot root, StructStat file, int owner) {
        if (!S_ISREG(file.st_mode) || file.st_nlink != 1 || file.st_uid != owner || (root.shared() && file.st_gid != 1023))
            throw new SecurityException();
    }

    private record Read(Cheevos.Files files, Map<String, String> hashes) {}

    private static Read cheevosRead(Cheevos.Target target, CheevosRoot root, int uid) throws Exception {
        Map<String, byte[]> bytes = new HashMap<>();
        Map<String, String> hashes = new HashMap<>();
        for (Cheevos.Spec spec : target.files()) {
            byte[] data = null;
            try (Dir parent = Dir.walk(folder(root, spec))) {
                int owner = owner(root, parent, uid);
                String dest = parent.path + "/" + name(spec);
                // A publish cut off between link and unlink leaves a second name on the new file; drop it first,
                // or the single-link check below would refuse that file on every later read.
                clearFixTemps(parent.path);
                StructStat old = stat(dest);
                if (old != null) {
                    checkFile(root, old, owner);
                    data = configBytes(dest);
                    if (data.length > Cheevos.LIMIT) throw new SecurityException();
                }
            } catch (Exception e) {
                if (!missing(e)) throw e;
            }
            if (data != null) bytes.put(spec.id(), data);
            hashes.put(spec.id(), data == null ? "" : SettingFixes.hash(data));
        }
        return new Read(new Cheevos.Files(bytes), hashes);
    }

    private static Reply seen(CheevosSignIn.Seen seen) {
        return new Reply(List.of(), null, new Snapshot(seen.state(), seen.encode(), "", ""));
    }

    private Reply cheevos(CheevosSignIn.Wire wire) throws Exception {
        try {
            return cheevosOp(wire);
        } catch (Exception e) {
            String message = String.valueOf(e.getMessage());
            // Anything after the first published file, even busy, keeps the journal: it proves which token is Foldcade's.
            if (fixPublished) throw new IllegalStateException("committed: sign-in verification failed");
            if (e instanceof IllegalStateException && (message.startsWith("busy:") || message.equals("fuse"))) throw e;
            // Never pass on a message or trace: a request or a file here can hold a token.
            throw new IllegalStateException("Sign-in failed: " + e.getClass().getSimpleName());
        }
    }

    private Reply cheevosOp(CheevosSignIn.Wire wire) throws Exception {
        Cheevos.Target target = wire.target();
        CheevosRoot root = cheevosRoot(target, wire.pkg(), wire.uid());
        boolean write = wire.mode() == CheevosSignIn.Mode.APPLY;
        CheevosSignIn.Seen unknown = new CheevosSignIn.Seen(Cheevos.Account.UNKNOWN, "", false, Map.of(), false, Map.of());
        if (root == null) {
            if (write) throw new IllegalStateException("busy: emulator folder changed");
            return seen(unknown);
        }
        Read read;
        try {
            read = cheevosRead(target, root, wire.uid());
        } catch (Exception e) {
            if (write) throw e;
            return seen(unknown);
        }
        Cheevos.Account account = Cheevos.account(target, read.files(), wire.ours());
        switch (wire.mode()) {
            case STATUS -> {
                return seen(new CheevosSignIn.Seen(account.state(), account.user(), account.token(), read.hashes(),
                    false, Map.of()));
            }
            case PLAN -> {
                Cheevos.Result plan = null;
                if (Cheevos.eligible(account, wire.user())) {
                    try { plan = Cheevos.apply(target, read.files(), wire.user(), wire.token(), wire.ours()); }
                    catch (Cheevos.Invalid ignored) { }
                }
                return seen(new CheevosSignIn.Seen(account.state(), account.user(), account.token(), read.hashes(),
                    plan != null && plan.changes(), plan == null ? Map.of() : plan.written()));
            }
            case APPLY -> { }
        }
        if (!read.hashes().equals(wire.expect())) throw new IllegalStateException("busy: settings changed");
        Cheevos.Result result;
        try {
            result = Cheevos.apply(target, read.files(), wire.user(), wire.token(), wire.ours());
        } catch (Cheevos.Invalid e) { throw new IllegalStateException("busy: settings changed"); }
        if (!"true".equals(SaveAttributes.command("/system/bin/getprop", "ro.fuse.bpf.is_running")))
            throw new IllegalStateException("fuse");
        requireTargetStopped(target, wire.pkg(), wire.uid());
        for (Cheevos.Spec spec : target.files()) {
            byte[] edited = result.files().get(spec.id());
            if (edited == null) continue;
            cheevosPublish(target, root, spec, wire, read.files().get(spec.id()), edited);
        }
        Read after = cheevosRead(target, root, wire.uid());
        for (Cheevos.Spec spec : target.files()) {
            byte[] edited = result.files().get(spec.id());
            if (edited != null && !Arrays.equals(edited, after.files().get(spec.id())))
                throw new IOException("Sign-in verification failed");
        }
        Cheevos.Account now = Cheevos.account(target, after.files(), wire.ours());
        return seen(new CheevosSignIn.Seen(now.state(), now.user(), now.token(), after.hashes(), false, Map.of()));
    }

    /** Every installed variant that could share the folder, not just the caller's. */
    private static void requireTargetStopped(Cheevos.Target target, String pkg, int uid) throws Exception {
        requireStopped(pkg, uid);
        for (String other : target.packages()) {
            if (other.equals(pkg)) continue;
            StructStat data = stat("/data/data/" + other);
            if (data != null) requireStopped(other, data.st_uid);
        }
    }

    private void cheevosPublish(Cheevos.Target target, CheevosRoot root, Cheevos.Spec spec, CheevosSignIn.Wire wire,
                                byte[] before, byte[] edited) throws Exception {
        try (Dir parent = Dir.walk(folder(root, spec))) {
            int owner = owner(root, parent, wire.uid());
            String dest = parent.path + "/" + name(spec);
            StructStat old = stat(dest);
            if ((old == null) != (before == null)) throw new IllegalStateException("busy: settings changed");
            ParcelFileDescriptor previous = old == null ? null : open(dest, O_RDONLY);
            try {
                if (previous != null) {
                    checkFile(root, Os.fstat(previous.getFileDescriptor()), owner);
                    if (!Arrays.equals(configBytes(dest), before)) throw new IllegalStateException("busy: settings changed");
                }
                ParcelFileDescriptor source = previous;
                if (source == null) {
                    if (!spec.create()) throw new SecurityException();
                    String template = parent.path + "/" + spec.template();
                    StructStat model = stat(template);
                    if (model == null) throw new IllegalStateException("busy: emulator settings missing");
                    checkFile(root, model, owner);
                    source = open(template, O_RDONLY);
                }
                try {
                    SaveAttributes plan = SaveAttributes.plan(parent.fd, source, false, true);
                    clearFixTemps(parent.path);
                    String tmp = parent.path + "/.foldcade-fix-" + UUID.randomUUID() + ".tmp";
                    boolean moved = false;
                    try (ParcelFileDescriptor file = open(tmp, O_CREAT | O_EXCL | O_WRONLY)) {
                        plan.inheritProject(file);
                        plan.apply(file);
                        try (FileOutputStream out = new FileOutputStream(file.getFileDescriptor())) {
                            out.write(edited);
                            Os.fsync(file.getFileDescriptor());
                        }
                        if (!Arrays.equals(configBytes(tmp), edited)) throw new IOException("Sign-in verification failed");
                        requireTargetStopped(target, wire.pkg(), wire.uid());
                        plan.verify(file);
                        if (previous != null) {
                            plan.verify(previous);
                            if (!Arrays.equals(configBytes(dest), before)) throw new IllegalStateException("busy: settings changed");
                        }
                        unchanged(tmp, file);
                        unchanged(dest, previous);
                        checkDeadline();
                        if (previous != null) {
                            Os.rename(tmp, dest);
                            fixPublished = moved = true;
                        } else {
                            // Never replaces a file the emulator created meanwhile. Published once linked.
                            Os.link(tmp, dest);
                            fixPublished = true;
                            Os.remove(tmp);
                            moved = true;
                        }
                        Os.fsync(parent.fd.getFileDescriptor());
                        unchanged(dest, file);
                        plan.verify(file);
                    } finally {
                        if (!moved) {
                            try { Os.remove(tmp); } catch (Exception ignored) { /* The next write clears it. */ }
                        }
                    }
                } finally {
                    if (source != previous) source.close();
                }
            } finally {
                if (previous != null) previous.close();
            }
        }
    }
}
