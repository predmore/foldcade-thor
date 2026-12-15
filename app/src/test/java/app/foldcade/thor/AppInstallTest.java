package app.foldcade.thor;

import static app.foldcade.thor.AppInstall.*;
import static org.junit.Assert.*;

import android.content.pm.ApplicationInfo;
import android.content.res.XmlResourceParser;
import java.io.*;
import java.lang.reflect.Proxy;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

public class AppInstallTest {
    private static final String CALLER = "app.foldcade.debug", PLUGIN = "app.foldcade.thor.debug";
    private static final String PKG = "dev.test.game", PATH = "/data/user/0/" + PLUGIN + "/cache/install-123.apk";
    private static final String SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final Identity APK = new Identity(PKG, 2, Set.of("a", "b"), 0, false);

    private static void error(String expected, ThrowingRunnable action) {
        assertEquals(expected, assertThrows(Failure.class, action).code);
    }

    @Test public void commandIsRestrictedAndOnlyInstallsHaveLongTimeout() {
        Commands.Command command = Commands.install(0, CALLER, 321, PATH);
        assertEquals("/system/bin/cat " + PATH + " | /system/bin/pm install -r -i " + CALLER + " --user 0 -S 321", command.shell);
        assertEquals(180_000, command.timeoutMs);
        assertEquals(10_000, Commands.ID.timeoutMs);
        for (String bad : new String[]{PATH + ";id", PATH + "\n", "/tmp/install-123.apk", PATH.replace("123", "../")}) {
            assertThrows(IllegalArgumentException.class, () -> Commands.install(0, CALLER, 321, bad));
        }
        assertThrows(IllegalArgumentException.class, () -> Commands.install(1, CALLER, 321, PATH));
        assertThrows(IllegalArgumentException.class, () -> Commands.install(-1, CALLER, 321, PATH));
        assertThrows(IllegalArgumentException.class, () -> Commands.install(0, "dev.other", 321, PATH));
        assertThrows(IllegalArgumentException.class, () -> Commands.install(0, CALLER + ";id", 321, PATH));
        assertThrows(IllegalArgumentException.class, () -> Commands.install(0, CALLER, 0, PATH));
        assertThrows(IllegalArgumentException.class, () -> Commands.install(0, CALLER, MAX_BYTES + 1, PATH));
    }

    @Test public void protectedTargetsAndMalformedDigestsFail() throws Exception {
        validate(PKG, CALLER, PLUGIN, SHA);
        for (String pkg : new String[]{null, CALLER, PLUGIN, "com.topjohnwu.magisk", PKG + ";id"}) {
            error("bad_request", () -> validate(pkg, CALLER, PLUGIN, SHA));
        }
        for (String sha : new String[]{null, "", SHA.toUpperCase(), SHA + "0", SHA.substring(1)}) {
            error("bad_request", () -> validate(PKG, CALLER, PLUGIN, sha));
        }
    }

    @Test public void sizeAndDigestBindExactBytes() throws Exception {
        checkSize(MAX_BYTES, Long.MAX_VALUE);
        error("bad_request", () -> checkSize(0, Long.MAX_VALUE));
        error("bad_request", () -> checkSize(MAX_BYTES + 1, Long.MAX_VALUE));
        error("no_space", () -> checkSize(1024, 2048));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] abc = {'a','b','c'};
        copy(new ByteArrayInputStream(abc), out, 3, SHA);
        assertArrayEquals(abc, out.toByteArray());
        error("digest_mismatch", () -> copy(new ByteArrayInputStream(abc), out, 4, SHA));
        error("digest_mismatch", () -> copy(new ByteArrayInputStream(abc), out, 3, "1".repeat(64)));
        error("bad_request", () -> copy(new ByteArrayInputStream(abc), out, 2, SHA));
    }

    @Test public void onlyStandaloneSignedMatchingAppsCanBeUpdated() throws Exception {
        check(PKG, APK, null);
        check(PKG, APK, APK);
        check(PKG, APK, new Identity(PKG, 1, Set.of("b", "a"), 0, false));
        error("bad_request", () -> check("dev.wrong", APK, null));
        error("bad_request", () -> check(PKG, new Identity(PKG, 2, Set.of(), 0, false), null));
        error("bad_request", () -> check(PKG, new Identity(PKG, 2, APK.signers(), 0, true), null));
        for (int flags : new int[]{ApplicationInfo.FLAG_SYSTEM, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP}) {
            error("bad_request", () -> check(PKG, APK, new Identity(PKG, 1, APK.signers(), flags, false)));
        }
        error("signer_changed", () -> check(PKG, APK, new Identity(PKG, 1, Set.of("a"), 0, false)));
        error("downgrade", () -> check(PKG, APK, new Identity(PKG, 3, APK.signers(), 0, false)));
    }

    @Test public void readBackRejectsSystemPackagesEvenWithMatchingVersionAndSigners() throws Exception {
        checkInstalled(APK, APK);
        error("failed", () -> checkInstalled(APK, null));
        for (int flags : new int[]{ApplicationInfo.FLAG_SYSTEM, ApplicationInfo.FLAG_UPDATED_SYSTEM_APP}) {
            Identity system = new Identity(PKG, APK.version(), APK.signers(), flags, false);
            error("failed", () -> checkInstalled(APK, system));
        }
    }

    @Test public void baseManifestCannotRequireSplits() throws Exception {
        scan("<application android:isSplitRequired='false'/>");
        error("bad_request", () -> scan("<application android:isSplitRequired='true'/>"));
        error("bad_request", () -> scan("<uses-split android:name='feature'/><application/>"));
    }

    // Supply the Android parser methods used by the scanner from a plain XML fixture.
    private static void scan(String body) throws Exception {
        String manifest = "<manifest xmlns:android='http://schemas.android.com/apk/res/android' package='"
            + PKG + "'>" + body + "</manifest>";
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        NodeList tags = factory.newDocumentBuilder().parse(new InputSource(new StringReader(manifest)))
            .getElementsByTagName("*");
        int[] index = {-1};
        XmlResourceParser parser = (XmlResourceParser) Proxy.newProxyInstance(
            AppInstallTest.class.getClassLoader(), new Class<?>[]{XmlResourceParser.class},
            (proxy, method, args) -> {
                if (method.getName().equals("next")) {
                    return ++index[0] < tags.getLength() ? XmlResourceParser.START_TAG : XmlResourceParser.END_DOCUMENT;
                }
                Element tag = (Element) tags.item(index[0]);
                if (method.getName().equals("getName")) return tag.getTagName();
                String ns = (String) args[0], name = (String) args[1];
                String value = tag.hasAttributeNS(ns, name) ? tag.getAttributeNS(ns, name) : null;
                return switch (method.getName()) {
                    case "getAttributeValue" -> value;
                    case "getAttributeBooleanValue" -> Boolean.parseBoolean(value);
                    default -> throw new AssertionError(method);
                };
            });
        checkManifest(parser);
    }

    @Test public void pmMustConfirmAndKnownErrorsAreMapped() throws Exception {
        checkResult(new RootRunner.Result(0, "Success\n"));
        error("failed", () -> checkResult(new RootRunner.Result(-1, "Success")));
        error("failed", () -> checkResult(new RootRunner.Result(0, "Failure")));
        error("no_space", () -> checkResult(new RootRunner.Result(1, "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]")));
        error("signer_changed", () -> checkResult(new RootRunner.Result(1, "INSTALL_FAILED_UPDATE_INCOMPATIBLE")));
        error("downgrade", () -> checkResult(new RootRunner.Result(1, "INSTALL_FAILED_VERSION_DOWNGRADE")));
    }
}
