/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SaveSession.*;
import static org.junit.Assert.*;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import org.junit.Test;

public class SaveRulesTest {
    @Test public void dualScreenAppsOnlyExposeTheirFolderRecords() throws Exception {
        checkFolderRecord("io.github.kyannon.gbads");
        checkFolderRecord("io.github.iosue_iulianus.retrods");
    }

    private void checkFolderRecord(String pkg) throws Exception {
        SavePath base = SavePath.base(pkg);
        assertEquals("appdata:" + pkg + "/files", base.id());
        read(pkg, "data-folder.cfg");
        assertThrows(SecurityException.class, () -> base.child("prefs.cfg"));
        assertThrows(SecurityException.class, () -> SavePath.parse(SavePath.DATA + "/" + pkg + "/files"));
        SavePath file = base.child("data-folder.cfg");
        byte[] record = "# GBA DS\ndata_dir = /storage/emulated/0/GBA DS\ndata_dir_now = /sdcard/Games\n".getBytes();
        assertArrayEquals(record, SaveSettings.read(new ByteArrayInputStream(record), file));
        assertThrows(IOException.class, () -> SaveSettings.read(new ByteArrayInputStream("other = x".getBytes()), file));
    }

    private static final String HOME = "config/dev_hdd0/home/00000001/";
    private static final String XBOX = "content/E03000001BD332FD/53450812/";
    private static final String WIIU = "mlc01/usr/save/00050000/10184d00/";
    private static final String SWITCH = "nand/user/save/0000000000000000/531A300C16FBE52A313FA3E220BCF1F8/04FFFFFFFFFF0000";
    private static final String DUCK = "com.github.stenzek.duckstation";

    private static SavePath path(String pkg, String rel) {
        SavePath base = SavePath.base(pkg);
        return SavePath.parse(base.id() + (base.legacy() ? "" : "/") + rel);
    }
    private static void read(String pkg, String rel) {
        SavePath file = path(pkg, rel);
        assertTrue(file.permits(false));
        assertFalse(file.writable());
        new Request(Op.READ, file, "save-1.tmp");
        assertThrows(SecurityException.class, () -> new Request(Op.COMMIT, file, "save-1.tmp"));
        assertThrows(SecurityException.class, () -> new Request(Op.DELETE, file, ""));
    }
    private static void deny(String pkg, String... paths) {
        for (String rel : paths) assertThrows(rel, SecurityException.class, () -> path(pkg, rel));
    }
    private static void unit(String pkg, String rel, boolean folder) {
        SavePath unit = path(pkg, rel);
        assertEquals(unit, unit.unit());
        assertTrue(unit.writable());
        assertTrue(unit.permits(folder));
        new Request(folder ? Op.MKDIR : Op.CREATE, unit, "");
        SavePath file = folder ? unit.child("data.bin") : unit;
        assertEquals(unit, file.unit());
        assertTrue(file.permits(false));
        new Request(Op.COMMIT, file, "save-1.tmp");
        new Request(Op.DELETE, unit, "");
        new Request(Op.RENAME, unit, unit.name());
        assertFalse(unit.parent().writable());
        assertThrows(SecurityException.class, () -> new Request(Op.DELETE, unit.parent(), ""));
        for (String part : List.of("..", ".", "a/b", "a\\b", "\0", ".foldcade-staging"))
            assertThrows(part, SecurityException.class, () -> unit.child(part));
        if (folder) for (String part : List.of("shadercache", "gpu_drivers", "Shaders", "cache", "code_cache",
                "lib", "cheats", "patches", "load", "textures", "resources", "shared_prefs", "databases", "logs", "LOGS2")) {
            SavePath nested = unit.child(part).child("data");
            assertTrue(nested.readable());
            assertEquals(unit, nested.unit());
            new Request(Op.READ, nested, "save-1.tmp");
            new Request(Op.COMMIT, nested, "save-1.tmp");
            new Request(Op.DELETE, nested, "");
            assertThrows(part, SecurityException.class, () -> unit.parent().child(part));
        }
        if (!folder && !unit.permits(true)) {
            assertThrows(SecurityException.class, () -> new Request(Op.MKDIR, unit, ""));
            assertThrows(SecurityException.class, () -> unit.child("nested"));
        }
        if (folder && !unit.permits(false))
            assertThrows(SecurityException.class, () -> new Request(Op.CREATE, unit, ""));
    }
    private static void createOnly(String pkg, String rel) {
        SavePath file = path(pkg, rel);
        assertTrue(file.createOnly());
        new Request(Op.CREATE, file, "");
        new Request(Op.COMMIT, file, "save-2.tmp");
        for (Op op : List.of(Op.MKDIR, Op.RENAME, Op.DELETE))
            assertThrows(SecurityException.class, () -> new Request(op, file, "test"));
        assertThrows(SecurityException.class, () -> file.child("data"));
    }

