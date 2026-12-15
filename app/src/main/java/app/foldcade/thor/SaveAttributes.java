/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.StructStat;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** All lookups use pinned descriptors, including the framework's path-only xattr API. */
record SaveAttributes(int uid, int gid, int mode, byte[] label, String project) {
    private static final String LABEL = "security.selinux";
    private static String pinned(ParcelFileDescriptor file) { return "/proc/self/fd/" + file.getFd(); }

    static String command(String... arguments) throws IOException {
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).start();
        try (InputStream in = process.getInputStream()) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.waitFor() != 0) throw new IOException("Cannot verify " + arguments[0]);
            return text;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally { process.destroy(); }
    }

    // Android's Os has no FS_IOC_FSGETXATTR binding. Toybox lsattr -p issues it for us.
    private static String project(ParcelFileDescriptor file) throws IOException {
        String path = "/proc/" + Os.getpid() + "/fd/" + file.getFd();
        String[] fields = command("/system/bin/lsattr", "-pd", path).split("\\s+");
        if (fields.length != 3 || !fields[0].matches("[0-9]+") || !fields[2].equals(path))
            throw new IOException("Unknown project ID");
        return fields[0];
    }
    static int mode(int parent, boolean directory) {
        return directory ? 0700 | (parent & 02070) : 0600 | (parent & 0060);
    }
    static SaveAttributes plan(ParcelFileDescriptor parent, ParcelFileDescriptor previous, boolean directory, boolean appdata)
            throws Exception {
        ParcelFileDescriptor source = previous == null ? parent : previous;
        StructStat s = Os.fstat(source.getFileDescriptor());
        int permissions = previous != null ? s.st_mode & 07777
            : appdata ? (directory ? 0700 : 0600) : mode(s.st_mode, directory);
        return new SaveAttributes(s.st_uid, s.st_gid, permissions,
            Os.getxattr(pinned(source), LABEL), project(parent));
    }
    // The shared PSP folder can have a project ID without the inheritance flag.
    // Only change the pinned, newly created temporary file. apply() verifies it.
    void inheritProject(ParcelFileDescriptor file) throws IOException {
        if (!project.equals(project(file))) command("/system/bin/chattr", "-p", project,
            "/proc/" + Os.getpid() + "/fd/" + file.getFd());
    }

    void apply(ParcelFileDescriptor file) throws Exception {
        FileDescriptor fd = file.getFileDescriptor();
        Os.fchown(fd, uid, gid);
        Os.fchmod(fd, mode);
        if (!Arrays.equals(label, Os.getxattr(pinned(file), LABEL))) Os.setxattr(pinned(file), LABEL, label, 0);
        verify(file);
    }
    void verify(ParcelFileDescriptor file) throws Exception {
        StructStat s = Os.fstat(file.getFileDescriptor());
        if (s.st_uid != uid || s.st_gid != gid || (s.st_mode & 07777) != mode
                || !Arrays.equals(label, Os.getxattr(pinned(file), LABEL)) || !project.equals(project(file)))
            throw new IOException("Save attributes changed");
    }
}
