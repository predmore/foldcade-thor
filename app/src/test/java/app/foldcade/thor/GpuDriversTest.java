/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.GpuDrivers.*;
import static org.junit.Assert.*;

import java.util.Set;
import org.junit.Test;

public class GpuDriversTest {
    private static final String SHA = HOKKAIDO_TURNIP.sha256();

    @Test public void onlyThePinnedDriverAndItsHashAreAccepted() throws Exception {
        assertSame(HOKKAIDO_TURNIP, validate("hokkaido.turnip", "app.foldcade.debug", SHA, Set.of("driver", "sha256")));
        assertEquals("/data/media/0/Android/data/dev.lichii.android/files/gpu_drivers", HOKKAIDO_TURNIP.folder());
        assertEquals(2_597_027L, HOKKAIDO_TURNIP.size());
        String[][] bad = {
            {"hokkaido.other", "app.foldcade.debug", SHA},
            {"hokkaido.turnip", "dev.other", SHA},
            {"hokkaido.turnip", "app.foldcade.debug", SHA.replace('a', 'b')},
            {"hokkaido.turnip", "app.foldcade.debug", SHA.toUpperCase(java.util.Locale.ROOT)},
            {"hokkaido.turnip", "app.foldcade.debug", null},
            {null, "app.foldcade.debug", SHA},
        };
        for (String[] args : bad) {
            assertEquals("bad_request", assertThrows(Failure.class,
                () -> validate(args[0], args[1], args[2], Set.of("driver", "sha256"))).code);
        }
        // No path, name or any other extra can come with the call.
        for (Set<String> keys : java.util.List.of(Set.of("driver", "sha256", "path"), Set.of("sha256"), Set.of("driver", "sha256", "package"))) {
            assertEquals("bad_request", assertThrows(Failure.class,
                () -> validate("hokkaido.turnip", "app.foldcade", SHA, keys)).code);
        }
    }

    @Test public void anyOtherEntryInTheFolderIsThePlayers() {
        String ours = HOKKAIDO_TURNIP.file();
        assertFalse(othersPresent(new String[0], HOKKAIDO_TURNIP));
        String temp = TEMP_PREFIX + java.util.UUID.randomUUID() + ".tmp";
        assertTrue(temp(temp));
        assertFalse(othersPresent(new String[]{ours, temp}, HOKKAIDO_TURNIP));
        // Only the worker's exact temp names are skipped, the same ones it cleans up.
        for (String name : new String[]{TEMP_PREFIX + "x.tmp", TEMP_PREFIX + "x.zip", temp + ".zip", TEMP_PREFIX
                + java.util.UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT) + ".tmp"}) {
            assertFalse(name, temp(name));
            assertTrue(name, othersPresent(new String[]{ours, name}, HOKKAIDO_TURNIP));
        }
        assertTrue(othersPresent(new String[]{ours, "Turnip-v27.0.0-20261212.zip"}, HOKKAIDO_TURNIP));
        assertTrue(othersPresent(new String[]{"driver.adpkg"}, HOKKAIDO_TURNIP));
        assertTrue(othersPresent(new String[]{".hidden"}, HOKKAIDO_TURNIP));
    }

    @Test public void theWorkerPipeCarriesOnlyAnIdAUidAndAStagedName() {
        Write write = Write.decode(new Write(HOKKAIDO_TURNIP, 10214, "driver-123.tmp").encode());
        assertSame(HOKKAIDO_TURNIP, write.driver());
        assertEquals(10214, write.uid());
        for (String arg : new String[]{"hokkaido.turnip:10214:../driver-1.tmp", "hokkaido.turnip:10214:driver-1.tmp:x",
                "hokkaido.turnip:9999:driver-1.tmp", "other:10214:driver-1.tmp", "hokkaido.turnip:10214:install-1.apk"}) {
            assertThrows(SecurityException.class, () -> Write.decode(arg));
        }
        assertThrows(SecurityException.class, () -> new SaveSession.Request(SaveSession.Op.DRIVER_WRITE,
            SavePath.parse(SavePath.DATA), "hokkaido.turnip:10214:/data/x"));
    }

    @Test public void aPathInTheSettingOtherThanFoldcadesIsThePlayersPick() {
        String ours = HOKKAIDO_TURNIP.selection();
        String[] players = {
            "[GpuDriver]\ndriver_path=/storage/emulated/0/Android/data/dev.lichii.android/files/gpu_drivers/Turnip.zip\ndriver_path\\default=false\n",
            "[Core]\nx=1\n[gpudriver]\r\n  DRIVER_PATH = mine.zip \r\n",
        };
        for (String text : players) assertTrue(text, playerSelection(text, HOKKAIDO_TURNIP));
        String[] notPlayers = {
            "[GpuDriver]\ndriver_path=\ndriver_path\\default=true\n",
            "[GpuDriver]\ndriver_path=" + ours + "\ndriver_path\\default=false\n",
            "[Other]\ndriver_path=mine.zip\n",
            "",
        };
        for (String text : notPlayers) assertFalse(text, playerSelection(text, HOKKAIDO_TURNIP));
    }
}
