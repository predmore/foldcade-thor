/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.HokkaidoFirmware.*;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HokkaidoFirmwareTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void onlyMissingDestinationsAreEligible() {
        assertTrue(KEYS.needed(new String[]{"title.keys", "console.keys"}));
        assertFalse(KEYS.needed(new String[]{"prod.keys"}));
        assertFalse(KEYS.needed(new String[]{"PROD.KEYS"}));
        assertTrue(FIRMWARE.needed(new String[]{}));
        assertFalse(FIRMWARE.needed(new String[]{".hidden"}));
        assertFalse(FIRMWARE.needed(new String[]{"one.nca"}));
    }

    @Test public void keysAreBoundedTextAndPreservedExactly() throws Exception {
        byte[] sample = "a_b = 0F\r\n\nx=ff\n".getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(sample, keys(new ByteArrayInputStream(sample)));
        for (String bad : new String[]{"", "  ", "name", "=aa", "x=zz", "x=ff\nno", "x=00\0", "x=" + "a".repeat(KEYS.limit)})
            assertThrows(IOException.class, () -> keys(new ByteArrayInputStream(bad.getBytes(StandardCharsets.US_ASCII))));
    }

    private int count(String... names) throws Exception {
        File file = tmp.newFile();
        try (var out = new ZipOutputStream(new FileOutputStream(file))) {
            for (String name : names) {
                out.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) out.write(42);
                out.closeEntry();
            }
        }
        try (var zip = new ZipFile(file)) { return entries(zip).size(); }
    }

    @Test public void wholeArchiveMustBeFlatUniqueAndNonempty() throws Exception {
        assertEquals(2, count("one.nca", "two.cnmt.nca"));
        assertThrows(IOException.class, () -> count());
        for (String bad : new String[]{"../x.nca", "dir/", "dir/x.nca", "d\\x.nca", "/x.nca", "x.txt", "ONE.nca"})
            assertThrows(IOException.class, () -> count("one.nca", bad));
        assertThrows(IOException.class, () -> copy(new ByteArrayInputStream(new byte[2]), new ByteArrayOutputStream(), 1, 0));
        assertThrows(IOException.class, () -> copy(new ByteArrayInputStream(new byte[1]), new ByteArrayOutputStream(), 1, 0));
    }

    @Test public void privateRequestCannotNameOtherFiles() {
        assertEquals(KEYS, Request.decode("KEYS:10214:firmware-42.tmp").item());
        for (String arg : new String[]{"KEYS:0:", "KEYS:10214:../file", "FIRMWARE:10214:save-1.tmp"})
            assertThrows(SecurityException.class, () -> Request.decode(arg));
    }
}
