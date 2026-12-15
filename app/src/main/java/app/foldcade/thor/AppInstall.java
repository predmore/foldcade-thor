/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.res.XmlResourceParser;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Set;
import org.xmlpull.v1.XmlPullParserException;

/** Owns the verified cache file until the root executor has checked the install result. */
record AppInstall(PackageManager pm, String caller, File file, long size, Identity archive)
        implements AutoCloseable {
    static final long MAX_BYTES = 4L << 30;
    record Identity(String pkg, long version, Set<String> signers, int flags, boolean split) {
        boolean system() {
            return (flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        }
    }

    static void validate(String pkg, String caller, String plugin, String sha) throws Failure {
        if (!AppAccess.validName(caller) || !CallerPolicy.PINS.containsKey(caller)
                || !AppAccess.validName(pkg) || pkg.equals(plugin) || pkg.equals(caller)
                || pkg.equals("com.topjohnwu.magisk") || sha == null || !sha.matches("[0-9a-f]{64}")) {
            throw new Failure("bad_request", "Invalid install target or SHA-256");
        }
    }

    static void checkSize(long size, long free) throws Failure {
        if (size <= 0 || size > MAX_BYTES) throw new Failure("bad_request", "Invalid APK size");
        if (free < 2 * size + (64L << 20)) throw new Failure("no_space", "Not enough room to install");
    }

    static void check(String pkg, Identity apk, Identity current) throws Failure {
        if (apk == null || !pkg.equals(apk.pkg) || apk.split || apk.signers.isEmpty()) {
            throw new Failure("bad_request", "Expected a signed standalone APK for this package");
        }
        if (current == null) return;
        if (!pkg.equals(current.pkg) || current.split || current.system()) {
            throw new Failure("bad_request", "Cannot replace this app");
        }
        if (!apk.signers.equals(current.signers)) throw new Failure("signer_changed", "Signing key changed");
        if (apk.version < current.version) throw new Failure("downgrade", "A newer version is installed");
    }

    private static Identity identity(PackageInfo info) throws Failure {
        if (info == null || info.applicationInfo == null || info.signingInfo == null
                || info.signingInfo.getApkContentsSigners() == null) {
            throw new Failure("bad_request", "Cannot read the app signature");
        }
        Set<String> signers = new HashSet<>();
        for (Signature signer : info.signingInfo.getApkContentsSigners()) signers.add(signer.toCharsString());
        return new Identity(info.packageName, info.getLongVersionCode(), signers,
            info.applicationInfo.flags, info.splitNames != null && info.splitNames.length != 0);
    }

    // A lone split can have an empty splitNames list. Check the manifest itself too.
    private static Identity standalone(PackageManager pm, File file) throws Failure {
        PackageInfo info = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        Identity apk = identity(info);
        ApplicationInfo app = info.applicationInfo;
        app.sourceDir = app.publicSourceDir = file.getPath();
        try (XmlResourceParser xml = pm.getResourcesForApplication(app).getAssets()
                .openXmlResourceParser("AndroidManifest.xml")) {
            checkManifest(xml);
        } catch (PackageManager.NameNotFoundException | IOException | XmlPullParserException e) {
            throw new Failure("bad_request", "Cannot read the APK manifest");
        }
        return apk;
    }

    static void checkManifest(XmlResourceParser xml) throws IOException, XmlPullParserException, Failure {
        String android = "http://schemas.android.com/apk/res/android";
        int event;
        while ((event = xml.next()) != XmlResourceParser.END_DOCUMENT) {
            if (event != XmlResourceParser.START_TAG) continue;
            if ("manifest".equals(xml.getName()) && (xml.getAttributeValue(null, "split") != null
                    || xml.getAttributeValue(android, "requiredSplitTypes") != null)
                    || "application".equals(xml.getName()) && xml.getAttributeBooleanValue(android, "isSplitRequired", false)
                    || "uses-split".equals(xml.getName())) {
                throw new Failure("bad_request", "Split APKs are unsupported");
            }
        }
    }

    private static Identity installed(PackageManager pm, String pkg, int matchFlags) throws Failure {
        try { return identity(pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES | matchFlags)); }
        catch (PackageManager.NameNotFoundException absent) { return null; }
    }

    static AppInstall prepare(Context context, String arg, Bundle extras, String caller) throws Failure {
        ParcelFileDescriptor apk = extras == null ? null : extras.getParcelable("apk", ParcelFileDescriptor.class);
        if (apk == null) throw new Failure("bad_request", "Missing APK descriptor");
        File file = null;
        boolean ready = false;
        try {
            String pkg = extras.getString("package");
            String sha = extras.getString("sha256");
            long size;
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(apk)) {
                if (arg != null) throw new Failure("bad_request", "Unexpected install argument");
                validate(pkg, caller, context.getPackageName(), sha);
                FileDescriptor fd = apk.getFileDescriptor();
                StructStat stat = Os.fstat(fd);
                int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
                if (!OsConstants.S_ISREG(stat.st_mode) || (flags & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY) {
                    throw new Failure("bad_request", "Expected a read-only APK file");
                }
                size = stat.st_size;
                File cache = context.getCacheDir();
                checkSize(size, cache.getUsableSpace());
                file = File.createTempFile("install-", ".apk", cache);
                try (OutputStream out = new FileOutputStream(file)) { copy(in, out, size, sha); }
            }
            PackageManager pm = context.getPackageManager();
            Identity archive = standalone(pm, file);
            check(pkg, archive, installed(pm, pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES));
            ready = true;
            return new AppInstall(pm, caller, file, size, archive);
        } catch (IOException | ErrnoException e) {
            throw new Failure("failed", "Cannot stage APK");
        } finally {
            if (!ready && file != null) delete(file);
        }
    }

    static void copy(InputStream in, OutputStream out, long size, String sha) throws IOException, Failure {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        byte[] buffer = new byte[128 * 1024];
        long remaining = size;
        int count;
        while ((count = in.read(buffer)) != -1) {
            remaining -= count;
            if (remaining < 0) throw new Failure("bad_request", "APK grew while copying");
            digest.update(buffer, 0, count);
            out.write(buffer, 0, count);
        }
        StringBuilder actual = new StringBuilder();
        for (byte b : digest.digest()) actual.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        if (remaining != 0 || !sha.contentEquals(actual)) throw new Failure("digest_mismatch", "APK bytes changed");
    }

    static void checkResult(RootRunner.Result result) throws Failure {
        if (result.code() == 0 && result.out().trim().equals("Success")) return;
        String message = result.out();
        if (message.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE")) throw new Failure("no_space", "Not enough room");
        if (message.contains("INSTALL_FAILED_VERSION_DOWNGRADE")) throw new Failure("downgrade", "A newer version is installed");
        if (message.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE")) throw new Failure("signer_changed", "Incompatible update");
        throw new Failure("failed", "Android did not confirm installation");
    }

    static void checkInstalled(Identity archive, Identity actual) throws Failure {
        if (actual == null || !archive.pkg.equals(actual.pkg) || archive.version != actual.version
                || !archive.signers.equals(actual.signers) || actual.split || actual.system()) {
            throw new Failure("failed", "Installed APK did not match");
        }
    }

    Bundle run(RootRunner root) throws Failure {
        // Another install may have finished while we staged or waited in the queue.
        // Include packages removed for this user, but verify success for this user only.
        check(archive.pkg, archive, installed(pm, archive.pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES));
        checkResult(root.run(Commands.install(Process.myUid() / 100_000, caller, size, file.getPath())));
        Identity actual = installed(pm, archive.pkg, 0);
        checkInstalled(archive, actual);
        try {
            if (!caller.equals(pm.getInstallSourceInfo(archive.pkg).getInstallingPackageName())) {
                throw new Failure("failed", "Installer did not match");
            }
        } catch (PackageManager.NameNotFoundException e) {
            throw new Failure("failed", "Cannot verify installer");
        }
        Bundle result = new Bundle();
        result.putBoolean("ok", true);
        result.putLong("versionCode", actual.version);
        return result;
    }

    private static void delete(File file) {
        if (!file.delete() && file.exists()) Log.w("FoldcadeThor", "Could not remove staged APK");
    }
    @Override public void close() { delete(file); }
}
