/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.SaveSession.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

import java.io.*;
import java.util.List;
import org.junit.Test;

public class AppDataTest {
    private static final String MELON = "me.magnum.melonds";
    private static final SavePath PREFS = SavePath.parse("appdata:" + MELON + "/shared_prefs/" + MELON + "_preferences.xml");

    @Test public void onlyTheExactPrivateFileIsReadable() {
        for (SaveRules.Rule rule : SaveRules.PRIVATE) for (String pkg : rule.packages()) {
            String rel = switch (pkg) {
                case "com.armsx2", "com.armsx2.nightly", "come.nanodata.armsx2" -> "shared_prefs/ARMSX2.xml";
                case "org.ppsspp.ppsspp", "org.ppsspp.ppssppgold" -> "files/memstick_dir.txt";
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
