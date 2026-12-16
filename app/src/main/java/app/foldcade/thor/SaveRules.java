/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.util.List;
import static java.util.List.of;

/** Paths are relative to base. A tree includes its descendants. A file never does. */
final class SaveRules {
    static final String LEGACY = "dev.lichii.android";
    static final long DEFAULT = 64L << 20, LARGE = 1L << 30;
    static final String NAND = "nand/user/save";
    static final String STORAGE = NAND + "/{hex16}", ACCOUNT = NAND + "/account";
    static final String PROFILE = STORAGE + "/{hex32}", USER = ACCOUNT + "/{uuid}";
    static final String HOME = "config/dev_hdd0/home/{dec8}";
    static final String CONTENT = "content/{hex16}/{hex8}";
    static final String MLC = "mlc01/usr/save/{hex8}/{hex8}";

    enum Kind { FILE, DIRECTORY, EITHER }
    record Unit(String pattern, Kind kind) {}
    record Rule(List<String> packages, String base, List<String> files, List<String> settings,
                List<String> trees, List<Unit> units, List<String> creatable, List<String> createOnly,
                List<String> locks, List<String> activities, long maxFile) {}

    static final String INSTALLED = "config/dev_flash/.installed";

    // Presence only. Never enumerate log files or allow an open under this marker.
    static final java.util.Map<String, String> MARKERS =
        java.util.Map.of("aenu.aps3e", "logs", "aenu.aps3e.premium", "logs");

    static final Rule SWITCH = new Rule(of(LEGACY, "dev.eden.eden_emulator", "dev.legacy.eden_emulator", "dev.igawa6.edenduo"),
        "files", of("config/config.ini", "keys/prod.keys", "nand/system/save/8000000000000010/su/avators/profiles.dat"),
        of(), of(NAND), of(new Unit(PROFILE + "/{hex16}", Kind.DIRECTORY), new Unit(USER + "/{hex16}", Kind.DIRECTORY)),
        of("nand/user", NAND, STORAGE, ACCOUNT, PROFILE, USER), of(), of(),
        of("org.yuzu.yuzu_emu.activities.EmulationActivity"), DEFAULT);

    static final List<String> EX = of("com.explusalpha.GbaEmu", "com.explusalpha.GbcEmu", "com.explusalpha.NesEmu",
            "com.explusalpha.Snes9xPlus", "com.explusalpha.MdEmu");
    private static final List<String> ARMS = of("com.armsx2", "com.armsx2.nightly", "come.nanodata.armsx2");
    private static final List<String> PSP = of("org.ppsspp.ppsspp", "org.ppsspp.ppssppgold", "org.ppsspp.ppssppduo");
    private static final List<String> MELON = of("me.magnum.melonds", "me.magnum.melonds.nightly");
    static final List<String> AZAHAR = of("org.azahar_emu.azahar", "io.github.lime3ds.android");

    private static Rule settings(List<String> packages, String base, String file) {
        return new Rule(packages, base, of(), of(file), of(), of(), of(), of(), of(), of(), SettingFixes.LIMIT);
    }

    static final Rule M64 = new Rule(of("org.mupen64plusae.v3.fzurita", "org.mupen64plusae.v3.fzurita.pro",
            "org.mupen64plusae.v3.fzurita.amazon", "org.mupen64plusae.v3.alpha"),
        "files", of(), of(), of(),
        of(new Unit("GameData/{n64Save}", Kind.FILE),
            new Unit("GameData/{n64Game}/SramData/{n64Save}", Kind.FILE)),
        of("GameData", "GameData/{n64Game}", "GameData/{n64Game}/SramData"), of(), of(),
        of("paulscode.android.mupen64plusae.game.GameActivity"), DEFAULT);
    static final Rule M64_PREFS = settings(M64.packages(), "shared_prefs", "{pkg}_preferences.xml");

    static final Rule DUAL_SCREEN = settings(of("io.github.kyannon.gbads", "io.github.iosue_iulianus.retrods"), "files", "data-folder.cfg");
    static final Rule POKE_PREFS = settings(of("com.pokedaisy.app"), "shared_prefs", "pokedaisy.xml");
    static final List<Rule> PRIVATE = of(M64, DUAL_SCREEN, POKE_PREFS,
        settings(AZAHAR, "shared_prefs", "{pkg}_preferences.xml"),
        settings(MELON, "shared_prefs", "{pkg}_preferences.xml"),
        settings(ARMS, "shared_prefs", "ARMSX2.xml"),
        settings(PSP, "files", "memstick_dir.txt"),
        settings(EX, "files", "config"));

