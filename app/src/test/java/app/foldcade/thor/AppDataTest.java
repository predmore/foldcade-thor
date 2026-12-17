/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SaveSession.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

import java.io.*;
import java.util.List;
import java.nio.file.Files;
import org.junit.Test;

public class AppDataTest {
    private static final String MELON = "me.magnum.melonds";
    private static final SavePath PREFS = SavePath.parse("appdata:" + MELON + "/shared_prefs/" + MELON + "_preferences.xml");

    @Test public void onlyAnIdlePlayerCanBeStoppedForSaveSync() {
        SaveBusy idle = new SaveBusy(false, null, false, false);
        assertTrue(DeviceController.canStopIdle(idle));
        assertFalse(DeviceController.canStopIdle(null));
        for (String activity : List.of("LibraryActivity", "LinkActivity", "SaveEditorActivity")) {
            String dump = "ActivityRecord{123 u0 com.pokedaisy.app/." + activity + " t42}";
            assertFalse(DeviceController.canStopIdle(idle.withSignals(false, false,
                SaveBusy.anyActivity(dump, "com.pokedaisy.app"))));
        }
        assertFalse(DeviceController.canStopIdle(idle.withSignals(true, false, true)));
        assertFalse(DeviceController.canStopIdle(idle.withSignals(false, true, false)));
        assertEquals("am kill --user 0 com.pokedaisy.app", Commands.killCached(0, "com.pokedaisy.app").toString());
    }

    @Test public void pokeDaisyWithoutAFilesFolderHasNoInternalMarker() throws Exception {
        java.util.concurrent.Callable<Boolean> noFiles = () -> { throw new FileNotFoundException("files"); };
        assertFalse(SaveWorker.pokeLocationUnconfirmed(noFiles, () -> false));
        assertTrue(SaveWorker.pokeLocationUnconfirmed(noFiles, () -> true));
        assertTrue(SaveWorker.pokeLocationUnconfirmed(() -> true, () -> false));
        assertFalse(SaveWorker.pokeLocationUnconfirmed(() -> false, () -> false));
        assertThrows(IOException.class, () -> SaveWorker.pokeLocationUnconfirmed(
            () -> { throw new IOException("unreadable"); }, () -> false));
        assertThrows(SecurityException.class, () -> SaveWorker.pokeLocationUnconfirmed(
            () -> false, () -> { throw new SecurityException("Unsupported save entry"); }));
    }

    @Test public void pokeDaisyFinishingThreadsKeepTheProcessAlive() throws Exception {
        var process = Files.createTempDirectory("poke-process");
        var task = process.resolve("task");
        var main = task.resolve("100");
        var worker = task.resolve("101");
        try {
            // The process exited between the uid check and the thread list.
            assertFalse(SaveSignals.pokeCoreActive(process.toFile()));
            Files.createDirectories(task);
            assertTrue(task.toFile().setReadable(false));
            try {
                assertThrows(IOException.class, () -> SaveSignals.pokeCoreActive(process.toFile()));
            } finally { task.toFile().setReadable(true); }
            Files.createDirectories(main);
            Files.createDirectory(worker);
            Files.writeString(main.resolve("comm"), "m.pokedaisy.app\n");
            assertFalse(SaveSignals.pokeCoreActive(process.toFile())); // second thread exited
            for (String name : List.of("pokedaisy-emu", "pokedaisy-link", "pokedaisy-link-", "pokedaisy-link-close")) {
                Files.writeString(worker.resolve("comm"), name + "\n");
                assertTrue(SaveSignals.pokeCoreActive(process.toFile()));
            }
            Files.writeString(worker.resolve("comm"), "RenderThread\n");
            assertFalse(SaveSignals.pokeCoreActive(process.toFile()));
        } finally {
            for (var path : List.of(worker.resolve("comm"), main.resolve("comm"), worker, main, task, process))
                Files.deleteIfExists(path);
        }
    }

