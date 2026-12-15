/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.List;
import org.junit.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static app.foldcade.thor.SettingFixes.*;
import static org.junit.Assert.*;

public class GamepadVmuTest {
    private static Config parse(Fix fix, String text) { return fix.parse(text.getBytes(UTF_8)); }

    private static String apply(Fix fix, String before) {
        Config config = parse(fix, before);
        assertTrue(fix.validInverse(config.value()));
        byte[] applied = config.edit(fix.target());
        Config current = fix.parse(applied);
        assertTrue(fix.right(current));
        assertArrayEquals(applied, current.edit(fix.target()));
        Config restored = fix.parse(current.restore(config.value(), fix.target()));
        assertEquals(config.value(), restored.value());
        return new String(applied, UTF_8);
    }

    @Test public void thorGamepadAndOmittedDefaults() {
        String thor = "{\"guiSettings\":{\"language\":\"en\"},\"emulationSettings\":{\"isPadVisible\":true},"
            + "\"hotkeySettings\":{\"QUIT\":{\"keys\":[106,105]},\"TOGGLE_PAUSE\":{\"keys\":[106,107]}}}";
        assertTrue(FRACTAL.right(parse(FRACTAL, thor)));
        assertEquals(thor, apply(FRACTAL, thor.replace("true", "false")));
        assertEquals(thor, apply(FRACTAL, thor.replace("\"isPadVisible\":true", "")));
        assertEquals(thor, apply(FRACTAL, thor.replace("true", "true,\"isPadOnSecondScreen\":false")));
        assertTrue(FRACTAL.allowed(false, false, false));
        for (String root : List.of("{}", " \n{  \"unrelated\":1 }\t")) {
            String applied = apply(FRACTAL, root);
            assertArrayEquals(root.getBytes(UTF_8), parse(FRACTAL, applied).restore(parse(FRACTAL, root).value(), 0));
        }
    }

    @Test public void editsOnlyDirectMembersAndKeepsLaterChoices() {
        String prefix = "{ \"other\":[-1.2E+03,true,false,null,\"🎮\\n\\uD83C\\uDFAE\","
            + "{\"isPadVisible\":false}],\r\n\"emulation\\u0053ettings\":{ ";
        String end = "\"isPad\\u0056isible\" : false , \"b\":33 }}";
        String both = prefix + "\"isPadOnSecondScreen\":false," + end;
        assertEquals(prefix + end.replace("false", "true"), apply(FRACTAL, both));
        String changed = prefix + "\"isPadOnSecondScreen\":true," + end.replace("false", "true");
        assertArrayEquals(changed.replace(" : true", " : false").getBytes(UTF_8),
            parse(FRACTAL, changed).restore(parse(FRACTAL, both).value(), 0));
        String added = "{\"emulationSettings\":{\"isPadVisible\":true,\"speed\":2}}";
        assertArrayEquals("{\"emulationSettings\":{\"speed\":2}}".getBytes(UTF_8),
            parse(FRACTAL, added).restore(parse(FRACTAL, "{}").value(), 0));
        for (String other : List.of("", "\"x\":true,", "\"isPadVisible\":true,", "\"isPadVisible\":false,"))
            apply(FRACTAL, "{\"emulationSettings\":{" + other + "\"isPadOnSecondScreen\":false}}");
    }

    @Test public void refusesInvalidJsonAnywhere() {
        for (String bad : List.of("", "null", "[]", "{}{}", "{}//", "{,}", "{'x':1}", "{\"x\":1,}",
                "{\"x\":1,\"\\u0078\":2}", "{\"emulationSettings\":null}",
                "{\"emulationSettings\":{\"isPadOnSecondScreen\":0}}",
                "{\"emulationSettings\":{\"isPadVisible\":\"true\"}}"))
            assertNull(bad, parse(FRACTAL, bad));
        for (String bad : List.of("[1,]", "[1 2]", "{\"a\":1,\"a\":2}", "truex", "NaN", "-01", "1.",
                "+1", ".1", "1e+", "١", "\"\\x00\"", "\"\\uD800\"", "\"\\uDC00\"", "\"\\u0xz0\"",
                "\"\n\"", "\"a\tb\"", "1\f", "[", "[".repeat(1000) + "]".repeat(1000)))
            assertNull(bad, parse(FRACTAL, "{\"other\":" + bad + "}"));
        assertNull(FRACTAL.parse(new byte[]{'{','"',(byte) 0xff,'"',':','1','}'}));
        assertNull(parse(FRACTAL, "{}" + " ".repeat(LIMIT - 2)).edit(0));
    }

    @Test public void flycastChecksHomePathAndOverrides() throws Exception {
        String home = "<map><string name=\"home_directory\">/storage/emulated/0/Android/data/"
            + "com.flycast.emulator/files</string></map>";
        assertTrue(PrefsXml.defaultFlycastHome(home.getBytes(UTF_8)));
        for (String bad : List.of(home.replace("files", "other"), "<map/>", home.replace("</map>", "")
                + home.substring(5))) assertFalse(PrefsXml.defaultFlycastHome(bad.getBytes(UTF_8)));
        for (String bad : List.of("Dreamcast.VMUPath = /elsewhere", "PerGameVmu = true",
                "PerGameVmu=no\nPerGameVmu=yes", "Dreamcast.AutoLoadState=yes ; comment"))
            assertNull(parse(FLYCAST, "[config]\n" + bad));
        assertTrue(FLYCAST.right(parse(FLYCAST, "")));
        assertTrue(FLYCAST.right(parse(FLYCAST, "[config]\nDreamcast.VMUPath = \n[GAME]\nconfig.Audio = no")));
        for (String key : FLYCAST.keys()) {
            Config game = parse(FLYCAST, "[config]\nPerGameVmu=no\n[GAME]\n" + key + "=yes");
            assertTrue(SaveWorker.shadowed(new Operation(FLYCAST, "com.flycast.emulator", 10140,
                Operation.APPLY, "", true), game));
            assertFalse(SaveWorker.shadowed(new Operation(FLYCAST, "com.flycast.emulator", 10140,
                1, "", false), game));
        }
    }

    @Test public void flycastFixesOnlyPresentFlagsAndChecksSharedCard() {
        String header = "[config]\n; comment\nOther = keep\n";
        String a = "PerGameVmu = yes\n", b = "UsePhysicalVmuMemory=no\n", c = "Dreamcast.AutoLoadState = no";
        for (int mask = 1; mask < 8; mask++) {
            String before = header + ((mask & 1) == 0 ? a : a.replace("yes", "no"))
                + ((mask & 2) == 0 ? b : b.replace("no", "yes"))
                + ((mask & 4) == 0 ? c : c.replace("no", "yes"));
            assertEquals(header + a + b + c, apply(FLYCAST, before));
            assertArrayEquals(before.getBytes(UTF_8), parse(FLYCAST, header + a + b + c).restore(mask, 0));
        }
        assertEquals(header + c, apply(FLYCAST, header + c.replace("no", "yes")));
        assertEquals(List.of("data/vmu_save_A1.bin"), FLYCAST.probes(parse(FLYCAST, header + "PerGameVmu=no")));
        assertTrue(FLYCAST.probes(parse(FLYCAST, "")).isEmpty());
        assertFalse(FLYCAST.allowed(false, false, true));
        assertTrue(FLYCAST.allowed(false, false, false));
        assertTrue(FLYCAST.allowed(true, false, true));
    }
}
