package app.foldcade.thor;

import static app.foldcade.thor.AppAccess.*;
import static app.foldcade.thor.Commands.*;
import static org.junit.Assert.*;
import android.content.pm.ApplicationInfo;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class AppAccessTest {
    private static final String CALLER = "app.foldcade.debug", PLUGIN = "app.foldcade.thor.debug",
        APP = "dev.example.emu", HOME = "app.foldcade";

    @Test public void packageSyntaxIsBoundedAndUnambiguous() {
        assertTrue(validName("com.Example_2.app"));
        assertTrue(validName("a." + "b".repeat(253)));
        for (String bad : new String[]{null, "", "app", ".example", "app.", "a..b", "a.0b", "0a.b",
                "a.b-c", "a.b ", "a.b\n", "a.b;id", "a.b$(id)", "a." + "b".repeat(254)}) {
            assertFalse(validName(bad));
        }
    }

    @Test public void onlyCallerCanReceiveUsageAndSettings() {
        for (Grant grant : new Grant[]{Grant.USAGE, Grant.SETTINGS}) {
            assertTrue(allowed(CALLER, CALLER, PLUGIN, grant, false, null, true, 0, false));
            assertFalse(allowed(HOME, CALLER, PLUGIN, grant, false, null, true, 0, false));
        }
    }

    @Test public void filesNeedsManifestAndEnabledAppAndAllowsCaller() {
        for (String pkg : new String[]{CALLER, APP}) {
            assertTrue(allowed(pkg, CALLER, PLUGIN, Grant.FILES, false, null, true, 0, true));
            assertFalse(allowed(pkg, CALLER, PLUGIN, Grant.FILES, false, null, true, 0, false));
            assertFalse(allowed(pkg, CALLER, PLUGIN, Grant.FILES, false, null, false, 0, true));
        }
    }

    @Test public void systemAndPluginAreExcludedFromFilesStatusAndStop() {
        for (Grant grant : new Grant[]{null, Grant.FILES}) {
            for (boolean stop : new boolean[]{false, true}) {
                assertFalse(allowed(PLUGIN, CALLER, PLUGIN, grant, stop, HOME, true, 0, true));
                for (int flag : new int[]{ApplicationInfo.FLAG_SYSTEM, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP}) {
                    assertFalse(allowed(APP, CALLER, PLUGIN, grant, stop, HOME, true, flag, true));
                }
            }
        }
    }

    @Test public void stopProtectsHomeAndMagiskAndFailsClosedWithoutHome() {
        for (String pkg : new String[]{HOME, "com.topjohnwu.magisk"}) {
            assertTrue(allowed(pkg, CALLER, PLUGIN, null, false, HOME, true, 0, false));
            assertFalse(allowed(pkg, CALLER, PLUGIN, null, true, HOME, true, 0, false));
        }
        for (boolean stop : new boolean[]{false, true}) {
            assertFalse(allowed(CALLER, CALLER, PLUGIN, null, stop, HOME, true, 0, false));
            assertTrue(allowed(APP, CALLER, PLUGIN, null, stop, HOME, true, 0, false));
        }
        assertFalse(allowed(APP, CALLER, PLUGIN, null, true, null, true, 0, false));
    }

    @Test public void processMatchesOnlyPackageOrPrivateProcesses() throws Failure {
        String ps = "  UID NAME      \n0 init\n10150 other." + APP + "\n10150 " + APP + ".other\n10150 " + APP + "2:game\n";
        assertFalse(running(ps, APP, 10150));
        assertTrue(running(ps + "10150 " + APP + " \n", APP, 10150));
        assertTrue(running(ps + "10150 " + APP + ":game\n", APP, 10150));
        for (String invalid : new String[]{"", "UID NAME\n", "NAME\n" + APP, "ps: error\ninit"}) {
            assertThrows(Failure.class, () -> running(invalid, APP, 10150));
        }
    }

    @Test public void anotherUsersCopyIsNotRunning() throws Failure {
        String ps = "UID NAME\n1010150 " + APP + "\n1010150 " + APP + ":game\n";
        assertFalse(running(ps, APP, 10150));
        assertTrue(running(ps + "10150 " + APP + "\n", APP, 10150));
    }

    @Test public void uidModeTakesPrecedenceOverPackageHistory() throws Failure {
        assertTrue(allowedMode("Uid mode: MANAGE_EXTERNAL_STORAGE: allow\nMANAGE_EXTERNAL_STORAGE: default; time=+3h ago", Grant.FILES));
        assertFalse(allowedMode("Uid mode: MANAGE_EXTERNAL_STORAGE: ignore\nMANAGE_EXTERNAL_STORAGE: allow", Grant.FILES));
        assertTrue(allowedMode("GET_USAGE_STATS: allow; time=+2h ago", Grant.USAGE));
        assertFalse(allowedMode("WRITE_SETTINGS: default; time=+1d ago", Grant.SETTINGS));
        assertFalse(allowedMode("No operations.\nDefault mode: default", Grant.FILES));
        assertThrows(Failure.class, () -> allowedMode("WRITE_SETTINGS: allow", Grant.USAGE));
    }

    @Test public void grantVerifiesWriteAndSkipsExistingGrant() throws Failure {
        for (Grant grant : Grant.values()) {
            AppAccess request = new AppAccess(10, CALLER, 1010150, grant, false);
            List<Command> calls = new ArrayList<>();
            RootRunner root = command -> {
                calls.add(command);
                return new RootRunner.Result(0, grant.op + (calls.size() == 1 ? ": default" : ": allow"));
            };
            assertTrue(request.apply(root));
            assertTrue(request.apply(root));
            Command get = appOpGet(10, CALLER, grant);
            assertEquals(List.of(get, appOpAllow(10, CALLER, grant), get, get), calls);
            assertFalse(request.apply(command -> new RootRunner.Result(0, grant.op + ": ignore")));
        }
    }

    @Test public void stopFailsIfProcessSurvivesOrCommandFails() {
        AppAccess stop = new AppAccess(10, APP, 1010150, null, true);
        List<Command> calls = new ArrayList<>();
        Failure busy = assertThrows(Failure.class, () -> stop.apply(command -> {
            calls.add(command);
            return new RootRunner.Result(0, "UID NAME\n1010150 " + APP + ":game");
        }));
        assertEquals("failed", busy.code);
        assertEquals(List.of(forceStop(10, APP), PROCESSES), calls);
        calls.clear();
        assertThrows(Failure.class, () -> stop.apply(command -> {
            calls.add(command);
            return new RootRunner.Result(1, "");
        }));
        assertEquals(List.of(forceStop(10, APP)), calls);
    }
}