    @Test public void pokeDaisySharesOnlyBatteryFilesAndFolderChoices() throws Exception {
        String pkg = "com.pokedaisy.app";
        SavePath saves = SavePath.base(pkg).child("saves");
        for (String name : List.of("Game.sav", "Game.srm")) {
            SavePath battery = saves.child(name);
            assertTrue(battery.writable());
            assertTrue(battery.permits(false));
            assertFalse(battery.permits(true));
        }
        assertThrows(SecurityException.class, () -> saves.child("Game.state"));
        assertThrows(SecurityException.class, () -> SavePath.base(pkg).child("states"));
        String xml = "<map><string name='account'>private</string><string name='romsavedir_A&amp;B.gba'>/sdcard/Games</string></map>";
        assertEquals("<map><string name=\"romsavedir_A&amp;B.gba\">/sdcard/Games</string></map>",
            new String(SaveSettings.read(new ByteArrayInputStream(xml.getBytes(UTF_8)),
                SavePath.privateBase(pkg).child("pokedaisy.xml")), UTF_8));
    }

    @Test public void pokeDaisyKeepsTheFolderOrderAndRejectsAmbiguousSettings() throws Exception {
        SavePath prefs = SavePath.privateBase("com.pokedaisy.app").child("pokedaisy.xml");
        String one = "<string name='saves_dir_override'>/storage/emulated/0/Saves</string>";
        String extra = "<string name='extra_save_dirs'>/games/a&#10;/games/b</string>";
        String cloud = "<boolean name='cloud_sync_saves' value='false'/>";
        String xml = "<map>" + one + extra + cloud + "</map>";
        assertEquals(xml.replace("'", "\""), new String(SaveSettings.read(new ByteArrayInputStream(xml.getBytes(UTF_8)), prefs), UTF_8));
        for (String invalid : List.of(cloud + cloud, cloud.replace("false", "yes"), one + one, one.replace("/storage", "relative"), one.replace("/0/", "/../"))) {
            byte[] bytes = ("<map>" + invalid + "</map>").getBytes(UTF_8);
            assertThrows(IOException.class, () -> SaveSettings.read(new ByteArrayInputStream(bytes), prefs));
        }
    }

    @Test public void onlyTheExactPrivateFileIsReadable() {
        for (SaveRules.Rule rule : SaveRules.PRIVATE) for (String pkg : rule.packages()) {
            if (rule == SaveRules.M64) continue; // Mixed private access is covered below.
            String rel = switch (pkg) {
                case "com.armsx2", "com.armsx2.nightly", "come.nanodata.armsx2" -> "shared_prefs/ARMSX2.xml";
                case "com.pokedaisy.app" -> "shared_prefs/pokedaisy.xml";
                case "io.github.kyannon.gbads", "io.github.iosue_iulianus.retrods" -> "files/data-folder.cfg";
                case "org.ppsspp.ppsspp", "org.ppsspp.ppssppgold", "org.ppsspp.ppssppduo" -> "files/memstick_dir.txt";
                case "me.magnum.melonds", "me.magnum.melonds.nightly", "org.azahar_emu.azahar",
                     "io.github.lime3ds.android" -> "shared_prefs/" + pkg + "_preferences.xml";
                default -> "files/config";
            };
            String prefix = "appdata:" + pkg + "/";
            SavePath file = SavePath.parse(prefix + rel);
            assertEquals(prefix + rel, file.id());
            assertEquals("/data/data/" + pkg + "/" + rel, file.absolute());
            assertEquals(SavePath.privateBase(pkg), file.parent());
            assertTrue(file.settings());
            assertFalse(file.permits(true));
            new Request(Op.LIST, file.parent(), "");
            assertThrows(SecurityException.class, () -> new Request(Op.LIST, file, ""));
            assertThrows(SecurityException.class, () -> file.parent().child("other"));
            assertThrows(SecurityException.class, () -> file.child("child"));
            new Request(Op.READ, file, "save-1.tmp");
            for (SavePath path : List.of(file, file.parent(), file.parent().parent(), SavePath.parse("appdata:"))) {
                assertFalse(path.acceptsFolders());
                assertFalse(path.writable());
                assertFalse(path.createOnly());
                assertFalse(path.creatableFolder());
                for (Op op : List.of(Op.CREATE, Op.MKDIR, Op.CHECK, Op.COMMIT, Op.RENAME, Op.DELETE, Op.FIX_WRITE))
                    assertThrows(SecurityException.class, () -> new Request(op, path, "save-1.tmp"));
                if (!path.equals(file)) assertThrows(SecurityException.class, () -> new Request(Op.READ, path, "save-1.tmp"));
            }
            for (String other : List.of("databases/db", "shared_prefs/other.xml", "code_cache/a", "lib/a",
                    "files/saves/a.sav", "files/bios/a", "files/memcards/Card.ps2", "files/other", rel + ".bak",
                    rel + "/child", rel + "/../other", "files/config", "shared_prefs/ARMSX2.xml", "files/memstick_dir.txt"))
                if (!other.equals(rel)) assertThrows(prefix + other, SecurityException.class, () -> SavePath.parse(prefix + other));
            assertThrows(SecurityException.class, () -> SavePath.parse(SavePath.DATA + "/" + pkg + "/" + rel));
        }
    }

