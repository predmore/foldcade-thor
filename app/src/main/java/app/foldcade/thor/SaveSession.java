/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/** Owned by the device executor. Only the installed APK path ever enters a shell command. */
final class SaveSession {
    enum Op { STAT, LIST, READ, CHECK, CREATE, MKDIR, DELETE, RENAME, COMMIT, STATUS, BASES, FIX_READ, FIX_WRITE, DRIVER_WRITE, FIRMWARE, CHEEVOS;
        // Verifying project IDs on hundreds of NCAs takes longer than a single save operation.
        int timeoutSeconds() { return this == FIRMWARE ? 60 : 30; }
    }
    record Entry(SavePath path, boolean directory, long size, long modified) {
        void send(DataOutputStream out) throws IOException {
            out.writeUTF(path.id()); out.writeBoolean(directory); out.writeLong(size); out.writeLong(modified);
        }
        static Entry receive(DataInputStream in) throws IOException {
            return new Entry(SavePath.parse(in.readUTF()), in.readBoolean(), in.readLong(), in.readLong());
        }
    }
    record Request(Op op, SavePath path, String arg) {
        Request {
            if (path.appdata() && op != Op.READ && op != Op.LIST && op != Op.STAT && op != Op.STATUS) {
                if (path.pkg().isEmpty() || path.rule() != SaveRules.M64 || op == Op.FIX_READ || op == Op.FIX_WRITE)
                    throw new SecurityException("Read-only settings");
            }
            if (op == Op.COMMIT || op == Op.READ) {
                if (!arg.matches("save-[0-9]+\\.tmp")) throw new SecurityException("Invalid staging file");
            }
            switch (op) {
                case STATUS -> {
                    if (!path.equals(SavePath.base(path.pkg())) && path.unit() == null)
                        throw new SecurityException("Invalid status document");
                    if (!arg.isEmpty() && (path.rule() != SaveRules.SWITCH || !SavePath.validTitle(arg)
                            || path.title() != null && !path.title().name().equalsIgnoreCase(arg)))
                        throw new IllegalArgumentException("Invalid title");
                }
                case BASES -> {
                    if (!path.equals(SavePath.parse(SavePath.DATA))) throw new SecurityException();
                }
                case FIRMWARE -> {
                    if (!path.equals(SavePath.parse(SavePath.DATA))) throw new SecurityException();
                    HokkaidoFirmware.Request.decode(arg);
                }
                case DRIVER_WRITE -> {
                    if (!path.equals(SavePath.parse(SavePath.DATA))) throw new SecurityException();
                    GpuDrivers.Write.decode(arg);
                }
                case CHEEVOS -> {
                    if (!path.equals(SavePath.parse(SavePath.DATA))) throw new SecurityException();
                    CheevosSignIn.Wire.decode(arg);
                }
                case RENAME -> {
                    path.requireWritable();
                    SavePath target = path.parent().child(arg);
                    target.requireWritable();
                    if (path.rule() == SaveRules.SWAP2 && !path.unit().equals(target.unit()))
                        throw new SecurityException("Cannot rename a title");
                }
                case CREATE, CHECK, COMMIT -> {
                    if (!path.createOnly()) path.requireWritable();
                    if (!path.permits(false)) throw new SecurityException("Expected file");
                }
                case MKDIR -> {
                    if (!path.creatableFolder()) path.requireWritable();
                    if (!path.permits(true)) throw new SecurityException("Expected directory");
                }
                case DELETE -> path.requireWritable();
                case READ -> {
                    if (!path.permits(false) || path.presenceOnly()) throw new SecurityException("Expected readable file");
                }
                case LIST -> {
                    if (path.appdata() && !path.permits(true)) throw new SecurityException("Expected directory");
                }
                case STAT -> { }
            }
        }
        void send(DataOutputStream out) throws IOException {
            out.writeUTF(op.name()); out.writeUTF(path.id()); out.writeUTF(arg); out.flush();
        }
        // A sign-in request carries a token. Never print an argument.
        @Override public String toString() { return "Request[" + op + " " + path.id() + "]"; }
        static Request receive(DataInputStream in) throws IOException {
            return new Request(Op.valueOf(in.readUTF()), SavePath.parse(in.readUTF()), in.readUTF());
        }
    }
    record Reply(List<Entry> entries, SaveBusy busy, SettingFixes.Snapshot snapshot, boolean needed) {
        Reply(List<Entry> entries, SaveBusy busy, SettingFixes.Snapshot snapshot) { this(entries, busy, snapshot, false); }
        Reply(List<Entry> entries, SaveBusy busy) { this(entries, busy, null); }
        void send(DataOutputStream out) throws IOException {
            out.writeUTF("");
            out.writeBoolean(needed);
            out.writeInt(entries.size());
            for (Entry e : entries) e.send(out);
            out.writeBoolean(snapshot != null);
            if (snapshot != null) snapshot.send(out);
            out.writeBoolean(busy != null);
            if (busy != null) {
                out.writeBoolean(busy.running()); out.writeUTF(busy.title() == null ? "" : busy.title());
                out.writeBoolean(busy.locked()); out.writeBoolean(busy.journal());
                out.writeBoolean(busy.game()); out.writeBoolean(busy.open()); out.writeBoolean(busy.activity());
            }
        }
        static Reply receive(DataInputStream in) throws IOException {
            boolean needed = in.readBoolean();
            List<Entry> entries = new ArrayList<>();
            for (int i = in.readInt(); i > 0; i--) entries.add(Entry.receive(in));
            SettingFixes.Snapshot snapshot = in.readBoolean() ? SettingFixes.Snapshot.receive(in) : null;
            SaveBusy busy = null;
            if (in.readBoolean()) {
                boolean running = in.readBoolean();
                String title = in.readUTF();
                busy = new SaveBusy(running, title.isEmpty() ? null : title, in.readBoolean(), in.readBoolean(),
                    in.readBoolean(), in.readBoolean(), in.readBoolean());
            }
            return new Reply(entries, busy, snapshot, needed);
        }
    }
    /** The path isn't on disk. Providers report it as FileNotFoundException, as callers expect. */
    static final class Missing extends IllegalStateException {
        Missing(String message) { super(message); }
    }
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private Process child;
    private DataInputStream in;
    private DataOutputStream out;

