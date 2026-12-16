/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import static app.foldcade.thor.Cheevos.*;
import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;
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
        map.putAll(result.files());
        return new Files(map);
    }
    /** Apply, then check the emulator reads back as signed in, and the journal holds only the token's hash. */
    private static Files signIn(Target target, Files before) throws Exception {
        Result applied = apply(target, before, USER, TOKEN);
        Files signed = after(before, applied);
        Account account = account(target, signed);
        assertEquals(Account.SIGNED_IN, account.state());
        assertEquals(USER, account.user());
        assertTrue(account.token());
        String journal = new JSONObject(applied.written()).toString();
        assertFalse(journal.contains(TOKEN));
        assertEquals(applied.written(), decode(target, new JSONObject(journal)));
        assertEquals(List.of(sha(TOKEN)), new ArrayList<>(applied.written().values()));
        // Signed in: a second sign-in writes nothing.
        assertFalse(apply(target, signed, USER, TOKEN, applied.written()).changes());
        return signed;
    }

    @Test public void aReplacementThatNeverLandsKeepsTheOldTokenFoldcades() throws Exception {
        String cfg = "cheevos_enable = \"false\"\r\ncheevos_token = \"\"\r\ncheevos_username = \"\"\r\n";
        Result first = apply(RETROARCH, files("cfg", cfg), USER, TOKEN);
        Files signed = after(files("cfg", cfg), first);
        String slot = first.written().keySet().iterator().next();
        String next = "NewTokenNewToken1";
        // The journal while a refresh is in flight: the old hash, then the new one. The write never landed.
        Map<String, String> pending = Map.of(slot, sha(TOKEN) + " " + sha(next));
        assertEquals(pending, decode(RETROARCH, new JSONObject(pending)));
        assertTrue(apply(RETROARCH, signed, USER, next, pending).changes());
        // Without the old hash the token would read as the player's, and nothing would ever be written.
        assertFalse(apply(RETROARCH, signed, USER, next, Map.of(slot, sha(next))).changes());
        assertThrows(Invalid.class, () -> decode(RETROARCH, new JSONObject(Map.of(slot,
            String.join(" ", sha("a"), sha("b"), sha("c"), sha("d"), sha("e"))))));
    }

    @Test public void onlyRetroAchievementsNamesAndTokensAreAccepted() {
        for (String ok : List.of("ab", "Player1", "A2345678901234567890")) assertTrue(ok, validUser(ok));
        for (String bad : Arrays.asList(null, "", "a", "A23456789012345678901", "two words", "name_1", "näme", "a\nb", "x=y"))
            assertFalse(String.valueOf(bad), validUser(bad));
        for (String ok : List.of(TOKEN, "A234567890123456789012345678901")) assertTrue(validToken(ok));
        for (String bad : Arrays.asList(null, "short", "A2345678901234567890123456789012", "AbCdEfGh1234567\"",
                "AbCdEfGh 12345678", "AbCdEfGh1234567\n")) assertFalse(String.valueOf(bad), validToken(bad));
    }

    @Test public void retroArchKeysLandInPlace() throws Exception {
        String cfg = "cheevos_enable = \"false\"\r\ncheevos_hardcore_mode_enable = \"true\"\r\ncheevos_token = \"\"\r\n"
            + "cheevos_username = \"\"\r\nvideo_driver = \"vulkan\"\r\n";
        Files signed = signIn(RETROARCH, files("cfg", cfg));
        assertEquals("cheevos_enable = \"true\"\r\ncheevos_hardcore_mode_enable = \"true\"\r\ncheevos_token = \""
            + TOKEN + "\"\r\ncheevos_username = \"" + USER + "\"\r\nvideo_driver = \"vulkan\"\r\n", s(signed.get("cfg")));
    }

    @Test public void missingKeysAreAdded() throws Exception {
        Files signed = signIn(RETROARCH, files("cfg", "video_driver = \"vulkan\""));
        assertEquals("video_driver = \"vulkan\"\ncheevos_username = \"" + USER + "\"\ncheevos_token = \"" + TOKEN
            + "\"\ncheevos_enable = \"true\"\n", s(signed.get("cfg")));
        assertThrows(Invalid.class, () -> apply(RETROARCH, files("cfg", "#include \"other.cfg\"\n"), USER, TOKEN));
    }

    @Test public void dolphinAndFlycastStartFromEmptyFiles() throws Exception {
        Files dolphin = signIn(DOLPHIN, files("ini", ""));
        assertEquals("[Achievements]\nUsername = " + USER + "\nApiToken = " + TOKEN + "\nEnabled = True\n", s(dolphin.get("ini")));
        Files flycast = signIn(FLYCAST, files("ini", ""));
        assertEquals("[achievements]\nUserName = " + USER + "\nToken = " + TOKEN + "\nEnabled = yes\n", s(flycast.get("ini")));
        // A section between others, CRLF, a BOM and no final newline.
        String ini = "\ufeff[Achievements]\r\nEnabled = False\r\nHardcoreEnabled = True\r\n\r\n[Other]\r\nA = 1";
        Files signed = signIn(DOLPHIN, files("ini", ini));
        assertEquals("\ufeff[Achievements]\r\nEnabled = True\r\nHardcoreEnabled = True\r\nUsername = " + USER
            + "\r\nApiToken = " + TOKEN + "\r\n\r\n[Other]\r\nA = 1", s(signed.get("ini")));
        signIn(DOLPHIN, files("ini", "[Other]\nA = 1"));
        signIn(FLYCAST, files("ini", "[config]\nPerGameVmu = yes\n\n[achievements]\nHardcoreMode = no"));
    }

    @Test public void ppssppKeepsTheTokenInItsSecretFileOnly() throws Exception {
        String ini = "[General]\r\nCheckForNewVersion = False\r\n[Achievements]\r\nAchievementsEnable = False\r\n"
            + "AchievementsChallengeMode = True\r\nAchievementsUserName = \r\nAchievementsHost = \r\n";
        Files before = files("ini", ini);
        assertEquals(Account.SIGNED_OUT, account(PPSSPP, before).state());
        Files signed = signIn(PPSSPP, before);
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
        Files signed = signIn(ARMSX2, before);
        assertEquals("[Achievements]\nUsername = " + USER + "\nToken = " + TOKEN + "\n", s(signed.get("secrets")));
        assertArrayEquals(b(base), signed.get("base"));
        assertNull(apply(ARMSX2, before, USER, TOKEN).files().get("base"));
        assertEquals(Account.MISSING, account(ARMSX2, files()).state());
        // The base layer's mirrored name counts as ARMSX2's account.
        assertEquals("Other", account(ARMSX2, files("base", base.replace("Enabled", "Username = Other\nEnabled"))).user());
        assertThrows(Invalid.class, () -> apply(ARMSX2, files("base", base.replace("Enabled", "Username = Other\nEnabled")),
            USER, TOKEN));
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
        Map<String, String> ours = apply(DOLPHIN, files("ini", ""), USER, TOKEN).written();
        CheevosSignIn.Wire wire = new CheevosSignIn.Wire(CheevosSignIn.Mode.PLAN, DOLPHIN, "org.dolphinemu.dolphinemu",
            10151, USER, TOKEN, null, ours);
        CheevosSignIn.Wire decoded = CheevosSignIn.Wire.decode(wire.encode());
        assertEquals(TOKEN, decoded.token());
        assertEquals(ours, decoded.ours());
        String tampered = wire.encode().replace("org.dolphinemu.dolphinemu", "com.flycast.emulator");
        SecurityException e = assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(tampered));
        assertFalse(String.valueOf(e.getMessage()).contains(TOKEN));
        assertNull(e.getCause());
        SecurityException parse = assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode("{" + TOKEN));
        assertFalse(String.valueOf(parse.getMessage()).contains(TOKEN));
        // Status never carries an account or a token. Apply needs the hashes it previewed.
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(wire.encode().replace("PLAN", "STATUS")));
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(wire.encode().replace("PLAN", "APPLY")));
        assertNull(CheevosSignIn.Wire.decode(new CheevosSignIn.Wire(CheevosSignIn.Mode.STATUS, DOLPHIN,
            "org.dolphinemu.dolphinemu", 10151, null, null, null, Map.of()).encode()).user());
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(new CheevosSignIn.Wire(CheevosSignIn.Mode.STATUS,
            DOLPHIN, "org.dolphinemu.dolphinemu", 10151, USER, null, null, Map.of()).encode()));
        // There's no restore.
        assertThrows(SecurityException.class, () -> CheevosSignIn.Wire.decode(wire.encode().replace("PLAN", "RESTORE")));
        SaveSession.Request request = new SaveSession.Request(SaveSession.Op.CHEEVOS, SavePath.parse(SavePath.DATA), wire.encode());
        assertFalse(request.toString().contains(TOKEN));
    }

    /** PPSSPP's INI was reset, but its token file survived: whose token it is can't be told, so it's left alone. */
    @Test public void aTokenWithoutANameIsNeverOverwrittenUnlessFoldcadeWroteIt() throws Exception {
        Files reset = files("ini", "[Achievements]\nAchievementsEnable = True\n", "dat", "TheirTheirTheir1");
        assertEquals(Account.UNKNOWN, account(PPSSPP, reset).state());
        assertThrows(Invalid.class, () -> apply(PPSSPP, reset, USER, TOKEN));
        Files dolphin = files("ini", "[Achievements]\nApiToken = TheirTheirTheir1\n");
        assertEquals(Account.UNKNOWN, account(DOLPHIN, dolphin).state());
        assertThrows(Invalid.class, () -> apply(DOLPHIN, dolphin, USER, TOKEN));
        // Foldcade's own token, after the INI lost the name: the journal proves it, so a refresh replaces it.
        Files fresh = files("ini", "[Achievements]\nAchievementsUserName = \n");
        Result first = apply(PPSSPP, fresh, USER, TOKEN);
        Files lost = new Files(new HashMap<>(Map.of("ini", fresh.get("ini"), "dat", after(fresh, first).get("dat"))));
        assertEquals(Account.UNKNOWN, account(PPSSPP, lost).state());
        assertEquals(Account.SIGNED_OUT, account(PPSSPP, lost, first.written()).state());
        Result again = apply(PPSSPP, lost, USER, "NewNewNewNew1234", first.written());
        assertEquals("NewNewNewNew1234", s(after(lost, again).get("dat")));
        assertEquals(Map.of(slot("dat", ""), sha("NewNewNewNew1234")), again.written());
    }

    /** A refreshed token replaces only Foldcade's own: the journal's hash must match what the emulator holds. */
    @Test public void aRefreshReplacesOnlyFoldcadesOwnToken() throws Exception {
        Files before = files("ini", "[Achievements]\nEnabled = False\n");
        Result applied = apply(DOLPHIN, before, USER, TOKEN);
        Files once = after(before, applied);
        Result again = apply(DOLPHIN, once, USER, "NewNewNewNew1234", applied.written());
        assertEquals("[Achievements]\nEnabled = True\nUsername = " + USER + "\nApiToken = NewNewNewNew1234\n",
            s(after(once, again).get("ini")));
        // Without the journal, the same token is the player's own, and stays.
        assertFalse(apply(DOLPHIN, once, USER, "NewNewNewNew1234").changes());
        // A journal for another token proves nothing.
        assertFalse(apply(DOLPHIN, once, USER, "NewNewNewNew1234", Map.of(slot("ini", "ApiToken"), sha("OtherOtherOther1"))).changes());
        for (Target target : ALL) {
            Files empty = target == PPSSPP ? files("ini", "[Achievements]\n") : target == ARMSX2 ? files("base", "") : files(
                target.files().get(0).id(), "");
            Map<String, String> written = apply(target, empty, USER, TOKEN).written();
            assertEquals(target.id(), 1, written.size());
            assertEquals(target.id(), sha(TOKEN), written.values().iterator().next());
        }
    }

    /**
     * Dolphin: Foldcade wrote the name, token and switch. The player then signs in there themselves, with the same
     * name. Their token is never replaced, even with Foldcade's old journal.
     */
    @Test public void aSameNameSignInInTheEmulatorIsThePlayersWhole() throws Exception {
        Files before = files("ini", "[Achievements]\nEnabled = False\n");
        Result applied = apply(DOLPHIN, before, USER, TOKEN);
        String mine = s(after(before, applied).get("ini"));
        Files relogged = files("ini", mine.replace("ApiToken = " + TOKEN, "ApiToken = TheirTheirTheir1"));
        assertEquals(Account.SIGNED_IN, account(DOLPHIN, relogged, applied.written()).state());
        assertFalse(apply(DOLPHIN, relogged, USER, TOKEN, applied.written()).changes());
        assertFalse(apply(DOLPHIN, relogged, USER, TOKEN).changes());
        // Signed in to their own token with achievements off: not even the switch changes.
        Files off = files("ini", "[Achievements]\nUsername = " + USER + "\nApiToken = TheirTheirTheir1\nEnabled = False\n");
        assertFalse(apply(DOLPHIN, off, USER, TOKEN).changes());
        // The emulator dropped the token after a failed login: the same account gets it back.
        Files dropped = files("ini", mine.replace("ApiToken = " + TOKEN, "ApiToken = "));
        assertTrue(s(apply(DOLPHIN, dropped, USER, TOKEN).files().get("ini")).contains("ApiToken = " + TOKEN));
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
        assertThrows(Invalid.class, () -> apply(PPSSPP, loggedOut, "Other", TOKEN));
        assertEquals(Account.SIGNED_IN, account(PPSSPP, files("ini", s(loggedOut.get("ini")), "dat", TOKEN)).state());
    }

    /** The journal holds only token hashes in this target's slots. Anything else is refused whole. */
    @Test public void theJournalNeverHoldsAToken() throws Exception {
        Files other = files("cfg", "cheevos_username = \"" + USER + "\"\ncheevos_token = \"TheirTheirTheir1\"\n");
        Result result = apply(RETROARCH, other, USER, TOKEN);
        assertFalse(result.changes());
        assertTrue(result.written().isEmpty());
        Files dat = files("ini", "[Achievements]\nAchievementsUserName = " + USER + "\n", "dat", "TheirTheirTheir1");
        assertNull(apply(PPSSPP, dat, USER, TOKEN).files().get("dat"));
        assertEquals(1, decode(DOLPHIN, new JSONObject().put(slot("ini", "ApiToken"), sha(TOKEN))).size());
        for (JSONObject bad : List.of(new JSONObject().put(slot("ini", "ApiToken"), TOKEN),
                new JSONObject().put(slot("ini", "Username"), sha(TOKEN)),
                new JSONObject().put(slot("cfg", "cheevos_token"), sha(TOKEN)),
                new JSONObject().put("user", USER).put("plan", new org.json.JSONArray())))
            assertThrows(bad.toString(), Invalid.class, () -> decode(DOLPHIN, bad));
    }

    /** A journal that can't be read proves nothing, so every token there counts as the player's own. */
    @Test public void anUnreadableJournalProvesNothing() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("cheevos").toFile();
        CheevosSignIn.Journal journal = new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 1, DOLPHIN);
        assertTrue(journal.ours.isEmpty());
        Map<String, String> ours = apply(DOLPHIN, files("ini", ""), USER, TOKEN).written();
        // As Journal.save writes it.
        java.io.File file = new java.io.File(root, "cheevos/org.dolphinemu.dolphinemu/1/journal.json");
        assertTrue(file.getParentFile().mkdirs());
        java.nio.file.Files.write(file.toPath(), b(new JSONObject(ours).toString()));
        assertFalse(s(java.nio.file.Files.readAllBytes(file.toPath())).contains(TOKEN));
        assertEquals(ours, new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 1, DOLPHIN).ours);
        // A plan from an earlier build, or a damaged file: no proof.
        java.nio.file.Files.write(file.toPath(), b("{\"user\":\"" + USER + "\",\"plan\":[]}"));
        assertTrue(new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 1, DOLPHIN).ours.isEmpty());
        java.nio.file.Files.write(file.toPath(), b("{"));
        assertTrue(new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 1, DOLPHIN).ours.isEmpty());
        // Another install's record goes with it.
        new CheevosSignIn.Journal(root, "org.dolphinemu.dolphinemu", 2, DOLPHIN);
        assertFalse(file.exists());
    }
}