    @Test public void mupenOnlyAllowsGameDataFilesAndTheirExactParents() {
        String hash = "0123456789abcdef0123456789ABCDEF";
        for (String pkg : SaveRules.M64.packages()) {
            String prefix = "appdata:" + pkg + "/";
            SavePath base = SavePath.base(pkg);
            assertEquals(prefix + "files", base.id());
            assertFalse(base.creatableFolder());
            assertTrue(base.acceptsFolders());
            new Request(Op.STATUS, base, "");
            SavePath data = base.child("GameData");
            for (String game : List.of(hash, "FOLDCADE TEST (U) " + hash, "FOLDCADE TEST E " + hash)) {
                SavePath folder = data.child(game);
                for (SavePath dir : List.of(data, folder, folder.child("SramData"))) {
                    assertEquals(dir, SavePath.parse(dir.id()));
                    new Request(Op.LIST, dir, "");
                    new Request(Op.STAT, dir, "");
                    new Request(Op.MKDIR, dir, "");
                    assertTrue(dir.acceptsFolders());
                    assertFalse(dir.writable());
                    assertFalse(dir.readable());
                    assertThrows(SecurityException.class, () -> new Request(Op.DELETE, dir, ""));
                    if (dir.equals(folder)) {
                        assertThrows(SecurityException.class, () -> dir.child("Game.eep"));
                        continue;
                    }
                    for (String ext : List.of("eep", "sra", "fla", "mpk")) {
                        SavePath save = dir.child("Game (USA)." + ext);
                        assertEquals(save, SavePath.parse(save.id()));
                        new Request(Op.STAT, save, "");
                        assertThrows(SecurityException.class, () -> new Request(Op.LIST, save, ""));
                        assertEquals(save, save.unit());
                        assertEquals(save, SaveWire.scope(base, save.id(), null));
                        assertFalse(save.settings());
                        assertFalse(save.permits(true));
                        for (Op op : List.of(Op.CREATE, Op.READ, Op.CHECK, Op.COMMIT, Op.DELETE))
                            new Request(op, save, "save-1.tmp");
                        new Request(Op.RENAME, save, "other.eep");
                        assertThrows(SecurityException.class, () -> new Request(Op.RENAME, save, "other.ini"));
                        assertThrows(SecurityException.class, () -> new Request(Op.FIX_WRITE, save, ""));
                        assertThrows(SecurityException.class, () -> save.child("another.eep"));
                        assertTrue(SaveBusy.matchesFd(save.absolute(), base));
                        assertTrue(SaveBusy.matchesFd(save.absolute().replace("/data/data/", "/data/user/0/"), save));
                        assertFalse(SaveBusy.matchesFd(dir.child("other.eep").absolute(), save));
                    }
                }
            }
            // SaveWorker.list constructs each child before stat and skips rejected names.
            assertThrows(SecurityException.class, () -> base.child("config"));
            assertThrows(SecurityException.class, () -> data.child("game.sav"));
            assertThrows(SecurityException.class, () -> data.child("other"));
            assertThrows(SecurityException.class, () -> data.child(hash).child("SlotSaves"));
            assertThrows(SecurityException.class, () -> data.child(hash).child("SramData").child("game.ini"));
            String legacy = "GAME: TEST? (U) " + hash;
            if (pkg.equals("org.mupen64plusae.v3.alpha"))
                assertTrue(data.child(legacy).child("SramData").child("Game.eep").writable());
            else assertThrows(SecurityException.class, () -> data.child(legacy));
            assertThrows(SecurityException.class, () -> data.child("bad/" + legacy));
            assertThrows(SecurityException.class, () -> data.child("bad\\" + legacy));
            for (String rel : List.of("databases", "lib", "code_cache", "shared_prefs/other.xml",
                    "shared_prefs/" + pkg + "_preferences.xml.bak", "files/config", "files/private.eep",
                    "files/GameData/.eep", "files/GameData/game.sav", "files/GameData/Game.eep.bak",
                    "files/GameData/game.eep/child", "files/GameData/" + hash + "/SramData/game.mpk/child",
                    "files/GameData/other", "files/GameData/other/game.eep", "files/GameData/SramData/game.eep",
                    "files/GameData/" + hash + "/SlotSaves/a.eep", "files/GameData/" + hash + "/SramData/a.ini",
                    "files/GameData/" + hash + "/SramData/extra/game.sra", "files/GameData/../a.eep"))
                assertThrows(rel, SecurityException.class, () -> SavePath.parse(prefix + rel));
            assertThrows(SecurityException.class, () -> SavePath.parse(SavePath.DATA + "/" + pkg + "/files/GameData"));
        }
    }

