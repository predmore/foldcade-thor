/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.*;
import java.util.List;
import java.util.Set;

/**
 * Graphics drivers Foldcade may place for an emulator. Each is pinned here by its exact size and SHA-256,
 * with its own file name, so root only ever writes these bytes to one fixed file. Foldcade names a driver
 * by id and sends its bytes; it never names a path. Nothing here opens, unpacks or loads a driver.
 */
final class GpuDrivers {
    private GpuDrivers() {}

    /** [file] lands in the emulator's own driver folder, `Android/data/<pkg>/files/gpu_drivers/`. */
    record Driver(String id, String pkg, String file, long size, String sha256, long minVersionCode) {
        String folder() { return SavePath.LOWER + "/" + pkg + "/files/gpu_drivers"; }
        /** The path the emulator itself stores in its settings for a driver in that folder. */
        String selection() { return "/storage/emulated/0/Android/data/" + pkg + "/files/gpu_drivers/" + file; }
    }

    // Banners-Turnip v27.0.0-20261212 (Mesa main 8314cf0), the build Hokkaido 0.8.1 ran Switch 2 games with on the Thor.
    // https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261212/Turnip-v27.0.0-20261212.zip
    static final Driver HOKKAIDO_TURNIP = new Driver("hokkaido.turnip", "dev.lichii.android",
        "foldcade-turnip-v27.0.0-20261212.zip", 2_597_027L,
        "675cf8e3ebac0110cd891f43a9c3fa888409ea94fba4c15bf027d74db32b30e0", 34480510);
    static final List<Driver> ALL = List.of(HOKKAIDO_TURNIP);
    static final String TEMP_PREFIX = ".foldcade-driver-";
    private static final java.util.regex.Pattern TEMP =
        java.util.regex.Pattern.compile("\\.foldcade-driver-[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\\.tmp");

    /** Exactly the names the root worker gives its unpublished copies, and nothing else. */
    static boolean temp(String name) { return TEMP.matcher(name).matches(); }

    static Driver find(String id) {
        for (Driver driver : ALL) if (driver.id.equals(id)) return driver;
        return null;
    }

    static Driver forPackage(String pkg) {
        for (Driver driver : ALL) if (driver.pkg.equals(pkg)) return driver;
        return null;
    }

    static Driver validate(String id, String caller, String sha, Set<String> keys) throws Failure {
        Driver driver = find(id);
        if (driver == null || !AppAccess.validName(caller) || !CallerPolicy.PINS.containsKey(caller)
                || !driver.sha256.equals(sha) || !Set.of("driver", "sha256").equals(keys))
            throw new Failure("bad_request", "Unknown driver or SHA-256");
        return driver;
    }

    /** Any entry besides Foldcade's own file and its temporary files is a driver the player added. */
    static boolean othersPresent(String[] names, Driver driver) {
        for (String name : names) {
            if (name.equals(driver.file) || temp(name)) continue;
            return true;
        }
        return false;
    }

    /**
     * True when `[GpuDriver] driver_path` names a driver other than Foldcade's own: one the player picked.
     * Only a hint that the player chose; edits go through the strict parser, which refuses such a file.
     */
    static boolean playerSelection(String text, Driver driver) {
        String section = "";
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("[")) {
                int close = trimmed.indexOf(']');
                section = close < 0 ? "" : trimmed.substring(1, close).trim();
                continue;
            }
            int equals = trimmed.indexOf('=');
            if (equals < 1 || !section.equalsIgnoreCase("GpuDriver")
                    || !trimmed.substring(0, equals).trim().equalsIgnoreCase("driver_path")) continue;
            String value = trimmed.substring(equals + 1).trim();
            if (!value.isEmpty() && !value.equals(driver.selection())) return true;
        }
        return false;
    }

    /** The private pipe to the root worker: a pinned id, the emulator's uid and the plugin's staged copy. */
    record Write(Driver driver, int uid, String stage) {
        String encode() { return driver.id + ":" + uid + ":" + stage; }
        static Write decode(String arg) {
            String[] fields = arg.split(":", -1);
            if (fields.length != 3 || !fields[1].matches("[0-9]{5}") || !fields[2].matches("driver-[0-9]+\\.tmp"))
                throw new SecurityException();
            Driver driver = find(fields[0]);
            int uid = Integer.parseInt(fields[1]);
            if (driver == null || uid < 10000 || uid >= 100000) throw new SecurityException();
            return new Write(driver, uid, fields[2]);
        }
    }

    /** Owns the plugin's verified copy until the root worker has placed it. */
    record Install(Context context, Driver driver, File stage) implements AutoCloseable {
        static Install prepare(Context context, String arg, Bundle extras, String caller) throws Failure {
            if (Process.myUid() >= 100000) throw new Failure("unsupported", "Drivers require Android user 0");
            ParcelFileDescriptor zip = extras == null ? null : extras.getParcelable("driver", ParcelFileDescriptor.class);
            if (zip == null) throw new Failure("bad_request", "Missing driver descriptor");
            File file = null;
            boolean ready = false;
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(zip)) {
                Driver driver = validate(arg, caller, extras.getString("sha256"), extras.keySet());
                FileDescriptor fd = zip.getFileDescriptor();
                StructStat stat = Os.fstat(fd);
                int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
                if (!OsConstants.S_ISREG(stat.st_mode) || (flags & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY
                        || stat.st_size != driver.size) throw new Failure("bad_request", "Expected the pinned driver file");
                File cache = context.getCacheDir();
                if (cache.getUsableSpace() < 2 * driver.size + (64L << 20)) throw new Failure("no_space", "Not enough room");
                file = File.createTempFile("driver-", ".tmp", cache);
                try (OutputStream out = new FileOutputStream(file)) { AppInstall.copy(in, out, driver.size, driver.sha256); }
                ready = true;
                return new Install(context, driver, file);
            } catch (IOException | ErrnoException e) {
                throw new Failure("failed", "Cannot stage driver");
            } finally {
                if (!ready && file != null && !file.delete()) Log.w("FoldcadeThor", "Could not remove staged driver");
            }
        }

        Bundle run(SaveSession saves) throws Failure {
            int uid;
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(driver.pkg, 0);
                if (info.applicationInfo == null || !info.applicationInfo.enabled
                        || info.getLongVersionCode() < driver.minVersionCode) throw new Failure("unsupported", "Emulator version unsupported");
                uid = info.applicationInfo.uid;
            } catch (PackageManager.NameNotFoundException e) { throw new Failure("bad_request", "Emulator unavailable"); }
            try {
                saves.run(context, new SaveSession.Request(SaveSession.Op.DRIVER_WRITE, SavePath.parse(SavePath.DATA),
                    new Write(driver, uid, stage.getName()).encode()));
            } catch (SaveSession.Missing e) {
                // The emulator hasn't made its folders yet. It does on its first start.
                throw new Failure("missing", "Open the emulator once first");
            } catch (IllegalStateException e) {
                if (String.valueOf(e.getMessage()).startsWith("busy:")) throw new Failure("busy", e.getMessage());
                Log.w("FoldcadeThor", "Driver write failed", e);
                throw new Failure("failed", "Driver write failed");
            } catch (IOException | RuntimeException e) {
                Log.w("FoldcadeThor", "Driver write failed", e);
                throw new Failure("failed", "Driver write failed");
            }
            Bundle result = new Bundle();
            result.putBoolean("ok", true);
            return result;
        }

        @Override public void close() {
            if (!stage.delete() && stage.exists()) Log.w("FoldcadeThor", "Could not remove staged driver");
        }
    }
}
