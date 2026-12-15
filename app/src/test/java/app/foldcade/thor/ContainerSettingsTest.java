/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.List;
import org.junit.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static app.foldcade.thor.SettingFixes.*;
import static org.junit.Assert.*;

public class ContainerSettingsTest {
    private static Config parse(Fix fix, String text) {
        return fix.parse(text.getBytes(UTF_8));
    }

    private static void roundTrip(Fix fix, String before, String after) {
        Config old = parse(fix, before);
        assertNotNull(old);
        assertFalse(fix.right(old));
        assertTrue(fix.validInverse(old.value()));
        byte[] applied = old.edit(fix.target());
        assertArrayEquals(after.getBytes(UTF_8), applied);
        Config current = fix.parse(applied);
        assertTrue(fix.right(current));
        assertArrayEquals(applied, current.edit(fix.target()));
        assertArrayEquals(old.data(), current.edit(old.value()));
    }

    @Test public void sanitizedThorFilesUseDefaultsAndSurviveASetupRoundTrip() {
        // Minimal excerpts from the five captures. Identifiers, directories and unrelated keys removed.
        String header = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n";
        String melon = header + "    <boolean name=\"use_rom_dir\" value=\"false\" />\n</map>\n";
        String arms = header + "    <string name=\"config.game.A\">{&quot;memoryCardSlot1Filename&quot;:"
            + "&quot;mcd001.ps2&quot;}</string>\n    <string name=\"config.global\">{&quot;memoryCardSlot1Enabled&quot;:"
            + "true,&quot;memoryCardSlot1Filename&quot;:&quot;mcd001.ps2&quot;}</string>\n</map>\n";
        String dolphin = "[Analytics]\nEnabled = False\nPermissionAsked = True\n";
        String duck = "[MemoryCards]\nCard1Type = PerGameTitle\n";
        String retro = "auto_overrides_enable = \"true\"\n"
            + "rgui_config_directory = \"/storage/emulated/0/RetroArch/config\"\n"
            + "savefiles_in_content_dir = \"false\"\nsort_savefiles_by_content_enable = \"false\"\n"
            + "sort_savefiles_enable = \"true\"\n";
        assertTrue(DOLPHIN.right(parse(DOLPHIN, dolphin)));
        assertTrue(ARMS.right(parse(ARMS, arms)));
        assertFalse(parse(ARMS, arms).shadowed());
        roundTrip(MELON, melon.replace("false", "true"), melon);
        String enabled = arms.replace("</map>", "<boolean name=\"memcard.perGame\" value=\"true\" /></map>");
        roundTrip(ARMS, enabled, enabled.replace("value=\"true\"", "value=\"false\""));
        roundTrip(DOLPHIN, dolphin + "[Core]\nSlotA = 1\n", dolphin + "[Core]\nSlotA = 8\n");
        roundTrip(DUCK, duck.replace("PerGameTitle", "Shared"), duck);
        roundTrip(RETRO, retro.replace("sort_savefiles_enable = \"true\"", "sort_savefiles_enable = \"false\""), retro);
    }

    @Test public void xmlChangesOnlyOneBooleanOrInsertsAndRemovesIt() {
        String start = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\r\n<map>\r\n"
            + "<!-- <boolean name=\"use_rom_dir\" value=\"true\" /> -->"
            + "<set name='a'><string>🎮 &amp; &lt;</string><string /></set>\r\n";
        String key = "<boolean name=\"use_rom_dir\" value=\"false\" />";
        roundTrip(MELON, start + "</map>\n", start + key + "</map>\n");
        roundTrip(MELON, "<map />", "<map >" + key + "</map>");
        roundTrip(MELON, start + key.replace("false", "true") + "</map>", start + key + "</map>");
        String arms = start + "<boolean value = 'true' name='memcard.perGame'></boolean></map>";
        roundTrip(ARMS, arms, arms.replace("'true'", "'false'"));
        assertTrue(ARMS.right(parse(ARMS, "<map />")));
        assertArrayEquals("<map />".getBytes(UTF_8), parse(ARMS, "<map />").edit(1));
    }