    @Test public void mupenUsesCountryCodeDisplayNamesForGameFolders() {
        String hash = "0123456789abcdef0123456789ABCDEF";
        for (String pkg : SaveRules.M64.packages()) {
            String prefix = "appdata:" + pkg + "/files/GameData/PAPER MARIO ";
            String suffix = " " + hash + "/SramData/game.eep";
            for (String symbol : List.of("Unknown", "Demo", "Beta", "JU", "G", "U", "F", "I", "J",
                    "K", "JK", "S", "A", "E")) {
                SavePath save = SavePath.parse(prefix + "(" + symbol + ")" + suffix);
                assertTrue(save.readable());
                assertTrue(save.writable());
            }
            // Both upstream enums render EUROPE_2 (0x58, ASCII X) as (E).
            assertThrows(SecurityException.class, () -> SavePath.parse(prefix + "(X) " + hash));
        }
    }

    @Test public void mupenGameActivityOrAnOpenSaveBlocksWrites() {
        for (String pkg : SaveRules.M64.packages()) {
            SavePath base = SavePath.base(pkg);
            assertTrue(SaveWorker.mupenRunning(pkg, (pkg + ":EmulationProcess")::equals));
            assertTrue(SaveWorker.mupenRunning(pkg, "paulscode.android.mupen64plusae.GameActivity"::equals));
            assertFalse(SaveWorker.mupenRunning(pkg, "other:EmulationProcess"::equals));
            String component = pkg + "/paulscode.android.mupen64plusae.game.GameActivity";
            String dump = "ActivityRecord{abc u0 " + component + " t42}";
            boolean playing = base.rule().activities().stream()
                .anyMatch(name -> SaveBusy.activityOpen(dump, pkg + "/" + name));
            SaveBusy idle = new SaveBusy(false, null, false, false);
            assertThrows(IllegalStateException.class, () -> idle.withSignals(playing, false, true).check(true));
            SavePath file = base.child("GameData").child("Game.eep");
            boolean open = SaveBusy.matchesFd(file.absolute() + " (deleted)", file);
            assertThrows(IllegalStateException.class, () -> idle.withSignals(false, open, false).check(true));
            idle.withSignals(false, false, true).check(true);
        }
    }

