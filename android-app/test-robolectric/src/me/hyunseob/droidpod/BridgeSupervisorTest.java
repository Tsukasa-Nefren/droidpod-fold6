package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * How BridgeService runs tsfunnel and tells it about the network: what it
 * hands the process it launches, which of the lines the process prints it
 * acts on, what it does when the process ends, and what it sends when
 * Android reports a change of the network.
 *
 * tsfunnel here is a shell script that writes down what it was given and
 * prints lines when the test tells it to.
 */
@RunWith(RobolectricTestRunner.class)
public class BridgeSupervisorTest {
    private static final String BASE = "https://pixel.tail1234.ts.net";
    /** A fixed place, because the service puts the path in its status when the binary is missing. */
    private static final File LIB = new File("/tmp/droidpod-test-native");
    private static final File RUN = new File("/tmp/droidpod-test-run");

    private final TimeZone zone = TimeZone.getDefault();

    @After
    public void zoneBack() throws Exception {
        TimeZone.setDefault(zone);
        OnlyOne.give();
    }

    @Before
    public void freshInstall() throws Exception {
        OnlyOne.take();
        TestApp.reset();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        for (File dir : new File[] {LIB, RUN}) {
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();
            dir.mkdirs();
        }
    }

    @Test
    public void launch() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
        TestApp.prefs().edit()
                .putString(Prefs.KEY_HOSTNAME, "pixel")
                .putString(Prefs.KEY_AUTHKEY, "tskey-auth-example")
                .commit();
        Set<Thread> before = Thread.getAllStackTraces().keySet();

        log.title("the service starts and the tsfunnel binary is not there");
        b.running(true).startSupervisor();
        await("the status to say the binary is missing",
                () -> BridgeState.get().lastStatus.startsWith("Missing libtsfunnel.so"));
        log.effects();

        log.title("the binary is there: the next try, 5 seconds after the last, launches it");
        installFakeTsfunnel();
        await("the first launch", () -> new File(RUN, "started.1").exists());
        log.effects();
        log.text(given(1));

        log.title("tsfunnel prints lines: only those with this launch's tag count, from either stream");
        new File(RUN, "go.1").createNewFile();
        await("the last line to be read", () -> BridgeState.get().lastStatus.startsWith("Serving MCP"));
        log.effects();

        log.title("the process ends with code 7");
        new File(RUN, "exit.1").createNewFile();
        await("the status to say it stopped",
                () -> BridgeState.get().lastStatus.startsWith("Tailscale process stopped"));
        log.effects();

