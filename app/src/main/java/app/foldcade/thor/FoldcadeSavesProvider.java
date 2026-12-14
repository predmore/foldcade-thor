/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SaveSession.*;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.util.Log;
import java.io.*;
import java.util.concurrent.*;

public final class FoldcadeSavesProvider extends DocumentsProvider {
    private static final String[] ROOT_COLUMNS = { Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_ICON };
    private static final String[] COLUMNS = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS };
    // Close is asynchronous across Binder. Order verification reads, renames and
    // directory listings after the commit, outside the executor that performs it.
    private final ConcurrentMap<SavePath, CompletableFuture<Void>> pending = new ConcurrentHashMap<>();
    private final HandlerThread closeThread = new HandlerThread("save-close");
    @Override public boolean onCreate() { closeThread.start(); return true; }

    private void authenticate() {
        if (!CallerAuth.allowed(this)) throw new SecurityException("not_allowed");
    }
    private <T> T run(Callable<T> work) {
        try { return controller().submit(work).get(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException problem) throw problem;
            throw new IllegalStateException(e.getCause());
        }
    }
    private DeviceController controller() { return DeviceController.get(getContext()); }
    private void awaitWrites(SavePath path) {
        pending.forEach((target, future) -> {
            if (!target.equals(path) && !target.descendantOf(path)) return;
            try { future.get(35, TimeUnit.SECONDS); }
            catch (ExecutionException e) {
                pending.remove(target, future);
                throw new IllegalStateException(e.getCause().getMessage(), e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch (TimeoutException e) { throw new IllegalStateException("busy: pending save write", e); }
        });
    }
    private Reply execute(Op op, SavePath path, String arg) {
        Request request = new Request(op, path, arg);
        if (op != Op.COMMIT && op != Op.STATUS) awaitWrites(path);
        return run(() -> {
            if (!SavePath.ROOTS.get(path.root()).installed(getContext())) throw new IllegalStateException("not_installed");
            DeviceController c = controller();
            if (!"granted".equals(c.root.state()) && !"granted".equals(c.root.probe(false)))
                throw new IllegalStateException("no_root");
            return c.saves.run(getContext(), request);
        });
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection == null ? ROOT_COLUMNS : projection);
        if (CallerAuth.allowed(this) && run(() -> "granted".equals(controller().root.probe(false)))) {
            for (String root : SavePath.available(getContext())) {
                result.newRow().add(Root.COLUMN_ROOT_ID, root).add(Root.COLUMN_DOCUMENT_ID, root + ":")
                    .add(Root.COLUMN_TITLE, root).add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                    .add(Root.COLUMN_ICON, R.drawable.ic_launcher);
            }
        }
        return result;
    }
    @Override public boolean isChildDocument(String parent, String child) {
        authenticate();
        SavePath path = SavePath.parse(child), ancestor = SavePath.parse(parent);
        return path.descendantOf(ancestor) || (parent.equals(ancestor.root()) && path.equals(ancestor));
    }
    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        authenticate();
        return cursor(projection, found(() -> execute(Op.STAT, SavePath.parse(id), "")));
    }
    @Override public Cursor queryChildDocuments(String id, String[] projection, String sort) throws FileNotFoundException {
        authenticate();
        return cursor(projection, found(() -> execute(Op.LIST, SavePath.parse(id), "")));
    }
    private interface Work<T> { T run(); }
    /** A path that isn't on disk is FileNotFoundException, the type document clients catch. */
    private static <T> T found(Work<T> work) throws FileNotFoundException {
        try { return work.run(); }
        catch (Missing missing) { throw new FileNotFoundException(missing.getMessage()); }
    }
    private Cursor cursor(String[] projection, Reply reply) {
        MatrixCursor result = new MatrixCursor(projection == null ? COLUMNS : projection);
        for (Entry e : reply.entries()) {
            SavePath path = e.path();
            int flags = path.writable() ? Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME
                | (e.directory() ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE) : 0;
            if (e.directory() && path.acceptsFolders()) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
            result.newRow().add(Document.COLUMN_DOCUMENT_ID, path.id()).add(Document.COLUMN_DISPLAY_NAME, path.name())
                .add(Document.COLUMN_MIME_TYPE, e.directory() ? Document.MIME_TYPE_DIR : "application/octet-stream")
                .add(Document.COLUMN_SIZE, e.size()).add(Document.COLUMN_LAST_MODIFIED, e.modified())
                .add(Document.COLUMN_FLAGS, flags);
        }
        return result;
    }
    @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        authenticate();
        SavePath path = SavePath.parse(parent).child(name);
        found(() -> execute(Document.MIME_TYPE_DIR.equals(mime) ? Op.MKDIR : Op.CREATE, path, ""));
        return path.id();
    }
    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        authenticate();
        SavePath path = SavePath.parse(id);
        SavePath to = path.parent().child(name);
        to.requireWritable();
        found(() -> execute(Op.RENAME, path, name));
        return to.id();
    }
    @Override public void deleteDocument(String id) throws FileNotFoundException {
        authenticate();
        found(() -> execute(Op.DELETE, SavePath.parse(id), ""));
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        authenticate();
        return open(SavePath.parse(id), mode, signal);
    }
    private ParcelFileDescriptor open(SavePath path, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        boolean write = !mode.equals("r");
        if (write && !mode.equals("w") && !mode.equals("wt") && !mode.equals("rw") && !mode.equals("rwt"))
            throw new FileNotFoundException("Unsupported mode");
        if (write) found(() -> execute(Op.CHECK, path, ""));
        try {
            File stage = File.createTempFile("save-", ".tmp", getContext().getCacheDir());
            boolean handedOff = false;
            CompletableFuture<Void> commit = new CompletableFuture<>();
            try {
                if (!write || mode.equals("rw")) found(() -> execute(Op.READ, path, stage.getName()));
                if (!write) return ParcelFileDescriptor.open(stage, ParcelFileDescriptor.MODE_READ_ONLY);
                if (pending.putIfAbsent(path, commit) != null) throw new IllegalStateException("busy: concurrent save write");
                ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(stage, ParcelFileDescriptor.parseMode(mode),
                    new Handler(closeThread.getLooper()), error -> {
                        try {
                            if (error != null) throw new IllegalStateException("Abandoned save write", error);
                            execute(Op.COMMIT, path, stage.getName());
                            commit.complete(null);
                            pending.remove(path, commit);
                        } catch (RuntimeException failure) {
                            commit.completeExceptionally(failure);
                            Log.e("FoldcadeThor", "Save commit failed", failure);
                        }
                        finally { stage.delete(); }
                    });
                handedOff = true;
                return descriptor;
            } finally {
                if (!handedOff) {
                    pending.remove(path, commit);
                    commit.completeExceptionally(new IOException("Save descriptor unavailable"));
                    stage.delete();
                }
            }
        } catch (IOException e) { throw new FileNotFoundException(e.toString()); }
    }
    @Override public Uri canonicalize(Uri uri) { authenticate(); return super.canonicalize(uri); }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        authenticate();
        if (!"saves.status".equals(method)) return super.call(method, arg, extras);
        if (arg == null || !SavePath.ROOTS.containsKey(arg)) return DeviceController.error("unknown_root", "Unknown save root");
        String title = extras == null ? null : extras.getString("title");
        if (title != null && !SavePath.validTitle(title)) return DeviceController.error("bad_request", "Invalid title");
        Bundle result = new Bundle();
        boolean installed = SavePath.ROOTS.get(arg).installed(getContext());
        String root = run(() -> controller().root.probe(false));
        result.putBoolean("ok", true);
        result.putString("root", root);
        result.putBoolean("installed", installed);
        SaveBusy b = new SaveBusy(false, null, false, false);
        if (installed && root.equals("granted"))
            b = execute(Op.STATUS, SavePath.parse(arg), title == null ? "" : title).busy();
        result.putBoolean("running", b.running());
        if (b.title() != null) result.putString("runningTitle", b.title());
        if (title != null) result.putBoolean("titleBusy", b.locked() || b.journal());
        result.putBoolean("journal", b.journal());
        return result;
    }
}
