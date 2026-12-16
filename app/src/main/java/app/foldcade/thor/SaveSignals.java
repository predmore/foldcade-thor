/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.NoSuchFileException;

/** Root worker only. Ignore vanished processes and descriptors, never a failed inspection. */
final class SaveSignals {
    // PokeDaisy can finish saving after its activity disappears. DS and custom folders
    // can be outside the bridge, so an empty descriptor scan alone cannot prove exit.
    static boolean pokeCoreActive(File process) throws IOException {
        File directory = new File(process, "task");
        File[] tasks = directory.listFiles();
        if (tasks == null) {
            // As with fd below: a process that exited after the uid check has no threads left.
            // Any other reason the list is unreadable still fails closed.
            try {
                Files.readAttributes(directory.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException gone) {
                return false;
            }
            throw new IOException("Cannot inspect PokeDaisy threads");
        }
        for (File task : tasks) {
            try {
                String name = new String(Files.readAllBytes(new File(task, "comm").toPath()), StandardCharsets.UTF_8);
                // Linux truncates a thread name to 15 bytes, including pokedaisy-link-close.
                if (name.startsWith("pokedaisy-emu") || name.startsWith("pokedaisy-link")) return true;
            } catch (NoSuchFileException gone) {
                // A thread can exit between listing the tasks and reading its name.
            }
        }
        return false;
    }

    static boolean batteryInUse(SavePath scope, int uid) throws Exception {
        File[] processes = new File("/proc").listFiles();
        if (processes == null) throw new IOException("Cannot inspect processes");
        for (File process : processes) {
            if (!process.getName().matches("[0-9]+")) continue;
            try {
                if (Os.stat(process.getPath()).st_uid != uid) continue;
                if (SaveRules.POKE_PREFS.packages().contains(scope.pkg()) && pokeCoreActive(process)) return true;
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
