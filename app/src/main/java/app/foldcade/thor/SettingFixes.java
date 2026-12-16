/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** The complete private settings ACL. No file, key or value is supplied by Foldcade. */
final class SettingFixes {
    static final int LIMIT = 1 << 20;
    enum Format { EX_CONFIG, PREFS_XML, INI, CFG, JSON }
    interface Config {
        byte[] data();
        int value();
        byte[] edit(int target);
        default byte[] restore(int inverse, int target) {
            return value() == target ? edit(inverse) : data();
        }
        default boolean shadowed() { return false; }
        default boolean customDirectory() { return false; }
    }

    // Inverses are bounded enum indices, EX record values or a mask of changed CFG flags.
    record Fix(String id, List<String> packages, String file, Format format, long minVersionCode,
               List<String> keys, int recordId, int target) {
        Config parse(byte[] data) { return parse(data, null); }

        Config parseOverride(byte[] data) {
            // Each INI fix owns a single section. RetroArch CFG files have no sections.
            String key = keys.get(0);
            return parse(data, format == Format.INI ? key.substring(0, key.indexOf('.')) : null);
        }

        private Config parse(byte[] data, String overrideSection) {
            if (data.length > LIMIT) return null;
            if (format == Format.EX_CONFIG) return ExConfig.parse(data, recordId);
            try {
                String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(data)).toString();
                if (text.indexOf(0) >= 0) return null;
                if (format == Format.JSON) return FractalJson.parse(data, text);
                return format == Format.PREFS_XML ? PrefsXml.parse(this, data, text)
                    : SettingsIni.parse(this, data, text, overrideSection);
            } catch (java.nio.charset.CharacterCodingException e) { return null; }
        }

        boolean validInverse(int value) {
            if (launch() && format == Format.INI) return LaunchIni.validInverse(this, value);
            return switch (format) {
                case EX_CONFIG -> value >= -1 && value <= 3;
                case PREFS_XML -> value == 1 || ((this == MELON || this == DUO) && (value == -1 || value == PrefsXml.EMPTY_MAP));
                case CFG -> value > 0 && value < 8;
                case JSON -> FractalJson.validInverse(value);
                case INI -> this == FLYCAST ? value > 0 && value < 8 : value > 0 && value < SettingsIni.values(this).size()
                    && !SettingsIni.alternate(this, value);
            };
        }

        boolean hostProbe() { return this == MELON || this == ARMS || this == DUCK || this == RETRO; }
        boolean allowed(boolean again, boolean hostChecked, boolean stranded) {
            return again || (!stranded && (!hostProbe() || hostChecked));
        }

        List<String> probes(Config config) {
            if (right(config)) return List.of();
            // Only turning PerGameVmu on (bit 0) moves A1 off the shared card.
            if (this == FLYCAST) return (config.value() & 1) != 0 ? List.of("data/vmu_save_A1.bin") : List.of();
            if (this == DUCK && !config.customDirectory()) return List.of("memcards/shared_card_1.mcd");
            if (this == DOLPHIN) return List.of("GC/MemoryCardA.USA.raw", "GC/MemoryCardA.EUR.raw",
                "GC/MemoryCardA.JAP.raw");
            return List.of();
        }