    @Test public void refusesAmbiguousOrUnsafeXml() {
        String entry = "<boolean name='use_rom_dir' value='true'/>";
        for (String bad : List.of("<!DOCTYPE map SYSTEM 'file:///never'><map/>", "<prefs/>",
                "<map>" + entry + entry + "</map>", "<map>" + entry.replace("true", "1") + "</map>",
                "<map>" + entry.replace("boolean", "string") + "</map>", "<map>", "<map/>tail"))
            assertNull(parse(MELON, bad));
        for (Fix fix : ALL) {
            assertNull(fix.parse(new byte[]{(byte) 0xff}));
            assertNull(fix.parse(new byte[LIMIT + 1]));
            assertNull(parse(fix, "a=b\0"));
        }
    }

    @Test public void gameOverridesAreDetectedWithoutEditingThem() {
        String arms = "<map><string name='config.game.A'>{&quot;memoryCardSlot1Filename&quot;:&quot;a.ps2&quot;}</string></map>";
        assertTrue(parse(ARMS, arms).shadowed());
        // Thor has an explicit per-game filename identical to the default global assignment.
        assertFalse(parse(ARMS, arms.replace("a.ps2", "mcd001.ps2")).shadowed());
        assertFalse(parse(ARMS, arms.replace("</map>", "<string name='config.global'>"
            + "{\"memoryCardSlot1Filename\":\"a.ps2\"}</string></map>")).shadowed());
        assertFalse(parse(ARMS, arms.replace("memoryCardSlot1Filename", "resolution")).shadowed());
        assertTrue(((SettingsIni) parse(DUCK, "[memorycards]\nCARD1TYPE=Shared")).override());
        assertTrue(((SettingsIni) parse(DOLPHIN, "[Core]\nSlotA=1")).override());
        assertTrue(((SettingsIni) parse(RETRO, "savefiles_in_content_dir = \"true\"")).override());
        assertFalse(((SettingsIni) parse(DOLPHIN, "[Other]\nSlotA=1")).override());
    }

    @Test public void onlyGameInisTolerateNonSettingsOutsideTheCardSection() {
        String cheats = "[Gecko]\n$Example\n01234567 89ABCDEF\n[OnFrame]\n$Patch\n";
        String bindings = "[Pad1]\nCross=Button1\nCross=Button2\n";
        assertNull(parse(DOLPHIN, cheats));
        assertNull(parse(DUCK, bindings));
        assertFalse(((SettingsIni) DOLPHIN.parseOverride(cheats.getBytes(UTF_8))).override());
        assertFalse(((SettingsIni) DUCK.parseOverride(bindings.getBytes(UTF_8))).override());
        assertTrue(((SettingsIni) DOLPHIN.parseOverride((cheats + "[core]\nSlotA=1").getBytes(UTF_8))).override());
        assertTrue(((SettingsIni) DUCK.parseOverride(("[MemoryCards]\nCard1Type=Shared\n" + bindings)
            .getBytes(UTF_8))).override());
        assertNull(DOLPHIN.parseOverride((cheats + "[Core]\nSlotA").getBytes(UTF_8)));
        assertNull(DUCK.parseOverride((bindings + "[MemoryCards]\nCard1Type=Shared\nCard1Type=None").getBytes(UTF_8)));
        assertNull(RETRO.parseOverride("#include \"other.cfg\"".getBytes(UTF_8)));
    }

    @Test public void perGameCardBlocksSetupButLeavesGlobalRestoreAvailable() throws Exception {
        String xml = "<map><boolean name='memcard.perGame' value='false'/>"
            + "<string name='config.game.A'>{&quot;memoryCardSlot1Filename&quot;:&quot;a.ps2&quot;}</string></map>";
        Config current = parse(ARMS, xml);
        for (String expected : List.of("", hash(current.data()))) {
            Operation apply = new Operation(ARMS, "com.armsx2", 10136, Operation.APPLY, expected, true);
            Operation restore = new Operation(ARMS, "com.armsx2", 10136, 1, expected, false);
            assertTrue(SaveWorker.shadowed(apply, current));
            assertFalse(SaveWorker.shadowed(restore, current));
            assertArrayEquals(xml.replace("false", "true").getBytes(UTF_8),
                current.restore(restore.inverse(), ARMS.target()));
        }
    }