    @Test public void mirroredRootAndManifest() throws Exception {
        String manifest = Files.readString(Path.of("src/main/AndroidManifest.xml"));
        Set<String> packages = new HashSet<>();
        for (SaveRules.Rule r : SaveRules.ALL) for (String pkg : r.packages()) {
            assertTrue(packages.add(pkg));
            assertTrue(manifest.contains("<package android:name=\"" + pkg + "\""));
            SavePath base = SavePath.base(pkg);
            assertEquals(pkg, base.pkg());
            if (!base.legacy()) {
                assertTrue(base.descendantOf(SavePath.parse(SavePath.DATA)));
                assertEquals(SavePath.DATA + "/" + pkg + "/" + r.base(), base.id());
            }
            assertFalse(base.creatableFolder());
            assertFalse(base.writable());
            deny(pkg, "../files", "/save", "cache/a", ".foldcade-staging", "files/../../");
        }
        assertEquals(29, packages.size());
        for (String id : List.of("primary:Android/data/", "primary:Android/dataXYZ", "primary:Android/data/dev.lichii.android",
                "primary:Android/data/aenu.aps3e/files/other", "primary:Android/data/unknown", "appdata:/", "android-data"))
            assertThrows(SecurityException.class, () -> SavePath.parse(id));
    }
    @Test public void ps3() {
        for (String pkg : List.of("aenu.aps3e", "aenu.aps3e.premium")) {
            unit(pkg, HOME + "savedata/BLUS30464-ALIAS_SKATER", true);
            read(pkg, "config/config.yml");
            SavePath config = SavePath.base(pkg).child("config");
            assertTrue(config.permits(true));
            for (String name : List.of("vfs.yml", "default_config.yml")) {
                read(pkg, "config/" + name);
                assertTrue(config.child(name).settings());
            }
            SavePath flash = config.child("dev_flash");
            assertTrue(flash.permits(true));
            SavePath marker = flash.child(".installed");
            assertTrue(marker.permits(false));
            assertFalse(marker.permits(true));
            assertFalse(marker.readable());
            assertThrows(SecurityException.class, () -> new Request(Op.READ, marker, "save-1.tmp"));
            assertThrows(SecurityException.class, () -> new Request(Op.COMMIT, marker, "save-1.tmp"));
            deny(pkg, "config/other.yml", "config/dev_flash/.installed/child");
            read(pkg, HOME + "localusername");
            assertTrue(path(pkg, "logs").marker());
            assertFalse(path(pkg, "logs").readable());
            assertTrue(path(pkg, HOME + "savedata").creatableFolder());
            createOnly(pkg, "firmware/PS3UPDAT.PUP");
            deny(pkg, "logs/latest", "config/dev_hdd0/home/0000000a/savedata/X", HOME + "trophy",
                "config/dev_flash/system", "firmware/other.pup", "roms/game");
        }
    }
    @Test public void xbox() {
        String pkg = "xendroid.compose.fork";
        unit(pkg, XBOX + "00000001/Skate", true);
        unit(pkg, XBOX + "00000001/container", false);
        read(pkg, XBOX + "Headers/data/file");
        read(pkg, "content/E03000001BD332FD/FFFE07D1/00010000/profile");
        for (String file : List.of("default_config.toml", "xenia-canary.config.toml", "config/game.toml")) read(pkg, file);
        deny(pkg, XBOX + "00010000/profile", XBOX + "00000002/content", "content/ABC/53450812/00000001/X",
            ".xenia-canary.config.toml.lock", "config/dir/file");
    }
    @Test public void wiiU() {
        String pkg = "dev.dfd.fractal";
        unit(pkg, WIIU + "user/80000001", true);
        unit(pkg, WIIU + "user/common", true);
        read(pkg, WIIU + "meta/meta.xml");
        read(pkg, "settings.xml");
        deny(pkg, WIIU + "code", "mlc01/usr/save/00050000/10184d0x/user/common", "mlc01/usr/title");
    }
    @Test public void flycast() throws Exception {
        String pkg = "com.flycast.emulator";
        unit(pkg, "data/MK-51000_vmu_save_A1.bin", false);
        unit(pkg, "data/T_1234567M_vmu_save_A1.bin", false);
        read(pkg, "emu.cfg");
        SavePath config = path(pkg, "emu.cfg");
        assertTrue(config.settings());
        String settings = "[config]\nPerGameVmu = yes\nDreamcast.VMUPath = \nUsePhysicalVmuMemory = no\n";
        String input = settings + "[achievements]\nUserName = private\nToken = hidden\n";
        assertEquals(settings, new String(SaveSettings.read(new ByteArrayInputStream(input.getBytes()), config)));
        deny(pkg, "data/vmu_save_A1.bin", "data/vmu_save_B1.bin", "data/_vmu_save_A1.bin",
            "data/MK-51000_vmu_save_A2.bin", "data/MK-51000_vmu_save_A1.BIN", "data/other.bin",
            "MK-51000_vmu_save_A1.bin", "data/sub/MK-51000_vmu_save_A1.bin", "data/dc_flash.bin",
            "data/12345678901_vmu_save_A1.bin", "data/é123456789_vmu_save_A1.bin");
        for (char invalid : " /\\:*?|<>\"".toCharArray())
            deny(pkg, "data/A" + invalid + "B_vmu_save_A1.bin");
        SavePath card = path(pkg, "data/T_1234567M_vmu_save_A1.bin");
        assertThrows(SecurityException.class, () -> new Request(Op.RENAME, card, "vmu_save_A1.bin"));
        assertFalse(card.parent().creatableFolder());
    }
    @Test public void gameCube() {
        String pkg = "org.dolphinemu.dolphinemu";
        for (String region : List.of("USA", "JAP", "EUR")) unit(pkg, "GC/" + region + "/Card A/B.GCI", false);
        read(pkg, "Config/Dolphin.ini");
        read(pkg, "GameSettings/GM8E01r2.ini");
        assertTrue(path(pkg, "GameSettings/GM8E01r2.ini").settings());
        deny(pkg, "GameSettings/other.xml");
        deny(pkg, "GC/USA/Card B/game.gci", "GC/USA/Card A/game.raw", "GC/PAL/Card A/game.gci", "Wii", "Config/game.xml");
    }
    @Test public void cards() {
        for (String pkg : List.of("com.armsx2", "com.armsx2.nightly", "come.nanodata.armsx2")) {
            unit(pkg, "memcards/mcd001.ps2", true);
            unit(pkg, "memcards/mcd002.ps2", false);
            for (String file : List.of("PCSX2-Android.ini", "armsx2-settings.json", "gamesettings/per-game.ini")) read(pkg, file);
            createOnly(pkg, "bios/ps2.bin");
            deny(pkg, "memcards/data.mcd", "gamesettings/a/b", "bios/a/b");
        }
        unit(DUCK, "memcards/Skate_1.mcd", false);
        read(DUCK, "settings.ini");
        read(DUCK, "gamesettings/SLUS.ini");
        createOnly(DUCK, "bios/psx.bin");
        deny(DUCK, "savestates/game", "memcards/game.ps2", "gamesettings/game.bin");
    }
    @Test public void switchTitles() {
        for (String pkg : List.of("dev.lichii.android", "dev.eden.eden_emulator", "dev.legacy.eden_emulator", "dev.igawa6.edenduo")) {
            unit(pkg, SWITCH, true);
            unit(pkg, "nand/user/save/account/531A300C-16FB-E52A-313F-A3E220BCF1F8/04FFFFFFFFFF0000", true);
            read(pkg, "config/config.ini");
            read(pkg, "keys/prod.keys");
            read(pkg, "nand/system/save/8000000000000010/su/avators/profiles.dat");
            read(pkg, SWITCH + ".lock");
            assertFalse(path(pkg, SWITCH + ".restore/data").writable());
            deny(pkg, "keys/title.keys", "nand/system/Contents", "config/other.ini");
        }
    }
    @Test public void handhelds() {
        for (String pkg : List.of("org.ppsspp.ppsspp", "org.ppsspp.ppssppgold", "org.ppsspp.ppssppduo")) {
            unit(pkg, "PSP/SAVEDATA/ULUS12345", true);
            read(pkg, "PSP/SYSTEM/ppsspp.ini");
            deny(pkg, "PSP/PPSSPP_STATE", "PSP/GAME", "PSP/SYSTEM/controls.ini", "memstick_dir.txt");
        }
        for (String pkg : List.of("me.magnum.melonds", "me.magnum.melonds.nightly")) {
            unit(pkg, "saves/Tetris DS (USA).sav", false);
            deny(pkg, "saves/Tetris.state", "roms", "config");
        }
        for (String name : List.of("GbaEmu", "GbcEmu", "NesEmu", "Snes9xPlus", "MdEmu")) {
            String pkg = "com.explusalpha." + name;
            unit(pkg, "EmuEx/game/saves/file.sav", false);
            unit(pkg, "EmuEx/game/saves/data", true);
            deny(pkg, "EmuEx/game/config", "EmuEx/game/states/file", "config");
        }
    }

