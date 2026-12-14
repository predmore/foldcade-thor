/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.function.IntPredicate;

record SaveBusy(boolean running, String title, boolean locked, boolean journal) {
    static final String[] JOURNALS = {".new", ".re", ".restore", ".pend1", ".pend2", ".restore-set", ".old"};

    static SaveBusy game(String log, IntPredicate alive) {
        String title = null, state = "";
        int pid = 0;
        for (String line : log.split("\\r?\\n")) {
            if (line.startsWith("title=")) {
                title = line.substring(6).trim();
                pid = 0;
            }
            if (line.startsWith("pid=")) {
                try { pid = Integer.parseInt(line.substring(4).trim()); }
                catch (NumberFormatException e) { pid = 0; }
            }
            if (line.startsWith("state=")) state = line.substring(6).trim();
        }
        boolean running = state.equals("running") && pid > 0 && alive.test(pid);
        return new SaveBusy(running, running && title != null && SavePath.validTitle(title) ? title : null, false, false);
    }

    /** An activity record for [component] in `dumpsys activity activities`, as `pkg/class` ending the record's name. */
    static boolean activityOpen(String dump, String component) {
        for (String line : dump.split("\\n")) {
            int at = line.indexOf("ActivityRecord{");
            if (at < 0) continue;
            int found = line.indexOf(" " + component, at);
            if (found < 0) continue;
            int after = found + 1 + component.length();
            if (after == line.length() || line.charAt(after) == ' ' || line.charAt(after) == '}') return true;
        }
        return false;
    }

    static boolean locked(String locks, long inode) {
        for (String line : locks.split("\\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 6 && fields[5].endsWith(":" + inode)) return true;
        }
        return false;
    }
    void check(boolean write) {
        if (journal || (write && (locked || running))) throw new IllegalStateException("busy: " +
            (journal ? "save journal present" : locked ? "title locked" : "game running"));
    }
}