    @Test public void dolphinRequiresDefaultRawCardNames() {
        String core = "[Core]\nSlotA=1\nMemoryCardSize = ";
        assertNotNull(parse(DOLPHIN, core + "-1"));
        assertNotNull(parse(DOLPHIN, core + "-1 ; default"));
        for (String size : List.of("0", "4", "unknown", "")) assertNull(parse(DOLPHIN, core + size));
    }

    @Test public void iniPreservesSpacingCommentsLineEndingsAndUnrelatedLaterEdits() {
        String duck = "\ufeff[MemoryCards]\r\n  Card1Type = Shared  ; keep\r\n[Other]\r\nCard1Type=Shared";
        roundTrip(DUCK, duck, duck.replaceFirst("Shared", "PerGameTitle"));
        assertTrue(DUCK.right(parse(DUCK, duck.replace("Shared", "PerGameFileTitle"))));
        for (String value : List.of("1", "255", "0xFF"))
            roundTrip(DOLPHIN, "[core]\nslota = " + value + " # note", "[core]\nslota = 8 # note");
        assertTrue(DOLPHIN.right(parse(DOLPHIN, "[General]\nFlag=1")));
        assertArrayEquals("[Core]\nSlotA=1\nNew=2".getBytes(UTF_8),
            parse(DOLPHIN, "[Core]\nSlotA=8\nNew=2").edit(parse(DOLPHIN, "[Core]\nSlotA=1").value()));
        for (String bad : List.of("[Core]\nSlotA=42", "[Core]\nSlotA=1\nSLOTA=8", "[Core]\n[core]",
                "[Core]\nGCIFolderAPath=/custom", "[Core\nSlotA=1")) assertNull(parse(DOLPHIN, bad));
        assertNull(parse(DUCK, "[MemoryCards]\nCard1Type=Unknown"));
        assertNull(parse(RETRO, "#include \"other.cfg\""));
        assertNull(parse(RETRO, "sort_savefiles_enable = yes"));
    }

    @Test public void retroRestoresOnlyFlagsThatChanged() {
        String a = "sort_savefiles_enable = \"true\"\n";
        String b = "sort_savefiles_by_content_enable = \"false\"\n";
        String c = "savefiles_in_content_dir = \"false\" # keep";
        for (int mask = 1; mask < 8; mask++) {
            String before = ((mask & 1) == 0 ? a : a.replace("true", "false"))
                + ((mask & 2) == 0 ? b : b.replace("false", "true"))
                + ((mask & 4) == 0 ? c : c.replace("false", "true"));
            roundTrip(RETRO, before, a + b + c);
        }
        roundTrip(RETRO, c.replace("false", "true"), c);
        String changed = a + b.replace("false", "true") + c;
        assertArrayEquals(changed.replace(a, a.replace("true", "false")).getBytes(UTF_8),
            parse(RETRO, changed).restore(1, RETRO.target()));
    }

    @Test public void privateProbesAndHostChecksGateAutomaticWrites() {
        String shared = "[MemoryCards]\nCard1Type=Shared";
        assertEquals(List.of("memcards/shared_card_1.mcd"), DUCK.probes(parse(DUCK, shared)));
        assertTrue(DUCK.probes(parse(DUCK, shared + "\nDirectory=custom")).isEmpty());
        assertEquals(3, DOLPHIN.probes(parse(DOLPHIN, "[Core]\nSlotA=1")).size());
        assertTrue(DOLPHIN.probes(parse(DOLPHIN, "[Core]\nSlotA=8")).isEmpty());
        for (Fix fix : List.of(MELON, ARMS, DUCK, RETRO, DOLPHIN)) {
            assertFalse(fix.allowed(false, true, true));
            assertTrue(fix.allowed(true, false, true));
            assertTrue(fix.allowed(false, true, false));
            assertEquals(fix == DOLPHIN, fix.allowed(false, false, false));
        }
    }
}
