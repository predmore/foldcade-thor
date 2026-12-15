/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.os.Bundle;
import android.os.Process;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** One snapshot at a time on the device executor. SQLite never sees the live path. */
final class GameNativeLibrary {
    static final String METHOD = "library.gamenative";
    // Even at 160 UTF-16 units per title the reply stays below 400 KiB.
    private static final int LIMIT = 1000;
    private static final int TITLE = 160;

    static int uid(Context context) {
        if (Process.myUid() >= 100000) return -1;
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo("app.gamenative", 0);
            return info.enabled && info.uid >= 10000 && info.uid < 100000 ? info.uid : -1;
        } catch (PackageManager.NameNotFoundException e) { return -1; }
    }

    private String lastStamp;
    private Bundle lastReply;
    // A database that couldn't be read stays unreadable until GameNative writes it again.
    private String failedStamp;
    private Failure lastFailure;

    Bundle read(File cache, RootRunner root, int uid) throws Failure {
        RootRunner.Result stat = root.run(Commands.gameNativeStat(uid));
        if (stat.code() != 0 || stat.out().isBlank()) throw new Failure("unknown", "GameNative stat unavailable");
        String stamp = uid + ":" + stat.out();
        if (stamp.equals(lastStamp)) return lastReply;
        if (stamp.equals(failedStamp)) throw lastFailure;

        File dir = new File(cache, "gamenative");
        try {
            try {
                lastReply = snapshot(dir, root, uid);
            } catch (Failure malformed) {
                // A checkpoint between streams can leave the copy unreadable. Start over once.
                try {
                    lastReply = snapshot(dir, root, uid);
                } catch (Failure again) {
                    failedStamp = stamp;
                    lastFailure = again;
                    throw again;
                }
            }
            lastStamp = stamp;
            failedStamp = null;
            return lastReply;
        } catch (IOException e) {
            // A root timeout or filesystem failure is not a malformed database.
            throw new Failure("unknown", "GameNative snapshot unavailable");
        }
    }

    private static Bundle snapshot(File dir, RootRunner root, int uid) throws Failure, IOException {
        File copy = new File(dir, "pluvia.db");
        try {
            if (!dir.isDirectory() && !dir.mkdir()) throw new IOException();
            SQLiteDatabase.deleteDatabase(copy);
            // Pre-create as the plugin. Root only streams bytes into these files.
            for (String suffix : List.of("", "-wal", "-shm")) {
                if (!new File(dir, "pluvia.db" + suffix).createNewFile()) throw new IOException();
            }
            if (root.run(Commands.gameNativeCopy(uid)).code() != 0) throw new IOException();
            for (String suffix : List.of("-wal", "-shm")) {
                File sidecar = new File(dir, "pluvia.db" + suffix);
                if (sidecar.length() == 0 && !sidecar.delete()) throw new IOException();
            }
            return query(copy);
        } finally {
            SQLiteDatabase.deleteDatabase(copy);
        }
    }

    static Bundle query(File copy) throws Failure {
        ArrayList<String> sources = new ArrayList<>();
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<String> titles = new ArrayList<>();
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(copy.getPath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS)) {
            int version = db.getVersion();
            if (version != 30 && version != 31) throw unknown();
            // GameNative 69ae9509 SteamAppDao, GOGGameDao and EpicGameDao.
            // Compile every projection even when a previous store filled the reply.
            for (Store store : STORES) {
                try (Cursor rows = db.rawQuery(store.sql + " LIMIT " + LIMIT, null)) {
                    while (ids.size() < LIMIT && rows.moveToNext()) {
                        String raw = rows.getString(0);
                        if (raw == null || !raw.matches("[0-9]{1,10}")) continue;
                        long id = Long.parseLong(raw);
                        String title = rows.getString(1);
                        if (id <= 0 || id > Integer.MAX_VALUE || title == null || title.isBlank()) continue;
                        sources.add(store.source);
                        ids.add((int) id);
                        int end = Math.min(TITLE, title.length());
                        if (Character.isHighSurrogate(title.charAt(end - 1))) end--;
                        titles.add(title.substring(0, end));
                    }
                }
            }
        } catch (SQLiteException e) { throw unknown(); }
        Bundle reply = new Bundle();
        reply.putBoolean("ok", true);
        reply.putStringArray("sources", sources.toArray(new String[0]));
        reply.putIntArray("ids", ids.stream().mapToInt(Integer::intValue).toArray());
        reply.putStringArray("titles", titles.toArray(new String[0]));
        return reply;
    }

    private static Failure unknown() { return new Failure("unknown", "Unrecognized GameNative database"); }

    private record Store(String source, String sql) {}
    private static final List<Store> STORES = List.of(
        new Store("STEAM", "SELECT steam_app.id, substr(steam_app.name,1,160) FROM steam_app "
            + "INNER JOIN app_info ON steam_app.id = app_info.id WHERE app_info.is_downloaded = 1 ORDER BY steam_app.name ASC"),
        new Store("GOG", "SELECT id, substr(title,1,160) FROM gog_games WHERE is_installed = 1 AND exclude = 0 ORDER BY title ASC"),
        new Store("EPIC", "SELECT id, substr(title,1,160) FROM epic_games WHERE is_installed = 1 AND is_dlc = 0 "
            + "AND namespace != 'ue' AND namespace != '89efe5924d3d467c839449ab6ab52e7f' ORDER BY title ASC")
    );
}