    record Available(List<SavePath> bases, boolean hokkaidoInstalled) {
        String[] packages() { return bases.stream().map(SavePath::pkg).distinct().toArray(String[]::new); }
        String[] roots() {
            List<String> roots = new ArrayList<>();
            if (hokkaidoInstalled) roots.add(SavePath.HOKKAIDO);
            for (String root : List.of(SavePath.ANDROID, SavePath.APPDATA))
                if (bases.stream().anyMatch(p -> root.equals(p.root()))) roots.add(root);
            return roots.toArray(String[]::new);
        }
    }
    Available available(Context context) {
        boolean installed = SavePath.base(SaveRules.LEGACY).installed(context);
        try {
            Reply reply = run(context, new Request(Op.BASES, SavePath.parse(SavePath.DATA), ""));
            return new Available(reply.entries().stream().map(Entry::path).filter(p -> p.installed(context))
                .collect(java.util.stream.Collectors.toList()), installed);
        } catch (RuntimeException | IOException failure) {
            android.util.Log.w("FoldcadeThor", "Save discovery failed", failure);
            return new Available(List.of(), installed);
        }
    }

    void close() {
        if (child != null) child.destroyForcibly();
        child = null;
    }

    Reply run(Context context, Request request) throws IOException {
        if (child == null || !child.isAlive()) {
            String apk = context.getApplicationInfo().sourceDir.replace("'", "'\\''");
            child = new ProcessBuilder("su", "-t", "0", "-c", "CLASSPATH='" + apk
                + "' exec /system/bin/app_process /system/bin app.foldcade.thor.SaveWorker")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            in = new DataInputStream(new BufferedInputStream(child.getInputStream()));
            out = new DataOutputStream(new BufferedOutputStream(child.getOutputStream()));
        }
        Process active = child;
        ScheduledFuture<?> deadline = timer.schedule(() -> { active.destroyForcibly(); }, request.op().timeoutSeconds(), TimeUnit.SECONDS);
        try {
            request.send(out);
            String error = in.readUTF();
            if (error.startsWith(SaveWorker.MISSING)) throw new Missing(error);
            if (!error.isEmpty()) throw new IllegalStateException(error);
            return Reply.receive(in);
        } catch (IOException e) {
            close();
            throw e; // Never replay a mutation after transport failure.
        } finally { deadline.cancel(false); }
    }
}
