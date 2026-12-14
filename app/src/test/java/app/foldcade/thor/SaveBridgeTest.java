/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SaveSession.*;
import static org.junit.Assert.*;

import java.io.*;
import java.util.List;
import org.junit.Test;

public class SaveBridgeTest {
    private final SavePath root = SavePath.parse("hokkaido:");
    private final SavePath profile = SavePath.parse("hokkaido:nand/user/save/0000000000000000/531A300C16FBE52A313FA3E220BCF1F8");
    private final SavePath title = profile.child("04FFFFFFFFFF0000");

    @Test public void treeAliasAndAncestors() {
        assertEquals(root, SavePath.parse("hokkaido"));
        assertTrue(title.descendantOf(root));
        assertFalse(root.descendantOf(root));
        assertFalse(root.child("config").readable());
        assertTrue(root.child("config").child("config.ini").readable());
        assertTrue(SavePath.parse("hokkaido:nand/system/save/8000000000000010/su/avators/profiles.dat").readable());
        // Foldcade reads header_key to find a title id in an untagged NSP or XCI.
        assertTrue(root.child("keys").child("prod.keys").readable());
        assertFalse(root.child("keys").readable());
        for (String path : List.of("config/private", "keys/title.keys", "keys/console.keys", "nand/user/saves", "nand/system/save/unlisted"))
            assertThrows(SecurityException.class, () -> SavePath.parse("hokkaido:" + path));
        assertThrows(SecurityException.class, () -> SavePath.parse("unknown:"));
    }
    @Test public void refusesTraversalAndControlCharacters() {
        for (String part : List.of("", ".", "..", "a/b", "a\\b", "\0", "a\nb", "\t", "\u007f", "\u0085"))
            assertThrows(SecurityException.class, () -> title.child(part));
        for (String suffix : List.of("/../save", "//file", "/.", "/file/"))
            assertThrows(SecurityException.class, () -> SavePath.parse(title.id() + suffix));
    }
    @Test public void onlyCommittedTitlesAreWritable() {
        assertFalse(profile.writable());
        assertTrue(title.writable());
        assertEquals(title, title.child("000").child("Auto").title());
        assertTrue(SavePath.parse("hokkaido:nand/user/save/account/531A300C-16FB-E52A-313F-A3E220BCF1F8/04FFFFFFFFFF0000").writable());
        assertFalse(profile.child("not-a-title").writable());
        for (String suffix : List.of(".lock", ".work", "_device", ".new", ".re", ".restore", ".pend1", ".pend2", ".restore-set", ".old"))
            assertFalse(profile.child(title.name() + suffix).child("data").writable());
    }
    @Test public void freshInstallFoldersAreCreatableButHoldNoFiles() {
        SavePath storage = SavePath.parse("hokkaido:nand/user/save/0000000000000000");
        assertTrue(storage.creatableFolder());
        assertTrue(profile.creatableFolder());
        assertTrue(SavePath.parse("hokkaido:nand/user/save/account").creatableFolder());
        assertTrue(SavePath.parse("hokkaido:nand/user/save").acceptsFolders());
        assertTrue(SavePath.parse("hokkaido:nand/user/save").creatableFolder());
        assertTrue(SavePath.parse("hokkaido:nand/user").creatableFolder());
        assertTrue(SavePath.parse("hokkaido:nand").acceptsFolders());
        assertFalse(SavePath.parse("hokkaido:nand").creatableFolder());
        assertFalse(storage.writable());
        assertFalse(profile.writable());
        new Request(Op.MKDIR, profile, "");
        assertThrows(SecurityException.class, () -> new Request(Op.CREATE, profile, ""));
        assertThrows(SecurityException.class, () -> new Request(Op.DELETE, profile, ""));
        assertThrows(SecurityException.class, () -> new Request(Op.MKDIR, SavePath.parse("hokkaido:nand"), ""));
        assertThrows(SecurityException.class, () -> new Request(Op.CREATE, SavePath.parse("hokkaido:nand/user/save"), ""));
    }
    @Test public void temporaryCopiesStayOutOfTitleFolders() {
        assertEquals(profile, title.staging());
        assertEquals(profile, title.child("000").child("Auto").staging());
        assertEquals(SavePath.parse("hokkaido:nand/user/save/0000000000000000"), profile.staging());
    }
    @Test public void emulationActivityRecord() {
        String component = "dev.lichii.android/org.yuzu.yuzu_emu.activities.EmulationActivity";
        String open = "ACTIVITY MANAGER ACTIVITIES\n  * Hist  #0: ActivityRecord{6f1c2a u0 " + component + " t88}\n";
        assertTrue(SaveBusy.activityOpen(open, component));
        assertTrue(SaveBusy.activityOpen("ActivityRecord{6f1c2a u0 " + component + "}", component));
        assertFalse(SaveBusy.activityOpen("ACTIVITY MANAGER ACTIVITIES\n  * Hist  #0: ActivityRecord{1 u0 dev.lichii.android/.MainActivity t3}\n", component));
        assertFalse(SaveBusy.activityOpen("ActivityRecord{1 u0 " + component + "Settings t3}", component));
        assertFalse(SaveBusy.activityOpen("mLastFocused " + component, component));
    }
    @Test public void lastStateAndLivePid() {
        String log = "title=" + title.name() + "\npid=42\nstate=running\nlog=abc\n";
        SaveBusy live = SaveBusy.game(log, pid -> pid == 42);
        assertEquals(title.name(), live.title());
        live.check(false);
        assertThrows(IllegalStateException.class, () -> live.check(true));
        assertFalse(SaveBusy.game(log, pid -> false).running());
        assertFalse(SaveBusy.game(log + "state=stopped\n", pid -> true).running());
        assertFalse(SaveBusy.game("pid=-2\nstate=running", pid -> true).running());
    }
    @Test public void exactLockInodeAndJournal() {
        String locks = "37: FLOCK  ADVISORY  WRITE 21937 fe:2f:277157 0 EOF\n38: POSIX ADVISORY WRITE 99 fe:2f:42 0 EOF\n";
        assertTrue(SaveBusy.locked(locks, 277157));
        assertTrue(SaveBusy.locked(locks, 42));
        assertFalse(SaveBusy.locked(locks, 7157));
        assertFalse(SaveBusy.locked(locks, 21937));
        for (boolean write : List.of(true, false))
            assertTrue(assertThrows(IllegalStateException.class,
                () -> new SaveBusy(false, null, false, true).check(write)).getMessage().startsWith("busy:"));
    }
    @Test public void listingRoundTrip() throws Exception {
        List<Entry> entries = List.of(new Entry(title, true, 3452, 1234567890000L),
            new Entry(title.child("α ' file 🎮.bin"), false, 1L << 34, 1234567890123L));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new Reply(entries, null).send(new DataOutputStream(bytes));
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals("", in.readUTF());
        assertEquals(entries, Reply.receive(in).entries());
    }
    @Test public void commitIsFramedDataAndOnlyAcceptsPrivateStageNames() throws Exception {
        Request request = new Request(Op.COMMIT, title.child("a ' $() ;.bin"), "save-12.tmp");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        request.send(new DataOutputStream(bytes));
        assertEquals(request, Request.receive(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
        assertThrows(SecurityException.class, () -> new Request(Op.COMMIT, title, "../save-1.tmp"));
        assertThrows(SecurityException.class, () -> new Request(Op.COMMIT, profile, "save-1.tmp"));
        assertThrows(SecurityException.class, () -> new Request(Op.RENAME, title, "sub/file"));
    }
}
