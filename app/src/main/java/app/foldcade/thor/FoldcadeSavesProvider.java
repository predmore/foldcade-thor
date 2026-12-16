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
import java.util.List;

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
            if (!path.pkg().isEmpty() && !path.installed(getContext())) throw new IllegalStateException("not_installed");
            DeviceController c = controller();
            if (!"granted".equals(c.root.state()) && !"granted".equals(c.root.probe(false)))
                throw new IllegalStateException("no_root");
            if (path.pkg().isEmpty()) {
                if (op == Op.STAT) return new Reply(List.of(new Entry(path, true, 0, 0)), null);
                if (op != Op.LIST) throw new SecurityException("Virtual root");
                List<Entry> children = new java.util.ArrayList<>();
                for (SavePath base : c.saves.available(getContext()).bases())
                    if (base.root().equals(path.root())) children.add(new Entry(path.child(base.pkg()), true, 0, 0));
                return new Reply(children, null);
            }
            return c.saves.run(getContext(), request);
        });
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection == null ? ROOT_COLUMNS : projection);
        if (CallerAuth.allowed(this) && run(() -> "granted".equals(controller().root.probe(false)))) {
            for (String root : run(() -> controller().saves.available(getContext()).roots())) {
                result.newRow().add(Root.COLUMN_ROOT_ID, root).add(Root.COLUMN_DOCUMENT_ID, SavePath.parse(SavePath.tree(root)).id())
                    .add(Root.COLUMN_TITLE, root).add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                    .add(Root.COLUMN_ICON, R.drawable.ic_launcher);
            }
        }
        return result;
    }
    @Override public boolean isChildDocument(String parent, String child) {
        authenticate();
        SavePath path = SavePath.parse(child), ancestor = SavePath.parse(parent);
        return path.descendantOf(ancestor) || (parent.equals(SavePath.tree(ancestor.root())) && path.equals(ancestor));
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
        ParcelFileDescriptor fd = open(SavePath.parse(id), mode, signal);
        if (BuildConfig.DEBUG && id.equals("hokkaido:config/config.ini") && mode.equals("r"))
            Log.i("FoldcadeThor", "Hokkaido config read by " + getCallingPackage() + " bytes=" + fd.getStatSize());
        return fd;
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
        Bundle result = status(arg, extras);
        if (BuildConfig.DEBUG && SavePath.HOKKAIDO.equals(arg))
            Log.i("FoldcadeThor", "Hokkaido status for " + getCallingPackage() + " ok=" + result.getBoolean("ok"));
        return result;
    }

    private Bundle status(String arg, Bundle extras) {
        boolean legacy = SavePath.HOKKAIDO.equals(arg);
        SavePath base;
        if (arg == null) return DeviceController.error("unknown_root", "Unknown save root");
        try { base = SavePath.base(legacy ? SaveRules.LEGACY : arg); }
        catch (SecurityException e) { return DeviceController.error("unknown_root", "Unknown save root"); }
        String title = extras == null ? null : extras.getString("title");
        String document = extras == null ? null : extras.getString("document");
        SavePath scope;
        try {
            scope = SaveWire.scope(base, document, title);
        } catch (IllegalArgumentException | SecurityException e) {
            return DeviceController.error("bad_request", "Invalid save document or title");
        }
        boolean installed = base.installed(getContext());
        String root = run(() -> controller().root.probe(false));
        if (!legacy && !"granted".equals(root)) return DeviceController.error("no_root", "Root unavailable");
        SaveBusy b = new SaveBusy(false, null, false, false);
        if (installed && root.equals("granted")) {
            try { b = execute(Op.STATUS, scope, title == null ? "" : title).busy(); }
            catch (IllegalStateException e) {
                return statusError(e);
            }
        }
        Bundle result = new Bundle();
        SaveWire.status(legacy, root, installed, b, title != null || scope.title() != null).forEach((key, value) -> {
            if (value instanceof Boolean flag) result.putBoolean(key, flag);
            else result.putString(key, (String) value);
        });
        return result;
    }

    static Bundle statusError(IllegalStateException e) {
        if ("fuse".equals(e.getMessage())) return DeviceController.error("fuse", "FUSE-BPF unavailable");
        if (SaveWorker.UNSUPPORTED_SWAP_SAVE.equals(e.getMessage()))
            return DeviceController.error("unsupported", "Unsupported Swap2 save layout");
        return DeviceController.error("busy", "Cannot verify save status");
    }

    /** Called only on the local provider instance by the debug status page. No Binder route. */
    void debugCheck(StringBuilder report) throws Exception {
        if (!BuildConfig.DEBUG) throw new SecurityException();

        String[] packages = run(() -> controller().handle("state", null, null).getStringArray("savePackages"));
        report.append("savePackages (").append(packages.length).append(")\n");
        for (String root : List.of(SavePath.ANDROID, SavePath.APPDATA)) {
            for (Entry entry : execute(Op.LIST, SavePath.parse(SavePath.tree(root)), "").entries()) {
                String pkg = entry.path().pkg();
                if (entry.path().rule() == SaveRules.M64) {
                    SavePath prefs = entry.path().child("shared_prefs").child(pkg + "_preferences.xml");
                    debugSettings(prefs, report);
                } else if (entry.path().appdata()) {
                    SavePath dir = SavePath.privateBase(pkg);
                    for (Entry file : execute(Op.LIST, dir, "").entries()) debugSettings(file.path(), report);
                } else if (SavePath.rule(pkg).settings().contains("retroarch.cfg")) {
                    debugSettings(SavePath.base(pkg).child("retroarch.cfg"), report);
                }
            }
        }
        for (String pkg : packages) {
            SavePath base = SavePath.base(pkg);
            String probe = switch (pkg) {
                case "dev.lichii.android" -> "config/config.ini";
                case "dev.eden.eden_emulator", "dev.legacy.eden_emulator", "dev.igawa6.edenduo" -> "nand/user/save";
                case "aenu.aps3e", "aenu.aps3e.premium" -> "config/config.yml";
                case "xendroid.compose.fork" -> "content";
                case "dev.dfd.fractal" -> "settings.xml";
                case "org.dolphinemu.dolphinemu" -> "GC";
                case "com.armsx2", "com.armsx2.nightly", "come.nanodata.armsx2" -> "PCSX2-Android.ini";
                case "com.github.stenzek.duckstation" -> "settings.ini";
                case "com.flycast.emulator" -> "data";
                case "me.magnum.melonds", "me.magnum.melonds.nightly" -> "saves";
                default -> base.rule() == SaveRules.M64 ? "GameData" : "";
            };
            String line = pkg + " " + probe;
            try {
                Bundle state = status(pkg, null);
                if (!state.getBoolean("ok")) throw new IOException(state.getString("error"));
                line += " game=" + state.getBoolean("game") + " open=" + state.getBoolean("open")
                    + " activity=" + state.getBoolean("activity");
                if (base.legacy()) Log.i("FoldcadeThor", "hokkaido status " + status("hokkaido", null));
                SavePath path = probe.isEmpty() ? base : SavePath.parse(base.id() + (base.legacy() ? "" : "/") + probe);
                if (execute(Op.STAT, path, "").entries().get(0).directory())
                    line += " entries=" + execute(Op.LIST, path, "").entries().size();
                else try (var fd = open(path, "r", null)) { line += " bytes=" + fd.getStatSize(); }
            } catch (Exception e) { line += " " + e; }
            Log.i("FoldcadeThor", line);
            report.append(line).append('\n');
        }
    }

    private void debugSettings(SavePath path, StringBuilder report) {
        String line = path.id();
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(open(path, "r", null))) {
            byte[] bytes = input.readAllBytes();
            line += " bytes=" + bytes.length + " sha256=" + SettingFixes.hash(bytes);
        } catch (Exception e) { line += " " + e; }
        Log.i("FoldcadeThor", line);
        report.append(line).append('\n');
    }
}
