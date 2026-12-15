/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import java.io.File;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class GameNativeLibraryTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private File fixture(int version, String extra) throws Exception {
        File file = folder.newFile();
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null)) {
            db.setVersion(version);
            db.execSQL("CREATE TABLE steam_app(id INTEGER, name TEXT)");
            db.execSQL("CREATE TABLE app_info(id INTEGER, is_downloaded INTEGER)");
            db.execSQL("CREATE TABLE gog_games(id TEXT, title TEXT, is_installed INTEGER, exclude INTEGER)");
            db.execSQL("CREATE TABLE epic_games(id INTEGER, catalog_id TEXT, title TEXT, is_installed INTEGER, is_dlc INTEGER, namespace TEXT)");
            db.execSQL("INSERT INTO steam_app VALUES (1,'Steam'),(2,'Owned'),(3,'Missing')");
            db.execSQL("INSERT INTO app_info VALUES (1,1),(2,0)");
            db.execSQL("INSERT INTO gog_games VALUES ('001','GOG',1,0),('4','Hidden',1,1),('5','Owned',0,0),"
                + "('9oops','Bad',1,0),('2147483648','Overflow',1,0),('0','Zero',1,0)");
            db.execSQL("INSERT INTO epic_games VALUES (7,'9','Z',1,0,'x'),(8,'10','A',1,0,'x'),"
                + "(9,'','DLC',1,1,'x'),(10,'','UE',1,0,'ue'),(11,'','Owned',0,0,'x'),"
                + "(12,'','UE2',1,0,'89efe5924d3d467c839449ab6ab52e7f')");
            if (extra != null) db.execSQL(extra);
        }
        return file;
    }

    @Test public void installedGamesOnlyOnBothSchemas() throws Exception {
        for (int version : new int[]{30, 31}) {
            Bundle b = GameNativeLibrary.query(fixture(version, null));
            assertTrue(b.getBoolean("ok"));
            assertEquals(Set.of("ok", "ids", "sources", "titles"), b.keySet());
            assertArrayEquals(new int[]{1, 1, 8, 7}, b.getIntArray("ids"));
            assertArrayEquals(new String[]{"STEAM", "GOG", "EPIC", "EPIC"}, b.getStringArray("sources"));
            assertArrayEquals(new String[]{"Steam", "GOG", "A", "Z"}, b.getStringArray("titles"));
        }
    }

    @Test public void noPartialReplyForMissingColumnsTablesOrUnexpectedVersion() throws Exception {
        for (File file : new File[]{fixture(29, null), fixture(32, null), fixture(30, "DROP TABLE app_info"),
                fixture(31, "ALTER TABLE epic_games RENAME COLUMN namespace TO store")}) {
            assertEquals("unknown", assertThrows(Failure.class, () -> GameNativeLibrary.query(file)).code);
        }
    }

    @Test public void readsCommittedRowsStillInTheCopiedWal() throws Exception {
        File original = fixture(30, null);
        File copy = new File(folder.getRoot(), "copy.db");
        try (SQLiteDatabase db = SQLiteDatabase.openDatabase(original.getPath(), null,
                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
            db.execSQL("UPDATE app_info SET is_downloaded=1 WHERE id=2");
            for (String suffix : new String[]{"", "-wal", "-shm"}) {
                java.nio.file.Files.copy(new File(original + suffix).toPath(), new File(copy + suffix).toPath());
            }
        }
        assertArrayEquals(new int[]{2, 1, 1, 8, 7}, GameNativeLibrary.query(copy).getIntArray("ids"));
    }

    @Test public void unchangedStampSkipsCopyAndMalformedSnapshotsRetryOnlyOnce() throws Exception {
        File good = fixture(30, "INSERT INTO gog_games VALUES ('6','Alpha',1,0)");
        File bad = fixture(30, "DROP TABLE app_info");
        class FakeRoot implements RootRunner {
            String stamp = "4096:now";
            int copies;
            int broken = 1;
            public Result run(Commands.Command command) {
                if (command.equals(Commands.gameNativeStat(10132))) return new Result(0, stamp);
                assertEquals(Commands.gameNativeCopy(10132), command);
                copies++;
                try {
                    java.nio.file.Files.copy((copies <= broken ? bad : good).toPath(),
                        new File(folder.getRoot(), "gamenative/pluvia.db").toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.io.IOException e) { throw new AssertionError(e); }
                return new Result(0, "");
            }
        }
        FakeRoot root = new FakeRoot();
        GameNativeLibrary library = new GameNativeLibrary();
        for (int i = 0; i < 2; i++) {
            assertArrayEquals(new int[]{1, 6, 1, 8, 7},
                library.read(folder.getRoot(), root, 10132).getIntArray("ids"));
            assertEquals(2, root.copies);
        }
        root.stamp += "\n8192:later";
        root.broken = 4;
        assertThrows(Failure.class, () -> library.read(folder.getRoot(), root, 10132));
        assertEquals(4, root.copies);
        // The same unreadable database isn't copied again until GameNative writes it.
        assertThrows(Failure.class, () -> library.read(folder.getRoot(), root, 10132));
        assertEquals(4, root.copies);
        root.stamp += "\n12288:newer";
        library.read(folder.getRoot(), root, 10132);
        assertEquals(5, root.copies);
    }

    @Test public void boundsTheWholeReply() throws Exception {
        Bundle b = GameNativeLibrary.query(fixture(30, "WITH RECURSIVE n(i) AS (VALUES(2) UNION ALL "
            + "SELECT i+1 FROM n WHERE i<1100) INSERT INTO gog_games SELECT i,printf('%0300d',i),1,0 FROM n"));
        assertEquals(1000, b.getIntArray("ids").length);
        assertEquals(160, b.getStringArray("titles")[500].length());
    }
}