        log.title("3 seconds later it is launched again, with what the settings say by then");
        TestApp.prefs().edit()
                .putString(Prefs.KEY_HOSTNAME, "pixel-two")
                .remove(Prefs.KEY_AUTHKEY)
                .putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET)
                .putBoolean(Prefs.KEY_PAUSED, true)
                .commit();
        await("the second launch", () -> new File(RUN, "started.2").exists());
        log.effects();
        log.text(given(2));

        log.title("the service stops: the loop ends after the process does");
        b.running(false);
        new File(RUN, "go.2").createNewFile();
        new File(RUN, "exit.2").createNewFile();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
            t.join(20_000);
            if (t.isAlive()) throw new AssertionError("the loop did not end");
        }
        log.effects();
        log.text("  launches: " + new String(Files.readAllBytes(new File(RUN, "count").toPath()),
                StandardCharsets.UTF_8).trim() + "\n");
        Golden.check("supervisor-launch", log.text());
    }

    @Test
    public void aModeChosenDuringTheLaunchIsApplied() throws Exception {
        changedDuringTheLaunch(b -> BridgeService.setNetworkMode(TestApp.app(), Prefs.MODE_TAILNET), "tailnet pixel key-1");
        assertFalse("the diagnostics show no Funnel start", TestApp.app()
                .getSharedPreferences("connection_history", Context.MODE_PRIVATE).getAll().containsValue("FUNNEL_START"));
    }

    @Test
    public void aHostnameSetDuringTheLaunchIsApplied() throws Exception {
        changedDuringTheLaunch(b -> b.service.onStartCommand(
                new Intent().putExtra(Prefs.KEY_HOSTNAME, "pixel-two"), 0, 1), "funnel pixel-two key-1");
    }

    @Test
    public void anAuthKeySetDuringTheLaunchIsApplied() throws Exception {
        changedDuringTheLaunch(b -> b.service.onStartCommand(
                new Intent().putExtra(Prefs.KEY_AUTHKEY, "key-2"), 0, 1), "funnel pixel key-2");
    }

    /** What onDestroy does, at the moment in which there is no process to stop yet. */
    @Test
    public void aServiceThatStopsDuringTheLaunchLeavesNoProcess() throws Exception {
        changedDuringTheLaunch(b -> {
            b.running(false);
            b.service.supervisor.restartTsProcess();
        }, null);
    }

    /**
     * Makes a change after the loop has read the settings and before it knows the process it starts, then
     * expects a process with what the settings say now, at once and as the only one (none for null).
     */
    private static void changedDuringTheLaunch(Consumer<Bridge> change, String want) throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_HOSTNAME, "pixel").putString(Prefs.KEY_AUTHKEY, "key-1").commit();
        File runs = new File(RUN, "runs");
        runs.createNewFile();
        File bin = new File(LIB, "libtsfunnel.so");
        Files.write(bin.toPath(), ("#!/bin/sh\necho \"$$ $TS_MODE $TS_HOSTNAME $TS_AUTHKEY\" >> " + runs + "\nexec sleep 30\n")
                .getBytes(StandardCharsets.UTF_8));
        if (!bin.setExecutable(true)) throw new AssertionError("cannot make the fake tsfunnel executable");
        Bridge b = new Bridge(new Transcript());
        b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
        TestApp.running(b.service);
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        long[] changedAt = new long[1];
        PrintStream log = ShadowLog.stream;
        ShadowLog.stream = new PrintStream(new ByteArrayOutputStream()) {
            @Override
            public void println(String line) {
                if (changedAt[0] != 0 || !line.contains("Launching ")) return;
                changedAt[0] = System.currentTimeMillis();
                change.accept(b);
            }
        };
        try {
            b.running(true).startSupervisor();
            if (want != null) {
                await("a process with the new settings", () -> last(runs).endsWith(" " + want));
                long took = System.currentTimeMillis() - changedAt[0];
                assertTrue("without the 3 seconds after a process that ended by itself: " + took, took < 3000);
                assertEquals(want.startsWith("funnel"), BridgeState.get().childFunnel);
                assertNotEquals(0L, BridgeState.get().childStartedAt);
            } else {
                Thread.sleep(1500);
                assertEquals(0L, BridgeState.get().childStartedAt);
            }
            List<String> all = Files.readAllLines(runs.toPath(), StandardCharsets.UTF_8);
            for (String run : all) {
                boolean current = want != null && run.equals(all.get(all.size() - 1));
                assertEquals(all + " " + run, current, new File("/proc/" + run.split(" ")[0]).exists());
            }
        } finally {
            ShadowLog.stream = log;
            b.running(false);
            b.service.supervisor.restartTsProcess();
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
                t.join(20_000);
                if (t.isAlive()) throw new AssertionError("the loop did not end");
            }
        }
    }

    private static String last(File lines) throws Exception {
        List<String> all = Files.readAllLines(lines.toPath(), StandardCharsets.UTF_8);
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    /** How tsfunnel answers an update after which it has rebound its connections. */
    private static final String REBOUND = "{\"ok\":true,\"online\":true,\"rebound\":true}";

    /** A phone whose default network the test changes, with the callbacks Android makes for it, in their order. */
    private static final class Phone implements AutoCloseable {
        final ConnectivityManager cm = TestApp.app().getSystemService(ConnectivityManager.class);
        final NetworkInfo wifi = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        final NetworkInfo mobile = cm.getNetworkInfo(ConnectivityManager.TYPE_MOBILE);
        final Bridge bridge = new Bridge(new Transcript()).running(true);
        final FakeTsfunnel tsfunnel = new FakeTsfunnel().answer("/control/network", 200, REBOUND);
        final ConnectivityManager.NetworkCallback android;

        Phone() throws Exception {
            bridge.service.supervisor.registerNetworkCallback();
            android = shadowOf(cm).getNetworkCallbacks().iterator().next();
        }

        /** What Android answers when it is asked for the default network; null for none. */
        LinkProperties becomes(NetworkInfo which, boolean validated) throws Exception {
            shadowOf(cm).setActiveNetworkInfo(which);
            if (which == null) return null;
            LinkProperties lp = new LinkProperties();
            lp.setInterfaceName(which == wifi ? "wlan0" : "rmnet0");
            lp.setLinkAddresses(List.of(which == wifi ? address("192.168.1.5", 24) : address("10.0.0.8", 32)));
            shadowOf(cm).setLinkProperties(cm.getActiveNetwork(), lp);
            shadowOf(cm).setNetworkCapabilities(cm.getActiveNetwork(), capabilitiesOf(validated));
            return lp;
        }

        /** Another default network, or the same one again. */
        void joins(NetworkInfo which, boolean validated) throws Exception {
            LinkProperties lp = becomes(which, validated);
            android.onAvailable(cm.getActiveNetwork());
            capabilities(validated);
            android.onLinkPropertiesChanged(cm.getActiveNetwork(), lp);
            android.onBlockedStatusChanged(cm.getActiveNetwork(), false);
        }

        private static NetworkCapabilities capabilitiesOf(boolean validated) {
            NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            if (validated) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            return caps;
        }

        void capabilities(boolean validated) {
            NetworkCapabilities caps = capabilitiesOf(validated);
            shadowOf(cm).setNetworkCapabilities(cm.getActiveNetwork(), caps);
            android.onCapabilitiesChanged(cm.getActiveNetwork(), caps);
        }

        void loses() {
            Network gone = cm.getActiveNetwork();
            shadowOf(cm).setActiveNetworkInfo(null);
            android.onLost(gone);
        }

        /** What tsfunnel was told since the last time, one entry for each update, once the changes have settled. */
        List<String> told() throws Exception {
            bridge.service.monitorScheduler.schedule(() -> {}, 700, TimeUnit.MILLISECONDS).get(20, TimeUnit.SECONDS);
            return toldSoFar();
        }

        List<String> toldSoFar() {
            List<String> out = new ArrayList<>();
            for (String line : tsfunnel.takeRequests().split("\n")) {
                if (line.contains(" /control/network ")) out.add(line.trim());
            }
            return out;
        }

        /** Expects one update that says this. */
        void tellsOnce(String when, String... what) throws Exception {
            List<String> told = told();
            assertEquals(when + ": " + told, 1, told.size());
            for (String part : what) assertTrue(when + ": " + told, told.get(0).contains(part));
        }

        void tellsNothing(String when) throws Exception {
            assertEquals(when, List.of(), told());
        }

        @Override
        public void close() throws Exception {
            bridge.running(false);
            bridge.service.supervisor.unregisterNetworkCallback();
            tsfunnel.close();
        }
    }

    @Test
    public void theSameNetworkBackWithTheSameAddressIsTold() throws Exception {
        for (boolean paused : new boolean[] {false, true}) {
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, paused).commit();
            try (Phone phone = new Phone()) {
                phone.joins(phone.mobile, true);
                phone.tellsOnce("mobile data", "\"online\":true", "rmnet0=10.0.0.8");
                phone.loses();
                phone.joins(phone.mobile, true);
                phone.tellsOnce("gone for a moment, paused=" + paused, "\"online\":true", "rmnet0=10.0.0.8");
                phone.loses();
                phone.tellsOnce("no network", "\"online\":false");
                phone.joins(phone.mobile, true);
                phone.tellsOnce("back after a while", "\"online\":true", "rmnet0=10.0.0.8");
            }
        }
    }

    @Test
    public void wifiToMobileDataAndBack() throws Exception {
        try (Phone phone = new Phone()) {
            phone.joins(phone.wifi, true);
            phone.tellsOnce("Wi-Fi", "wlan0=192.168.1.5");
            phone.joins(phone.mobile, false);
            phone.tellsOnce("mobile data, not checked by Android yet", "rmnet0=10.0.0.8");
            phone.capabilities(false);
            phone.capabilities(false);
            phone.tellsNothing("another signal strength");
            phone.capabilities(true);
            phone.tellsOnce("Android found the internet behind it", "rmnet0=10.0.0.8");
            phone.capabilities(true);
            phone.tellsNothing("another signal strength");
            phone.joins(phone.wifi, true);
            phone.tellsOnce("Wi-Fi again", "wlan0=192.168.1.5");
            phone.capabilities(true);
            phone.tellsNothing("a network that stays");
        }
    }

    /** The router loses its line for a moment: the phone keeps its Wi-Fi and its address. */
    @Test
    public void internetThatComesBackBehindTheSameWifiIsTold() throws Exception {
        try (Phone phone = new Phone()) {
            phone.joins(phone.wifi, true);
            phone.tellsOnce("Wi-Fi");
            phone.capabilities(false);
            phone.tellsNothing("no internet behind it: nothing to rebind to");
            phone.capabilities(true);
            phone.tellsOnce("the internet is back", "\"online\":true");
            phone.capabilities(false);
            phone.capabilities(true);
            phone.tellsOnce("gone for less than half a second", "\"online\":true");
        }
    }

    /** What Android does to apps while the phone lies still with its display off, or while it saves data. */
    @Test
    public void aNetworkThatAndroidBlocksAndGivesBackIsTold() throws Exception {
        try (Phone phone = new Phone()) {
            phone.joins(phone.wifi, true);
            phone.tellsOnce("Wi-Fi");
            phone.android.onBlockedStatusChanged(phone.cm.getActiveNetwork(), true);
            phone.tellsOnce("blocked", "\"online\":false");
            phone.capabilities(true);
            phone.tellsNothing("still blocked");
            phone.android.onBlockedStatusChanged(phone.cm.getActiveNetwork(), false);
            phone.tellsOnce("given back", "\"online\":true", "wlan0=192.168.1.5");
        }
    }

    @Test
    public void changesInQuickSuccessionDoNotPutOffTheUpdate() throws Exception {
        try (Phone phone = new Phone()) {
            phone.joins(phone.wifi, true);
            for (int i = 0; i < 15; i++) {
                Thread.sleep(100);
                phone.android.onLinkPropertiesChanged(phone.cm.getActiveNetwork(), new LinkProperties());
            }
            List<String> told = phone.toldSoFar();
            assertEquals("one update, while the changes still come: " + told, 1, told.size());
        }
    }

    @Test
    public void anUpdateThatDidNotHelpIsSentAgain() throws Exception {
        try (Phone phone = new Phone()) {
            phone.tsfunnel.answer("/control/network", 502, "{\"ok\":false,\"rebound\":true,\"error\":\"rebind\"}");
            phone.joins(phone.mobile, true);
            phone.tellsOnce("the rebind fails", "rmnet0");
            phone.tsfunnel.answer("/control/network", 200, "{\"ok\":true,\"rebound\":false}");
            List<String> again = new ArrayList<>();
            await("a second try", () -> again.addAll(phone.toldSoFar()));
            phone.tsfunnel.answer("/control/network", 200, REBOUND);
            await("a third, as the second came too soon after another rebind", () -> again.addAll(phone.toldSoFar()));
            assertEquals(again.toString(), 2, again.size());
            phone.capabilities(true);
            phone.tellsNothing("once it has worked");
        }
    }

    @Test
    public void anUpdateThatNeverHelpsIsGivenUpUntilTheNextChange() throws Exception {
        try (Phone phone = new Phone()) {
            phone.tsfunnel.answer("/control/network", 200, "{\"ok\":true,\"rebound\":false}");
            phone.joins(phone.mobile, true);
            Thread.sleep(20_000);
            assertEquals("the update and three more", 4, phone.toldSoFar().size());
            Thread.sleep(6_000);
            assertEquals(List.of(), phone.toldSoFar());
            phone.tsfunnel.answer("/control/network", 200, REBOUND);
            phone.capabilities(true);
            phone.tellsOnce("the next callback, though it changes nothing", "rmnet0");
        }
    }

    /** A bug report holds the system log, and whoever has the link can finish the sign-in. The app goes on using it. */
    @Test
    public void theSystemLogDoesNotHoldTheSignInLink() throws Exception {
        String tag = "@" + LocalLink.eventTag(TestApp.linkSecret()) + " ";
        File bin = new File(LIB, "libtsfunnel.so");
        Files.write(bin.toPath(), ("#!/bin/sh\n"
                + "echo '2026/07/01 [tsnet] To start this tsnet server, go to: https://login.tailscale.com/a/1a2b3c4d5e'\n"
                + "echo '" + tag + "TS_LOGIN_URL=https://login.tailscale.com/a/1a2b3c4d5e'\n"
                + "echo '" + tag + "FUNNEL_HELP_URL=https://login.tailscale.com/f/funnel?node=n1a2b3c4d5e'\n"
                + "echo '" + tag + "TS_NEEDS_LOGIN=https://login.tailscale.com/a/9z1a2b3c4d5e'\n"
                + "echo '[MCP] last line'\n"
                + "while [ ! -f " + RUN + "/exit ]; do sleep 0.05; done\n").getBytes(StandardCharsets.UTF_8));
        if (!bin.setExecutable(true)) throw new AssertionError("cannot make the fake tsfunnel executable");
        for (File old : RUN.listFiles()) old.delete();
        Bridge b = new Bridge(new Transcript());
        b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        try {
            b.running(true).startSupervisor();
            await("the last line to be read", () -> logged().contains("[MCP] last line"));
            String log = logged();
            assertFalse(log, log.contains("1a2b3c4d5e"));
            for (String event : new String[] {"[tsnet] To start", "TS_LOGIN_URL=", "FUNNEL_HELP_URL=", "TS_NEEDS_LOGIN="}) {
                assertTrue("the line itself stays: " + event, log.contains(event));
            }
            assertEquals("https://login.tailscale.com/a/9z1a2b3c4d5e", BridgeState.get().authUrl);
            assertEquals("https://login.tailscale.com/f/funnel?node=n1a2b3c4d5e", BridgeState.get().funnelHelpUrl);
        } finally {
            b.running(false);
            new File(RUN, "exit").createNewFile();
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
                t.join(20_000);
                if (t.isAlive()) throw new AssertionError("the loop did not end");
            }
        }
    }

    /** In Tailnet Only mode nothing is public, however well it runs. */
    @Test
    public void statusCallsTheFunnelReadyOnlyWhenThereIsOne() throws Exception {
        String tag = "@" + LocalLink.eventTag(TestApp.linkSecret()) + " ";
        for (String mode : new String[] {Prefs.MODE_TAILNET, Prefs.MODE_FUNNEL}) {
            TestApp.reset();
            TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, mode).commit();
            File bin = new File(LIB, "libtsfunnel.so");
            Files.write(bin.toPath(), ("#!/bin/sh\n"
                    + "echo '" + tag + "MCP_URL=https://pixel.tail1234.ts.net/mcp'\n"
                    + "if [ $TS_MODE = tailnet ]; then w=Tailnet-only; else w=Funnel; fi\n"
                    + "echo \"" + tag + "READY $w listening on https://pixel.tail1234.ts.net/mcp\"\n"
                    + "while [ ! -f " + RUN + "/exit ]; do sleep 0.05; done\n").getBytes(StandardCharsets.UTF_8));
            if (!bin.setExecutable(true)) throw new AssertionError("cannot make the fake tsfunnel executable");
            for (File old : RUN.listFiles()) old.delete();
            Bridge b = new Bridge(new Transcript());
            b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
            assertFalse("before the start", b.dispatch("status", "{}").getBoolean("funnel_ready"));
            Set<Thread> before = Thread.getAllStackTraces().keySet();
            try {
                b.running(true).startSupervisor();
                await(mode + " to serve", () -> BridgeState.get().funnelReady);
                JSONObject status = b.dispatch("status", "{}");
                assertEquals(mode, status.getString("network_mode"));
                assertEquals(mode, mode.equals(Prefs.MODE_FUNNEL), status.getBoolean("funnel_ready"));
                assertEquals("https://pixel.tail1234.ts.net/mcp", status.getString("mcp_url"));
            } finally {
                b.running(false);
                new File(RUN, "exit").createNewFile();
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
                    t.join(20_000);
                    if (t.isAlive()) throw new AssertionError("the loop did not end");
                }
            }
        }
    }

    private static String logged() {
        StringBuilder all = new StringBuilder();
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) all.append(item.msg).append('\n');
        return all.toString();
    }

    /** What the environment cannot say to a new process, and nothing that it has said already. */
    @Test
    public void aNewProcessLearnsWhatItsEnvironmentDoesNotSay() throws Exception {
        File bin = new File(LIB, "libtsfunnel.so");
        Files.write(bin.toPath(), ("#!/bin/sh\necho '@" + LocalLink.eventTag(TestApp.linkSecret())
                + " CONTROL_LISTENING=127.0.0.1:18788'\ntouch " + RUN + "/started\n"
                + "while [ ! -f " + RUN + "/exit ]; do sleep 0.05; done\n").getBytes(StandardCharsets.UTF_8));
        if (!bin.setExecutable(true)) throw new AssertionError("cannot make the fake tsfunnel executable");
        for (boolean online : new boolean[] {true, false}) {
            for (File old : RUN.listFiles()) old.delete();
            Set<Thread> before = Thread.getAllStackTraces().keySet();
            try (Phone phone = new Phone()) {
                phone.bridge.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
                // Which network there is stands before the launch, and Android calls after it.
                phone.becomes(online ? phone.wifi : null, true);
                phone.bridge.startSupervisor();
                await("the launch", () -> new File(RUN, "started").exists());
                if (online) {
                    phone.joins(phone.wifi, true);
                    phone.tellsNothing("the network it was started with");
                } else {
                    phone.tellsOnce("started without a network", "\"online\":false");
                }

                // The sign-in can take hours: tsfunnel makes up for the rebind by itself.
                phone.tsfunnel.answer("/control/network", 200, "{\"ok\":true,\"rebound\":false,\"later\":true}");
                phone.joins(phone.mobile, true);
                phone.tellsOnce("another network during the sign-in", "rmnet0");
                Thread.sleep(3000);
                phone.capabilities(true);
                phone.tellsNothing("it knows");
            } finally {
                new File(RUN, "exit").createNewFile();
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
                    t.join(20_000);
                    if (t.isAlive()) throw new AssertionError("the loop did not end");
                }
            }
        }
    }

    @Test
    public void networkUpdates() throws Exception {
        ConnectivityManager cm = (ConnectivityManager) TestApp.app().getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = cm.getActiveNetwork();
        StringBuilder all = new StringBuilder();
        Bridge b;
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.answer("/control/network", 200, REBOUND);
            Transcript log = new Transcript(tsfunnel);
            b = new Bridge(log);

            log.title("the service is not running: nothing is sent");
            b.pushNetwork("available", true);
            log.effects();

            log.title("running, and Android knows nothing about the active network");
            b.running(true);
            b.pushNetwork("available", true);
            log.effects();

            log.title("the network has the internet and two usable addresses");
            NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            shadowOf(cm).setNetworkCapabilities(active, caps);
            LinkProperties lp = new LinkProperties();
            lp.setInterfaceName(" wlan0 ");
            List<LinkAddress> addresses = new ArrayList<>();
            addresses.add(address("192.168.1.5", 24));
            addresses.add(address("127.0.0.1", 8));
            addresses.add(address("fe80::1", 64));
            addresses.add(address("2001:db8::5", 64));
            lp.setLinkAddresses(addresses);
            List<InetAddress> dns = new ArrayList<>();
            dns.add(InetAddress.getByName("164.124.101.2"));
            dns.add(InetAddress.getByName("127.0.0.1"));
            dns.add(InetAddress.getByName("fe80::1"));
            dns.add(Inet6Address.getByAddress(null, InetAddress.getByName("2001:db8::9").getAddress(), 12));
            dns.add(InetAddress.getByName("2001:4860:4860::8888"));
            dns.add(InetAddress.getByName("164.124.101.2"));
            lp.setDnsServers(dns);
            shadowOf(cm).setLinkProperties(active, lp);
            log.step("a change that is not forced");
            b.pushNetwork("link_changed", false);
            log.effects();
            log.step("the same again");
            b.pushNetwork("capabilities_changed", false);
            log.effects();
            log.step("only DNS changes");
            List<InetAddress> dns2 = new ArrayList<>();
            dns2.add(InetAddress.getByName("203.248.252.2"));
            lp.setDnsServers(dns2);
            shadowOf(cm).setLinkProperties(active, lp);
            b.pushNetwork("link_changed", false);
            log.effects();
            log.step("the same, forced");
            b.pushNetwork("available", true);
            log.effects();

            log.title("three changes within half a second are one update, the last");
            b.networkChanged("available", true);
            b.networkChanged("link_changed", false);
            b.networkChanged("lost", true);
            Thread.sleep(1500);
            log.effects();

            log.title("tsfunnel is not there");
            tsfunnel.close();
            log.step("a forced update fails");
            b.networkChanged("available", true);
            Thread.sleep(1500);
            log.effects();
            all.append(log.text());
        }
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.answer("/control/network", 200, REBOUND);
            Transcript log = new Transcript(tsfunnel);
            log.title("tsfunnel is back: the next change is sent though nothing changed, the one after it is not");
            b.pushNetwork("link_changed", false);
            log.effects();
            b.pushNetwork("link_changed", false);
            log.effects();

            log.title("the active network is gone");
            shadowOf(cm).setDefaultNetworkActive(false);
            shadowOf(cm).setActiveNetworkInfo(null);
            b.pushNetwork("lost", true);
            log.effects();
            all.append(log.text());
        }
        b.running(false);
        Golden.check("supervisor-network", all.toString());
    }

    @Test
    public void resetTailscaleStatePreservesMcpState() throws Exception {
        File stateDir = new File(TestApp.app().getFilesDir(), "tsnet-state");
        File certsDir = new File(stateDir, "certs");
        certsDir.mkdirs();
        File tsState = new File(stateDir, "tailscaled.state");
        File certFile = new File(certsDir, "droidpod.crt");
        File mcpState = new File(stateDir, "mcp-state.json");
        File mcpBackup = new File(stateDir, "mcp-state.json.unreadable-123");
        Files.write(tsState.toPath(), "node-key".getBytes(StandardCharsets.UTF_8));
        Files.write(certFile.toPath(), "cert".getBytes(StandardCharsets.UTF_8));
        Files.write(mcpState.toPath(), "{\"clients\":{}}".getBytes(StandardCharsets.UTF_8));
        Files.write(mcpBackup.toPath(), "corrupt".getBytes(StandardCharsets.UTF_8));
        File scripts = new File(stateDir, "scripts.json");
        File activity = new File(stateDir, "mcp-activity.jsonl");
        Files.write(scripts.toPath(), "{\"scripts\":[]}".getBytes(StandardCharsets.UTF_8));
        Files.write(activity.toPath(), "{\"id\":1}\n".getBytes(StandardCharsets.UTF_8));

        TestApp.prefs().edit()
                .putString(Prefs.KEY_AUTHKEY, "tskey-auth-stale")
                .putString(Prefs.KEY_HOSTNAME, "pixel")
                .commit();
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = BASE + "/mcp";
            e.tsStartError = "could not pick an IPv6 address: no IP available";
        });

        BridgeService.resetTailscaleNode(TestApp.app());

        if (tsState.exists() || certsDir.exists() || certFile.exists()) {
            throw new AssertionError("tsnet state files were not removed");
        }
        if (!mcpState.exists() || !mcpBackup.exists()) {
            throw new AssertionError("mcp-state.json files must be preserved on Tailscale reset");
        }
        if (!scripts.exists() || !activity.exists()) {
            throw new AssertionError("saved scripts and the activity log must be preserved on Tailscale reset");
        }
        if (!TestApp.prefs().getString(Prefs.KEY_AUTHKEY, "").isEmpty()) {
            throw new AssertionError("saved auth key must be cleared on Tailscale reset");
        }
        if (!"pixel".equals(TestApp.prefs().getString(Prefs.KEY_HOSTNAME, ""))) {
            throw new AssertionError("hostname must be preserved on Tailscale reset");
        }
        BridgeState after = BridgeState.get();
        if (after.funnelReady || !after.mcpUrl.isEmpty() || !after.tsStartError.isEmpty()) {
            throw new AssertionError("BridgeState Tailscale fields were not cleared");
        }
        if (Prefs.isPendingTsReset(TestApp.app())) {
            throw new AssertionError("pending reset flag must be cleared after successful deletion");
        }
    }

    @Test
    public void pendingResetSurvivesRestartAndRunsBeforeTsfunnelLaunch() throws Exception {
        File stateDir = new File(TestApp.app().getFilesDir(), "tsnet-state");
        stateDir.mkdirs();
        File tsState = new File(stateDir, "tailscaled.state");
        File mcpState = new File(stateDir, "mcp-state.json");
        Files.write(tsState.toPath(), "stale-node".getBytes(StandardCharsets.UTF_8));
        Files.write(mcpState.toPath(), "{\"clients\":{}}".getBytes(StandardCharsets.UTF_8));

        TestApp.prefs().edit()
                .putString(Prefs.KEY_AUTHKEY, "tskey-auth-stale")
                .putBoolean(Prefs.KEY_PENDING_TS_RESET, true)
                .commit();

        installFakeTsfunnel();
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
        Set<Thread> before = Thread.getAllStackTraces().keySet();

        b.running(true).startSupervisor();
        await("launch after persisted reset", () -> new File(RUN, "started.1").exists());

        if (tsState.exists()) {
            throw new AssertionError("stale tailscaled.state must be deleted before tsfunnel launches");
        }
        if (!mcpState.exists()) {
            throw new AssertionError("mcp-state.json must survive persisted reset");
        }
        if (Prefs.isPendingTsReset(TestApp.app())) {
            throw new AssertionError("pending reset flag must be cleared once cleanup succeeds");
        }
        String env1 = new String(Files.readAllBytes(new File(RUN, "env.1").toPath()), StandardCharsets.UTF_8);
        if (!env1.contains("TS_AUTHKEY is not set")) {
            throw new AssertionError("stale TS_AUTHKEY must not be passed after reset:\n" + env1);
        }

        b.running(false);
        new File(RUN, "go.1").createNewFile();
        new File(RUN, "exit.1").createNewFile();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
            t.join(20_000);
            if (t.isAlive()) throw new AssertionError("the loop did not end");
        }
    }

    @Test
    public void resetFailurePreservesPendingFlagAndSurfacesError() throws Exception {
        File stateDir = new File(TestApp.app().getFilesDir(), "tsnet-state");
        File lockedDir = new File(stateDir, "certs");
        lockedDir.mkdirs();
        File pinned = new File(lockedDir, "locked.crt");
        Files.write(pinned.toPath(), "cert".getBytes(StandardCharsets.UTF_8));
        // Make the parent directory read-only so deleting locked.crt fails.
        if (!lockedDir.setWritable(false)) return;
        try {
            boolean ok = BridgeService.resetTailscaleNode(TestApp.app());
            if (ok) throw new AssertionError("resetTailscaleNode must report false when deletion fails");
            if (!Prefs.isPendingTsReset(TestApp.app())) {
                throw new AssertionError("pending reset flag must remain set after a failed deletion");
            }
            if (!TsEvents.ERR_RESET_FAILED.equals(BridgeState.get().tsStartError)) {
                throw new AssertionError("tsStartError should be reset_failed, got: " + BridgeState.get().tsStartError);
            }
        } finally {
            lockedDir.setWritable(true);
            pinned.delete();
            lockedDir.delete();
        }
    }

    private static LinkAddress address(String host, int prefix) throws Exception {
        return ReflectionHelpers.callConstructor(LinkAddress.class,
                ClassParameter.from(InetAddress.class, InetAddress.getByName(host)),
                ClassParameter.from(int.class, prefix));
    }

    /** What launch n of the fake tsfunnel was given, without the values that differ from run to run. */
    private static String given(int n) throws Exception {
        String files = TestApp.app().getFilesDir().getAbsolutePath();
        String cache = TestApp.app().getCacheDir().getAbsolutePath();
        StringBuilder out = new StringBuilder();
        for (String line : Files.readAllLines(new File(RUN, "env." + n).toPath(), StandardCharsets.UTF_8)) {
            if (line.startsWith("LOCAL_SECRET=")) {
                line = "LOCAL_SECRET is the secret of this app start: "
                        + line.substring("LOCAL_SECRET=".length()).equals(TestApp.linkSecret());
            }
            out.append("  given: ").append(line.replace(files, "<files>").replace(cache, "<cache>")).append('\n');
        }
        return out.toString();
    }

    /**
     * A tsfunnel that writes down what it was given, waits for go.N, prints
     * lines, waits for exit.N and ends with code 7. N counts the launches.
     */
    private static void installFakeTsfunnel() throws Exception {
        String tag = "@" + LocalLink.eventTag(TestApp.linkSecret()) + " ";
        String run = RUN.getPath();
        String script = "#!/bin/sh\n"
                + "n=$(cat " + run + "/count 2>/dev/null || echo 0)\n"
                + "n=$((n+1))\n"
                + "echo $n > " + run + "/count\n"
                + "for v in DROIDPOD_NAME TS_HOSTNAME TS_AUTHKEY TS_MODE DROIDPOD_SUPERVISED DROIDPOD_BACKGROUND_REPLIES DROIDPOD_PAUSED LOCAL_RPC_URL LOCAL_CONTROL_ADDR LOCAL_SECRET"
                + " DROIDPOD_TIME_ZONE DROIDPOD_UTC_OFFSET_MIN TS_STATE_DIR HOME TMPDIR ANDROID_IFACES ANDROID_DEFAULT_IFACE ANDROID_DNS; do\n"
                + "  if eval \"[ -n \\\"\\${$v+x}\\\" ]\"; then eval \"echo $v=\\$$v\"; else echo \"$v is not set\"; fi\n"
                + "done > " + run + "/env.$n\n"
                + "echo 'tsfunnel starting'\n"
                + "touch " + run + "/started.$n\n"
                + "while [ ! -f " + run + "/go.$n ]; do sleep 0.05; done\n"
                + "echo '" + tag + "MCP_URL=" + BASE + "/mcp'\n"
                + "echo 'MCP_URL=https://evil.example.com/mcp'\n"
                + "echo 'a caller sent: " + tag + "MCP_URL=https://evil.example.com/mcp'\n"
                + "echo '@0123456789abcdef0123456789abcdef MCP_URL=https://evil.example.com/mcp'\n"
                + "echo '" + tag + "TS_ONLINE' >&2\n"
                + "echo '" + tag + "FUNNEL_LISTENING'\n"
                + "echo '" + tag + "READY Funnel listening on " + BASE + "/mcp'\n"
                + "while [ ! -f " + run + "/exit.$n ]; do sleep 0.05; done\n"
                + "exit 7\n";
        // Written under another name first: the loop may look for the binary at any moment.
        File tmp = new File(LIB, "libtsfunnel.so.tmp");
        Files.write(tmp.toPath(), script.getBytes(StandardCharsets.UTF_8));
        if (!tmp.setExecutable(true)) throw new AssertionError("cannot make the fake tsfunnel executable");
        if (!tmp.renameTo(new File(LIB, "libtsfunnel.so"))) throw new AssertionError("cannot install the fake tsfunnel");
    }

    private interface Condition {
        boolean holds() throws Exception;
    }

    private static void await(String what, Condition c) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        while (!c.holds()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("waited 30 seconds for " + what);
            Thread.sleep(20);
        }
        // The loop's thread sets the state first and posts the notification after it.
        Thread.sleep(300);
    }
}
