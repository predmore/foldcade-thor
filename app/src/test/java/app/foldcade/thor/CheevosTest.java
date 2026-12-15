/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.Cheevos.*;
import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONArray;
import org.junit.Test;

public class CheevosTest {
    private static final String USER = "FoldcadeQa", TOKEN = "AbCdEfGh12345678";

    private static byte[] b(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String s(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
    private static Files files(Object... pairs) {
        Map<String, byte[]> map = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) if (pairs[i + 1] != null) map.put((String) pairs[i], b((String) pairs[i + 1]));
        return new Files(map);
    }
    private static Files after(Files before, Result result) {
        Map<String, byte[]> map = new HashMap<>(before.bytes());
        result.files().forEach((id, bytes) -> { if (bytes == Result.DELETE) map.remove(id); else map.put(id, bytes); });
        return new Files(map);
    }
    /** Apply, check, then restore must give back every original byte. */
    private static Files roundTrip(Target target, Files before) throws Exception {
        Result applied = apply(target, before, USER, TOKEN);
        Files signed = after(before, applied);
        Account account = account(target, signed);
        assertEquals(Account.SIGNED_IN, account.state());
        assertEquals(USER, account.user());
        assertTrue(account.token());
        // The plan survives the journal and never holds the token.
        JSONArray json = encode(applied.plan());
        assertFalse(json.toString().contains(TOKEN));
        List<FilePlan> plan = decode(target, new JSONArray(json.toString()));
        Files restored = after(signed, restore(target, signed, USER, plan));
        assertEquals(before.bytes().keySet(), restored.bytes().keySet());
        for (String id : before.bytes().keySet()) assertArrayEquals(id, before.get(id), restored.get(id));
        return signed;
    }

    @Test public void onlyRetroAchievementsNamesAndTokensAreAccepted() {
        for (String ok : List.of("ab", "Player1", "A2345678901234567890")) assertTrue(ok, validUser(ok));
        for (String bad : Arrays.asList(null, "", "a", "A23456789012345678901", "two words", "name_1", "näme", "a\nb", "x=y"))
            assertFalse(String.valueOf(bad), validUser(bad));
        for (String ok : List.of(TOKEN, "A234567890123456789012345678901")) assertTrue(validToken(ok));
        for (String bad : Arrays.asList(null, "short", "A2345678901234567890123456789012", "AbCdEfGh1234567\"",
                "AbCdEfGh 12345678", "AbCdEfGh1234567\n")) assertFalse(String.valueOf(bad), validToken(bad));
    }

    @Test public void retroArchKeysLandInPlaceAndComeBackByteExact() throws Exception {
        String cfg = "cheevos_enable = \"false\"\r\ncheevos_hardcore_mode_enable = \"true\"\r\ncheevos_token = \"\"\r\n"
            + "cheevos_username = \"\"\r\nvideo_driver = \"vulkan\"\r\n";
        Files signed = roundTrip(RETROARCH, files("cfg", cfg));
        assertEquals("cheevos_enable = \"true\"\r\ncheevos_hardcore_mode_enable = \"true\"\r\ncheevos_token = \""
            + TOKEN + "\"\r\ncheevos_username = \"" + USER + "\"\r\nvideo_driver = \"vulkan\"\r\n", s(signed.get("cfg")));
    }

    @Test public void missingKeysAreAddedAndRemovedAgain() throws Exception {
        Files signed = roundTrip(RETROARCH, files("cfg", "video_driver = \"vulkan\""));
        assertEquals("video_driver = \"vulkan\"\ncheevos_username = \"" + USER + "\"\ncheevos_token = \"" + TOKEN
            + "\"\ncheevos_enable = \"true\"\n", s(signed.get("cfg")));
        assertThrows(Invalid.class, () -> apply(RETROARCH, files("cfg", "#include \"other.cfg\"\n"), USER, TOKEN));
    }

    @Test public void dolphinAndFlycastStartFromEmptyFiles() throws Exception {
        Files dolphin = roundTrip(DOLPHIN, files("ini", ""));
        assertEquals("[Achievements]\nUsername = " + USER + "\nApiToken = " + TOKEN + "\nEnabled = True\n", s(dolphin.get("ini")));
        Files flycast = roundTrip(FLYCAST, files("ini", ""));
        assertEquals("[achievements]\nUserName = " + USER + "\nToken = " + TOKEN + "\nEnabled = yes\n", s(flycast.get("ini")));
        // A section between others, CRLF, a BOM and no final newline.
        String ini = "\ufeff[Achievements]\r\nEnabled = False\r\nHardcoreEnabled = True\r\n\r\n[Other]\r\nA = 1";
        Files signed = roundTrip(DOLPHIN, files("ini", ini));
        assertEquals("\ufeff[Achievements]\r\nEnabled = True\r\nHardcoreEnabled = True\r\nUsername = " + USER
            + "\r\nApiToken = " + TOKEN + "\r\n\r\n[Other]\r\nA = 1", s(signed.get("ini")));
        roundTrip(DOLPHIN, files("ini", "[Other]\nA = 1"));
        roundTrip(FLYCAST, files("ini", "[config]\nPerGameVmu = yes\n\n[achievements]\nHardcoreMode = no"));
    }

    @Test public void ppssppKeepsTheTokenInItsSecretFileOnly() throws Exception {
        String ini = "[General]\r\nCheckForNewVersion = False\r\n[Achievements]\r\nAchievementsEnable = False\r\n"
            + "AchievementsChallengeMode = True\r\nAchievementsUserName = \r\nAchievementsHost = \r\n";
        Files before = files("ini", ini);
        assertEquals(Account.SIGNED_OUT, account(PPSSPP, before).state());
        Files signed = roundTrip(PPSSPP, before);
        assertEquals(TOKEN, s(signed.get("dat")));
        assertFalse(s(signed.get("ini")).contains(TOKEN));
        assertTrue(s(signed.get("ini")).contains("AchievementsUserName = " + USER + "\r\n"));
        assertTrue(s(signed.get("ini")).contains("AchievementsEnable = True\r\n"));
        // Hardcore is never touched.
        assertTrue(s(signed.get("ini")).contains("AchievementsChallengeMode = True\r\n"));
        // The same account with a token of its own: it's the player's sign-in, and nothing changes, not even the switch.
        assertFalse(apply(PPSSPP, files("ini", ini.replace("AchievementsUserName = ", "AchievementsUserName = " + USER),
            "dat", "OldOldOldOld1234"), USER, TOKEN).changes());
    }

    @Test public void armsx2WritesOnlyTheSecretsLayer() throws Exception {
        String base = "[UI]\nX = 1\n\n[Achievements]\nEnabled = true\nChallengeMode = false\n";
        Files before = files("base", base);
        Files signed = roundTrip(ARMSX2, before);
        assertEquals("[Achievements]\nUsername = " + USER + "\nToken = " + TOKEN + "\n", s(signed.get("secrets")));
        assertArrayEquals(b(base), signed.get("base"));
        assertEquals(Account.MISSING, account(ARMSX2, files()).state());
        // ARMSX2 copies the name into its base INI at the next start. Restore takes that copy back too.
        Result applied = apply(ARMSX2, before, USER, TOKEN);
        Files started = after(before, applied);
        String mirrored = base.replace("ChallengeMode = false\n", "ChallengeMode = false\nUsername = " + USER + "\n");
        started = new Files(new HashMap<>(Map.of("secrets", started.get("secrets"), "base", b(mirrored))));
        Files restored = after(started, restore(ARMSX2, started, USER, decode(ARMSX2, new JSONArray(encode(applied.plan()).toString()))));
        assertArrayEquals(b(base), restored.get("base"));
        assertNull(restored.get("secrets"));
        // A name that was there first stays.
        Files had = files("base", mirrored);
        Result same = apply(ARMSX2, had, USER, TOKEN);
        assertEquals(1, same.plan().size());
        assertArrayEquals(b(mirrored), after(after(had, same), restore(ARMSX2, after(had, same), USER, same.plan())).get("base"));
        // The base layer's mirrored name counts as ARMSX2's account.
        assertEquals("Other", account(ARMSX2, files("base", base.replace("Enabled", "Username = Other\nEnabled"))).user());
    }

    @Test public void anotherAccountIsNeverReplaced() throws Exception {
        Files other = files("cfg", "cheevos_username = \"SomeoneElse\"\ncheevos_token = \"\"\n");
        assertEquals("SomeoneElse", account(RETROARCH, other).user());
        assertFalse(eligible(account(RETROARCH, other), USER));
        assertThrows(Invalid.class, () -> apply(RETROARCH, other, USER, TOKEN));
        // The same account in another case is the same account: only the missing token is added.
        Files same = files("cfg", "cheevos_username = \"foldcadeqa\"\ncheevos_token = \"\"\ncheevos_enable = \"true\"\n");
        Result result = apply(RETROARCH, same, USER, TOKEN);
        assertEquals("cheevos_username = \"foldcadeqa\"\ncheevos_token = \"" + TOKEN + "\"\ncheevos_enable = \"true\"\n",
            s(result.files().get("cfg")));
        // Already signed in with this token: nothing to write.
        assertFalse(apply(RETROARCH, after(same, result), USER, TOKEN).changes());
        // Unreadable layouts are never edited.
        for (String bad : List.of("[Achievements]\nUsername = a\n[achievements]\n", "[Achievements]\nusername = x\n",
                "[Achievements]\nUsername = a\nUsername = b\n", "[Achievements\n")) {
            assertEquals(bad, Account.UNKNOWN, account(DOLPHIN, files("ini", bad)).state());
            assertThrows(Invalid.class, () -> apply(DOLPHIN, files("ini", bad), USER, TOKEN));
        }
        assertEquals(Account.MISSING, account(DOLPHIN, files()).state());
    }

    @Test public void restoreLeavesWhatThePlayerChangedSince() throws Exception {
        Files before = files("ini", "[Achievements]\nEnabled = False\n");
        Result applied = apply(DOLPHIN, before, USER, TOKEN);
        String signed = s(applied.files().get("ini"));
        // The emulator dropped the token after a failed login. Username and Enabled still come back.
        Files dropped = files("ini", signed.replace("ApiToken = " + TOKEN, "ApiToken = "));
        assertEquals("[Achievements]\nEnabled = False\nApiToken = \n", s(restore(DOLPHIN, dropped, USER, applied.plan()).files().get("ini")));
        // Signed in again in the emulator itself, with a token of its own: hands off, even for the same name.
        Files relogged = files("ini", signed.replace("ApiToken = " + TOKEN, "ApiToken = TheirTheirTheir1"));
        assertFalse(restore(DOLPHIN, relogged, USER, applied.plan()).changes());
        Files ppsspp = after(files("ini", "[Achievements]\nAchievementsUserName = \n"), apply(PPSSPP,
            files("ini", "[Achievements]\nAchievementsUserName = \n"), USER, TOKEN));
        List<FilePlan> pspPlan = apply(PPSSPP, files("ini", "[Achievements]\nAchievementsUserName = \n"), USER, TOKEN).plan();
        Files theirDat = new Files(new HashMap<>(Map.of("ini", ppsspp.get("ini"), "dat", b("TheirTheirTheir1"))));
        assertFalse(restore(PPSSPP, theirDat, USER, pspPlan).changes());
        // Signed out in PPSSPP, which deletes the token file: the name and switch Foldcade set come back.
        Files loggedOut = new Files(new HashMap<>(Map.of("ini", ppsspp.get("ini"))));
        assertEquals("[Achievements]\nAchievementsUserName = \n", s(restore(PPSSPP, loggedOut, USER, pspPlan).files().get("ini")));
        // Signed in to another account in the emulator: nothing is restored.
        Files switched = files("ini", signed.replace("Username = " + USER, "Username = Other"));
        assertFalse(restore(DOLPHIN, switched, USER, applied.plan()).changes());
        // A later sign-in keeps the first original, so restore reaches the player's value.
        Files once = after(before, applied);
        Result again = apply(DOLPHIN, once, USER, "NewNewNewNew1234", applied.plan());
        assertTrue(s(after(once, again).get("ini")).contains("ApiToken = NewNewNewNew1234"));
        List<FilePlan> merged = merge(applied.plan(), again.plan());
        Files twice = after(once, again);
        assertArrayEquals(before.get("ini"), after(twice, restore(DOLPHIN, twice, USER, merged)).get("ini"));
        // A token the emulator itself wrote since is the player's, and is what restore keeps.
        Files theirs = files("ini", s(once.get("ini")).replace(TOKEN, "TheirTheirTheir1"));
        Result mine = apply(DOLPHIN, theirs, USER, TOKEN);
        Files back = after(after(theirs, mine), restore(DOLPHIN, after(theirs, mine), USER, merge(applied.plan(), mine.plan())));
        assertTrue(s(back.get("ini")).contains("ApiToken = TheirTheirTheir1"));
    }

    @Test public void plansAreCheckedAgainstTheTarget() throws Exception {
        String foreign = "[{\"file\":\"ini\",\"created\":false,\"section\":false,\"newline\":false,"
            + "\"keys\":[{\"name\":\"Core\",\"after\":\"x\"}]}]";
        assertThrows(Invalid.class, () -> decode(DOLPHIN, new JSONArray(foreign)));
        String clear = foreign.replace("Core", "ApiToken").replace("\"x\"", "\"plain\"");
        assertThrows(Invalid.class, () -> decode(DOLPHIN, new JSONArray(clear)));
        // ARMSX2's base INI only ever holds the name it copied, never a value Foldcade wrote.
        String base = foreign.replace("\"ini\"", "\"base\"").replace("Core", "Username").replace("\"x\"", "\"FoldcadeQa\"");
        assertEquals(1, decode(ARMSX2, new JSONArray(base)).size());
        String replaced = base.replace("\"after\"", "\"before\":\"Other\",\"after\"");
        assertThrows(Invalid.class, () -> decode(ARMSX2, new JSONArray(replaced)));
    }

    @Test public void armsx2DataFolderComesFromItsOwnPreference() {
        String files = "/data/media/0/Android/data/com.armsx2/files";
        String prefs = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <string name=\"systemDir\">%s</string>\n"
            + "    <boolean name=\"memcard.perGame\" value=\"false\" />\n</map>\n";
        assertEquals("/data/media/0/ARMSX2", armsRoot(b(String.format(prefs, "/storage/emulated/0/ARMSX2")), "com.armsx2"));
        assertEquals(files, armsRoot(b("<map />"), "com.armsx2"));
        assertEquals(files, armsRoot(b(String.format(prefs, "/storage/emulated/0/Android/data/com.armsx2/files")), "com.armsx2"));
        for (String bad : List.of("/storage/emulated/0/../data", "/storage/emulated/0/Android/data/other/files",
                "content://x", "/data/data/com.armsx2", "/storage/emulated/0/", "/storage/emulated/0//x"))
            assertNull(bad, armsRoot(b(String.format(prefs, bad)), "com.armsx2"));
        assertNull(armsRoot(b("<!DOCTYPE map [<!ENTITY x \"y\">]><map/>"), "com.armsx2"));
    }

    @Test public void wireRequestsAreStrictAndNeverEcho() throws Exception {
        CheevosSignIn.Wire wire = new CheevosSignIn.Wire(CheevosSignIn.Mode.PLAN, DOLPHIN, "org.dolphinemu.dolphinemu",
            10151, USER, null, TOKEN, null, null);
        assertEquals(TOKEN, CheevosSignIn.Wire.decode(wire.encode()).token());
        String tampered = wire.encode().replace("org.dolphinemu.dolphinemu", "com.flycast.emulator");
        SecurityException e = assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(tampered));
        assertFalse(String.valueOf(e.getMessage()).contains(TOKEN));
        assertNull(e.getCause());
        SecurityException parse = assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode("{" + TOKEN));
        assertFalse(String.valueOf(parse.getMessage()).contains(TOKEN));
        // Status never carries a token. Apply needs the hashes it previewed.
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(wire.encode().replace("PLAN", "STATUS")));
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(wire.encode().replace("PLAN", "APPLY")));
        SaveSession.Request request = new SaveSession.Request(SaveSession.Op.CHEEVOS, SavePath.parse(SavePath.DATA), wire.encode());
        assertFalse(request.toString().contains(TOKEN));
        // A journal travels with its owner. A restore needs both, and a sign-in never names one.
        List<FilePlan> plan = apply(DOLPHIN, files("ini", ""), USER, TOKEN).plan();
        CheevosSignIn.Wire restore = new CheevosSignIn.Wire(CheevosSignIn.Mode.RESTORE, DOLPHIN, "org.dolphinemu.dolphinemu",
            10151, "Bob", USER, null, Map.of("ini", ""), plan);
        assertEquals(USER, CheevosSignIn.Wire.decode(restore.encode()).owner());
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(new CheevosSignIn.Wire(CheevosSignIn.Mode.RESTORE,
            DOLPHIN, "org.dolphinemu.dolphinemu", 10151, "Bob", null, null, Map.of("ini", ""), plan).encode()));
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(new CheevosSignIn.Wire(CheevosSignIn.Mode.PLAN,
            DOLPHIN, "org.dolphinemu.dolphinemu", 10151, USER, USER, TOKEN, null, plan).encode()));
        assertEquals(1, CheevosSignIn.Wire.decode(new CheevosSignIn.Wire(CheevosSignIn.Mode.PLAN, DOLPHIN,
            "org.dolphinemu.dolphinemu", 10151, USER, null, TOKEN, null, plan).encode()).plan().size());
    }

    // ---- Review findings ----

    /** Alice chose Only Foldcade, so RetroArch keeps her. Bob signs in to Foldcade, then signs out everywhere. */
    @Test public void restoreOnlyUndoesTheAccountAskingForIt() throws Exception {
        Files before = files("cfg", "video_driver = \"vulkan\"\n");
        Result alice = apply(RETROARCH, before, "Alice", TOKEN);
        Files signed = after(before, alice);
        // Bob's sign-in never replaces Alice's.
        assertFalse(eligible(account(RETROARCH, signed), "Bob"));
        assertFalse(restore(RETROARCH, signed, "Alice", "Bob", alice.plan()).changes());
        // Only Alice, in any case, can undo her own.
        assertArrayEquals(before.get("cfg"), after(signed, restore(RETROARCH, signed, "Alice", "alice", alice.plan())).get("cfg"));
        assertFalse(restore(RETROARCH, signed, "Alice", null, alice.plan()).changes());
        // RetroArch still holds what Foldcade signed in for Alice, so her record stays for when she's back.
        assertFalse(theirs(RETROARCH, signed, "Alice", alice.plan()));
        // The plugin only offers or runs a restore for the journal's own account.
        java.io.File root = java.nio.file.Files.createTempDirectory("cheevos").toFile();
        CheevosSignIn.Journal journal = new CheevosSignIn.Journal(root, "com.retroarch.aarch64", 1, RETROARCH);
        assertFalse(CheevosSignIn.mine(journal, "Alice"));
        journal.user = "Alice";
        journal.plan = alice.plan();
        assertFalse(CheevosSignIn.mine(journal, "Bob"));
        assertFalse(CheevosSignIn.mine(journal, null));
        assertTrue(CheevosSignIn.mine(journal, "alice"));
    }

    /** PPSSPP's INI was reset, but its token file survived: whose token it is can't be told, so it's left alone. */
    @Test public void aTokenWithoutANameIsNeverOverwrittenUnlessFoldcadeWroteIt() throws Exception {
        Files reset = files("ini", "[Achievements]\nAchievementsEnable = True\n", "dat", "TheirTheirTheir1");
        assertEquals(Account.UNKNOWN, account(PPSSPP, reset).state());
        assertThrows(Invalid.class, () -> apply(PPSSPP, reset, USER, TOKEN));
        Files dolphin = files("ini", "[Achievements]\nApiToken = TheirTheirTheir1\n");
        assertEquals(Account.UNKNOWN, account(DOLPHIN, dolphin).state());
        assertThrows(Invalid.class, () -> apply(DOLPHIN, dolphin, USER, TOKEN));
        // Foldcade's own token, after the INI lost the name: the journal proves it, so it's replaced and restorable.
        Files fresh = files("ini", "[Achievements]\nAchievementsUserName = \n");
        Result first = apply(PPSSPP, fresh, USER, TOKEN);
        Files lost = new Files(new HashMap<>(Map.of("ini", fresh.get("ini"), "dat", after(fresh, first).get("dat"))));
        assertEquals(Account.SIGNED_OUT, account(PPSSPP, lost, first.plan()).state());
        Result again = apply(PPSSPP, lost, USER, "NewNewNewNew1234", first.plan());
        assertEquals("NewNewNewNew1234", s(after(lost, again).get("dat")));
        List<FilePlan> merged = merge(first.plan(), again.plan());
        Files signed = after(lost, again);
        Files restored = after(signed, restore(PPSSPP, signed, USER, merged));
        assertNull(restored.get("dat"));
        assertArrayEquals(fresh.get("ini"), restored.get("ini"));
    }

    /**
     * Dolphin: Foldcade wrote the name, token and switch. The player then signs in there themselves, with the same
     * name. Their token is never replaced, and no restore takes back part of their account.
     */
    @Test public void aSameNameSignInInTheEmulatorIsThePlayersWhole() throws Exception {
        Files before = files("ini", "[Achievements]\nEnabled = False\n");
        Result applied = apply(DOLPHIN, before, USER, TOKEN);
        String mine = s(after(before, applied).get("ini"));
        Files relogged = files("ini", mine.replace("ApiToken = " + TOKEN, "ApiToken = TheirTheirTheir1"));
        assertTrue(theirs(DOLPHIN, relogged, USER, applied.plan()));
        assertEquals(Account.SIGNED_IN, account(DOLPHIN, relogged, applied.plan()).state());
        // The next launch: nothing to write, even with the old record as proof of Foldcade's token.
        assertFalse(apply(DOLPHIN, relogged, USER, TOKEN, applied.plan()).changes());
        assertFalse(apply(DOLPHIN, relogged, USER, TOKEN).changes());
        // A restore with the old record leaves the whole account: name, their token, and achievements on.
        assertFalse(restore(DOLPHIN, relogged, USER, applied.plan()).changes());
        assertEquals("[Achievements]\nEnabled = True\nUsername = " + USER + "\nApiToken = TheirTheirTheir1\n", s(relogged.get("ini")));
        // A different name in the emulator is theirs too.
        assertTrue(theirs(DOLPHIN, files("ini", mine.replace("Username = " + USER, "Username = Other")), USER, applied.plan()));
        // Untouched, Foldcade's sign-in is its own, and restore takes back the whole account.
        assertFalse(theirs(DOLPHIN, after(before, applied), USER, applied.plan()));
        assertArrayEquals(before.get("ini"), after(after(before, applied), restore(DOLPHIN, after(before, applied), USER,
            applied.plan())).get("ini"));
    }

    /**
     * A token of the player's own, even with achievements off, gets nothing: had Foldcade turned the switch on, a
     * plan with no token in it couldn't tell a later sign-in of theirs, and restore would turn achievements off on it.
     */
    @Test public void everyPlanHoldsTheTokenSoRestoreSeesALaterSignIn() throws Exception {
        Files own = files("ini", "[Achievements]\nUsername = " + USER + "\nApiToken = TheirTheirTheir1\nEnabled = False\n");
        assertFalse(apply(DOLPHIN, own, USER, TOKEN).changes());
        for (Target target : ALL) {
            Files empty = target == PPSSPP ? files("ini", "[Achievements]\n") : target == ARMSX2 ? files("base", "") : files(
                target.files().get(0).id(), "");
            boolean token = false;
            for (FilePlan file : apply(target, empty, USER, TOKEN).plan())
                for (KeyPlan key : file.keys()) token |= key.after().startsWith("#");
            assertTrue(target.id(), token);
        }
    }

    /** PPSSPP's logout clears the token and keeps the name: that's signed out, still named. */
    @Test public void aNameWithoutATokenIsSignedOut() throws Exception {
        Files loggedOut = files("ini", "[Achievements]\nAchievementsUserName = " + USER + "\nAchievementsEnable = True\n");
        Account account = account(PPSSPP, loggedOut);
        assertEquals(Account.SIGNED_OUT, account.state());
        assertEquals(USER, account.user());
        assertFalse(account.token());
        // The same account fills the token back in. Another never replaces the name.
        assertEquals(TOKEN, s(apply(PPSSPP, loggedOut, USER, TOKEN).files().get("dat")));
        assertFalse(eligible(account, "Other"));
        assertEquals(Account.SIGNED_IN, account(PPSSPP, files("ini", s(loggedOut.get("ini")), "dat", TOKEN)).state());
    }

    /** A journal never holds a token: another token is never replaced, and a plan with one is refused. */
    @Test public void theJournalNeverHoldsAToken() throws Exception {
        Files other = files("cfg", "cheevos_username = \"" + USER + "\"\ncheevos_token = \"TheirTheirTheir1\"\n");
        Result result = apply(RETROARCH, other, USER, TOKEN);
        assertFalse(result.changes());
        assertTrue(result.plan().isEmpty());
        Files dat = files("ini", "[Achievements]\nAchievementsUserName = " + USER + "\n", "dat", "TheirTheirTheir1");
        assertNull(apply(PPSSPP, dat, USER, TOKEN).files().get("dat"));
        String leaked = "[{\"file\":\"ini\",\"created\":false,\"section\":false,\"newline\":false,"
            + "\"keys\":[{\"name\":\"ApiToken\",\"before\":\"TheirTheirTheir1\",\"after\":\"" + sha(TOKEN) + "\"}]}]";
        assertThrows(Invalid.class, () -> decode(DOLPHIN, new JSONArray(leaked)));
        String raw = "[{\"file\":\"dat\",\"created\":false,\"section\":false,\"newline\":false,"
            + "\"keys\":[{\"name\":\"\",\"before\":\"" + Base64.getEncoder().encodeToString(b("TheirTheirTheir1"))
            + "\",\"after\":\"" + sha(TOKEN) + "\"}]}]";
        assertThrows(Invalid.class, () -> decode(PPSSPP, new JSONArray(raw)));
        assertEquals(1, decode(DOLPHIN, new JSONArray(leaked.replace("TheirTheirTheir1", ""))).size());
    }

    /** A restore that finds the settings unreadable fails, and keeps the record: the host then keeps the account. */
    @Test public void anUnreadableRestoreKeepsTheRecord() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("cheevos").toFile();
        List<FilePlan> plan = apply(RETROARCH, files("cfg", ""), USER, TOKEN).plan();
        java.io.File file = new java.io.File(root, "cheevos/com.retroarch.aarch64/1/journal.json");
        assertTrue(file.getParentFile().mkdirs());
        java.nio.file.Files.write(file.toPath(), b(new org.json.JSONObject().put("user", USER).put("plan", encode(plan)).toString()));
        CheevosSignIn.Journal journal = new CheevosSignIn.Journal(root, "com.retroarch.aarch64", 1, RETROARCH);
        assertTrue(CheevosSignIn.mine(journal, USER));
        Failure failed = assertThrows(Failure.class, () -> CheevosSignIn.nothingToRestore(journal, Account.UNKNOWN));
        assertEquals("failed", failed.code);
        assertTrue(CheevosSignIn.mine(new CheevosSignIn.Journal(root, "com.retroarch.aarch64", 1, RETROARCH), USER));
        // Readable, with nothing of Foldcade's left: the player changed it all, so the record goes.
        CheevosSignIn.nothingToRestore(journal, Account.SIGNED_OUT);
        assertFalse(CheevosSignIn.mine(new CheevosSignIn.Journal(root, "com.retroarch.aarch64", 1, RETROARCH), USER));
    }

    /** A journal from an earlier build that held a token is refused, and deleted, never kept on disk. */
    @Test public void aRefusedJournalIsDeleted() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("cheevos").toFile();
        java.io.File file = new java.io.File(root, "cheevos/org.dolphinemu.dolphinemu/1/journal.json");
        assertTrue(file.getParentFile().mkdirs());
        String leaked = "{\"user\":\"" + USER + "\",\"plan\":[{\"file\":\"ini\",\"created\":false,\"section\":false,"
            + "\"newline\":false,\"keys\":[{\"name\":\"ApiToken\",\"before\":\"TheirTheirTheir1\",\"after\":\""
            + sha(TOKEN) + "\"}]}]}";
        java.nio.file.Files.write(file.toPath(), b(leaked));
        CheevosSignIn.Journal journal = new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 1, DOLPHIN);
        assertFalse(journal.has());
        assertFalse(file.exists());
        // A damaged file that can't even be parsed is only ignored: it may be a read that failed.
        java.nio.file.Files.write(file.toPath(), b("{"));
        assertFalse(new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 1, DOLPHIN).has());
        assertTrue(file.exists());
    }
}