    @Test public void reservedAncestorsCannotBeBypassedByParsingAWholePath() {
        deny("org.ppsspp.ppsspp", "PSP/SAVEDATA/cache/file");
        deny("com.explusalpha.GbaEmu", "EmuEx/logs/saves/game/data");
        deny(SaveRules.LEGACY, "nand/user/save/cache/file");
        assertTrue(path(SaveRules.LEGACY, SWITCH + "/cache/logs/Shaders").writable());
    }

    @Test public void postPublishVerificationFailureIsDiagnostic() {
        SaveWorker.verifyPublished(() -> { throw new IOException("attribute mismatch"); });
    }

    @Test public void byteLimitsIncludeTheBoundaryAndCountActualBytes() throws Exception {
        for (SaveRules.Rule rule : SaveRules.ALL) {
            boolean large = Set.of("aenu.aps3e", "xendroid.compose.fork", "dev.dfd.fractal").contains(rule.packages().get(0));
            assertEquals(rule.packages().contains("com.retroarch") ? 1L << 20 : large ? 1L << 30 : 64L << 20, rule.maxFile());
        }
        byte[] data = new byte[65537];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SaveWorker.transfer(new ByteArrayInputStream(data), out, data.length);
        assertArrayEquals(data, out.toByteArray());
        assertThrows(IOException.class, () -> SaveWorker.transfer(new ByteArrayInputStream(data), null, 65536));
    }

    @Test public void unsafeUnixEntries() throws Exception {
        Path dir = Files.createTempDirectory("save-test");
        try {
            Path file = Files.createFile(dir.resolve("file"));
            Path sym = Files.createSymbolicLink(dir.resolve("sym"), file);
            Path hard = Files.createLink(dir.resolve("hard"), file);
            Path fifo = dir.resolve("fifo");
            assertEquals(0, new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor());
            for (Path p : List.of(sym, hard, file, fifo)) {
                BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                int links = (int) Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
                assertThrows(SecurityException.class, () ->
                    SaveWorker.requireSafeEntry(attr.isDirectory(), attr.isRegularFile(), links));
            }
        } finally {
            try (var stream = Files.newDirectoryStream(dir)) { for (Path p : stream) Files.delete(p); }
            Files.delete(dir);
        }
    }
}