    @Test public void mupenOnlyReturnsValidatedLayoutAndStoragePreferences() throws Exception {
        for (String pkg : SaveRules.M64.packages()) {
            SavePath prefs = SavePath.parse("appdata:" + pkg + "/shared_prefs/" + pkg + "_preferences.xml");
            assertTrue(prefs.settings());
            new Request(Op.READ, prefs, "save-1.tmp");
            for (Op op : List.of(Op.MKDIR, Op.CREATE, Op.DELETE, Op.COMMIT, Op.CHECK, Op.RENAME, Op.FIX_WRITE))
                assertThrows(SecurityException.class, () -> new Request(op, prefs, "save-1.tmp"));
            String flag = "<boolean name=\"useFlatGameDataPath\" value=\"true\"/>";
            assertEquals("<map>" + flag + "</map>", filtered(prefs,
                "<map token=\"private\"><string name=\"other\">hidden</string>" + flag
                + "<set name=\"password\">" + flag + "</set></map>"));
            String type = "<string name=\"gameDataStorageType\">external</string>";
            String path = "<string name=\"gameDataStoragePath\">/sdcard/M64Plus</string>";
            for (String location : List.of("/sdcard/M64Plus", "file:///storage/emulated/0/M64Plus",
                    "content://com.android.externalstorage.documents/tree/primary%3AMy%20Games",
                    "/storage/1234-5678/Games &amp; Saves")) {
                String expected = type + flag + path.replace("/sdcard/M64Plus", location);
                assertEquals("<map>" + expected + "</map>", filtered(prefs,
                    "<map><set name=\"private\">" + type + path + "</set>" + expected
                    + "<string name=\"pathGameSaves\">hidden</string></map>"));
            }
            String internal = "<map>" + type.replace("external", "internal") + "</map>";
            assertEquals(internal, filtered(prefs, internal));
            for (String bad : List.of("relative", "https://host/path", "file://host/path", "file:opaque",
                    "content://provider", "content:opaque", "content://provider/document/id", "content://user@provider/tree/id",
                    "content://provider/tree/id?token=value", "file:///sdcard/%2e%2e/test", "/foo&#10;bar"))
                assertThrows(IOException.class, () -> filtered(prefs,
                    "<map>" + path.replace("/sdcard/M64Plus", bad) + "</map>"));
            for (String bad : List.of(type + type, path + path, type.replace("external", "EXTERNAL"),
                    type.replace("external", "<string>external</string>"), flag.replace("useFlatGameDataPath", "gameDataStoragePath")))
                assertThrows(IOException.class, () -> filtered(prefs, "<map>" + bad + "</map>"));
            assertEquals("<map></map>", filtered(prefs, "<map/>"));
            for (String bad : List.of("<!DOCTYPE map><map/>", "<map>" + flag + flag + "</map>",
                    "<map>" + flag.replace("true", "secret") + "</map>"))
                assertThrows(IOException.class, () -> filtered(prefs, bad));
        }
    }

    @Test public void rootsAndGrantsStaySeparate() {
        assertTrue(PREFS.descendantOf(SavePath.parse("appdata:")));
        for (String root : List.of("primary:Android/data", "hokkaido", "appdata:com.armsx2"))
            assertFalse(PREFS.descendantOf(SavePath.parse(root)));
        for (String id : List.of("appdata", "appdata:/", "appdata:unknown", "appdata:dev.lichii.android",
                "appdata:com.retroarch", "appdata:me.magnum.melonds/", "primary:appdata:", "hokkaido:" + PREFS.id()))
            assertThrows(SecurityException.class, () -> SavePath.parse(id));
        SaveWire.Link link = SaveWire.link(null, new String[]{"android-data", "appdata", "hokkaido"});
        assertEquals(List.of("primary:Android/data", "appdata:", "hokkaido"), link.trees());
        Available onlyPrivate = new Available(List.of(PREFS.parent()), true);
        assertArrayEquals(new String[]{"hokkaido", "appdata"}, onlyPrivate.roots());
        assertFalse(link.available(true, () -> onlyPrivate));
        assertTrue(SaveWire.link("appdata", null).available(true, () -> onlyPrivate));
        Available both = new Available(List.of(SavePath.base(MELON), PREFS.parent()), true);
        assertTrue(link.available(true, () -> both));
        assertArrayEquals(new String[]{MELON}, both.packages());
    }

    private static String filtered(SavePath path, String text) throws IOException {
        return new String(SaveSettings.read(new ByteArrayInputStream(text.getBytes(UTF_8)), path), UTF_8);
    }

