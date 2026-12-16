/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.List;
import static app.foldcade.thor.SettingFixes.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import org.junit.Test;

public class LaunchIniTest {
    private void roundTrip(Fix fix, String before, String after) {
        Config original = fix.parse(before.getBytes(UTF_8));
        assertFalse(fix.right(original));
        assertTrue(fix.validInverse(original.value()));
        assertArrayEquals(after.getBytes(UTF_8), original.edit(0));
        Config applied = fix.parse(after.getBytes(UTF_8));
        assertTrue(fix.right(applied));
        assertSame(applied.data(), applied.edit(0));
        assertArrayEquals(original.data(), applied.restore(original.value(), 0));
        assertSame(original.data(), original.restore(original.value(), 0));
    }

    @Test public void analyticsPreservesAnswersAndRestoresAbsence() {
        String core = "[Core]\r\nSlotA = 8\r\n";
        String header = "[Analytics]\r\n";
        String answer = "PermissionAsked = True\r\n";
        String off = "Enabled = False\r\n";
        roundTrip(ANALYTICS, core, header + answer + off + core);
        roundTrip(ANALYTICS, header + off, header + answer + off);
        roundTrip(ANALYTICS, header + answer.replace("True", "False"), header + off + answer);
        roundTrip(ANALYTICS, header + answer.replace("True", "False") + off, header + answer + off);
        Config optedIn = ANALYTICS.parse((header + answer + "Enabled = True").getBytes(UTF_8));
        assertTrue(ANALYTICS.right(optedIn));
        assertFalse(((LaunchIni) optedIn).declined());
        assertSame(optedIn.data(), optedIn.restore(7, 0));
        // Turned on without answering the prompt: the player's opt-in, never edited.
        assertNull(ANALYTICS.parse((header + "Enabled = True\r\n").getBytes(UTF_8)));
        assertNull(ANALYTICS.parse((header + answer.replace("True", "False") + "Enabled = True").getBytes(UTF_8)));
        assertNull(ANALYTICS.parse((header + answer + answer).getBytes(UTF_8)));
        assertNull(ANALYTICS.parse((header + "Enabled = perhaps").getBytes(UTF_8)));
        assertNull(ANALYTICS.parse(new byte[0]));
    }

    @Test public void duoMustProveItUsesAnotherStick() {
        String tree = "content://com.android.externalstorage.documents/tree/";
        assertTrue(separateDuoStick("/storage/emulated/0/Android/data/org.ppsspp.ppssppduo/files"));
        assertTrue(separateDuoStick(tree + "primary%3ADuo%2FPSP/document/primary%3ADuo%2FPSP"));
        assertTrue(separateDuoStick(tree + "primary%3ADuo"));
        for (String id : List.of("primary%3APSP", "primary%3apsP", "primary%3A%50SP", "primary%3A",
                "primary%3ADuo%2F..", "primary%3A%2FPSP", "primary%3APSP%2F", "bad%", "primary%3ADuo?x", "primary%3APSP%00", "primary%3A%FF")) {
            assertFalse(separateDuoStick(tree + id));
            assertFalse(separateDuoStick(tree + id + "/document/" + id));
        }
        assertFalse(separateDuoStick(tree + "primary%3ADuo/document/primary%3APSP"));
        assertFalse(separateDuoStick("/storage/emulated/0/PSP"));
        assertFalse(separateDuoStick(""));
    }

    @Test public void onlyTheStockMemoryStickIsAllowed() {
        String stock = "content://com.android.externalstorage.documents/tree/primary%3APSP/document/primary%3APSP";
        assertTrue(stockStick(stock));
        assertFalse(stockStick(stock.replace("PSP", "another")));
        assertFalse(stockStick(stock + "/../other"));
        assertFalse(stockStick(""));
        assertNull(find(PSP.id(), "org.ppsspp.ppssppgold"));
        assertNull(find(EDEN.id(), "dev.lichii.android"));
    }

    @Test public void updateChecksPreservePathsAndRejectUnknownPairs() {
        String qt = "[Android]\nenable_update_checks\\default=true\nenable_update_checks=true\n";
        String paths = "[Paths]\ngamedirs\\1\\path=content://test/%3Aé\n";
        for (Fix fix : List.of(EDEN, HOKKAIDO)) {
            roundTrip(fix, qt + paths, qt.replace("true", "false") + paths);
            assertNull(fix.parse(qt.replaceFirst("true", "false").getBytes(UTF_8)));
            assertNull(fix.parse((qt + "enable_update_checks=false").getBytes(UTF_8)));
            assertNull(fix.parse(paths.getBytes(UTF_8)));
            assertNull(fix.parse(qt.replace("true", "1").getBytes(UTF_8)));
        }
        String psp = "\ufeff[General]\r\nCheckForNewVersion = True  \r\n[Other]\r\nfoo=1";
        roundTrip(PSP, psp, psp.replace("True", "False"));
        assertNull(PSP.parse(psp.replace("True", "xxx").getBytes(UTF_8)));
        assertNull(PSP.parse(psp.replace("General", "Wrong").getBytes(UTF_8)));
    }

    @Test public void driverIsSetOnlyFromTheUntouchedDefaultAndRestoredOnlyFromFoldcadesOwn() {
        String ours = GpuDrivers.HOKKAIDO_TURNIP.selection();
        assertEquals("/storage/emulated/0/Android/data/dev.lichii.android/files/gpu_drivers/"
            + "foldcade-turnip-v27.0.0-20261212.zip", ours);
        String android = "[Android]\nenable_update_checks\\default=true\nenable_update_checks=true\n\n\n";
        String fresh = android + "[GpuDriver]\ndriver_path\\default=true\ndriver_path=\n";
        String set = android + "[GpuDriver]\ndriver_path\\default=false\ndriver_path=" + ours + "\n";
        roundTrip(DRIVER, fresh, set);
        // Without a trailing newline too, as the emulator writes its last section.
        roundTrip(DRIVER, fresh.stripTrailing(), set.stripTrailing());
        // The update-check fix in the same file is independent.
        assertArrayEquals(set.replace("checks=true", "checks=false").replace("checks\\default=true", "checks\\default=false")
            .getBytes(UTF_8), HOKKAIDO.parse(set.getBytes(UTF_8)).edit(0));
        String player = "/storage/emulated/0/Android/data/dev.lichii.android/files/gpu_drivers/Turnip-v27.0.0-20261212.zip";
        for (String chosen : List.of(
                set.replace(ours, player),                                   // the player's own driver
                set.replace(ours, ours + ".zip"),                            // a lookalike path
                set.replace(ours, ours.toUpperCase(java.util.Locale.ROOT)),
                fresh.replace("default=true", "default=false"),              // empty but marked as chosen
                set.replace("default=false", "default=true"),                // ours but marked as default
                fresh.replace("driver_path\\default=true\n", ""),          // no marker
                fresh.replace("driver_path=\n", ""),                         // no value
                fresh + "driver_path=\n",                                    // repeated key
                fresh.replace("[GpuDriver]", "[Other]"),
                android)) {
            assertNull(chosen, DRIVER.parse(chosen.getBytes(UTF_8)));
        }
        // A restore never touches a driver the player picked after Foldcade set its own.
        assertNull(DRIVER.parse(set.replace(ours, player).getBytes(UTF_8)));
        assertTrue(DRIVER.validInverse(1));
        assertFalse(DRIVER.validInverse(0));
        assertTrue(DRIVER.launch());
        assertSame(DRIVER, find(DRIVER.id(), "dev.lichii.android"));
        assertNull(find(DRIVER.id(), "dev.eden.eden_emulator"));
    }
}
