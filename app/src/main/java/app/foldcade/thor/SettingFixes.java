/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** The complete private settings ACL. No file, key or value is supplied by Foldcade. */
final class SettingFixes {
    static final int LIMIT = 1 << 20;
    enum Format { EX_CONFIG, PREFS_XML }
    record Fix(String id, List<String> packages, String file, Format format, long minVersionCode,
               String key, int recordId, int target) {
        ExConfig parse(byte[] data) {
            return switch (format) {
                case EX_CONFIG -> ExConfig.parse(data, recordId);
                case PREFS_XML -> null; // No enabled preferences editor yet.
            };
        }
    }
    static final Fix EX = new Fix("ex.launchNoState", SavePath.rule("com.explusalpha.GbcEmu").packages(),
        "files/config", Format.EX_CONFIG, 16010585, "CFGKEY_AUTOSAVE_LAUNCH_MODE", 98, 1);
    static final List<Fix> ALL = List.of(EX);

    static Fix find(String id, String pkg) {
        for (Fix fix : ALL) if (fix.id.equals(id) && pkg != null && fix.packages.contains(pkg)) return fix;
        return null;
    }

    static void requireIdle(String dump, String pkg) {
        // A paused activity in recents is still an open game. A header alone is inconclusive.
        if (!dump.contains("ACTIVITY MANAGER ACTIVITIES") || !dump.contains("ActivityRecord{")
                || dump.contains("DUMP TIMEOUT") || SaveBusy.anyActivity(dump, pkg))
            throw new IllegalStateException("busy: cannot confirm emulator is closed");
    }

    static String hash(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return java.util.Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    // Private worker pipe only. The inverse is the validated enum (or absence) from the latest apply.
    record Operation(Fix fix, int uid, int inverse, String expected) {
        static final int APPLY = -2;
        String encode() { return fix.id + ":" + uid + ":" + inverse + ":" + expected; }
        static Operation decode(SaveSession.Request request) {
            String[] fields = request.arg().split(":", -1);
            String pkg = request.path().pkg();
            if (fields.length != 4 || !request.path().equals(SavePath.base(pkg))) throw new SecurityException();
            Fix fix = find(fields[0], pkg);
            int uid = Integer.parseInt(fields[1]), inverse = Integer.parseInt(fields[2]);
            boolean write = request.op() == SaveSession.Op.FIX_WRITE;
            if (fix == null || uid < 10000 || uid >= 100000 || inverse < APPLY || inverse > 3
                    || !(write ? fields[3].matches("[a-zA-Z0-9+/]{43}=") : fields[3].isEmpty() || fields[3].equals("idle")))
                throw new SecurityException();
            return new Operation(fix, uid, inverse, fields[3]);
        }
    }

    record Snapshot(String state, byte[] bytes, String beforeHash, String afterHash) {
        static Snapshot unavailable(String state) { return new Snapshot(state, new byte[0], "", ""); }
        void send(DataOutputStream out) throws IOException {
            out.writeUTF(state);
            out.writeInt(bytes.length);
            out.write(bytes);
            out.writeUTF(beforeHash);
            out.writeUTF(afterHash);
        }
        static Snapshot receive(DataInputStream in) throws IOException {
            String state = in.readUTF();
            int size = in.readInt();
            if (size < 0 || size > LIMIT) throw new IOException("Invalid settings size");
            byte[] data = new byte[size];
            in.readFully(data);
            return new Snapshot(state, data, in.readUTF(), in.readUTF());
        }
    }
}