    @Test public void preferencesDropEntirePrivateSubtreesAndRefuseDtds() throws Exception {
        String clean = "<map><string name=\"sram_dir\">a&amp;b</string><boolean name=\"use_rom_dir\" value=\"false\"></boolean></map>";
        String dirty = clean.replace("</map>", "<set name=\"API_KeY\"><string>hidden</string></set>"
            + "<string name=\"t&#111;ken\">private</string><!-- hidden --></map>");
        assertEquals(clean, filtered(PREFS, dirty));
        for (String bad : List.of("<!DOCTYPE map><map/>", "<!DOCTYPE map SYSTEM 'file:///no'><map/>",
                "<!DOCTYPE map [<!ENTITY x 'evil'>]><map>&x;</map>", "<map>", "<other/>", "<map>\0</map>"))
            assertThrows(IOException.class, () -> filtered(PREFS, bad));
    }

    @Test public void retroArchDropsCredentialsButKeepsSaveSettings() throws Exception {
        for (String pkg : List.of("com.retroarch", "com.retroarch.aarch64", "com.retroarch.ra32")) {
            SavePath cfg = SavePath.base(pkg).child("retroarch.cfg");
            assertFalse(cfg.writable());
            assertTrue(cfg.settings());
            String keep = "savefile_directory = saves\nsort_savefiles_enable = true\n";
            String dirty = keep + "cheevos_enable=true\ntwitch_stream_key=a\npassword=b\nsession=c\n"
                + "[Cheevos]\nName=a\n[RetroAchievements]\nName=b\n[Achievements]\nName=c\n";
            assertEquals(keep, filtered(cfg, dirty));
        }
    }

    @Test public void credentialWordsInFolderNamesSurvive() throws Exception {
        SavePath cfg = SavePath.base("com.retroarch").child("retroarch.cfg");
        SavePath stick = SavePath.parse("appdata:org.ppsspp.ppsspp/files/memstick_dir.txt");
        for (String folder : List.of("username", "session", "token", "secret", "password", "cookie", "token=local")) {
            String path = "/storage/emulated/0/" + folder + "/saves";
            String settings = "savefile_directory = \"" + path + "\"\nsavestate_directory=" + path
                + "\nDirectory = " + path + "\n";
            assertEquals(settings, filtered(cfg, settings));
            assertEquals(path, filtered(stick, path));
            String xml = "<map><string name=\"sram_dir\">" + path + "</string></map>";
            assertEquals(xml, filtered(PREFS, xml));
        }
    }

    @Test public void onlyCrAndLfEndPrivateSettings() throws Exception {
        SavePath cfg = SavePath.base("com.retroarch").child("retroarch.cfg");
        String dirty = "\"Token\" = a\u2028hidden\rpassword=b\u2029hidden\r\nsession=c\u0085hidden\n"
            + "savefile_directory=/saves\u2028here\n";
        assertEquals("savefile_directory=/saves\u2028here\n", filtered(cfg, dirty));
    }

    @Test public void urlsWithCredentialsAreRemoved() throws Exception {
        SavePath cfg = SavePath.base("com.retroarch").child("retroarch.cfg");
        String clean = "ai_service_url = \"https://example.org/session?lang=en\"\n";
        String dirty = "ai_service_url = \"https://example.org/?api_key=private\"\n"
            + "other_url=https://example.org/?lang=en&TOKEN=private\n"
            + "other_url=https://example.org/?password=private\n"
            + "other_url=https://example.org/?session_id=private\n"
            + "other_url=https://user:private@example.org/\n";
        assertEquals(clean, filtered(cfg, dirty + clean));
    }

    @Test public void rawFilesStayIntactAndAllFormatsAreBounded() throws Exception {
        SavePath config = SavePath.parse("appdata:com.explusalpha.GbcEmu/files/config");
        SavePath stick = SavePath.parse("appdata:org.ppsspp.ppsspp/files/memstick_dir.txt");
        for (SavePath path : List.of(config, stick, PREFS, SavePath.base("com.retroarch").child("retroarch.cfg"))) {
            byte[] large = new byte[SettingFixes.LIMIT + 1];
            assertThrows(IOException.class, () -> SaveSettings.read(new ByteArrayInputStream(large), path));
        }
        byte[] raw = {2, 0, -1, 10};
        assertArrayEquals(raw, SaveSettings.read(new ByteArrayInputStream(raw), config));
        assertEquals("content://tree/PSP", filtered(stick, "content://tree/PSP"));
    }
}
