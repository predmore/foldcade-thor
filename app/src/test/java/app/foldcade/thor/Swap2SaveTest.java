/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class Swap2SaveTest {
    private static final String ID = "04007EF01F8AE000";
    private static final SavePath BASE = SavePath.base("com.swap2native");

    @Test public void onlyCommittedTitles() {
        SavePath title = BASE.child("saves").child(ID);
        SavePath file = title.child("000").child("Auto");
        assertEquals(title, file.title());
        assertTrue(file.writable());
        assertFalse(title.parent().writable());
        assertEquals(title, SaveWire.scope(BASE, title.id(), null));
        assertThrows(SecurityException.class, () ->
            new SaveSession.Request(SaveSession.Op.RENAME, title, "0400A3A01EE4C000"));
        for (String suffix : List.of(".lock", ".new", "_device", ".restore-set", ".work", ".pend1", ".pend2"))
            assertThrows(SecurityException.class, () -> title.parent().child(ID + suffix));
        for (String path : List.of("packs", "logs", "temp", "saves/01007EF01F8AE000", "saves/04007EF01F8AE001"))
            assertThrows(SecurityException.class, () -> SavePath.parse(BASE.id() + "/" + path));
    }

    @Test public void unsupportedLayoutIsDistinctFromAnUnverifiedStatus() {
        var excluded = FoldcadeSavesProvider.statusError(new IllegalStateException(SaveWorker.UNSUPPORTED_SWAP_SAVE));
        assertFalse(excluded.getBoolean("ok", true));
        assertEquals("unsupported", excluded.getString("error"));
        var unknown = FoldcadeSavesProvider.statusError(new IllegalStateException("busy: cannot verify save settings"));
        assertEquals("busy", unknown.getString("error"));
    }

    @Test public void settingsMustProveDefault() {
        String prefs = "<map><string name=\"folder_save_" + ID + "\">/elsewhere</string></map>";
        assertFalse(PrefsXml.defaultSwapSave(prefs.getBytes(StandardCharsets.UTF_8), ID));
        assertTrue(PrefsXml.defaultSwapSave(prefs.getBytes(StandardCharsets.UTF_8), "0400A3A01EE4C000"));
        assertThrows(IllegalArgumentException.class, () -> PrefsXml.defaultSwapSave("<map>".getBytes(StandardCharsets.UTF_8), ID));
    }
}
