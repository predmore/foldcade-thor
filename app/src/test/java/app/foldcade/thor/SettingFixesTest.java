/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SettingFixes.*;
import static app.foldcade.thor.SettingJournal.Action.*;
import static app.foldcade.thor.SettingJournal.decide;
import static org.junit.Assert.*;

import java.io.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.Test;

public class SettingFixesTest {
    private static final String GBC = "com.explusalpha.GbcEmu";
    private static final Pattern DENY = Pattern.compile(
        "driver|librar|libretro|cheat|patch|applygamesettings|cheevos|achievements|shader|dir|path|credential",
        Pattern.CASE_INSENSITIVE);

    @Test public void duoUpdatesRoundTripIncludingImplicitDefault() {
        assertTrue(DUO.launch());
        assertDestination(DUO, "shared_prefs/eden_duo_dual_screen.xml", Format.PREFS_XML, 0, 0);
        for (String xml : List.of("<map />", "<map><int name='mode' value='2' /></map>",
                "<map><long name='duo_update_last_check' value='1797440501610' /></map>",
                "<map><boolean name='duo_update_checks' value='true' /></map>")) {
            byte[] original = xml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Config before = DUO.parse(original);
            assertTrue(DUO.validInverse(before.value()));
            Config after = DUO.parse(before.edit(DUO.target()));
            assertTrue(DUO.right(after));
            assertArrayEquals(original, after.edit(before.value()));
        }
    }

    @Test public void aclIsClosedOverBothPackagesAndKeys() {
        assertEquals(List.of(EX, MELON, ARMS, DUCK, DOLPHIN, RETRO, FRACTAL, FLYCAST, ANALYTICS, EDEN, DUO, HOKKAIDO, PSP, DRIVER), ALL);
        assertDestination(FRACTAL, "files/datastore/appSettings.json", Format.JSON, 0, 0);
        assertDestination(FLYCAST, "files/emu.cfg", Format.INI, 0, 0);
        assertEquals(new java.io.File("/data/data/dev.dfd.fractal/files/datastore/appSettings.json"),
            FRACTAL.path("dev.dfd.fractal"));
        assertEquals(new java.io.File(SavePath.LOWER + "/com.flycast.emulator/files/emu.cfg"),
            FLYCAST.path("com.flycast.emulator"));
        for (int bad : new int[]{0, 7}) assertFalse(FRACTAL.validInverse(bad));
        for (int bad : new int[]{0, 8}) assertFalse(FLYCAST.validInverse(bad));
        assertEquals(List.of("dev.dfd.fractal"), FRACTAL.packages());
        assertEquals(List.of("com.flycast.emulator"), FLYCAST.packages());
        assertEquals(List.of("emulationSettings.isPadVisible", "emulationSettings.isPadOnSecondScreen"), FRACTAL.keys());
        assertEquals(List.of("config.PerGameVmu", "config.UsePhysicalVmuMemory", "config.Dreamcast.AutoLoadState"),
            FLYCAST.keys());
        assertDestination(EX, "files/config", Format.EX_CONFIG, 98, 1);
        assertDestination(MELON, "shared_prefs/<pkg>_preferences.xml", Format.PREFS_XML, 0, 0);
        assertDestination(ARMS, "shared_prefs/ARMSX2.xml", Format.PREFS_XML, 0, 0);
        assertDestination(DUCK, "files/settings.ini", Format.INI, 0, 0);
        assertDestination(DOLPHIN, "files/Config/Dolphin.ini", Format.INI, 0, 0);
        assertDestination(RETRO, "files/retroarch.cfg", Format.CFG, 0, 0);
        assertEquals(Set.of(GBC, "com.explusalpha.GbaEmu", "com.explusalpha.NesEmu",
            "com.explusalpha.MdEmu", "com.explusalpha.Snes9xPlus"), Set.copyOf(EX.packages()));
        assertEquals(Set.of("com.armsx2", "com.armsx2.nightly"), Set.copyOf(ARMS.packages()));
        assertNull(find(ARMS.id(), "come.nanodata.armsx2"));
        Set<String> keys = new HashSet<>();
        for (Fix fix : ALL) {
            // The driver keys hold a path, but only empty or the plugin's own pinned file (LaunchIniTest).
            if (fix == DRIVER) continue;
            for (String key : fix.keys()) {
                // These two literal booleans contain "dir". Neither accepts a path.
                if (!key.equals("use_rom_dir") && !key.equals("savefiles_in_content_dir"))
                    assertFalse(key, DENY.matcher(key).find());
                assertFalse(key, SaveSettings.SECRET.matcher(key).find());
                if (fix != HOKKAIDO) assertTrue(keys.add(key));
            }
            for (String pkg : fix.packages()) assertSame(fix, find(fix.id(), pkg));
        }
        assertEquals(Set.of("duo_update_checks", "CFGKEY_AUTOSAVE_LAUNCH_MODE", "use_rom_dir", "memcard.perGame",
            "MemoryCards.Card1Type", "Core.SlotA", "sort_savefiles_enable",
            "sort_savefiles_by_content_enable", "savefiles_in_content_dir",
            "emulationSettings.isPadVisible", "emulationSettings.isPadOnSecondScreen",
            "config.PerGameVmu", "config.UsePhysicalVmuMemory", "config.Dreamcast.AutoLoadState",
            "Analytics.PermissionAsked", "Analytics.Enabled", "Android.enable_update_checks",
            "Android.enable_update_checks\\default", "General.CheckForNewVersion"), keys);
        assertNull(find(EX.id(), "com.armsx2"));
        assertNull(find(EX.id(), GBC + "/../"));
        assertNull(find("ex.saveAppFolder", GBC));
        assertNull(find(EX.id(), null));
    }