    static final Rule SWAP2 = new Rule(of("com.swap2native"), "files", of(), of(), of(),
        of(new Unit("saves/{swapTitle}", Kind.DIRECTORY)), of("saves"), of(), of(),
        of("dev.nxnative.android.GameActivity"), DEFAULT);

    static final List<Rule> ALL = of(SWITCH, SWAP2,
        new Rule(POKE_PREFS.packages(), "files", of(), of(), of(),
            of(new Unit("saves/*.sav", Kind.FILE), new Unit("saves/*.srm", Kind.FILE)),
            of("saves"), of(), of(), of("com.pokedaisy.app.PokeDaisyActivity"), DEFAULT),
        settings(of("com.retroarch.aarch64", "com.retroarch", "com.retroarch.ra32"), "files", "retroarch.cfg"),
        new Rule(of("aenu.aps3e", "aenu.aps3e.premium"), "files/aps3e",
            of("config/config.yml", HOME + "/localusername", INSTALLED),
            of("config/vfs.yml", "config/default_config.yml"), of(),
            of(new Unit(HOME + "/savedata/*", Kind.DIRECTORY)), of(HOME, HOME + "/savedata", "firmware"),
            of("firmware/PS3UPDAT.PUP"), of(), of("aenu.aps3e.EmulatorActivity"), LARGE),
        new Rule(of("xendroid.compose.fork"), "files/compose",
            of("default_config.toml", "xenia-canary.config.toml", "config/*"), of(),
            of(CONTENT + "/Headers", "content/{hex16}/FFFE07D1/00010000"),
            of(new Unit(CONTENT + "/00000001/*", Kind.EITHER)),
            of("content/{hex16}", CONTENT, CONTENT + "/00000001"), of(),
            of(".xenia-canary.config.toml.lock"), of("xendroid.compose.EmulatorHostActivity"), LARGE),
        new Rule(of("dev.dfd.fractal"), "files", of("settings.xml"), of(), of(MLC + "/meta"),
            of(new Unit(MLC + "/user/*", Kind.DIRECTORY)),
            of("mlc01/usr/save/{hex8}", MLC, MLC + "/user"), of(), of(), of("dev.dfd.fractal.emulation.EmulationActivity"), LARGE),
        new Rule(of("org.dolphinemu.dolphinemu"), "files", of(), of("Config/*.ini", "GameSettings/*.ini"), of(),
            of(new Unit("GC/{reg}/Card A/*.gci", Kind.FILE)), of("GC/{reg}/Card A"), of(), of(),
            of("org.dolphinemu.dolphinemu.activities.EmulationActivity"), DEFAULT),
        new Rule(ARMS, "files", of(),
            of("PCSX2-Android.ini", "armsx2-settings.json", "gamesettings/*"), of(),
            of(new Unit("memcards/*.ps2", Kind.EITHER)), of("memcards", "bios"), of("bios/*"), of(), of(), DEFAULT),
        new Rule(of("com.github.stenzek.duckstation"), "files", of(), of("settings.ini", "gamesettings/*.ini"),
            of(), of(new Unit("memcards/*.mcd", Kind.FILE)), of("memcards", "bios"), of("bios/*"), of(),
            of("com.github.stenzek.duckstation.EmulationActivity"), DEFAULT),
        // NativeGLActivity also hosts the menu. Only a held VMU identifies a live game.
        new Rule(of("com.flycast.emulator"), "files", of(), of("emu.cfg"), of(),
            of(new Unit("data/{vmuA1}", Kind.FILE)), of(), of(), of(), of(), DEFAULT),
        new Rule(PSP, "files", of(), of("PSP/SYSTEM/ppsspp.ini"),
            of(), of(new Unit("PSP/SAVEDATA/*", Kind.DIRECTORY)), of("PSP", "PSP/SAVEDATA"), of(), of(), of(), DEFAULT),
        new Rule(MELON, "files", of(), of(), of(),
            of(new Unit("saves/*.sav", Kind.FILE)), of("saves"), of(), of(),
            of("me.magnum.melonds.ui.emulator.EmulatorActivity"), DEFAULT),
        new Rule(EX, "files", of(), of(), of(),
            of(new Unit("EmuEx/*/saves/*", Kind.EITHER)), of(), of(), of(), of(), DEFAULT));
}
