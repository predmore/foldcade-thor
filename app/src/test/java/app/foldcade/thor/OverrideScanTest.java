/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static app.foldcade.thor.SettingFixes.*;
import static org.junit.Assert.*;

public class OverrideScanTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final String PKG = "com.retroarch.aarch64";
    private static final String FILES = SavePath.LOWER + "/" + PKG + "/files";

    private static List<String> folders(String cfg) {
        SettingsIni ini = (SettingsIni) RETRO.parse(cfg.getBytes(UTF_8));
        return SettingsIni.retroFolders(PKG, ini.retroDirectory());
    }

    @Test public void omittedDirectoryUsesAndroidDefaultsButDefaultUsesTheConfigParent() {
        String key = "rgui_config_directory = ";
        String shared = "/data/media/0/RetroArch/config";
        String scoped = "/data/media/0/Android/media/" + PKG + "/RetroArch/config";
        assertEquals(List.of(shared, scoped, FILES + "/config", "/data/data/" + PKG + "/config"), folders(""));
        for (String value : List.of("\"default\" # comment", "default", "\"\""))
            assertEquals(List.of(FILES), folders(key + value));
        assertEquals(List.of(shared), folders(key + "\"/storage/emulated/0/RetroArch/config/\" # keep"));
        assertEquals(List.of(shared), folders(key + "/sdcard/RetroArch/config # keep"));
        assertEquals(List.of(scoped), folders(key + "/sdcard/Android/media/" + PKG + "/RetroArch/config"));
        assertEquals(List.of(FILES + "/config"), folders(key + "/sdcard/Android/data/" + PKG + "/files/config"));
        assertTrue(folders(key + "/sdcard/Android/data/com.retroarch/files/config").isEmpty());
        assertNull(RETRO.parse((key + "\"/sdcard/RetroArch/config#other\"").getBytes(UTF_8)));
        assertNull(RETRO.parse((key + "\"/custom\" # comment").getBytes(UTF_8)));
        assertNotNull(RETRO.parse(("auto_overrides_enable = \"false\" # off\n" + key
            + "\"/custom folder/#mine\"").getBytes(UTF_8)));
    }

    @Test public void coreContentAndGameConfigsCanEachShadowSorting() throws Exception {
        Path core = temp.newFolder("config", "Example Core").toPath();
        String setting = "sort_savefiles_enable = \"false\"";
        Files.writeString(core.resolve("ignored.cfg.bak"), setting);
        for (int i = 0; i < 300; i++)
            Files.writeString(core.resolve("unrelated" + i + ".cfg"), "video_smooth = \"false\"");
        SaveWorker.OverrideReader reader = path -> Files.readAllBytes(Path.of(path));
        SaveWorker.OverrideBudget budget = new SaveWorker.OverrideBudget();
        assertFalse(SaveWorker.overrides(core.toString(), RETRO, budget, reader));
        for (String file : List.of("Example Core.cfg", "Games.cfg", "One Game.cfg")) {
            Path path = Files.writeString(core.resolve(file), setting);
            assertTrue(SaveWorker.overrides(core.toString(), RETRO, budget, reader));
            Files.delete(path);
        }
    }

    @Test public void dolphinCardOverridesBlockSetupWhileMainFileRemainsStrict() throws Exception {
        SaveWorker.OverrideBudget budget = new SaveWorker.OverrideBudget();
        for (String key : List.of("GCIFolderAPath=/custom", "MemcardAPath=custom.raw", "MemoryCardSize=4")) {
            byte[] data = ("[Core]\n" + key).getBytes(UTF_8);
            assertTrue(budget.check(DOLPHIN, data));
            assertNull(DOLPHIN.parse(data));
        }
        assertFalse(budget.check(DOLPHIN, "[Core]\nMemoryCardSize=-1 ; default".getBytes(UTF_8)));
    }

    @Test public void largeLibraryAndLimitsKeepTheirReasonAcrossTheWorkerPipe() throws Exception {
        SaveWorker.OverrideBudget count = new SaveWorker.OverrideBudget();
        for (int i = 0; i < 10_000; i++) count.entry();
        assertLimit("10,000", assertThrows(SaveWorker.ScanLimit.class, count::entry));
        SaveWorker.OverrideBudget bytes = new SaveWorker.OverrideBudget();
        byte[] comment = "#".repeat(LIMIT).getBytes(UTF_8);
        for (int i = 0; i < 4; i++) assertFalse(bytes.check(RETRO, comment));
        assertLimit("4 MiB", assertThrows(SaveWorker.ScanLimit.class, () -> bytes.check(RETRO, new byte[1])));
        assertLimit("1 MiB", assertThrows(SaveWorker.ScanLimit.class,
            () -> new SaveWorker.OverrideBudget().check(DUCK, new byte[LIMIT + 1])));
    }

    private static void assertLimit(String limit, SaveWorker.ScanLimit error) throws IOException {
        ByteArrayOutputStream pipe = new ByteArrayOutputStream();
        Snapshot.scanLimit(error.getMessage()).send(new DataOutputStream(pipe));
        Snapshot result = Snapshot.receive(new DataInputStream(new ByteArrayInputStream(pipe.toByteArray())));
        assertEquals("unknown", result.state());
        assertTrue(result.detail().contains(limit));
    }
}