    private static void assertDestination(Fix fix, String file, Format format, int record, int target) {
        assertEquals(file, fix.file());
        assertEquals(format, fix.format());
        assertEquals(record, fix.recordId());
        assertEquals(target, fix.target());
    }

    private static byte[] bytes(int... values) {
        byte[] data = new byte[values.length];
        for (int i = 0; i < values.length; ++i) data[i] = (byte) values[i];
        return data;
    }

    @Test public void appendAndRemovePreserveAllOpaqueRecords() {
        byte[] before = bytes(2, 4,0,112,0,0,255, 3,0,113,0,2, 5,0,57,0,98,0,1);
        byte[] after = bytes(2, 4,0,112,0,0,255, 3,0,113,0,2, 5,0,57,0,98,0,1, 3,0,98,0,1);
        assertEquals(ExConfig.ABSENT, EX.parse(before).value());
        assertArrayEquals(after, EX.parse(before).edit(EX.target()));
        assertArrayEquals(after, EX.parse(after).edit(EX.target()));
        assertArrayEquals(before, EX.parse(after).edit(ExConfig.ABSENT));
        // EX can reorder the records, and the gamer may change other options after setup.
        byte[] changed = bytes(2, 3,0,98,0,1, 3,0,113,0,3);
        assertArrayEquals(bytes(2, 3,0,113,0,3), EX.parse(changed).edit(ExConfig.ABSENT));
    }

    @Test public void thorGbcReordersLaunchModeAndDropsRecord116OnPause() {
        // Record IDs and sizes observed on 1.5.85. Opaque payloads (including paths) are scrubbed.
        byte[] original = new byte[475];
        original[0] = 2;
        int pos = 1;
        for (int[] entry : new int[][] {{189,116}, {116,112}, {46,113}, {115,57}}) {
            original[pos] = (byte) entry[0];
            original[pos + 2] = (byte) entry[1];
            pos += entry[0] + 2;
        }
        assertEquals(original.length, pos);
        byte[] applied = EX.parse(original).edit(EX.target());
        assertEquals(480, applied.length);
        assertArrayEquals(original, EX.parse(applied).edit(ExConfig.ABSENT));

        byte[] paused = new byte[289];
        paused[0] = 2;
        System.arraycopy(original, 192, paused, 1, 166);
        System.arraycopy(applied, 475, paused, 167, 5);
        System.arraycopy(original, 358, paused, 172, 117);
        byte[] restored = EX.parse(paused).edit(ExConfig.ABSENT);
        assertEquals(284, restored.length);
        assertArrayEquals(Arrays.copyOfRange(original, 192, 475), Arrays.copyOfRange(restored, 1, 284));
    }

    @Test public void replaceOnlyOneByteIncludingWhenTheOriginalWasExplicitLoad() {
        for (int value = 0; value <= 3; value++) {
            byte[] before = bytes(2, 3,0,98,0,value, 3,0,57,0,234);
            byte[] after = EX.parse(before).edit(EX.target());
            assertArrayEquals(bytes(2, 3,0,98,0,1, 3,0,57,0,234), after);
            assertArrayEquals(before, EX.parse(after).edit(value));
        }
    }

    @Test public void rejectsUnknownVersionPartialRecordsWrongTypeAndAmbiguity() {
        for (byte[] data : List.of(bytes(), bytes(1), bytes(3), bytes(2,3), bytes(2,0,0,0,0),
            bytes(2,1,0,0,0), bytes(2,3,0,98,0), bytes(2,2,0,98,0), bytes(2,4,0,98,0,0,0),
            bytes(2,3,0,98,0,4), bytes(2,3,0,98,0,255), bytes(2,3,0,98,0,1,3,0,98,0,1),
            bytes(2,3,0,98,0,1,0), bytes(2,255,255,0,0))) assertNull(EX.parse(data));
        assertThrows(IllegalArgumentException.class, () -> EX.parse(bytes(2)).edit(4));
    }

