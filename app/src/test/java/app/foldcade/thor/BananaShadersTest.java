/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class BananaShadersTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String TITLE = "04007EF01F8AE000";

    @Test public void onlyUppercaseSixteenHexDigitTitles() {
        assertTrue(BananaShaders.validTitle(TITLE));
        for (String bad : new String[]{null, "", "04007ef01f8ae000", "04007EF01F8AE00", "04007EF01F8AE0000",
                "04007EF01F8AE00G", "../7EF01F8AE000", "04007EF01F8AE000'", "04007EF01F8AE000\n"}) {
            assertFalse(bad, BananaShaders.validTitle(bad));
            assertThrows(IllegalArgumentException.class, () -> Commands.bananaShaders(bad));
        }
    }

    @Test public void statusReadsOnlyTheTitlesPackFolder() {
        String shell = Commands.bananaShaders(TITLE).toString();
        assertTrue(shell.startsWith("su -t 0 -c '"));
        assertTrue(shell.contains("d=/data/media/0/Android/data/dev.lichii.android/files/packs/" + TITLE + ";"));
        assertEquals(2, shell.chars().filter(c -> c == '\'').count());
    }

    @Test public void launcherCommandIsFixed() {
        assertEquals("am start --user 0 --display 2 -n dev.lichii.android/dev.nxnative.android.MainActivity",
            Commands.bananaLauncher(0, 2).toString());
        assertThrows(IllegalArgumentException.class, () -> Commands.bananaLauncher(0, -1));
        assertThrows(IllegalArgumentException.class, () -> Commands.bananaLauncher(-1, 0));
    }

    @Test public void parsesOnlyKnownStates() throws Exception {
        assertEquals(BananaShaders.State.FULL, BananaShaders.parse("full\n"));
        assertEquals(BananaShaders.State.PARTIAL, BananaShaders.parse("partial"));
        assertEquals(BananaShaders.State.NONE, BananaShaders.parse("noise\nnone\n"));
        for (String bad : new String[]{null, "", "Full", "full partial", "permission denied"})
            assertThrows(Failure.class, () -> BananaShaders.parse(bad));
    }

    @Test public void startedNeedsAmsConfirmation() {
        assertTrue(BananaShaders.started("Starting: Intent { cmp=dev.lichii.android/dev.nxnative.android.MainActivity }\n"));
        assertFalse(BananaShaders.started(""));
        assertFalse(BananaShaders.started("Starting: Intent { }\nError: Activity class does not exist."));
    }

    @Test public void titleCallsTakeNoExtras() throws Exception {
        assertEquals(TITLE, BananaShaders.title(TITLE, null));
        assertThrows(Failure.class, () -> BananaShaders.title("x", null));
        android.os.Bundle extras = new android.os.Bundle();
        extras.putString("path", "/sdcard");
        assertThrows(Failure.class, () -> BananaShaders.title(TITLE, extras));
    }

    /** Runs the real script against a stand-in packs folder. */
    private String run() throws Exception {
        String script = BananaShaders.statusScript(TITLE)
            .replace(SavePath.LOWER + "/" + BananaShaders.PKG + "/files/packs", new File(tmp.getRoot(), "packs").getPath());
        java.lang.Process p = new ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor());
        return BananaShaders.parse(out).wire;
    }

    @Test public void scriptTellsPackStates() throws Exception {
        File pack = new File(tmp.getRoot(), "packs/" + TITLE);
        assertEquals("none", run());
        assertTrue(new File(pack, "shaders/layer/lib/v-35ab6d63d120").mkdirs());
        Files.write(new File(pack, "shaders/layer/lib/v-35ab6d63d120/dmsh_vk.lib").toPath(), new byte[]{1});
        assertEquals("none", run()); // Mid-Prepare: no pack.tsv yet.
        Files.write(new File(pack, "pack.tsv").toPath(), "format\t1\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("partial", run()); // The library built during play never counts.
        File full = new File(pack, "shaders/v-35ab6d63d120/dmsh_vk.lib");
        assertTrue(full.getParentFile().mkdirs());
        Files.write(full.toPath(), new byte[0]);
        assertEquals("partial", run()); // Empty: a cut-short copy.
        Files.write(full.toPath(), new byte[]{1});
        assertEquals("full", run());
        // After a Banana update, play builds shaders for its new version: the older full library no longer counts.
        File newer = new File(pack, "shaders/layer/lib/v-0123456789ab");
        assertTrue(newer.mkdirs());
        assertTrue(newer.setLastModified(new File(pack, "shaders/layer/lib/v-35ab6d63d120").lastModified() + 60_000));
        assertEquals("partial", run());
        File rebuilt = new File(pack, "shaders/v-0123456789ab/dmsh_vk.lib");
        assertTrue(rebuilt.getParentFile().mkdirs());
        Files.write(rebuilt.toPath(), new byte[]{1});
        assertEquals("full", run());
        assertTrue(rebuilt.delete());
        // A pack never played since it was prepared has no play-time folder: any full library counts.
        deleteTree(new File(pack, "shaders/layer"));
        assertEquals("full", run());
        assertTrue(full.delete());
        Files.createSymbolicLink(full.toPath(), new File(pack, "pack.tsv").toPath());
        assertEquals("partial", run());
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        assertTrue(file.delete());
    }
}
