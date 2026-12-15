/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SettingFixes.*;
import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SettingJournalTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();
    private static final String GBC = "com.explusalpha.GbcEmu";

    private SettingJournal open(long install) throws Exception {
        return new SettingJournal(root.getRoot(), GBC, EX, install, (file, bytes) -> {
            Files.createDirectories(file.getParentFile().toPath());
            Files.write(file.toPath(), bytes);
        });
    }

    private File folder(long install) {
        return new File(root.getRoot(), "settings-fixes/" + GBC + "/" + EX.id() + "/" + install);
    }

    private static Snapshot snapshot(int before, int after) {
        byte[] data = EX.parse(new byte[]{2}).edit(before);
        return new Snapshot(before == EX.target() ? "right" : "wrong", data,
            hash(data), hash(EX.parse(data).edit(after)));
    }

    @Test public void restoreUsesLatestSuccessfulSetupEvenAfterRejectedWrites() throws Exception {
        SettingJournal journal = open(10);
        journal.prepare(EX, snapshot(ExConfig.ABSENT, 1), Operation.APPLY);
        journal.finish("applied");
        assertEquals(ExConfig.ABSENT, open(10).inverse());

        journal.prepare(EX, snapshot(2, 1), Operation.APPLY);
        journal.finish("applied");
        journal = open(10);
        assertEquals(2, journal.inverse());
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(new File(folder(10), "original").toPath()));

        journal.prepare(EX, snapshot(1, 2), journal.inverse());
        journal.rejected("applied", true);
        assertEquals(2, open(10).inverse());
        journal.prepare(EX, snapshot(3, 1), Operation.APPLY);
        journal.rejected("applied", true);
        assertEquals(2, open(10).inverse());
    }

    @Test public void invalidRestoreValuesCannotBecomeWorkerOperations() throws Exception {
        open(10).finish("applied");
        for (String value : new String[]{"-2", "4", "1.5", "4294967296", "\"2\""}) {
            Files.writeString(new File(folder(10), "journal.json").toPath(), "{\"restoreTo\":" + value + "}");
            assertThrows(IOException.class, open(10)::inverse);
        }
    }

    @Test public void missingConfigResetsSetupButUnknownKeepsIt() throws Exception {
        for (String phase : new String[]{"applied", "kept", "restored", "failed", "prepared"}) {
            SettingJournal journal = open(10);
            if (!phase.equals("kept")) journal.prepare(EX, snapshot(2, 1), Operation.APPLY);
            journal.finish(phase);
            assertNotEquals("none", journal.observe(Snapshot.unavailable("unknown")));
            assertEquals("none", journal.observe(Snapshot.unavailable("missing")));
            assertFalse(journal.canRestore(""));
            assertFalse(folder(10).exists());
            journal = open(10);
            assertFalse(journal.hasOriginal());
            assertEquals(SettingJournal.Action.APPLY,
                SettingJournal.decide("settings.apply", journal.phase(""), "wrong", false));
        }
    }

    @Test public void aDriverThePlayerChoseKeepsFoldcadesOffThisInstall() throws Exception {
        java.util.function.LongFunction<SettingJournal> driver = install -> {
            try {
                return new SettingJournal(root.getRoot(), "dev.lichii.android", DRIVER, install, (file, bytes) -> {
                    Files.createDirectories(file.getParentFile().toPath());
                    Files.write(file.toPath(), bytes);
                });
            } catch (Exception e) { throw new AssertionError(e); }
        };
        Snapshot wrong = new Snapshot("wrong", new byte[]{1}, "a", "b");
        // Never seen: the untouched default is Foldcade's to set.
        assertSame(wrong, driver.apply(10).playerDriver(wrong));
        assertEquals("shadowed", driver.apply(10).playerDriver(Snapshot.unavailable("shadowed")).state());
        // Seen once, a System pick with the player's driver removed still isn't Foldcade's.
        SettingJournal journal = driver.apply(10);
        assertTrue(journal.playerChose());
        assertEquals("shadowed", journal.playerDriver(wrong).state());
        assertEquals(SettingJournal.Action.NONE, SettingJournal.decide("settings.apply", journal.phase(""),
            journal.playerDriver(wrong).state(), true));
        // Clear storage doesn't forget it. A new install does.
        assertEquals("none", journal.observe(Snapshot.unavailable("missing")));
        journal.finish("failed");
        assertEquals("none", journal.observe(Snapshot.unavailable("missing")));
        assertTrue(driver.apply(10).playerChose());
        assertSame(wrong, driver.apply(20).playerDriver(wrong));
        // Other states pass through untouched.
        Snapshot right = new Snapshot("right", new byte[]{1}, "a", "a");
        assertSame(right, driver.apply(20).playerDriver(right));
        // Removed → restored → Clear storage → a fresh default: deleting Foldcade's driver was a choice too.
        SettingJournal removed = driver.apply(30);
        removed.rememberPlayerChoice();
        removed.finish("restored");
        assertEquals("none", removed.observe(Snapshot.unavailable("missing")));
        assertEquals("shadowed", driver.apply(30).playerDriver(wrong).state());
    }

    @Test public void newInstallPrunesOnlyPreviousBackupsForThisFix() throws Exception {
        open(10).prepare(EX, snapshot(2, 1), Operation.APPLY);
        File unrelated = new File(folder(10).getParentFile(), "other");
        assertTrue(unrelated.mkdir());
        open(20).finish("kept");
        assertFalse(folder(10).exists());
        assertTrue(unrelated.exists());
        assertEquals("kept", open(20).phase(""));
    }

    @Test public void cleanupMatchesOnlyGeneratedFixTempNames() throws Exception {
        String uuid = UUID.randomUUID().toString();
        File stale = root.newFile(".foldcade-fix-" + uuid + ".tmp");
        File directory = root.newFolder(".foldcade-fix-" + UUID.randomUUID() + ".tmp");
        var link = Files.createSymbolicLink(new File(root.getRoot(), ".foldcade-fix-" + UUID.randomUUID() + ".tmp").toPath(),
            new File(root.getRoot(), "config").toPath());
        for (String other : new String[]{"config", ".foldcade-fix-backup.tmp", ".foldcade-" + uuid,
                ".foldcade-fix-" + uuid + ".tmp.bak", ".foldcade-fix-" + uuid + "xtmp"})
            root.newFile(other);
        SaveWorker.clearFixTemps(root.getRoot().getPath());
        assertFalse(stale.exists());
        assertTrue(directory.isDirectory());
        assertTrue(Files.isSymbolicLink(link));
        assertEquals(7, root.getRoot().list().length);
    }
}