    @Test public void applyOnceThenRespectLaterChangesAndRestoreOnlyOurValue() {
        String apply = "settings.apply", restore = "settings.restore";
        assertEquals(KEEP, decide(apply, "none", "right", false));
        assertEquals(APPLY, decide(apply, "none", "wrong", false));
        assertEquals(APPLY, decide(apply, "failed", "wrong", false));
        for (String phase : List.of("kept", "applied", "restored")) {
            assertEquals(NONE, decide(apply, phase, "wrong", false));
            assertEquals(APPLY, decide(apply, phase, "wrong", true));
            assertEquals(NONE, decide(apply, phase, "right", true));
            assertEquals(NONE, decide("settings.status", phase, "wrong", false));
            for (String state : List.of("missing", "unknown", "shadowed")) {
                assertEquals(NONE, decide(apply, phase, state, true));
                assertEquals(NONE, decide(restore, phase, state, false));
            }
        }
        assertEquals(RESTORE, decide(restore, "applied", "right", false));
        assertEquals(ACKNOWLEDGE, decide(restore, "applied", "wrong", false));
        assertEquals(NONE, decide(restore, "restored", "right", false));
        assertEquals(NONE, decide(restore, "kept", "right", false));
    }

    @Test public void lostReplyNeverTriggersASecondAutomaticEdit() {
        for (String current : List.of("old", "new", "user-changed", "")) {
            String phase = SettingJournal.recover("prepared", false, "new", current);
            assertEquals("applied", phase);
            assertEquals(NONE, decide("settings.apply", phase, "wrong", false));
        }
        assertEquals("restored", SettingJournal.recover("prepared", true, "old", "old"));
        assertEquals("applied", SettingJournal.recover("prepared", true, "old", "new"));
        assertEquals("failed", SettingJournal.recover("failed", false, "old", "new"));
    }

    @Test public void cachedProcessesNeedAnAffirmativeActivityCheckBeforeStop() throws Exception {
        String home = "ACTIVITY MANAGER ACTIVITIES\nActivityRecord{1 u0 app.foldcade/.PrimaryHomeActivity t2}";
        String ps = "UID NAME\n0 init\n10136 " + GBC + ":cache";
        assertTrue(AppAccess.running(ps, GBC, 10136));
        requireIdle(home, GBC);
        for (String dump : List.of("", "ACTIVITY MANAGER ACTIVITIES", home + "\nDUMP TIMEOUT",
                home + "\n  * Hist #0: ActivityRecord{3 u0 " + GBC + "/.MainActivity t5} state=STOPPED",
                home + "\n  topResumedActivity=ActivityRecord{4 u0 " + GBC + "/.Menu t3}"))
            assertThrows(IllegalStateException.class, () -> requireIdle(dump, GBC));
        assertFalse(AppAccess.running("UID NAME\n0 init", GBC, 10136));
    }

    @Test public void workerPipeRequiresExactBaseUidAndBoundedInverse() throws Exception {
        String hash = hash(bytes(2));
        Operation op = new Operation(EX, GBC, 10136, -1, hash, false);
        SavePath base = SavePath.parse(SavePath.DATA);
        assertEquals(op, Operation.decode(new SaveSession.Request(SaveSession.Op.FIX_WRITE, base, op.encode())));
        for (String arg : List.of("bad", "ex.launchNoState:0:1:" + hash, "ex.launchNoState:10136:4:" + hash,
                "ex.launchNoState:10136:1:idle", "ex.launchNoState:10136:1:"))
            assertThrows(SecurityException.class, () ->
                Operation.decode(new SaveSession.Request(SaveSession.Op.FIX_WRITE, base, arg + ":" + GBC + ":false")));
        assertThrows(SecurityException.class, () -> Operation.decode(
            new SaveSession.Request(SaveSession.Op.FIX_WRITE, SavePath.base("com.armsx2"), op.encode())));
        byte[] data = new byte[LIMIT];
        ByteArrayOutputStream pipe = new ByteArrayOutputStream();
        new SaveSession.Reply(List.of(), null, new Snapshot("wrong", data, hash, hash))
            .send(new DataOutputStream(pipe));
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(pipe.toByteArray()));
        assertEquals("", in.readUTF());
        assertArrayEquals(data, SaveSession.Reply.receive(in).snapshot().bytes());
        assertEquals(-1, in.read());
    }
}
