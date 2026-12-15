/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static org.junit.Assert.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.Test;

public class SaveWireTest {
    private static final String PKG = "com.github.stenzek.duckstation";
    private static final SavePath BASE = SavePath.base(PKG);
    private static final SavePath CARD = BASE.child("memcards").child("A.mcd");

    @Test public void oldHokkaidoGrantAndStatusHaveExactlyTheOldShape() {
        SaveWire.Link link = SaveWire.link("hokkaido", null);
        assertEquals(List.of("hokkaido"), link.trees());
        assertFalse(link.clip());
        assertEquals(0xc3, SaveWire.FLAGS);
        SaveBusy idle = new SaveBusy(false, null, false, false);
        assertEquals(Map.of("ok", true, "root", "granted", "installed", true, "running", false, "journal", false),
            SaveWire.status(true, "granted", true, idle, false));
        SaveBusy active = new SaveBusy(true, "04FFFFFFFFFF0000", true, false);
        assertEquals(Map.of("ok", true, "root", "granted", "installed", true, "running", true, "journal", false,
            "runningTitle", active.title(), "titleBusy", true), SaveWire.status(true, "granted", true, active, true));
    }
    @Test public void legacyAvailabilityAndTransfersAreIndependentOfBaseDiscovery() {
        SaveWire.Link link = SaveWire.link("hokkaido", null);
        for (boolean installed : List.of(true, false)) {
            SaveSession.Available empty = new SaveSession.Available(List.of(), installed);
            assertArrayEquals(installed ? new String[]{"hokkaido"} : new String[0], empty.roots());
            assertEquals(installed, link.available(installed, () -> { throw new AssertionError("BASES"); }));
            assertFalse(SaveWire.link(null, new String[]{"hokkaido", "android-data"}).available(installed, () -> empty));
        }
        assertEquals(Long.MAX_VALUE, SavePath.base(SaveRules.LEGACY).maxFile());
        assertEquals(64L << 20, SavePath.base("dev.eden.eden_emulator").maxFile());
    }

    @Test public void gameActivityRecordsUseShortAndCrossPackageNames() {
        for (String component : List.of(PKG + "/.EmulationActivity",
                "me.magnum.melonds/.ui.emulator.EmulatorActivity",
                "me.magnum.melonds.nightly/me.magnum.melonds.ui.emulator.EmulatorActivity",
                "aenu.aps3e/.EmulatorActivity", "aenu.aps3e.premium/aenu.aps3e.EmulatorActivity",
                "org.dolphinemu.dolphinemu/.activities.EmulationActivity",
                "dev.dfd.fractal/.emulation.EmulationActivity", "xendroid.compose.fork/xendroid.compose.EmulatorHostActivity",
                "dev.eden.eden_emulator/org.yuzu.yuzu_emu.activities.EmulationActivity")) {
            String[] parts = component.split("/");
            String cls = parts[1].startsWith(".") ? parts[0] + parts[1] : parts[1];
            assertEquals(List.of(cls), SavePath.rule(parts[0]).activities());
            assertTrue(SaveBusy.activityOpen("ActivityRecord{1 u0 " + component + " t3}", component));
            assertFalse(SaveBusy.activityOpen("ActivityRecord{1 u0 " + parts[0] + "/.MainActivity t3}", component));
        }
    }

