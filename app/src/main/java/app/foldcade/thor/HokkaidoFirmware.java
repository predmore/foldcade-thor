/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Context;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Only these two destinations, never a caller-supplied path. */
enum HokkaidoFirmware {
    KEYS("keys", "prod.keys", 1 << 20),
    FIRMWARE("nand/system/Contents", "registered", 1 << 30);

    static final String PKG = "dev.lichii.android";
    final String parent, name;
    final int limit;

    HokkaidoFirmware(String parent, String name, int limit) {
        this.parent = parent;
        this.name = name;
        this.limit = limit;
    }

    boolean needed(String[] entries) {
        return this == KEYS ? Arrays.stream(entries).noneMatch(name::equalsIgnoreCase) : entries.length == 0;
    }

    private static final Pattern TEMP =
        Pattern.compile("\\.foldcade-[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");

    static boolean temp(String name) { return TEMP.matcher(name).matches(); }

    static void removeRegular(Path file) throws IOException {
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file);
    }

    static final String INVALID = "Invalid Hokkaido file format";
    static final class InvalidFormat extends IOException {}

    static String errorCode(Exception e) {
        if (e instanceof IllegalStateException) {
            if (INVALID.equals(e.getMessage())) return "bad_request";
            if (String.valueOf(e.getMessage()).startsWith("busy:")) return "busy";
        }
        return "unavailable";
    }

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_]+[ \\t]*=[ \\t]*[0-9a-fA-F]+");
    static byte[] keys(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(KEYS.limit + 1);
        if (bytes.length > KEYS.limit) throw new InvalidFormat();
        boolean found = false;
        for (String line : new String(bytes, StandardCharsets.US_ASCII).split("\\r?\\n")) {
            String text = line.strip();
            if (text.isEmpty()) continue;
            if (!KEY.matcher(text).matches()) throw new InvalidFormat();
            found = true;
        }
        if (!found) throw new InvalidFormat();
        return bytes;
    }

    static List<ZipEntry> entries(ZipFile zip) throws IOException {
        if (zip.size() == 0 || zip.size() > 1024) throw new InvalidFormat();
        List<ZipEntry> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        long left = FIRMWARE.limit;
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (!name.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,249}\\.nca")
                    || !names.add(name.toLowerCase(Locale.ROOT)) || entry.getSize() <= 0 || entry.getSize() > left)
                throw new InvalidFormat();
            left -= entry.getSize();
            result.add(entry);
        }
        return result;
    }

    static void copy(InputStream in, OutputStream out, long size, long crc) throws IOException {
        CRC32 check = new CRC32();
        byte[] bytes = new byte[65536];
        for (int n; (n = in.read(bytes)) != -1;) {
            if ((size -= n) < 0) throw new InvalidFormat();
            if (crc >= 0) check.update(bytes, 0, n);
            out.write(bytes, 0, n);
        }
        if (size != 0 || crc >= 0 && crc != check.getValue()) throw new InvalidFormat();
    }

    record Request(HokkaidoFirmware item, int uid, String stage) {
        String encode() { return item + ":" + uid + ":" + stage; }
        static Request decode(String arg) {
            String[] fields = arg.split(":", -1);
            if (fields.length != 3 || !fields[1].matches("[1-9][0-9]{4}")
                    || !fields[2].matches("firmware-[0-9]+\\.tmp|")) throw new SecurityException();
            return new Request(valueOf(fields[0]), Integer.parseInt(fields[1]), fields[2]);
        }
    }

    static Bundle handle(Context context, SaveSession saves, String method, String arg, Bundle extras) throws Failure {
        File stage = null;
        try {
            HokkaidoFirmware item = valueOf(arg);
            if (android.os.Process.myUid() >= 100000) throw new SecurityException();
            if ("firmware.install".equals(method)) {
                ParcelFileDescriptor fd = extras == null ? null : extras.getParcelable("file", ParcelFileDescriptor.class);
                if (fd == null) throw new IOException();
                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                    var stat = Os.fstat(fd.getFileDescriptor());
                    int flags = Os.fcntlInt(fd.getFileDescriptor(), OsConstants.F_GETFL, 0);
                    if (extras.size() != 1 || !OsConstants.S_ISREG(stat.st_mode)
                            || (flags & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY
                            || stat.st_size <= 0 || stat.st_size > item.limit) throw new IOException();
                    stage = File.createTempFile("firmware-", ".tmp", context.getCacheDir());
                    try (var out = new FileOutputStream(stage)) { copy(in, out, stat.st_size, -1); }
                }
            } else if (extras != null && !extras.isEmpty()) throw new IOException();
            var app = context.getPackageManager().getApplicationInfo(PKG, 0);
            if (!app.enabled) throw new SecurityException();
            var request = new Request(item, app.uid, stage == null ? "" : stage.getName());
            var reply = saves.run(context, new SaveSession.Request(SaveSession.Op.FIRMWARE,
                SavePath.parse(SavePath.DATA), request.encode()));
            Bundle result = new Bundle();
            result.putBoolean("ok", true);
            result.putBoolean("needed", reply.needed());
            return result;
        } catch (Exception e) {
            throw new Failure(errorCode(e), "Cannot prepare Hokkaido");
        } finally {
            if (stage != null) stage.delete();
        }
    }
}
