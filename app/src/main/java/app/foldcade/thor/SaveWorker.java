/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static android.system.OsConstants.*;
import static app.foldcade.thor.SaveSession.*;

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
            try { result = new SaveWorker(System.nanoTime() + DEADLINE_NANOS).execute(request); }
            catch (Exception e) {
                out.writeUTF(missing(e) ? MISSING + request.path().id()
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
    private static StructStat stat(String name) throws Exception {
        try {
            StructStat s = Os.lstat(name);
            if (!S_ISDIR(s.st_mode) && (!S_ISREG(s.st_mode) || s.st_nlink != 1))
                throw new SecurityException("Unsupported save entry");
            return s;
        } catch (ErrnoException e) {
            if (e.errno == ENOENT) return null;
            throw e;
        }
    }
    private static Entry entry(SavePath path, StructStat s) throws IOException {
        if (s == null) throw new FileNotFoundException(path.id());
        boolean dir = S_ISDIR(s.st_mode);
        if (!dir && !path.readable()) throw new SecurityException("Not readable");
        return new Entry(path, dir, s.st_size, s.st_mtim.tv_sec * 1000 + s.st_mtim.tv_nsec / 1000000);
    }
    /**
     * The session gives up on a request after 30 s and kills the su client, but this process can
     * outlive it. A write never lands after the caller was told it failed: publishing stops 20 s after
     * the request arrives, which leaves room for su and app_process to start a fresh worker.
     */
    static final String MISSING = "not_found: ";
    private static final long DEADLINE_NANOS = 20_000_000_000L;
    private final long deadline;
    private SaveWorker(long deadline) { this.deadline = deadline; }
    private String base;
    private SavePath.Root spec;
    private SaveBusy game;
    private String locks;
    private SaveBusy busy(SavePath title) throws Exception {
        boolean journal = false, locked = false;
        try (Dir parent = Dir.walk(base + "/" + title.parent().path())) {
            String prefix = parent.path + "/" + title.name();
            for (String suffix : SaveBusy.JOURNALS) journal |= stat(prefix + suffix) != null;
            StructStat lock = stat(prefix + ".lock");
            if (lock != null) {
                if (locks == null) locks = text("/proc/locks");
                locked = SaveBusy.locked(locks, lock.st_ino);
            }
        }
        return new SaveBusy(game.running(), game.title(), locked, journal);
    }
    private static boolean missing(Exception e) {
        return e instanceof ErrnoException errno && errno.errno == ENOENT || e instanceof FileNotFoundException;
    }
    private static String text(String file) throws IOException {
        return new String(Files.readAllBytes(new File(file).toPath()), java.nio.charset.StandardCharsets.UTF_8);
    }
    private void game(String pkg) throws Exception {
        String log = "";
        try (Dir dir = Dir.walk("/data/data/" + pkg + "/files")) {
            String file = dir.path + "/last-exit.txt";
            if (stat(file) != null) {
                try (ParcelFileDescriptor fd = open(file, O_RDONLY);
                     InputStream input = new FileInputStream(fd.getFileDescriptor())) {
                    log = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        } catch (Exception e) {
            if (!missing(e)) throw e; // A fresh install has no files folder yet: no game has run.
        }
        game = SaveBusy.game(log, pid -> new File("/proc/" + pid).exists());
        // Only Banana Native writes last-exit.txt. Its game process, or Hokkaido's own emulation
        // activity, means a game holds its save in memory even when that record says otherwise.
        if (!game.running() && (processAlive(spec.gameProcess()) || activityOpen(spec.emulationActivity())))
            game = new SaveBusy(true, null, false, false);
    }
    static boolean processAlive(String name) {
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return false;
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
    /** Android keeps an activity record while the game is open, also in the background. Fails closed. */
    static boolean activityOpen(String component) throws IOException {
        Process dump = new ProcessBuilder("/system/bin/dumpsys", "activity", "activities").redirectErrorStream(true).start();
        try (InputStream in = dump.getInputStream()) {
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (dump.waitFor() != 0 || !text.contains("ACTIVITY MANAGER ACTIVITIES"))
                throw new IllegalStateException("busy: cannot tell whether a game is running");
            return SaveBusy.activityOpen(text, component);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("busy: cannot tell whether a game is running", e);
        } finally { dump.destroy(); }
    }
    private SaveBusy status(String root, String title) throws Exception {
        if (title.isEmpty()) return game;
        SavePath saves = new SavePath(root, "nand/user/save");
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
        return new SaveBusy(game.running(), game.title(), locked, journal);
    }
    private List<Entry> list(SavePath dir) throws Exception {
        List<Entry> result = new ArrayList<>();
        try (Dir parent = Dir.walk(base + "/" + dir.path())) {
            String[] names = new File(parent.path).list();
            if (names == null) throw new IOException("Cannot list saves");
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

    private Reply execute(Request request) throws Exception {
        SavePath path = request.path();
        SavePath.Root root = SavePath.ROOTS.get(path.root());
        spec = root;
        base = root.base();
        Op op = request.op();
        String arg = request.arg();
        boolean write = op != Op.LIST && op != Op.READ && op != Op.STAT && op != Op.STATUS;
        if (write || op == Op.STATUS) game(root.pkg());
        else game = new SaveBusy(false, null, false, false);
        if (op == Op.STATUS) return new Reply(List.of(), status(path.root(), arg));
        if (path.title() != null) busy(path.title()).check(write);
        if (op == Op.LIST) return new Reply(list(path), null);
        try (Dir parent = Dir.walk(base + "/" + path.parent().path())) {
            String dest = parent.path + "/" + (path.path().isEmpty() ? "." : path.name());
            StructStat old = stat(dest);
            if (op == Op.STAT) return new Reply(List.of(entry(path, old)), null);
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
                        busy(next.title()).check(true);
                        String to = parent.path + "/" + arg;
                        if (stat(to) != null) throw new IOException("Already exists");
                        Os.rename(dest, to);
                    }
                    case READ, CHECK, COMMIT -> {
                        if (e.directory()) throw new IOException("Expected a file");
                        if (op == Op.CHECK) break;
                        try (Dir cache = Dir.walk("/data/data/" + BuildConfig.APPLICATION_ID + "/cache")) {
                            String stage = cache.path + "/" + arg;
                            if (op == Op.COMMIT) publish(parent, dest, false, stage, path);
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
    private static void removable(String path) throws Exception {
        StructStat s = stat(path);
        if (s == null) throw new FileNotFoundException();
        if (!S_ISDIR(s.st_mode)) return;
        try (Dir dir = new Dir(path)) {
            String[] names = new File(dir.path).list();
            if (names == null) throw new IOException("Cannot list directory");
            for (String name : names) {
                SavePath.checkName(name);
                removable(dir.path + "/" + name);
            }
        }
    }
    private static void remove(String path) throws Exception {
        StructStat s = stat(path);
        if (s == null) throw new FileNotFoundException();
        if (S_ISDIR(s.st_mode)) {
            try (Dir dir = new Dir(path)) {
                String[] names = new File(dir.path).list();
                if (names == null) throw new IOException("Cannot list directory");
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
    private static byte[] copy(String source, String destination) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (ParcelFileDescriptor input = open(source, O_RDONLY);
             DigestInputStream in = new DigestInputStream(new FileInputStream(input.getFileDescriptor()), hash)) {
            if (destination == null) {
                byte[] buffer = new byte[65536];
                while (in.read(buffer) != -1) { /* hash */ }
            } else try (ParcelFileDescriptor output = open(destination, O_WRONLY);
                        FileOutputStream out = new FileOutputStream(output.getFileDescriptor())) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                Os.fsync(output.getFileDescriptor());
            }
        }
        return hash.digest();
    }
    /**
     * The temporary copy lives in the profile folder beside the title (see SavePath.staging), never
     * inside it: Banana Native clones the whole title folder at each mount, and a stray file there
     * would fail that clone or join the save. It takes the destination's owner, mode and label
     * before any byte is written, so even a crash leaves nothing Hokkaido can't read.
     */
    private void publish(Dir parent, String dest, boolean directory, String stage, SavePath path) throws Exception {
        SavePath stagingPath = path.staging();
        try (Dir staging = stagingPath.equals(path.parent()) ? null : Dir.walk(base + "/" + stagingPath.path())) {
            String home = staging == null ? parent.path : staging.path;
            clearLeftovers(home);
            String tmp = home + "/" + SavePath.TEMP_PREFIX + UUID.randomUUID();
            if (directory) Os.mkdir(tmp, 0700);
            ParcelFileDescriptor created = directory ? new Dir(tmp).fd : open(tmp, O_CREAT | O_EXCL | O_WRONLY);
            boolean moved = false;
            try (ParcelFileDescriptor file = created) {
                StructStat p = Os.fstat(parent.fd.getFileDescriptor());
                FileDescriptor fd = file.getFileDescriptor();
                Os.fchown(fd, p.st_uid, p.st_gid);
                Os.fchmod(fd, directory ? 0770 | (p.st_mode & 02000) : 0660);
                String attr = "security.selinux";
                String pinned = "/proc/self/fd/" + file.getFd();
                byte[] label = Os.getxattr(parent.path, attr);
                if (!Arrays.equals(label, Os.getxattr(pinned, attr))) Os.setxattr(pinned, attr, label, 0);
                if (stage != null) {
                    byte[] hash = copy(stage, tmp);
                    if (stat(stage).st_size != stat(tmp).st_size || !Arrays.equals(hash, copy(tmp, null)))
                        throw new IOException("Save verification failed");
                }
                Os.fsync(fd);
                game(spec.pkg());
                locks = null;
                if (path.title() != null) busy(path.title()).check(true);
                if (stat(tmp).st_ino != Os.fstat(fd).st_ino) throw new IOException("Temporary file changed");
                if (System.nanoTime() > deadline) throw new IllegalStateException("busy: the save write took too long");
                Os.rename(tmp, dest);
                moved = true;
                if (staging != null) Os.fsync(staging.fd.getFileDescriptor());
            } finally {
                if (!moved) {
                    try { removable(tmp); remove(tmp); } catch (Exception ignored) { /* The next write clears it. */ }
                }
            }
        }
    }

    /**
     * Move the target beside its title in one rename, then remove it. Power loss or a killed
     * worker leaves either the whole target or a hidden leftover the next write clears, never a
     * half-deleted save that Banana Native would clone as committed.
     */
    private void discard(Dir parent, String dest, SavePath path) throws Exception {
        removable(dest);
        SavePath stagingPath = path.staging();
        try (Dir staging = stagingPath.equals(path.parent()) ? null : Dir.walk(base + "/" + stagingPath.path())) {
            String home = staging == null ? parent.path : staging.path;
            String aside = home + "/" + SavePath.TEMP_PREFIX + UUID.randomUUID();
            Os.rename(dest, aside);
            Os.fsync(parent.fd.getFileDescriptor());
            if (staging != null) Os.fsync(staging.fd.getFileDescriptor());
            remove(aside);
        }
    }

    /** An earlier write cut short (power loss, a killed worker) can leave its temporary copy. */
    private static void clearLeftovers(String folder) throws Exception {
        String[] names = new File(folder).list();
        if (names == null) throw new IOException("Cannot list save folder");
        for (String name : names) {
            if (!name.startsWith(SavePath.TEMP_PREFIX)) continue;
            String leftover = folder + "/" + name;
            removable(leftover);
            remove(leftover);
        }
    }
}