        boolean right(Config config) {
            return config.value() == target || SettingsIni.alternate(this, config.value());
        }
        boolean launch() { return this == ANALYTICS || this == EDEN || this == DUO || this == HOKKAIDO || this == PSP || this == DRIVER; }
        boolean external() { return format == Format.INI || format == Format.CFG; }
        File path(String pkg) {
            if (!packages.contains(pkg)) throw new SecurityException();
            if (this == PSP) return new File("/data/media/0/PSP/SYSTEM/ppsspp.ini");
            return new File((external() ? SavePath.LOWER + "/" : "/data/data/") + pkg,
                file.replace("<pkg>", pkg));
        }
    }
    static final Fix EX = new Fix("ex.launchNoState", SaveRules.EX,
        "files/config", Format.EX_CONFIG, 16010585, List.of("CFGKEY_AUTOSAVE_LAUNCH_MODE"), 98, 1);
    static final Fix MELON = new Fix("melonds.saveNotBesideRom", SavePath.rule("me.magnum.melonds").packages(),
        "shared_prefs/<pkg>_preferences.xml", Format.PREFS_XML, 40, List.of("use_rom_dir"), 0, 0);
    static final Fix ARMS = new Fix("armsx2.perGameCardOff", List.of("com.armsx2", "com.armsx2.nightly"),
        "shared_prefs/ARMSX2.xml", Format.PREFS_XML, 1891, List.of("memcard.perGame"), 0, 0);
    static final Fix DUCK = new Fix("duckstation.cardPerGame", List.of("com.github.stenzek.duckstation"),
        "files/settings.ini", Format.INI, 12650, List.of("MemoryCards.Card1Type"), 0, 0);
    static final Fix DOLPHIN = new Fix("dolphin.slotAFolder", List.of("org.dolphinemu.dolphinemu"),
        "files/Config/Dolphin.ini", Format.INI, 43134, List.of("Core.SlotA"), 0, 0);
    static final Fix RETRO = new Fix("retroarch.saveSorting",
        List.of("com.retroarch.aarch64", "com.retroarch", "com.retroarch.ra32"),
        "files/retroarch.cfg", Format.CFG, 1763607214,
        List.of("sort_savefiles_enable", "sort_savefiles_by_content_enable", "savefiles_in_content_dir"), 0, 0);
    static final Fix FRACTAL = new Fix("fractal.gamepadScreen", List.of("dev.dfd.fractal"),
        "files/datastore/appSettings.json", Format.JSON, 10,
        List.of("emulationSettings.isPadVisible", "emulationSettings.isPadOnSecondScreen"), 0, 0);
    static final Fix FLYCAST = new Fix("flycast.vmuPerGame", List.of("com.flycast.emulator"),
        "files/emu.cfg", Format.INI, 3302,
        List.of("config.PerGameVmu", "config.UsePhysicalVmuMemory", "config.Dreamcast.AutoLoadState"), 0, 0);
    static final Fix ANALYTICS = new Fix("dolphin.analyticsAsked", DOLPHIN.packages(), DOLPHIN.file(),
        Format.INI, DOLPHIN.minVersionCode(), List.of("Analytics.PermissionAsked", "Analytics.Enabled"), 0, 0);
    private static final List<String> CHECKS = List.of("Android.enable_update_checks", "Android.enable_update_checks\\default");
    static final Fix EDEN = new Fix("eden.updateChecksOff", List.of("dev.eden.eden_emulator"),
        "files/config/config.ini", Format.INI, 32873047, CHECKS, 0, 0);
    static final Fix DUO = new Fix("eden-duo.updateChecksOff", List.of("dev.igawa6.edenduo"),
        "shared_prefs/eden_duo_dual_screen.xml", Format.PREFS_XML, 34419784, List.of("duo_update_checks"), 0, 0);
    static final Fix HOKKAIDO = new Fix("hokkaido.updateChecksOff", List.of("dev.lichii.android"),
        "files/config/config.ini", Format.INI, 34480510, CHECKS, 0, 0);
    // The only path either key accepts is Foldcade's own pinned driver file (GpuDrivers), never a caller's.
    static final Fix DRIVER = new Fix("hokkaido.gpuDriver", List.of(GpuDrivers.HOKKAIDO_TURNIP.pkg()),
        "files/config/config.ini", Format.INI, GpuDrivers.HOKKAIDO_TURNIP.minVersionCode(),
        List.of("GpuDriver.driver_path", "GpuDriver.driver_path\\default"), 0, 0);
    static final Fix PSP = new Fix("ppsspp.updateCheckOff", List.of("org.ppsspp.ppsspp"),
        "PSP/SYSTEM/ppsspp.ini", Format.INI, 120040000, List.of("General.CheckForNewVersion"), 0, 0);
    static final List<Fix> ALL = List.of(EX, MELON, ARMS, DUCK, DOLPHIN, RETRO, FRACTAL, FLYCAST, ANALYTICS, EDEN, DUO, HOKKAIDO, PSP, DRIVER);

    // Only the stock shared PSP tree. A copied INI does not prove which Memory Stick is active.
    static boolean stockStick(String selection) {
        return selection.equals("content://com.android.externalstorage.documents/tree/primary%3APSP/document/primary%3APSP");
    }

    // A non-PSP Memory Stick root gets a PSP child. Neither a volume root nor an
    // unrecognised path proves that the two apps have separate settings.
    static boolean separateDuoStick(String selection) {
        if (selection.equals("/storage/emulated/0/Android/data/org.ppsspp.ppssppduo/files")) return true;
        String prefix = "content://com.android.externalstorage.documents/tree/";
        if (!selection.startsWith(prefix) || selection.contains("?") || selection.contains("#")) return false;
        String[] parts = selection.substring(prefix.length()).split("/document/", -1);
        if (parts.length > 2 || parts.length == 2 && !parts[0].equals(parts[1]) || parts[0].contains("/")) return false;
        try {
            String id = java.net.URI.create(prefix + parts[0]).getPath().substring("/tree/".length());
            if (!id.matches("(?:primary|[a-fA-F0-9]{4}-[a-fA-F0-9]{4}):[^:]+") || id.equalsIgnoreCase("primary:PSP")) return false;
            for (String name : id.substring(id.indexOf(':') + 1).split("/", -1)) {
                if (name.isBlank() || name.equals(".") || name.equals("..") || name.chars().anyMatch(Character::isISOControl) || name.contains("\uFFFD")) return false;
            }
            return true;
        } catch (IllegalArgumentException invalid) { return false; }
    }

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
    record Operation(Fix fix, String pkg, int uid, int inverse, String expected, boolean confirmed) {
        static final int APPLY = -2;
        String encode() { return fix.id + ":" + uid + ":" + inverse + ":" + expected + ":" + pkg + ":" + confirmed; }
        static Operation decode(SaveSession.Request request) {
            String[] fields = request.arg().split(":", -1);
            if (fields.length != 6 || !request.path().equals(SavePath.parse(SavePath.DATA))
                    || !fields[5].matches("true|false")) throw new SecurityException();
            String pkg = fields[4];
            Fix fix = find(fields[0], pkg);
            int uid = Integer.parseInt(fields[1]), inverse = Integer.parseInt(fields[2]);
            boolean write = request.op() == SaveSession.Op.FIX_WRITE;
            if (fix == null || uid < 10000 || uid >= 100000 || (inverse != APPLY && !fix.validInverse(inverse))
                    || !(write ? fields[3].matches("[a-zA-Z0-9+/]{43}=") : fields[3].isEmpty() || fields[3].equals("idle")))
                throw new SecurityException();
            return new Operation(fix, pkg, uid, inverse, fields[3], Boolean.parseBoolean(fields[5]));
        }
    }

    record Snapshot(String state, byte[] bytes, String beforeHash, String afterHash, boolean stranded,
                    String detail) {
        Snapshot(String state, byte[] bytes, String beforeHash, String afterHash, boolean stranded) {
            this(state, bytes, beforeHash, afterHash, stranded, "");
        }
        static Snapshot scanLimit(String detail) {
            return new Snapshot("unknown", new byte[0], "", "", false, detail);
        }
        Snapshot(String state, byte[] bytes, String beforeHash, String afterHash) {
            this(state, bytes, beforeHash, afterHash, false);
        }
        static Snapshot unavailable(String state) { return new Snapshot(state, new byte[0], "", ""); }
        void send(DataOutputStream out) throws IOException {
            out.writeUTF(state);
            out.writeInt(bytes.length);
            out.write(bytes);
            out.writeUTF(beforeHash);
            out.writeUTF(afterHash);
            out.writeBoolean(stranded);
            out.writeUTF(detail);
        }
        static Snapshot receive(DataInputStream in) throws IOException {
            String state = in.readUTF();
            int size = in.readInt();
            if (size < 0 || size > LIMIT) throw new IOException("Invalid settings size");
            byte[] data = new byte[size];
            in.readFully(data);
            return new Snapshot(state, data, in.readUTF(), in.readUTF(), in.readBoolean(), in.readUTF());
        }
    }
}
