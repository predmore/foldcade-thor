/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/** Owned by the device executor. Only the installed APK path ever enters a shell command. */
final class SaveSession {
    enum Op { STAT, LIST, READ, CHECK, CREATE, MKDIR, DELETE, RENAME, COMMIT, STATUS }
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
            if (op == Op.COMMIT || op == Op.READ) {
                if (!arg.matches("save-[0-9]+\\.tmp")) throw new SecurityException("Invalid staging file");
            }
            if (op == Op.RENAME) SavePath.checkName(arg);
            if (op == Op.STATUS && !arg.isEmpty() && !SavePath.validTitle(arg)) throw new IllegalArgumentException("Invalid title");
            if (op == Op.MKDIR && path.creatableFolder()) { /* An empty storage, account or profile folder. */ }
            else if (op != Op.READ && op != Op.LIST && op != Op.STAT && op != Op.STATUS) path.requireWritable();
        }
        void send(DataOutputStream out) throws IOException {
            out.writeUTF(op.name()); out.writeUTF(path.id()); out.writeUTF(arg); out.flush();
        }
        static Request receive(DataInputStream in) throws IOException {
            return new Request(Op.valueOf(in.readUTF()), SavePath.parse(in.readUTF()), in.readUTF());
        }
    }
    record Reply(List<Entry> entries, SaveBusy busy) {
        void send(DataOutputStream out) throws IOException {
            out.writeUTF("");
            out.writeInt(entries.size());
            for (Entry e : entries) e.send(out);
            out.writeBoolean(busy != null);
            if (busy != null) {
                out.writeBoolean(busy.running()); out.writeUTF(busy.title() == null ? "" : busy.title());
                out.writeBoolean(busy.locked()); out.writeBoolean(busy.journal());
            }
        }
        static Reply receive(DataInputStream in) throws IOException {
            List<Entry> entries = new ArrayList<>();
            for (int i = in.readInt(); i > 0; i--) entries.add(Entry.receive(in));
            SaveBusy busy = null;
            if (in.readBoolean()) {
                boolean running = in.readBoolean();
                String title = in.readUTF();
                busy = new SaveBusy(running, title.isEmpty() ? null : title, in.readBoolean(), in.readBoolean());
            }
            return new Reply(entries, busy);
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
        ScheduledFuture<?> deadline = timer.schedule(() -> { active.destroyForcibly(); }, 30, TimeUnit.SECONDS);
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