    @Test public void treeOrderAndAvailablePackages() {
        SaveWire.Link link = SaveWire.link(null, new String[]{"android-data", "hokkaido"});
        assertEquals(List.of("primary:Android/data", "hokkaido"), link.trees());
        assertTrue(link.clip());
        assertThrows(SecurityException.class, () -> SaveWire.link(null, new String[]{"android-data", "unknown"}));
        assertThrows(SecurityException.class, () -> SaveWire.link(null, null));
        SaveSession.Available available = new SaveSession.Available(List.of(BASE,
            SavePath.base("aenu.aps3e"), SavePath.base("dev.lichii.android")), true);
        assertArrayEquals(new String[]{"hokkaido", "android-data"}, available.roots());
        assertArrayEquals(new String[]{PKG, "aenu.aps3e", "dev.lichii.android"}, available.packages());
    }
    @Test public void statusRequiresAUnitOfTheSamePackage() {
        assertEquals(CARD, SaveWire.scope(BASE, CARD.id(), null));
        assertEquals(BASE, SaveWire.scope(BASE, null, null));
        for (String id : List.of(BASE.id(), CARD.parent().id(), BASE.child("settings.ini").id(),
                SavePath.base("com.armsx2").child("memcards").child("B.ps2").id()))
            assertThrows(IllegalArgumentException.class, () -> SaveWire.scope(BASE, id, null));
        assertThrows(IllegalArgumentException.class, () -> SaveWire.scope(BASE, null, "0000000000000000"));
        assertThrows(SecurityException.class, () -> SaveWire.scope(BASE, CARD.id() + "/..", null));
    }
    @Test public void menuDoesNotBlockAndSignalsSurviveWorkerTransport() throws Exception {
        String dump = "ActivityRecord{1 u0 " + PKG + "/.MainActivity t3}";
        assertTrue(SaveBusy.anyActivity(dump, PKG));
        assertFalse(SaveBusy.anyActivity(dump, PKG + ".other"));
        SaveBusy menu = new SaveBusy(false, null, false, false, false, false, true);
        menu.check(true);
        for (boolean game : List.of(true, false)) {
            SaveBusy busy = new SaveBusy(true, null, false, false, game, !game, true);
            assertThrows(IllegalStateException.class, () -> busy.check(true));
            busy.check(false);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            new SaveSession.Reply(List.of(), busy).send(new DataOutputStream(bytes));
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
            assertEquals("", in.readUTF());
            assertEquals(busy, SaveSession.Reply.receive(in).busy());
            Map<String, Object> reply = SaveWire.status(false, "granted", true, busy, false);
            assertEquals(game, reply.get("game"));
            assertEquals(!game, reply.get("open"));
            assertEquals(true, reply.get("activity"));
        }
    }
    @Test public void flycastMenuAllowsRestoreUntilTheVmuOpens() {
        SavePath base = SavePath.base("com.flycast.emulator");
        SavePath card = base.child("data").child("MK-51000_vmu_save_A1.bin");
        String dump = "ActivityRecord{1 u0 com.flycast.emulator/.NativeGLActivity t3}";
        assertTrue(base.rule().activities().isEmpty());
        boolean active = SaveBusy.anyActivity(dump, base.pkg());
        assertTrue(active);
        SaveBusy idle = new SaveBusy(false, null, false, false);
        idle.withSignals(false, false, active).check(true);
        String fd = "/storage/emulated/0/Android/data/com.flycast.emulator/files/data/" + card.name();
        assertTrue(SaveBusy.matchesFd(fd, base));
        assertFalse(SaveBusy.matchesFd(fd, card.parent().child("OTHER_vmu_save_A1.bin")));
        assertFalse(SaveBusy.matchesFd(card.parent().absolute() + "/vmu_save_A1.bin", base));
        SaveBusy recheck = idle.withSignals(false, SaveBusy.matchesFd(fd, card), active);
        assertTrue(recheck.open());
        assertTrue(recheck.running());
        assertThrows(IllegalStateException.class, () -> recheck.check(true));
        recheck.check(false);
    }
    @Test public void openDescriptorMatchesOnlyTheRequestedUnit() {
        for (String mount : List.of("/storage/emulated/0/Android/data", "/data/media/0/Android/data",
                "/mnt/user/0/emulated/0/Android/data", "/mnt/pass_through/0/emulated/0/Android/data",
                "/data/data", "/data/user/0")) {
            String files = mount + "/" + PKG + "/files/";
            assertTrue(SaveBusy.matchesFd(files + "memcards/A.mcd", CARD));
            assertTrue(SaveBusy.matchesFd(files + "memcards/B.mcd", BASE));
            assertFalse(SaveBusy.matchesFd(files + "memcards/B.mcd", CARD));
            assertFalse(SaveBusy.matchesFd(files + "memcards/A.mcd2", CARD));
            assertFalse(SaveBusy.matchesFd(files + "logs/latest", BASE));
        }
        SavePath ps3 = SavePath.parse("primary:Android/data/aenu.aps3e/files/aps3e/config/dev_hdd0/home/00000001/savedata/A");
        assertTrue(SaveBusy.matchesFd(ps3.absolute() + "/data", ps3.child("other")));
        assertFalse(SaveBusy.matchesFd(ps3.absolute() + "B/data", ps3));
    }
    @Test public void yamlKeepsRemapsIntactOrRefusesTheWholeRead() throws Exception {
        byte[] remap = "/dev_hdd0/: /storage/custom".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(remap, SaveSettings.read(new ByteArrayInputStream(remap), "config/vfs.yml"));
        byte[] sensitive = "/dev_hdd0/: /storage/secret".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> SaveSettings.read(new ByteArrayInputStream(sensitive), "config/vfs.yml"));
        byte[] large = new byte[1024 * 1024 + 1];
        Arrays.fill(large, (byte) 'a');
        assertThrows(IOException.class, () -> SaveSettings.read(new ByteArrayInputStream(large), "config/default_config.yml"));
    }

    @Test public void settingsAndModes() throws Exception {
        String ini = "[MemoryCards]\nDirectory = memcards\n[Achievements]\nName=private\n[Other]\nAPI_KEY=secret\nCard=1\n";
        assertEquals("[MemoryCards]\nDirectory = memcards\n[Other]\nCard=1\n",
            new String(SaveSettings.filter(ini.getBytes(StandardCharsets.UTF_8), false), StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> SaveSettings.filter("{\"token\":\"hidden\"}".getBytes(StandardCharsets.UTF_8), true));
        assertEquals(0660, SaveAttributes.mode(02770, false));
        assertEquals(02770, SaveAttributes.mode(02770, true));
        assertEquals(0640, SaveAttributes.mode(02750, false));
        assertEquals(02750, SaveAttributes.mode(02750, true));
        assertEquals(0700, SaveAttributes.mode(0700, true));
    }
}
