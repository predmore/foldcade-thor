/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;

/** Root worker only. Ignore vanished processes and descriptors, never a failed inspection. */
final class SaveSignals {
    static boolean open(SavePath scope, int uid) throws Exception {
        File[] processes = new File("/proc").listFiles();
        if (processes == null) throw new IOException("Cannot inspect processes");
        for (File process : processes) {
            if (!process.getName().matches("[0-9]+")) continue;
            try {
                if (Os.stat(process.getPath()).st_uid != uid) continue;
                File directory = new File(process, "fd");
                File[] files = directory.listFiles();
                if (files == null) {
                    Os.stat(directory.getPath()); // ENOENT if the process exited
                    throw new IOException("Cannot inspect open files");
                }
                for (File file : files) {
                    try {
                        if (SaveBusy.matchesFd(Os.readlink(file.getPath()), scope)) return true;
                    } catch (ErrnoException e) {
                        if (e.errno != OsConstants.ENOENT) throw e;
                    }
                }
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) throw e;
            }
        }
        return false;
    }

    static String activities() {
        try {
            String dump = SaveAttributes.command("/system/bin/dumpsys", "activity", "activities");
            if (dump.contains("ACTIVITY MANAGER ACTIVITIES") && !dump.contains("DUMP TIMEOUT")) return dump;
        } catch (IOException ignored) { }
        throw new IllegalStateException("busy: cannot tell whether a game is running");
    }
}
