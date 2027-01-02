package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.app.Notification;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.service.notification.StatusBarNotification;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TakeControlTest {
    public static final class ViewerService extends PhoneAccessibilityService {
        boolean interrupt;
        int captures;
        int pixel;
        Runnable afterAction = () -> {};
        /** Runs once, while a request to watch looks at the screen. */
        Runnable onScreen;

        @Override Screenshot.ScreenContext displayContext() {
            Runnable r = onScreen;
            onScreen = null;
            if (r != null) r.run();
            return super.displayContext();
        }

        int homePresses;
        int backPresses;
        long homeReadyAt;
        /** What happens before each look for the launcher, by the number of looks so far. */
        java.util.function.IntConsumer onLook = n -> {};
        int looks;

        @Override boolean onlyHomeVisible(String home, long deadline) {
            onLook.accept(looks++);
            return SystemClock.uptimeMillis() >= homeReadyAt && super.onlyHomeVisible(home, deadline);
        }

        @Override boolean sendGlobal(int action) {
            if (action == GLOBAL_ACTION_BACK) {
                backPresses++;
                return true;
            }
            assertEquals(GLOBAL_ACTION_HOME, action);
            homePresses++;
            afterAction.run();
            return true;
        }

        @Override Bitmap readScreenshot(ScreenshotResult screenshot, Screenshot shot, boolean scale) {
            if (screenshot.getHardwareBuffer() != null) screenshot.getHardwareBuffer().close();
            captures++;
            if (interrupt) TakeControl.freeze();
            Bitmap bitmap = Bitmap.createBitmap(shot.screenWidth, shot.screenHeight, Bitmap.Config.ARGB_8888);
            bitmap.setPixel(100, 200, pixel);
            return bitmap;
        }
    }

    private ViewerService service;
    private RpcDispatcher rpc;
    private Node field;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        service = Robolectric.buildService(ViewerService.class).create().get();
        PhoneAccessibilityService.instance = service;
        rpc = new RpcDispatcher(service);
        field = show("test.form");
    }

    private int windows = 1;

    /** Android gives a new window a new id, and DroidPod remembers whose each one is. */
    private A11y screen() {
        A11y a = new A11y();
        windows += 10;
        ReflectionHelpers.setField(a, "nextWindowId", windows);
        return a;
    }

    private Node show(String pkg) {
        A11y window = screen();
        Node editor = Node.of(pkg, "EditText", 0, 0, 320, 100).edit().focus();
        Node root = Node.of(pkg, "View", 0, 0, 320, 470).add(editor);
        window.app("Form", root);
        ReflectionHelpers.callInstanceMethod(root.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        shadowOf(service).setWindows(window.service.getWindows());
        shadowOf(service).setRootInActiveWindow(window.service.getRootInActiveWindow());
        return editor;
    }

    private JSONObject call(String action, JSONObject p) {
        return rpc.dispatch(action, p, SystemClock.uptimeMillis() + 3000, "", 0);
    }

    private JSONObject viewer() throws Exception {
        return new JSONObject().put("session", "one");
    }

    private void begin() throws Exception {
        assertTrue(call("take_begin", viewer()).getBoolean("ok"));
    }

    private static void refusal(JSONObject result, String code) {
        assertEquals(result.toString(), code, result.optString("error_code"));
        assertFalse(result.has("base64") || result.has("screen") || result.has("package"));
    }

    private JSONObject idleViewer() throws Exception {
        return viewer().put("valid_until_ms", System.currentTimeMillis() + 30000);
    }

    private void installHome() throws Exception {
        ComponentName name = new ComponentName("test.home", "test.home.Main");
        shadowOf(service.getPackageManager()).addActivityIfNotPresent(name);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_HOME);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        shadowOf(service.getPackageManager()).addIntentFilterForActivity(name, filter);
        assertEquals("test.home", GuardAppList.homePackage(service));
    }

    @Test public void idleReturnRequiresTheSameViewerAndAConfirmedHome() throws Exception {
        installHome();
        begin();
        refusal(call("take_idle_end", new JSONObject()), "owner_control");
        refusal(call("take_idle_end", idleViewer().put("session", "old")), "owner_control");
        refusal(call("take_idle_end", idleViewer().put("_caller_id", "agent")), "owner_control");
        refusal(call("take_idle_end", idleViewer().put("valid_until_ms", 0)), "owner_control");
        assertEquals(0, service.homePresses);
        long start = SystemClock.uptimeMillis();
        refusal(rpc.dispatch("take_idle_end", idleViewer(), start + 15000, "", 0), "owner_control");
        assertEquals(1, service.homePresses);
        assertEquals(10000, SystemClock.uptimeMillis() - start);
        assertTrue(TakeControl.blocked(service));
    }

    /**
     * The return by itself with a launcher that hangs.
     *
     * @param answers how many questions it still answers before that
     * @param look what happens before each look for it, which says how many there were before
     */
    private JSONObject returnToASlowHome(int answers, java.util.function.IntConsumer look) throws Exception {
        SlowApps.reset();
        installHome();
        begin();
        service.afterAction = () -> {
            show("test.home");
            SlowApps.hangsAfter("test.home", answers);
        };
        service.onLook = look;
        try {
            return rpc.dispatch("take_idle_end", idleViewer(), SystemClock.uptimeMillis() + 15000, "", 0);
        } finally {
            SlowApps.reset();
        }
    }

    /** A launcher that starts again, or has much to do, gives no answer for five seconds. The return has ten. */
    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void theReturnByItselfWaitsForALauncherThatHangs() throws Exception {
        long start = SystemClock.uptimeMillis();
        JSONObject back = returnToASlowHome(0, n -> {
            if (n == 1) SlowApps.reset();
        });
        assertTrue(back.toString(), back.optBoolean("ok"));
        assertFalse(TakeControl.blocked(service));
        assertEquals(1, service.homePresses);
        assertTrue("the launcher was not asked", SystemClock.uptimeMillis() - start >= SlowApps.NEVER);
    }

    /** The launcher can say its name and then hang as the guard asks what it shows. */
    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void theReturnByItselfLooksAgainWhenTheGuardGetsNoAnswer() throws Exception {
        long start = SystemClock.uptimeMillis();
        JSONObject back = returnToASlowHome(1, n -> {
            if (n == 1) SlowApps.reset();
        });
        assertTrue(back.toString(), back.optBoolean("ok"));
        assertFalse(TakeControl.blocked(service));
        assertTrue("the guard did not ask", SystemClock.uptimeMillis() - start >= SlowApps.NEVER);
    }

    /** No answer is no proof that Home is there: the agents stay out, also when the launcher has said its name before. */
    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void aLauncherThatNeverAnswersGivesNobodyThePhone() throws Exception {
        for (int answers = 0; answers < 2; answers++) {
            long start = SystemClock.uptimeMillis();
            refusal(returnToASlowHome(answers, n -> { }), "owner_control");
            long took = SystemClock.uptimeMillis() - start;
            assertTrue("gave up after " + took + " ms", took >= 10000);
            assertTrue("went on for " + took + " ms", took <= 15000);
            assertEquals(answers + 1, service.homePresses);
            assertTrue(TakeControl.blocked(service));
            assertFalse(TakeControl.enterAgent(service));
        }
    }

    private void homeScreen(int rows) {
        A11y window = screen();
        Node page = Node.of("test.home", "android.widget.FrameLayout", 0, 0, 320, 470);
        for (int r = 0; r < rows; r++) {
            Node row = Node.of("test.home", "android.view.ViewGroup", 0, 20 * r, 320, 20 * r + 20);
            for (int c = 0; c < 6; c++) {
                row.add(Node.of("test.home", "android.widget.TextView", 50 * c, 20 * r, 50 * c + 50, 20 * r + 20).text("App " + r + c).click());
            }
            page.add(row);
        }
        Node root = Node.of("test.home", "android.widget.FrameLayout", 0, 0, 320, 470).add(page);
        window.app("Home", root);
        ReflectionHelpers.callInstanceMethod(root.info, "setSealed", ReflectionHelpers.ClassParameter.from(boolean.class, true));
        shadowOf(service).setWindows(window.service.getWindows());
        shadowOf(service).setRootInActiveWindow(window.service.getRootInActiveWindow());
    }

    /**
     * The return by itself with a launcher of 74 parts that takes so long for each answer, as tsfunnel asks for it: with
     * 15.5 seconds.
     */
    private JSONObject returnToABusyHome(long ms, java.util.function.IntConsumer look) throws Exception {
        SlowApps.reset();
        installHome();
        begin();
        service.looks = 0;
        service.onLook = look;
        service.afterAction = () -> {
            homeScreen(10);
            SlowApps.takes("test.home", ms);
        };
        try {
            return rpc.dispatch("take_idle_end", idleViewer(), SystemClock.uptimeMillis() + 15500, "", 0);
        } finally {
            SlowApps.reset();
        }
    }

    /** Every answer comes, and all of them together take longer than one look had. The return goes on until it has seen everything. */
    @Test @Config(sdk = 32, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void theReturnByItselfHasTimeForAHomeScreenThatAnswersSlowly() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        for (long ms : new long[] {100, 140, 180}) {
            long start = SystemClock.uptimeMillis();
            JSONObject back = returnToABusyHome(ms, n -> { });
            long took = SystemClock.uptimeMillis() - start;
            assertTrue(ms + " ms for each answer: " + back + " after " + took + " ms", back.optBoolean("ok"));
            assertTrue("not all of it was asked for: " + took, took >= 70 * ms);
            assertTrue("tsfunnel waits no longer: " + took, took <= 15500);
            assertFalse(TakeControl.blocked(service));
        }
    }

    /** With less time than all answers need nobody has seen all of Home, so the phone stays the owner's. */
    @Test @Config(sdk = 32, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void aHomeScreenThatWasNotSeenInTimeGivesNobodyThePhone() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        long start = SystemClock.uptimeMillis();
        refusal(returnToABusyHome(400, n -> { }), "app_slow");
        long took = SystemClock.uptimeMillis() - start;
        assertTrue("gave up after " + took + " ms", took >= 15000);
        assertTrue("went on for " + took + " ms", took <= 18000);
        assertTrue(TakeControl.blocked(service));
        assertFalse(TakeControl.enterAgent(service));
    }

    /** The guard reads all of a slow Home, and then another app is there, or the phone is paused: that look counts for nothing. */
    @Test @Config(sdk = 32, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void whatComesDuringASlowLookKeepsThePhoneTheOwners() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        refusal(returnToABusyHome(140, n -> {
            if (n == 1) show("test.form");
        }), "owner_control");
        assertTrue(TakeControl.blocked(service));
        call("take_end", new JSONObject());
        refusal(returnToABusyHome(140, n -> {
            if (n == 1) TakeControl.freeze();
        }), "owner_control");
        assertTrue(TakeControl.blocked(service));
    }

    /** Home changes while the guard reads it, as when its window goes over to the recent apps. Only a look at what is there now counts. */
    @Test @Config(sdk = 32, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void aHomeScreenThatChangesDuringTheLookIsLookedAtAgain() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        java.util.function.IntConsumer changes = n -> {
            if (n != 1) return;
            AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
            e.setPackageName("test.home");
            e.setClassName("android.widget.FrameLayout");
            service.onAccessibilityEvent(e);
        };
        assertTrue(returnToABusyHome(1, changes).optBoolean("ok"));
        assertEquals("two looks, each of which asks twice", 4, service.looks);
        refusal(returnToABusyHome(140, changes), "owner_control"); // no time is left for another one
        assertTrue(TakeControl.blocked(service));
    }

    private void toastOf(String pkg) {
        AccessibilityEvent toast = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED);
        toast.setPackageName(pkg);
        toast.setClassName("android.widget.Toast");
        toast.getText().add("Transfer sent");
        service.onAccessibilityEvent(toast);
    }

    /** A short message of a protected app keeps the guard from saying yes for some seconds. Then Home is all there is. */
    @Test public void theReturnByItselfWaitsForAMessageToGo() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        installHome();
        begin();
        service.afterAction = () -> {
            show("test.home");
            toastOf("test.secret");
        };
        long start = SystemClock.uptimeMillis();
        JSONObject back = rpc.dispatch("take_idle_end", idleViewer(), start + 15500, "", 0);
        long took = SystemClock.uptimeMillis() - start;
        assertTrue(back.toString(), back.optBoolean("ok"));
        assertTrue("the message was still there after " + took + " ms", took >= 4500);
        assertTrue("took " + took + " ms", took <= 5500);
        assertEquals(1, service.homePresses);
        assertFalse(TakeControl.blocked(service));
    }

    /** One message after the other, or something of a protected app that stays: nobody gets the phone, and the reason is the last one. */
    @Test public void theReturnByItselfDoesNotGetPastWhatStays() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        installHome();
        begin();
        service.afterAction = () -> show("test.home");
        service.onLook = n -> toastOf("test.secret");
        long start = SystemClock.uptimeMillis();
        refusal(rpc.dispatch("take_idle_end", idleViewer(), start + 15500, "", 0), "blocked_notification");
        assertEquals(10000, SystemClock.uptimeMillis() - start);
        assertTrue(TakeControl.blocked(service));
        assertFalse(TakeControl.enterAgent(service));
    }

    /** What ends the owner's time in control ends the wait for the message as well. */
    @Test public void aPauseEndsTheWaitForAMessage() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        installHome();
        begin();
        service.afterAction = () -> {
            show("test.home");
            toastOf("test.secret");
        };
        service.onLook = n -> {
            if (n == 3) TakeControl.freeze();
        };
        long start = SystemClock.uptimeMillis();
        refusal(rpc.dispatch("take_idle_end", idleViewer(), start + 15500, "", 0), "owner_control");
        assertTrue(SystemClock.uptimeMillis() - start < 2000);
        assertTrue(TakeControl.blocked(service));
    }

    /** Nobody looks again after a pause or a revocation that came while the launcher was asked. */
    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void anInterruptionEndsTheWaitForALauncherThatHangs() throws Exception {
        int[] looks = new int[1];
        refusal(returnToASlowHome(0, n -> {
            looks[0]++;
            TakeControl.freeze();
        }), "owner_control");
        assertEquals(1, looks[0]);
        assertTrue(TakeControl.blocked(service));
    }

    private static long orders = System.nanoTime() / 1000;

    private JSONObject ordered(String session) throws Exception {
        return new JSONObject().put("session", session).put("order", ++orders);
    }

    /** The tab is closed during a claim. tsfunnel drops that request and returns the phone on another connection. */
    @Test public void aClaimThatComesAfterItsReturnTakesNothing() throws Exception {
        java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1), goOn = new java.util.concurrent.CountDownLatch(1);
        JSONObject late = new JSONObject(ordered("one").toString()) {
            @Override public String optString(String name, String fallback) {
                read.countDown(); // the thread of the claim has its request, and gets no processor for a while
                try {
                    goOn.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.optString(name, fallback);
            }
        };
        FutureTask<JSONObject> claim = new FutureTask<>(() -> call("take_begin", late));
        new Thread(claim).start();
        assertTrue(read.await(5, TimeUnit.SECONDS));
        assertTrue(call("take_end", ordered("")).getBoolean("ok"));
        goOn.countDown();
        refusal(claim.get(5, TimeUnit.SECONDS), "owner_control");
        assertFalse("agents are kept out, and tsfunnel does not know", TakeControl.blocked(service));
        assertTrue(call("get_tree", new JSONObject().put("settle", "none")).has("screen"));
        assertTrue(call("take_begin", ordered("two")).getBoolean("ok"));
        assertTrue(TakeControl.blocked(service));
    }

    /** The other way round it is worse: the owner has the phone, and a return from before would open it to agents. */
    @Test public void aReturnFromBeforeAClaimDoesNotEndIt() throws Exception {
        JSONObject undo = ordered(""), idle = ordered("one").put("valid_until_ms", System.currentTimeMillis() + 30000);
        assertTrue(call("take_begin", ordered("one")).getBoolean("ok"));
        refusal(call("take_end", undo), "owner_control");
        service.afterAction = () -> fail("the owner has the phone");
        refusal(call("take_idle_end", idle), "owner_control");
        assertTrue(TakeControl.blocked(service));
        assertTrue(TakeControl.hideNotification(service, System.currentTimeMillis()));
        assertTrue(call("take_frame", viewer()).has("base64"));
        assertTrue(call("take_end", ordered("one")).getBoolean("ok"));
        assertFalse(TakeControl.blocked(service));
    }

    /**
     * Revoke gets no answer: nobody listens, or the answer does not come in time. The viewer goes through the server alone,
     * which has dropped it already if it did revoke the client, so the phone has nothing to stop and the return by itself works.
     */
    @Test public void revokeWithoutAnAnswerLeavesTheOwnerThePhone() throws Exception {
        installHome();
        service.afterAction = () -> show("test.home");
        for (boolean listens : new boolean[] {false, true}) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1)); // since the last picture
            begin();
            FakeTsfunnel ts = new FakeTsfunnel().hold("/control/revoke");
            try {
                if (!listens) ts.stopListening();
                assertThrows(java.io.IOException.class, () -> ControlClient.revokeClient(service, "client"));
                assertEquals(listens, ts.takeRequests().contains("/control/revoke"));
            } finally {
                ts.close();
            }
            JSONObject frame = call("take_frame", viewer());
            assertTrue("the picture stopped: " + frame, frame.has("base64"));
            assertFalse("agents stay out", TakeControl.enterAgent(service));
            JSONObject back = call("take_idle_end", idleViewer());
            assertTrue("the phone did not go back: " + back, back.optBoolean("ok"));
            assertFalse(TakeControl.blocked(service));
        }
    }

    /** The list in the app can still show a client that the server has forgotten. Revoke then changes nothing. */
    @Test public void revokingAClientThatIsGoneLeavesTheOwnerThePhone() throws Exception {
        installHome();
        service.afterAction = () -> show("test.home");
        try (FakeTsfunnel ts = new FakeTsfunnel()) {
            begin();
            ts.answer("/control/revoke", 404, "{\"ok\":false,\"error\":\"client_not_found\"}");
            assertFalse(ControlClient.revokeClient(service, "gone"));
            assertTrue(call("take_frame", viewer()).has("base64"));
            assertTrue(call("take_idle_end", idleViewer()).optBoolean("ok"));
            assertFalse(TakeControl.blocked(service));

            // tsfunnel drops the viewer with a client it knows, and may have when it says nothing of use.
            for (int status : new int[] {200, 500}) {
                begin();
                ts.answer("/control/revoke", status, "{\"ok\":" + (status == 200) + "}");
                if (status == 200) assertTrue(ControlClient.revokeClient(service, "known"));
                else assertThrows(java.io.IOException.class, () -> ControlClient.revokeClient(service, "known"));
                refusal(call("take_frame", viewer()), "owner_control");
                refusal(call("take_idle_end", idleViewer()), "owner_control");
                assertTrue(TakeControl.blocked(service));
                assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
            }
        }
    }

    @Test public void idleReturnKeepsPrivateNotificationsUntilCommitted() throws Exception {
        installHome();
        begin();
        service.afterAction = () -> show("test.home");
        long start = SystemClock.uptimeMillis();
        service.homeReadyAt = start + 9000;
        assertTrue(rpc.dispatch("take_idle_end", idleViewer(), start + 15000, "", 0).getBoolean("ok"));
        assertEquals(1, service.homePresses);
        assertFalse(TakeControl.blocked(service));
        long during = System.currentTimeMillis();
        Object old = TakeControl.pendingNotificationReturn(service);
        assertNotNull(old);
        try (FakeTsfunnel ts = new FakeTsfunnel()) {
            ts.status("{\"take_blocked\":true}");
            ControlClient.syncControl(service);
            assertTrue(TakeControl.hideNotification(service, during));
            begin();
            assertTrue(call("take_idle_end", idleViewer()).getBoolean("ok"));
            TakeControl.confirmNotificationReturn(service, old);
            assertTrue(TakeControl.hideNotification(service, during + 60000));
            ts.status("{\"take_blocked\":false}");
            ControlClient.syncControl(service);
            assertTrue(TakeControl.hideNotification(service, during));
            assertFalse(TakeControl.hideNotification(service, during + 60000));
        }
    }

    /** After a return by itself the app still closes the private time, and agents were told that the owner has control. */
    @Test public void theReturnByItselfTurnsNoAgentAway() throws Exception {
        installHome();
        begin();
        service.afterAction = () -> show("test.home");
        assertTrue(call("take_idle_end", idleViewer()).getBoolean("ok"));
        Object ticket = TakeControl.pendingNotificationReturn(service);
        assertNotNull(ticket);
        assertTrue(TakeControl.enterAgent(service)); // the call of one agent runs
        try {
            FutureTask<Void> confirm = new FutureTask<>(() -> TakeControl.confirmNotificationReturn(service, ticket), null);
            Thread sync = new Thread(confirm);
            sync.start();
            while (!confirm.isDone() && sync.getState() != Thread.State.WAITING) Thread.sleep(5);
            FutureTask<JSONObject> other = new FutureTask<>(() -> call("get_tree", new JSONObject().put("settle", "none")));
            new Thread(other).start();
            JSONObject tree = other.get(3, TimeUnit.SECONDS);
            assertTrue(tree.toString(), tree.has("screen"));
        } finally {
            TakeControl.exitAgent();
        }
    }

    private boolean homeWith(int type, String pkg, Rect bounds) {
        A11y windows = screen();
        windows.app("Home", Node.of("test.home", "View", 0, 0, 320, 470));
        windows.window(type, "Extra", bounds,
                Node.of(pkg, "View", bounds.left, bounds.top, bounds.right, bounds.bottom));
        shadowOf(service).setWindows(windows.service.getWindows());
        return service.onlyHomeVisible("test.home", Long.MAX_VALUE);
    }

    @Test public void idleReturnAllowsSystemBarsAndOffscreenWindowsOnly() {
        Screenshot.ScreenContext screen = service.screenContext();
        int w = screen.width, h = screen.height;
        int system = AccessibilityWindowInfo.TYPE_SYSTEM, ime = AccessibilityWindowInfo.TYPE_INPUT_METHOD;
        String ui = PhoneAccessibilityService.SYSTEM_UI;
        Rect handle = new Rect(w / 4, h - 8, w * 3 / 4, h);
        assertTrue(homeWith(system, ui, new Rect(0, 0, w, 20)));
        assertTrue(homeWith(system, ui, handle));
        assertTrue(homeWith(system, ui, new Rect(w - 8, h / 4, w, h * 3 / 4)));
        assertTrue(homeWith(ime, "test.keyboard", new Rect(0, h, w, h + 250)));
        assertFalse(homeWith(ime, "test.keyboard", new Rect(0, h - 1, w, h + 250)));
        // On a wide display the launcher's taskbar can float above the edge.
        Rect taskbar = new Rect(w / 2, h - 60, w - 20, h - 40);
        assertTrue(homeWith(system, "test.home", taskbar));
        assertFalse(homeWith(system, ui, taskbar));
        assertFalse(homeWith(system, "test.overlay", taskbar));
        assertFalse(homeWith(system, "test.overlay", handle));
        assertFalse(homeWith(system, ui, new Rect(0, h / 2, w, h / 2 + 20)));
        assertFalse(homeWith(system, ui, new Rect(0, h - 32, 32, h)));
        assertFalse(homeWith(AccessibilityWindowInfo.TYPE_APPLICATION, "test.app", handle));
    }

    /** The browser is closed as the owner gives the phone back: that is done here, and tsfunnel never heard of it. */
    @Test public void aReturnWhoseAnswerGotLostIsConfirmedToTheTimer() throws Exception {
        installHome();
        begin();
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        service.afterAction = () -> fail("the phone is in the hands of agents");
        assertTrue(call("take_idle_end", idleViewer()).optBoolean("ok"));
        refusal(call("take_idle_end", idleViewer().put(RpcDispatcher.PARAM_CALLER_ID, "agent")), "owner_control");
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        refusal(call("take_idle_end", idleViewer()), "paused");
    }

    @Test public void idleReturnCannotUnlockOrOutliveAnInterruption() throws Exception {
        installHome();
        begin();
        KeyguardManager km = service.getSystemService(KeyguardManager.class);
        shadowOf(km).setKeyguardLocked(true);
        service.afterAction = () -> fail("Home on a locked phone");
        refusal(call("take_idle_end", idleViewer()), "device_locked");
        shadowOf(km).setKeyguardLocked(false);
        service.afterAction = () -> { show("test.home"); TakeControl.freeze(); };
        refusal(call("take_idle_end", idleViewer()), "owner_control");
        assertTrue(TakeControl.blocked(service));
    }

    @Test public void isolationAndExplicitRelease() throws Exception {
        refusal(call("take_begin", viewer().put("_caller_id", "agent")), "owner_control");
        service.captureScreen(new JSONObject());
        begin();
        assertNull(ReflectionHelpers.getField(service, "current"));
        assertTrue(TakeControl.blocked(service));
        for (String action : new String[]{"screenshot", "get_tree", "click", "open_url", "files",
                "get_notifications", "reply_notification", "update", "release", "clipboard", "wait"}) {
            refusal(call(action, new JSONObject()), "owner_control");
        }
        assertEquals(1, call("status", new JSONObject()).length());
        assertTrue(call("status", new JSONObject()).getBoolean("take_blocked"));
        assertTrue(call("pairing_code", new JSONObject()).has("code"));
        rpc = new RpcDispatcher(service);
        TakeControl.freeze();
        refusal(call("take_frame", viewer()), "owner_control");
        refusal(call("find", new JSONObject()), "owner_control");
        assertTrue(call("take_begin", new JSONObject().put("session", "two")).getBoolean("ok"));
        refusal(call("take_frame", viewer()), "owner_control");
        refusal(call("take_end", viewer()), "owner_control");
        assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
        assertFalse(TakeControl.blocked(service));
        assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
        assertFalse(call("status", new JSONObject()).has("take_blocked"));
    }

    @Test public void noRawTapOfAnAgentGetsIntoTheOwnersHands() throws Exception {
        begin();
        refusal(rawTap(), "owner_control");
        rpc = new RpcDispatcher(service); // the block outlives a restart of the dispatcher
        refusal(rawTap(), "owner_control");
        assertEquals(0, shadowOf(service).getGesturesDispatched().size());
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        JSONObject after = rawTap();
        assertEquals(after.toString(), "sent", after.optString("outcome"));
        assertEquals(1, shadowOf(service).getGesturesDispatched().size());
    }

    private JSONObject rawTap() throws Exception {
        JSONObject p = new JSONObject().put("x", 90).put("y", 130).put("raw", true).put("return_tree", false);
        FutureTask<JSONObject> tap = new FutureTask<>(() -> call("click", p));
        new Thread(tap).start();
        for (long end = System.currentTimeMillis() + 3000; !tap.isDone() && System.currentTimeMillis() < end; Thread.sleep(2)) {
            if (shadowOf(service).getGesturesDispatched().isEmpty()) continue;
            org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch g = shadowOf(service).getGesturesDispatched().get(0);
            g.callback().onCompleted(g.description());
            break;
        }
        return tap.get(5, TimeUnit.SECONDS);
    }

    @Test public void binaryRoutesAreBlockedBeforeHandlingAnyPayload() throws Exception {
        begin();
        for (LocalLink.Answer answer : new LocalLink.Answer[]{
                PhoneFiles.handleBinaryUpload(service, new byte[0]),
                PhoneFiles.handleBinaryDownload(service, service, new byte[0])}) {
            assertEquals(409, answer.status);
            assertEquals("owner_control", new JSONObject(new String(answer.body,
                    java.nio.charset.StandardCharsets.UTF_8)).getString("error_code"));
        }
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertEquals(400, PhoneFiles.handleBinaryDownload(service, service, new byte[0]).status);
    }

    /** The first back closes a keyboard. Once that has closed by itself, the same back would close the page below. */
    @Test public void aBackMeantForTheKeyboardDoesNotReachThePage() throws Exception {
        A11y typing = screen();
        typing.app("Form", Node.of("test.form", "View", 0, 0, 320, 470));
        AccessibilityWindowInfo keyboard = typing.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                new Rect(0, 300, 320, 470), Node.of("test.keyboard", "View", 0, 300, 320, 470));
        java.util.List<AccessibilityWindowInfo> windows = new java.util.ArrayList<>(typing.service.getWindows());
        shadowOf(service).setWindows(windows);
        shadowOf(service).setRootInActiveWindow(typing.service.getRootInActiveWindow());
        begin();
        JSONObject back = viewer().put("action", "back").put("screenshot_id", frameID());
        JSONObject home = viewer().put("action", "home");

        windows.remove(keyboard);
        shadowOf(service).setWindows(windows);
        AccessibilityEvent closed = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED);
        ReflectionHelpers.setField(AccessibilityEvent.class, closed, "mWindowChangeTypes", AccessibilityEvent.WINDOWS_CHANGE_REMOVED);
        service.onAccessibilityEvent(closed);
        refusal(call("take_input", back), "stale_screenshot");
        assertEquals(0, service.backPresses);

        // From a picture without the keyboard it is meant for the page. Home leads to the same place from anywhere.
        assertEquals("sent", call("take_input", back.put("screenshot_id", frameID())).getString("outcome"));
        assertEquals(1, service.backPresses);
        home.put("screenshot_id", frameID());
        service.onAccessibilityEvent(closed);
        assertEquals("sent", call("take_input", home).getString("outcome"));
        assertEquals(1, service.homePresses);
    }

    private static boolean held() {
        PowerManager.WakeLock lock = ShadowPowerManager.getLatestWakeLock();
        return lock != null && lock.isHeld();
    }

    private void home() throws Exception {
        JSONObject input = viewer().put("action", "home")
                .put("screenshot_id", frameID());
        assertEquals("sent", call("take_input", input).getString("outcome"));
    }

    @Test public void successfulInputAloneKeepsTheDisplayForFifteenSeconds() throws Exception {
        ShadowPowerManager.clearWakeLocks();
        BridgeState.update(e -> e.serviceRunning = true);
        Prefs.setKeepScreenOn(service, true);
        begin();
        assertTrue(call("take_frame", viewer()).has("base64"));
        assertFalse(held());
        home();
        assertTrue(held());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10));
        assertTrue(call("take_frame", viewer()).has("base64"));
        assertTrue(held());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6));
        assertFalse(held());
        Prefs.setKeepScreenOn(service, false);
        home();
        assertFalse(held());
        Prefs.setKeepScreenOn(service, true);
        home();
        assertTrue(held());
        service.afterAction = TakeControl::freeze;
        home();
        assertFalse(held());
        begin();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        service.afterAction = () -> show("test.secret");
        home();
        service.screenHold.checkWindow("test.secret", false);
        assertTrue(held());
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertFalse(held());
        ShadowPowerManager.clearWakeLocks();
    }

    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void theOwnerSeesAndLeavesAnAppThatHangs() throws Exception {
        SlowApps.reset();
        try {
            begin();
            for (String pkg : new String[] {"test.form", "test.unknown"}) {
                if (pkg.equals("test.form")) frameID(); // so that its name is known
                else show(pkg);
                SlowApps.takes(pkg, SlowApps.NEVER);
                int homes = service.homePresses;
                long start = SystemClock.uptimeMillis();
                home();
                assertEquals(pkg, homes + 1, service.homePresses);
                assertTrue("no question took its five seconds", SystemClock.uptimeMillis() - start < SlowApps.NEVER);
            }
        } finally {
            SlowApps.reset();
        }
    }

    private void split(String left, String right) {
        A11y w = screen();
        AccessibilityWindowInfo front = w.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Left", new Rect(0, 0, 160, 470),
                Node.of(left, "View", 0, 0, 160, 470));
        shadowOf(front).setActive(true);
        shadowOf(front).setFocused(true);
        w.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Right", new Rect(160, 0, 320, 470), Node.of(right, "View", 160, 0, 320, 470));
        shadowOf(service).setWindows(w.service.getWindows());
        shadowOf(service).setRootInActiveWindow(front.getRoot());
    }

    /** Opening a page keeps an app busy for longer than a hurried question waits. What the owner does meanwhile still goes to it. */
    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void anAppThatIsBusyForAMomentGetsEveryInput() throws Exception {
        for (boolean two : new boolean[] {false, true}) {
            SlowApps.reset();
            try {
                if (two) split("test.form", "test.other");
                begin();
                JSONObject args = tap(1);
                assertEquals("sent", call("take_input", args).optString("outcome"));
                SlowApps.takes("test.form", 600);
                JSONObject again = call("take_input", args.put("seq", 2).put("x", 55));
                assertEquals(two + again.toString(), "sent", again.optString("outcome"));
                int seq = 2;
                for (long takes : new long[] {600, SlowApps.NEVER}) {
                    for (String action : new String[] {"swipe", "home"}) {
                        SlowApps.takes("test.form", 0);
                        args = tap(++seq).put("action", action).put("x2", 40).put("y2", 140);
                        SlowApps.takes("test.form", takes);
                        JSONObject r = call("take_input", args);
                        assertEquals(two + action + takes + r, "sent", r.optString("outcome"));
                    }
                }
                SlowApps.takes("test.form", 0);
                assertTrue(call("take_end", viewer()).getBoolean("ok"));
            } finally {
                SlowApps.reset();
            }
        }
    }

    @Test public void pendingAgentMustDrainBeforeOwnerCanSeeAnything() throws Exception {
        assertTrue(TakeControl.enterAgent(service));
        FutureTask<JSONObject> claim = new FutureTask<>(() -> call("take_begin", viewer()));
        try {
            new Thread(claim).start();
            assertThrows(java.util.concurrent.TimeoutException.class, () -> claim.get(60, TimeUnit.MILLISECONDS));
            assertFalse(TakeControl.blocked(service));
        } finally {
            TakeControl.exitAgent();
        }
        assertTrue(claim.get(3, TimeUnit.SECONDS).getBoolean("ok"));
        assertTrue(TakeControl.blocked(service));
    }

    /** tsfunnel drops the answer of an agent's phone_wait at once, but the phone went on looking until its time was up. */
    @Test public void aWaitOfAnAgentEndsWhenTheOwnerTakesControl() throws Exception {
        ownerGetsThePhoneDuring("wait", new JSONObject().put("text", "Nowhere").put("timeout_ms", 10000));
    }

    /** With another client on the screen, tsfunnel first has the phone look for the window that a phone_wait names. */
    @Test public void aWaitForAWindowEndsWhenTheOwnerTakesControl() throws Exception {
        ownerGetsThePhoneDuring("same_window", new JSONObject().put("window", "test.absent")
                .put("others", new org.json.JSONArray().put("test.form")).put("wait_ms", 10000));
    }

    private void ownerGetsThePhoneDuring(String action, JSONObject p) throws Exception {
        FutureTask<JSONObject> wait = new FutureTask<>(() -> rpc.dispatch(action, p, SystemClock.uptimeMillis() + 15000, "", 0));
        new Thread(wait).start();
        assertThrows(java.util.concurrent.TimeoutException.class, () -> wait.get(300, TimeUnit.MILLISECONDS));
        FutureTask<JSONObject> claim = new FutureTask<>(() -> rpc.dispatch("take_begin", viewer(),
                SystemClock.uptimeMillis() + 15000, "", 0));
        long start = System.nanoTime();
        new Thread(claim).start();
        while (!claim.isDone()) { // the phone's clock goes with the real one
            Thread.sleep(10);
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10));
        }
        long took = (System.nanoTime() - start) / 1_000_000;
        assertTrue(claim.get().toString(), claim.get().optBoolean("ok"));
        assertTrue("control came after " + took + " ms", took < 2000);
        refusal(wait.get(3, TimeUnit.SECONDS), "owner_control");
    }

    /** A list can take 45 seconds to read. The claim gave up long before that, and nobody had the phone then. */
    @Test public void aListThatIsReadEndsWhenTheOwnerTakesControl() throws Exception {
        A11y a = screen();
        Node list = Node.of("test.form", "androidx.recyclerview.widget.RecyclerView", 0, 0, 320, 470).scroll();
        list.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        for (int i = 0; i < 5; i++) {
            list.add(Node.of("test.form", "android.widget.TextView", 0, i * 90, 320, i * 90 + 90).text("Row " + i));
        }
        a.app("List", Node.of("test.form", "View", 0, 0, 320, 470).add(list));
        shadowOf(service).setWindows(a.service.getWindows());
        shadowOf(service).setRootInActiveWindow(a.service.getRootInActiveWindow());
        java.util.concurrent.atomic.AtomicInteger pages = new java.util.concurrent.atomic.AtomicInteger();
        shadowOf(list.info).setOnPerformActionListener((action, args) -> {
            int page = pages.incrementAndGet();
            try {
                Thread.sleep(100); // the page takes its time
            } catch (InterruptedException e) {
                return false;
            }
            for (int i = 0; i < 5; i++) list.kids().get(i).text("Row " + (page * 4 + i));
            return true;
        });
        ownerGetsThePhoneDuring("read_list", new JSONObject().put("max_scrolls", 30).put("max_items", 500));
        assertTrue("it was under way", pages.get() > 0);
    }

    /** An input runs to its end, and a claim that gives up on it leaves the next wait alone. */
    @Test public void aClaimThatFailedEndsNoLaterWait() throws Exception {
        assertTrue(TakeControl.enterAgent(service));
        try {
            FutureTask<JSONObject> claim = new FutureTask<>(() -> rpc.dispatch("take_begin", viewer(),
                    SystemClock.uptimeMillis() + 300, "", 0));
            new Thread(claim).start();
            refusal(claim.get(3, TimeUnit.SECONDS), "busy");
        } finally {
            TakeControl.exitAgent();
        }
        JSONObject wait = call("wait", new JSONObject().put("text", "Nowhere").put("timeout_ms", 0).put("return_tree", false));
        assertFalse(wait.toString(), wait.has("error_code"));
        assertFalse(wait.toString(), wait.getBoolean("matched"));
    }

    @Test public void lockAndPauseStillRefuseOwnerPixelsAndInput() throws Exception {
        begin();
        KeyguardManager km = (KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
        shadowOf(km).setKeyguardLocked(true);
        shadowOf(km).setIsDeviceLocked(true);
        for (String op : new String[]{"take_frame", "take_input"}) refusal(call(op, viewer()), "device_locked");
        shadowOf(km).setKeyguardLocked(false);
        shadowOf(km).setIsDeviceLocked(false);
        assertEquals(0, service.captures);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        for (String op : new String[]{"take_frame", "take_input", "take_begin"}) refusal(call(op, viewer()), "paused");
        assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
    }

    @Test public void ownerFieldEditHonorsTheInputPauseEpoch() throws Exception {
        begin();
        JSONObject text = viewer().put("action", "text").put("text", "edit").put("screenshot_id", frameID());
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            fail("A queued edit reached the app after a pause");
            return false;
        });
        Runnable queued = InputPauseGuard.atArrival(service, () -> refusal(call("take_input", text), "paused"));
        InputPauseGuard.setPaused(service, true);
        InputPauseGuard.setPaused(service, false);
        queued.run();
    }

    @Test public void onlyActiveViewerCanOperateProtectedAppsAndDroidPod() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        long seq = 0;
        for (String pkg : new String[]{"test.secret", BridgeService.PACKAGE}) {
            field = show(pkg);
            String code = pkg.equals(BridgeService.PACKAGE) ? "protected_ui" : "blocked_app";
            assertEquals(code, assertThrows(BridgeException.class, () -> service.guardScreen(true)).code);
            begin();
            refusal(call("take_frame", viewer().put("session", "wrong")), "owner_control");
            refusal(call("take_frame", viewer().put("_caller_id", "agent")), "owner_control");
            refusal(call("screenshot", new JSONObject()), "owner_control");
            assertEquals("owner_control", assertThrows(BridgeException.class,
                    () -> service.ownerPress(1, 1, service.ownerLayout(), false)).code);
            JSONObject full = stream("");
            assertTrue(full.toString(), full.has("base64"));
            assertFalse(full.has("file_id") || full.has("package"));
            for (String action : new String[]{"tap", "long_press", "swipe"}) {
                gesture(tap(++seq).put("action", action).put("x2", 40).put("y2", 140));
            }
            shadowOf(field.info).setOnPerformActionListener((action, args) -> {
                if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
                field.text(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
                return true;
            });
            JSONObject text = viewer().put("action", "text").put("text", "owner edit").put("screenshot_id", frameID());
            assertEquals("sent", sendText(text).getString("outcome"));
            assertEquals("owner edit", field.info.getText().toString());
            home();
            assertTrue(call("take_end", viewer()).getBoolean("ok"));
            refusal(call("take_frame", viewer()), "owner_control");
            assertEquals(code, call("screenshot", new JSONObject()).optString("error_code"));
            assertEquals(code, call("click", new JSONObject().put("x", 1).put("y", 1)).optString("error_code"));
            assertEquals(0, service.images.size());
        }
    }

    @Test @Config(sdk = 29)
    public void legacyViewerRequiresLocalCaptureConsentAndRechecksTheSession() throws Exception {
        show(BridgeService.PACKAGE);
        begin();
        long consent = LegacyScreenCapture.beginConsent();
        try {
            refusal(call("take_frame", viewer()), "protected_ui");
            refusal(call("take_input", viewer()), "protected_ui");
        } finally {
            LegacyScreenCapture.cancelConsent(consent);
        }
        refusal(call("take_frame", viewer()), "screenshot_consent");
        Screenshot.ScreenContext screen = service.screenContext();
        try {
            LegacyScreenCapture.setBackendForTest(ctx ->
                    Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888));
            assertTrue(call("take_frame", viewer()).has("base64"));
            LegacyScreenCapture.setBackendForTest(ctx -> {
                TakeControl.freeze();
                return Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888);
            });
            refusal(call("take_frame", viewer()), "owner_control");
        } finally {
            LegacyScreenCapture.setBackendForTest(null);
        }
    }

    @Test public void protectedNotificationIsVisibleOnlyToTheOwner() throws Exception {
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts",
                java.util.Collections.singleton("private notice"));
        A11y shade = new A11y();
        Node notice = Node.of("com.android.systemui", "TextView", 0, 0, 320, 100).text("Private notice");
        shade.window(android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM, "Shade",
                new android.graphics.Rect(0, 0, 320, 470), notice);
        shadowOf(service).setWindows(shade.service.getWindows());
        assertEquals("blocked_notification", assertThrows(BridgeException.class, service::guardPixels).code);
        begin();
        assertTrue(stream("").has("base64"));
        gesture(tap(1));
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertEquals("blocked_notification", assertThrows(BridgeException.class, service::guardPixels).code);
    }

    @Test public void ownerFrameIsNeverAnAgentImageAndInputConsumesGeometry() throws Exception {
        begin();
        JSONObject frame = call("take_frame", viewer());
        assertTrue(frame.toString(), frame.has("base64"));
        assertFalse(frame.has("file_id") || frame.has("package"));
        assertNull(ReflectionHelpers.callInstanceMethod(service, "lastScreenshotFor",
                ReflectionHelpers.ClassParameter.from(JSONObject.class, new JSONObject())));
        String id = frame.getString("screenshot_id");
        // One further capture during a tap must not invalidate the displayed frame.
        assertFalse(id.equals(frameID()));
        String text = "한글 입력";
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            field.text(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
            return true;
        });
        JSONObject p = viewer().put("screenshot_id", id).put("action", "text").put("text", text);
        JSONObject result = sendText(p);
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertEquals(1, result.length());
        assertEquals(text, field.info.getText());
        refusal(call("take_input", p), "stale_screenshot");
        p.put("screenshot_id", frameID());
        assertEquals("sent", sendText(p.put("text", "")).optString("outcome"));
        assertEquals("", field.info.getText().toString());
        p.put("screenshot_id", frameID());
        show("test.another");
        refusal(call("take_input", p), "stale_screenshot");
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertNull(ReflectionHelpers.getField(service, "current"));
        assertFalse(call("status", new JSONObject()).toString().contains(text));
    }

    private JSONObject sendText(JSONObject p) throws Exception {
        // The accessibility node returned to the service is a copy in Robolectric.
        // Let the bounded, asynchronous verification of its displayed text finish.
        FutureTask<JSONObject> type = new FutureTask<>(() -> call("take_input", p));
        new Thread(type).start();
        for (int i = 0; i < 100 && !type.isDone(); i++) {
            Thread.sleep(5);
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(25));
        }
        return type.get(1, TimeUnit.SECONDS);
    }

    private String frameID() throws Exception {
        JSONObject frame = call("take_frame", viewer());
        if (frame.has("retry_ms")) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(frame.getLong("retry_ms")));
            frame = call("take_frame", viewer());
        }
        return frame.getString("screenshot_id");
    }

    private void gesture(JSONObject args) throws Exception {
        org.robolectric.shadows.ShadowAccessibilityService shadow = shadowOf(service);
        int count = shadow.getGesturesDispatched().size();
        FutureTask<JSONObject> task = new FutureTask<>(() -> call("take_input", args));
        new Thread(task).start();
        for (int i = 0; i < 200 && !task.isDone() && shadow.getGesturesDispatched().size() <= count; i++) {
            Thread.sleep(5);
        }
        if (shadow.getGesturesDispatched().size() > count) {
            org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch d =
                    shadow.getGesturesDispatched().get(count);
            d.callback().onCompleted(d.description());
        }
        JSONObject result = task.get(2, TimeUnit.SECONDS);
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertEquals(count + 1, shadow.getGesturesDispatched().size());
    }

    private JSONObject stream(String id) throws Exception {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(335));
        return call("take_frame", viewer().put("base_id", id));
    }

    @Test public void onlyAnImmediatelyPrecedingOwnerFrameCanSupplyThePatchBase() throws Exception {
        begin();
        JSONObject full = stream("");
        assertTrue(full.toString(), full.has("base64"));
        assertFalse(full.has("patch_height") || full.has("package"));
        String first = full.getString("screenshot_id");
        JSONObject same = stream(first);
        assertTrue(same.getBoolean("unchanged"));
        assertTrue(same.getBoolean("ok"));
        assertNotEquals(first, same.getString("screenshot_id"));
        assertFalse(same.has("base64") || same.has("patch_height"));
        JSONObject old = stream(first);
        assertTrue(old.has("base64"));
        show("test.another");
        JSONObject changed = stream(old.getString("screenshot_id"));
        assertTrue(changed.has("base64"));
        show(BridgeService.PACKAGE);
        String id = changed.getString("screenshot_id");
        JSONObject own = stream(id);
        assertTrue(own.has("base64"));
        assertFalse(own.has("patch_height") || own.has("unchanged"));
        show("test.another");
        assertTrue(stream(id).has("base64"));
    }

    @Test public void jpegPatchesCoverAllChangedBandsAndClampAtLastRow() throws Exception {
        Screenshot shot = Screenshot.create(320, 470, new JSONObject(), null);
        Bitmap pixels = Bitmap.createBitmap(320, 470, Bitmap.Config.ARGB_8888);
        try {
            OwnerFrameEncoder first = new OwnerFrameEncoder(null, false);
            JSONObject full = first.encode(pixels, shot, 60).result;
            assertFalse(full.has("patch_y"));
            pixels.setPixel(1, 77, android.graphics.Color.RED);
            pixels.setPixel(319, 226, android.graphics.Color.RED);
            OwnerFrameEncoder next = new OwnerFrameEncoder(first.hashes, false);
            JSONObject patch = next.encode(pixels, shot, 60).result;
            assertEquals(320, patch.getInt("image_width"));
            assertEquals(470, patch.getInt("image_height"));
            assertEquals(64, patch.getInt("patch_y"));
            assertEquals(192, patch.getInt("patch_height"));
            byte[] bytes = android.util.Base64.decode(patch.getString("base64"), android.util.Base64.NO_WRAP);
            Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            assertEquals(320, decoded.getWidth());
            assertEquals(192, decoded.getHeight());
            decoded.recycle();
            pixels.setPixel(1, 469, android.graphics.Color.BLUE);
            JSONObject tail = new OwnerFrameEncoder(next.hashes, false).encode(pixels, shot, 60).result;
            assertEquals(448, tail.getInt("patch_y"));
            assertEquals(22, tail.getInt("patch_height"));
            assertFalse(tail.has("patch_x") || tail.has("patch_width"));
        } finally {
            pixels.recycle();
        }
    }

    @Test public void onlyAnOptedInStreamGetsNarrowPatches() throws Exception {
        begin();
        String full = stream("").getString("screenshot_id");
        service.pixel = android.graphics.Color.BLUE;
        JSONObject band = stream(full);
        assertTrue(band.has("patch_height"));
        assertFalse(band.has("patch_width") || band.has("patch_x"));
        service.pixel = android.graphics.Color.RED;
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(335));
        JSONObject tile = call("take_frame", viewer().put("base_id", band.getString("screenshot_id"))
                .put("crop", true));
        assertEquals(64, tile.getInt("patch_x"));
        assertEquals(64, tile.getInt("patch_width"));
        assertEquals(192, tile.getInt("patch_y"));
        assertEquals(64, tile.getInt("patch_height"));
        assertTrue(stream(tile.getString("screenshot_id")).getBoolean("unchanged"));
    }

    @Test public void narrowPatchesClampAtEdgesAndCanSpanTheFullHeight() throws Exception {
        Screenshot shot = Screenshot.create(317, 470, new JSONObject(), null);
        Bitmap pixels = Bitmap.createBitmap(317, 470, Bitmap.Config.ARGB_8888);
        try {
            OwnerFrameEncoder first = new OwnerFrameEncoder(null, true);
            JSONObject full = first.encode(pixels, shot, 60).result;
            assertFalse(full.has("patch_width") || full.has("patch_height"));
            pixels.setPixel(316, 469, android.graphics.Color.BLUE);
            OwnerFrameEncoder edge = new OwnerFrameEncoder(first.hashes, true);
            JSONObject tile = edge.encode(pixels, shot, 60).result;
            assertEquals(256, tile.getInt("patch_x"));
            assertEquals(448, tile.getInt("patch_y"));
            assertEquals(61, tile.getInt("patch_width"));
            assertEquals(22, tile.getInt("patch_height"));
            byte[] bytes = android.util.Base64.decode(tile.getString("base64"), android.util.Base64.NO_WRAP);
            Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            assertEquals(61, decoded.getWidth());
            assertEquals(22, decoded.getHeight());
            decoded.recycle();
            pixels.setPixel(129, 0, android.graphics.Color.RED);
            pixels.setPixel(316, 469, android.graphics.Color.GREEN);
            OwnerFrameEncoder column = new OwnerFrameEncoder(edge.hashes, true);
            JSONObject patch = column.encode(pixels, shot, 60).result;
            assertEquals(128, patch.getInt("patch_x"));
            assertEquals(189, patch.getInt("patch_width"));
            assertEquals(0, patch.getInt("patch_y"));
            assertEquals(470, patch.getInt("patch_height"));
            assertTrue(new OwnerFrameEncoder(column.hashes, true).encode(pixels, shot, 60)
                    .result.getBoolean("unchanged"));
        } finally {
            pixels.recycle();
        }
    }

    @Test public void earlyFrameDoesNotSleepOrConsumeInputGeometry() throws Exception {
        begin();
        String id = frameID();
        JSONObject early = call("take_frame", viewer());
        assertEquals(2, early.length());
        assertTrue(early.getBoolean("ok"));
        assertTrue(early.getInt("retry_ms") > 0 && early.getInt("retry_ms") <= 335);
        assertEquals(1, service.captures);
        gesture(viewer().put("action", "tap").put("x", 30).put("y", 50).put("screenshot_id", id));
        assertNotEquals(id, frameID());
        assertEquals(2, service.captures);
    }

    @Test public void onlyNewContentOrAWindowChangeSignalsTheOwnerCapture() throws Exception {
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_CLICKED);
        PhoneAccessibilityService.OwnerUpdate update = service.watchOwnerTap(event.getWindowId());
        event.setEventTime(update.since);
        service.onAccessibilityEvent(event);
        assertEquals(1, update.changed.getCount());
        event.setEventType(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        event.setEventTime(update.since - 1);
        service.onAccessibilityEvent(event);
        assertEquals(1, update.changed.getCount());
        event.setEventTime(update.since);
        service.onAccessibilityEvent(event);
        assertEquals(0, update.changed.getCount());

        update = service.watchOwnerTap(event.getWindowId() + 1);
        event.setEventTime(update.since);
        service.onAccessibilityEvent(event);
        assertEquals(1, update.changed.getCount());
        event.setEventType(AccessibilityEvent.TYPE_WINDOWS_CHANGED);
        service.onAccessibilityEvent(event);
        assertEquals(0, update.changed.getCount());
        service.awaitOwnerUpdate(SystemClock.uptimeMillis() + 100);
        assertNull(ReflectionHelpers.getField(service, "ownerUpdate"));
    }

    @Test public void tapWatchDoesNotDelayCooldownAndExpiresEvenForSilentApps() throws Exception {
        begin();
        JSONObject args = tap(1);
        gesture(args);
        PhoneAccessibilityService.OwnerUpdate update = ReflectionHelpers.getField(service, "ownerUpdate");
        assertNotNull(update);
        assertTrue(update.until > 0 && update.until <= SystemClock.uptimeMillis() + 40);
        String id = args.getString("screenshot_id");
        JSONObject pending = call("take_frame", viewer().put("base_id", id));
        assertTrue(pending.getInt("retry_ms") > 0);
        assertSame(update, ReflectionHelpers.getField(service, "ownerUpdate"));
        assertTrue(stream(id).has("screenshot_id"));
        assertNull(ReflectionHelpers.getField(service, "ownerUpdate"));
        gesture(tap(2));
        assertNotNull(ReflectionHelpers.getField(service, "ownerUpdate"));
        TakeControl.freeze();
        assertNull(ReflectionHelpers.getField(service, "ownerUpdate"));
    }

    @Test public void systemRateLimitIsTransientAndOtherFailuresStillBlock() throws Exception {
        begin();
        shadowOf(service).setTakeScreenshotErrorCode(ViewerService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT);
        JSONObject pending = call("take_frame", viewer());
        assertTrue(pending.getBoolean("ok"));
        assertTrue(pending.getInt("retry_ms") > 0);
        assertFalse(pending.has("base64"));
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(pending.getLong("retry_ms")));
        shadowOf(service).setTakeScreenshotErrorCode(ViewerService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR);
        refusal(call("take_frame", viewer()), "screenshot_failed");
    }

    private JSONObject tap(long seq) throws Exception {
        return viewer().put("action", "tap").put("x", 30).put("y", 50)
                .put("seq", seq).put("screenshot_id", frameID());
    }

    /** Video pictures that the display drew at given times. */
    static class Pictures implements OwnerVideo.Source {
        long cursor, at, change;
        boolean fresh = true;
        int stops, polls;
        /** Runs once, while the encoder is asked. */
        Runnable meanwhile;

        void draw() {
            at = SystemClock.uptimeMillis();
            fresh = true;
        }

        @Override public OwnerVideo.Batch poll(Screenshot shot, long after, long change) {
            polls++;
            this.change = change;
            Runnable r = meanwhile;
            meanwhile = null;
            if (r != null) r.run();
            if (after != cursor) return null;
            java.util.List<VideoQueue.Unit> units = fresh
                    ? java.util.List.of(new VideoQueue.Unit(new byte[] {1, 2, 3}, cursor == 0, at, at, false, false)) : java.util.List.of();
            if (fresh) cursor++;
            fresh = false;
            return new OwnerVideo.Batch(units, cursor, at);
        }

        @Override public void stop() {
            stops++;
            cursor = 0;
            fresh = true;
        }
    }

    private Pictures video() throws Exception {
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        begin();
        SystemClock.sleep(1000);
        pictures.draw();
        return pictures;
    }

    @After public void noVideo() {
        OwnerVideo.setSourceForTest(null);
    }

    private JSONObject videoFrame(long after) throws Exception {
        return call("take_frame", viewer().put("base_id", "").put("video", true).put("video_after", after));
    }

    private JSONObject tapOn(JSONObject picture, long seq) throws Exception {
        return viewer().put("screenshot_id", picture.getString("screenshot_id"))
                .put("seq", seq).put("action", "tap").put("x", 10).put("y", 10);
    }

    @Test public void videoReachesOnlyTheViewerAndEndsWithEveryHandoff() throws Exception {
        Pictures pictures = video();
        refusal(call("take_frame", viewer().put("session", "old").put("video", true)), "owner_control");
        JSONObject first = videoFrame(0);
        assertTrue(first.toString(), first.getBoolean("key"));
        assertEquals("[3]", first.getJSONArray("units").toString());
        assertEquals("AQID", first.getString("base64"));
        assertEquals(1, first.getLong("video_cursor"));
        // No accessibility screenshot is taken along the way.
        assertEquals(0, service.captures);
        assertTrue(videoFrame(1).getBoolean("unchanged"));
        assertEquals(30, videoFrame(7).getInt("retry_ms"));

        int stops = pictures.stops;
        TakeControl.freeze();
        assertEquals(stops + 1, pictures.stops);
        refusal(videoFrame(0), "owner_control");
        begin();
        stops = pictures.stops;
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertEquals(stops + 1, pictures.stops);
        refusal(videoFrame(0), "owner_control");
    }

    private JSONObject watch(long after) throws Exception {
        return call("take_watch", new JSONObject().put("after", after));
    }

    @Test public void watchingLeavesThePhoneToTheAgent() throws Exception {
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        // An agent call is still running, and another one starts meanwhile.
        assertTrue(TakeControl.enterAgent(service));
        try {
            JSONObject first = watch(0);
            assertTrue(first.toString(), first.getBoolean("key"));
            assertEquals("AQID", first.getString("base64"));
            assertTrue(watch(1).getBoolean("unchanged"));
            assertEquals(30, watch(7).getInt("retry_ms"));
            assertTrue(TakeControl.enterAgent(service));
            TakeControl.exitAgent();
        } finally {
            TakeControl.exitAgent();
        }
        assertFalse(TakeControl.blocked(service));
        assertEquals(0, service.captures);
    }

    @Test public void aWatchedPictureCannotAimAnInput() throws Exception {
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        JSONObject seen = watch(0);
        refusal(call("take_input", tapOn(seen, 1)), "owner_control");
        begin();
        refusal(call("take_input", tapOn(seen, 1)), "stale_screenshot");
    }

    @Test public void watchingEndsWhenSomeoneTakesControl() throws Exception {
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        watch(0);
        int stops = pictures.stops;
        begin();
        assertTrue(pictures.stops > stops);
        refusal(watch(0), "owner_control");
        // A lost viewer keeps the phone private until the owner returns it.
        TakeControl.freeze();
        refusal(watch(0), "owner_control");
        begin();
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertTrue(watch(0).toString(), watch(0).has("video_cursor") || watch(0).has("retry_ms"));
    }

    @Test public void askingForVideoDoesNotStartIt() throws Exception {
        JSONObject probe = new JSONObject().put("probe", true);
        assertFalse(call("take_watch", probe).getBoolean("ok"));
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        assertTrue(call("take_watch", probe).getBoolean("ok"));
        assertEquals(0, pictures.cursor);
        refusal(call("take_watch", probe.put(RpcDispatcher.PARAM_CALLER_ID, "agent")), "owner_control");
    }

    @Test public void watchingNeverFallsBackToScreenshots() throws Exception {
        refusal(watch(0), "screenshot_consent");
        assertEquals(0, service.captures);
    }

    @Test public void agentsCannotWatch() throws Exception {
        OwnerVideo.setSourceForTest(new Pictures());
        refusal(call("take_watch", new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "agent")), "owner_control");
    }

    /** A watch request that is past its first checks when {@code change} happens. */
    private Pictures watchDuring(Runnable change) throws Exception {
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        watch(0);
        pictures.draw();
        int polls = pictures.polls;
        int stops = pictures.stops;
        service.onScreen = change;
        refusal(watch(1), "owner_control");
        assertTrue("queued pictures are dropped", pictures.stops > stops);
        assertEquals("nothing starts again", polls, pictures.polls);
        assertEquals(0, pictures.cursor);
        return pictures;
    }

    @Test public void pausingWhileAPictureIsTakenLeavesNoVideoBehind() throws Exception {
        watchDuring(TakeControl::freeze);
    }

    // The phone can change hands and come back while the request is under way.
    @Test public void aRequestThatOutlivesAWholeHandoffCannotStartTheVideoAgain() throws Exception {
        watchDuring(() -> {
            try {
                begin();
                assertTrue(call("take_end", viewer()).getBoolean("ok"));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertFalse(TakeControl.blocked(service));
    }

    /** The Fold swaps its two displays behind the same id, whoever holds the phone. */
    @Test @Config(qualifiers = "w968dp-h2376dp-mdpi")
    public void unfoldingAndFoldingChangeThePictureAndWhatATapOnItMeans() throws Exception {
        Pictures pictures = video();
        JSONObject cover = videoFrame(0);
        assertEquals(720, cover.getInt("image_width"));
        assertEquals(1767, cover.getInt("image_height"));

        SystemClock.sleep(10);
        RuntimeEnvironment.setQualifiers("w1856dp-h2160dp-mdpi");
        // The display has not drawn the inner screen yet, and nothing has announced it.
        JSONObject between = videoFrame(1);
        refusal(call("take_input", tapOn(cover, 1)), "stale_screenshot");
        refusal(call("take_input", tapOn(between, 2)), "stale_screenshot");
        videoFrame(1);
        SystemClock.sleep(10);
        pictures.draw();
        JSONObject inner = videoFrame(1);
        // As wide as an agent's screenshot of it, since everything on it is smaller.
        assertEquals(1080, inner.getInt("image_width"));
        assertEquals(1257, inner.getInt("image_height"));
        gesture(tapOn(inner, 3).put("x", 540).put("y", 628));
        assertTappedAt(928, 1080);

        RuntimeEnvironment.setQualifiers("w2160dp-h1856dp-land-mdpi");
        videoFrame(2);
        SystemClock.sleep(10);
        pictures.draw();
        JSONObject turned = videoFrame(2);
        assertEquals(1080, turned.getInt("image_width"));
        assertEquals(928, turned.getInt("image_height"));

        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertEquals(1080, watch(0).getInt("image_width"));
        RuntimeEnvironment.setQualifiers("w968dp-h2376dp-port-mdpi");
        pictures.draw();
        JSONObject watched = watch(1);
        assertEquals(720, watched.getInt("image_width"));
        assertEquals(1767, watched.getInt("image_height"));
    }

    /** A client may hold one window while another works beside it. Neither notices that the owner looks on. */
    @Test public void watchingTakesNoWindowAndNoneStopsIt() throws Exception {
        Pictures pictures = new Pictures();
        OwnerVideo.setSourceForTest(pictures);
        InputLocks locks = ReflectionHelpers.getStaticField(RpcDispatcher.class, "inputLocks");
        int mine = service.screenContext().windowId;
        assertTrue(locks.tryWindow(mine, "click", "a").ok);
        try {
            assertTrue(watch(0).getBoolean("key"));
            assertEquals("click", locks.tryWindow(mine, "click", "b").busyWith);
            assertTrue("another window is as free as before", locks.tryWindow(mine + 1, "click", "b").ok);
            locks.releaseWindow(mine + 1);
        } finally {
            locks.releaseWindow(mine);
        }
        assertTrue(locks.tryGlobal("open_app", "a").ok);
        try {
            assertTrue(watch(1).getBoolean("unchanged"));
        } finally {
            locks.releaseGlobal();
        }
    }

    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void watchingAsksNoAppSoOneThatHangsDelaysNobody() throws Exception {
        SlowApps.reset();
        try {
            OwnerVideo.setSourceForTest(new Pictures());
            show("test.unknown");
            SlowApps.takes("test.unknown", SlowApps.NEVER);
            long start = SystemClock.uptimeMillis();
            assertTrue(watch(0).getBoolean("key"));
            assertEquals(start, SystemClock.uptimeMillis());
        } finally {
            SlowApps.reset();
        }
    }

    @Test public void aStillViewerNeverGetsVideo() throws Exception {
        video();
        JSONObject still = call("take_frame", viewer().put("base_id", ""));
        assertTrue(still.toString(), still.has("base64"));
        assertFalse(still.has("units") || still.has("video_cursor"));
        assertEquals(1, service.captures);
    }

    @Test public void videoKeepsItsNumberUntilThePictureIsOldOrTheScreenChanges() throws Exception {
        Pictures pictures = video();
        String id = videoFrame(0).getString("screenshot_id");
        for (int i = 1; i <= 5; i++) {
            SystemClock.sleep(33);
            pictures.draw();
            assertEquals(id, videoFrame(i).getString("screenshot_id"));
        }
        SystemClock.sleep(400);
        String later = videoFrame(6).getString("screenshot_id");
        assertNotEquals(id, later);
        show("test.other");
        assertNotEquals(later, videoFrame(6).getString("screenshot_id"));
    }

    @Test public void aVideoPictureFromBeforeAChangeCannotAimAtTheNewScreen() throws Exception {
        Pictures pictures = video();
        JSONObject before = videoFrame(0);
        SystemClock.sleep(10);
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED);
        service.onAccessibilityEvent(event);
        // The display has not drawn the new screen yet.
        JSONObject between = videoFrame(1);
        refusal(call("take_input", tapOn(between, 1)), "stale_screenshot");
        assertNotEquals(before.getString("screenshot_id"), between.getString("screenshot_id"));
        SystemClock.sleep(10);
        pictures.draw();
        gesture(tapOn(videoFrame(1), 2));
    }

    /** The same as anAppThatIsBusyForAMomentGetsEveryInput, for an owner who watches the video. */
    @Test @Config(sdk = 33, shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void aTapOnTheVideoReachesAnAppThatIsBusyForAMoment() throws Exception {
        for (boolean two : new boolean[] {false, true}) {
            for (boolean still : new boolean[] {false, true}) {
                SlowApps.reset();
                try {
                    if (two) split("test.form", "test.other");
                    Pictures pictures = video();
                    assertEquals("sent", call("take_input", tapOn(videoFrame(0), 1)).optString("outcome"));
                    SlowApps.takes("test.form", 600);
                    JSONObject busy = videoFrame(1);
                    if (!still) {
                        SystemClock.sleep(10);
                        pictures.draw();
                        busy = videoFrame(1);
                    }
                    JSONObject r = call("take_input", tapOn(busy, 2));
                    assertEquals("two " + two + " still " + still + r, "sent", r.optString("outcome"));
                    SlowApps.takes("test.form", 0);
                    r = call("take_input", tapOn(videoFrame(pictures.cursor), 3));
                    assertEquals("afterwards, two " + two + " still " + still + r, "sent", r.optString("outcome"));
                    assertTrue(call("take_end", viewer()).getBoolean("ok"));
                } finally {
                    SlowApps.reset();
                }
            }
        }
    }

    // A browser with a slow decoder can show a picture of the next record and
    // still send the number of the one before. That is only safe because the
    // phone compares the layout again when the input arrives.
    @Test public void anOlderNumberIsRefusedOnceTheLayoutHasChanged() throws Exception {
        Pictures pictures = video();
        JSONObject older = videoFrame(0);
        SystemClock.sleep(10);
        // The same app and window, but its contents have moved.
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        SystemClock.sleep(10);
        pictures.draw();
        assertNotEquals(older.getString("screenshot_id"), videoFrame(1).getString("screenshot_id"));
        refusal(call("take_input", tapOn(older, 1)), "stale_screenshot");
        assertEquals(0, shadowOf(service).getGesturesDispatched().size());
        gesture(tapOn(videoFrame(2), 2));
    }

    // JPEGs and video pictures of the same screen have different sizes, and the
    // viewer sends coordinates of the one it shows.
    @Test @Config(qualifiers = "w1080dp-h1920dp-mdpi")
    public void aTapIsMappedThroughTheSizeOfThePictureItWasAimedWith() throws Exception {
        Pictures pictures = video();
        videoFrame(0);
        long seq = 1;
        for (int wait : new int[] {0, 200, 390}) {
            SystemClock.sleep(1000);
            JSONObject still = call("take_frame", viewer());
            assertEquals(540, still.getInt("image_width"));
            assertEquals(960, still.getInt("image_height"));
            SystemClock.sleep(wait);
            pictures.draw();
            JSONObject moving = videoFrame(pictures.cursor);
            assertEquals(720, moving.getInt("image_width"));
            assertEquals(1280, moving.getInt("image_height"));
            // The center of either picture is the center of the screen.
            gesture(tapOn(still, seq++).put("x", 270).put("y", 480));
            assertTappedAt(540, 960);
            gesture(tapOn(moving, seq++).put("x", 360).put("y", 640));
            assertTappedAt(540, 960);
        }
    }

    private void assertTappedAt(int x, int y) {
        java.util.List<org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch> all =
                shadowOf(service).getGesturesDispatched();
        android.graphics.RectF at = new android.graphics.RectF();
        all.get(all.size() - 1).description().getStroke(0).getPath().computeBounds(at, true);
        assertEquals(x, at.left, 1);
        assertEquals(y, at.top, 1);
    }

    // The display drew nothing after the change, for whatever reason. Waiting
    // proves nothing about what the viewer sees, so it must not help.
    @Test public void noAmountOfTimeMakesAnOldPictureAimAtTheNewApp() throws Exception {
        Pictures pictures = video();
        JSONObject old = videoFrame(0);
        SystemClock.sleep(10);
        long before = SystemClock.uptimeMillis();
        SystemClock.sleep(10);
        show("test.other");
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        refusal(call("take_input", tapOn(old, 1)), "stale_screenshot");
        long seq = 2;
        for (int wait : new int[] {100, 100, 800, 5000}) {
            SystemClock.sleep(wait);
            JSONObject same = videoFrame(1);
            assertTrue(same.toString(), same.getBoolean("unchanged"));
            refusal(call("take_input", tapOn(same, seq++)), "stale_screenshot");
            // Nor may a button act on an app that the owner does not see.
            same = videoFrame(1);
            refusal(call("take_input", viewer().put("screenshot_id", same.getString("screenshot_id"))
                    .put("seq", seq++).put("action", "back")), "stale_screenshot");
        }
        assertEquals(0, shadowOf(service).getGesturesDispatched().size());
        assertTrue("the encoder is asked for a newer picture", pictures.change > before);

        // A picture that only arrives late does not count either.
        pictures.fresh = true;
        refusal(call("take_input", tapOn(videoFrame(1), seq++)), "stale_screenshot");
        SystemClock.sleep(10);
        pictures.draw();
        gesture(tapOn(videoFrame(2), seq));
        assertEquals(1, shadowOf(service).getGesturesDispatched().size());
    }

    @Test public void anotherAppNeedsANewPictureEvenBeforeItsEventArrives() throws Exception {
        Pictures pictures = video();
        videoFrame(0);
        SystemClock.sleep(10);
        show("test.other");
        refusal(call("take_input", tapOn(videoFrame(1), 1)), "stale_screenshot");
        SystemClock.sleep(500);
        refusal(call("take_input", tapOn(videoFrame(1), 2)), "stale_screenshot");
        // Found when the first of these requests looked. Drawn after that, so it shows it.
        videoFrame(1);
        SystemClock.sleep(10);
        pictures.draw();
        gesture(tapOn(videoFrame(1), 3));
    }

    @Test public void videoSaysWhetherItShowsTheLastInput() throws Exception {
        Pictures pictures = video();
        JSONObject first = videoFrame(0);
        SystemClock.sleep(5);
        gesture(tapOn(first, 1));
        SystemClock.sleep(5);
        assertTrue(videoFrame(1).optBoolean("before_input"));
        pictures.draw();
        assertFalse(videoFrame(1).optBoolean("before_input"));
    }

    /** An app can show another page without an event. Until the display has drawn again, nobody has seen that page. */
    @Test public void noAmountOfTimeMakesAnOldPictureTheResultOfABack() throws Exception {
        Pictures pictures = video();
        JSONObject page = videoFrame(0);
        SystemClock.sleep(5);
        long pressed = SystemClock.uptimeMillis();
        assertEquals("sent", call("take_input", viewer().put("screenshot_id", page.getString("screenshot_id"))
                .put("seq", 1).put("action", "back")).optString("outcome"));
        assertEquals(1, service.backPresses);
        for (int wait : new int[] {10, 200, 1000}) {
            SystemClock.sleep(wait);
            JSONObject old = videoFrame(1);
            assertTrue(wait + " ms: " + old, old.optBoolean("before_input"));
        }
        assertTrue("the encoder is asked for a newer picture", pictures.change >= pressed);
        pictures.draw();
        assertFalse(videoFrame(1).optBoolean("before_input"));
    }

    @Test public void burstNeedsFreshSequencesAndStableGeometry() throws Exception {
        begin();
        JSONObject args = tap(1);
        gesture(args);
        gesture(args.put("seq", 2).put("x", 55));
        refusal(call("take_input", args), "stale_input");
        args = tap(3);
        gesture(args);
        refusal(call("take_input", args.put("action", "home").put("seq", 4)), "stale_screenshot");
        args = tap(5);
        gesture(args);
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1201));
        refusal(call("take_input", args.put("seq", 6)), "stale_screenshot");
        args = tap(7);
        gesture(args);
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        refusal(call("take_input", args.put("seq", 8)), "stale_screenshot");
        assertEquals(5, shadowOf(service).getGesturesDispatched().size());
    }

    @Test public void lockInvalidatesPreexistingFramesEvenAfterUnlock() throws Exception {
        begin();
        JSONObject args = tap(1);
        gesture(args);
        KeyguardManager km = service.getSystemService(KeyguardManager.class);
        shadowOf(km).setKeyguardLocked(true);
        refusal(call("take_frame", viewer()), "device_locked");
        shadowOf(km).setKeyguardLocked(false);
        refusal(call("take_input", args.put("seq", 2)), "stale_screenshot");
        assertEquals(1, shadowOf(service).getGesturesDispatched().size());
    }

    @Test public void gesturesRequireCurrentInBoundsGeometryAndAreNeverReplayed() throws Exception {
        begin();
        JSONObject args = viewer().put("x", 30).put("y", 50).put("x2", 135).put("y2", 240);
        org.robolectric.shadows.ShadowAccessibilityService shadow = shadowOf(service);
        int count = 0;
        for (String action : new String[]{"tap", "long_press", "swipe"}) {
            args.put("action", action).put("screenshot_id", frameID());
            gesture(args);
            refusal(call("take_input", args), "stale_screenshot");
            assertEquals(++count, shadow.getGesturesDispatched().size());
        }
        args.put("screenshot_id", frameID());
        refusal(call("take_input", args.put("x", -1)), "out_of_bounds");
        assertEquals(3, shadow.getGesturesDispatched().size());
    }

    @Test public void revocationDuringCaptureDiscardsTheLateFrame() throws Exception {
        begin();
        service.interrupt = true;
        refusal(call("take_frame", viewer()), "owner_control");
        refusal(call("take_input", viewer()), "owner_control");
        assertTrue(TakeControl.blocked(service));
    }

    @Test public void privateNotificationIsNotReplayedOrSentOnReturn() throws Exception {
        NotificationBridgeService ns = Robolectric.buildService(NotificationBridgeService.class).create().get();
        long earlier = System.currentTimeMillis() - 60000;
        StatusBarNotification previous = new StatusBarNotification("test.form", "test.form", 2, null,
                10100, 1, 0, new Notification.Builder(service, "channel").setContentText("previous").build(),
                UserHandle.getUserHandleForUid(Process.myUid()), earlier);
        ns.onNotificationPosted(previous);
        begin();
        TestApp.prefs().edit().putString(Prefs.KEY_WEBHOOK_URL, "https://example.test/").commit();
        Notification notification = new Notification.Builder(service, "channel").setContentText("private").build();
        StatusBarNotification posted = new StatusBarNotification("test.form", "test.form", 1, null,
                10100, 1, 0, notification, UserHandle.getUserHandleForUid(Process.myUid()), System.currentTimeMillis());
        ns.onNotificationPosted(posted);
        assertFalse(Webhooks.dispatchNotificationWebhook(service, new JSONObject().put("package", "test.form")));
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        ns.onNotificationPosted(posted);
        assertFalse(TakeControl.hideNotification(service, earlier));
        assertFalse(TakeControl.hideNotification(service, System.currentTimeMillis() + 60000));
        JSONObject history = ns.getNotifications("", 20, false);
        assertEquals(1, history.getInt("count"));
        assertEquals("previous", history.getJSONArray("notifications").getJSONObject(0).getString("text"));
    }

    private StatusBarNotification posted(int id, Notification n, long at) {
        return new StatusBarNotification("test.form", "test.form", id, null, 10100, 1, 0, n,
                UserHandle.getUserHandleForUid(Process.myUid()), at);
    }

    /** The app posts a conversation again with the owner's answer in it, and Android goes on showing what the other one wrote. */
    @Test public void privateMessageStaysPrivateWhenTheOwnerAnswersIt() throws Exception {
        NotificationBridgeService ns = Robolectric.buildService(NotificationBridgeService.class).create().get();
        begin();
        long during = System.currentTimeMillis(), after = during + 60000;
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        android.app.Person me = new android.app.Person.Builder().setName("Me").build();
        android.app.Person anna = new android.app.Person.Builder().setName("Anna").build();
        Notification.MessagingStyle chat = new Notification.MessagingStyle(me).addMessage("secret", during, anna)
                .addMessage("ok", after, (android.app.Person) null);
        ns.onNotificationPosted(posted(1, new Notification.Builder(service, "channel").setWhen(after).setStyle(chat).build(), after));
        assertEquals(0, ns.getNotifications("", 20, false).getInt("count"));

        chat.addMessage("later", after + 1000, anna);
        ns.onNotificationPosted(posted(1, new Notification.Builder(service, "channel").setWhen(after).setStyle(chat).build(), after + 1000));
        String seen = ns.getNotifications("", 20, false).getJSONArray("notifications").toString();
        assertTrue(seen, seen.contains("later"));
        assertFalse(seen, seen.contains("secret"));
    }

    /** An app posts its notification again for many reasons, and Android gives it a new time then. */
    @Test public void privateNotificationStaysPrivateWhenTheAppPostsItAgain() throws Exception {
        NotificationBridgeService ns = Robolectric.buildService(NotificationBridgeService.class).create().get();
        long before = System.currentTimeMillis() - 60000;
        begin();
        long during = System.currentTimeMillis();
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        long after = during + 60000;
        Notification.Builder plain = new Notification.Builder(service, "channel").setWhen(during);
        ns.onNotificationPosted(posted(1, plain.setContentText("private").build(), after));
        android.app.Person anna = new android.app.Person.Builder().setName("Anna").build();
        Notification.MessagingStyle chat = new Notification.MessagingStyle(anna).addMessage("secret", during, anna);
        ns.onNotificationPosted(posted(2, new Notification.Builder(service, "channel").setWhen(after)
                .setStyle(chat).build(), after));
        assertEquals(0, ns.getNotifications("", 20, false).getInt("count"));

        // What comes later is for agents again, and so is what was up before, even if it names a time in between.
        chat.addMessage("later", after, anna);
        ns.onNotificationPosted(posted(2, new Notification.Builder(service, "channel").setWhen(after)
                .setStyle(chat).build(), after));
        ns.onNotificationPosted(posted(3, plain.setContentText("meeting").build(), before));
        String seen = ns.getNotifications("", 20, false).getJSONArray("notifications").toString();
        assertTrue(seen, seen.contains("later") && seen.contains("meeting"));
        assertFalse(seen, seen.contains("private") || seen.contains("secret"));
    }

    private void copied(String text, long at) {
        ClipboardManager cm = service.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("", text));
        ReflectionHelpers.callInstanceMethod(cm.getPrimaryClip().getDescription(), "setTimestamp",
                ReflectionHelpers.ClassParameter.from(long.class, at));
    }

    private void agentsRead(String text) throws Exception {
        assertEquals(text, ClipboardActivity.readFocused(service).getString("text"));
    }

    private void agentsAreRefusedTheClip() {
        assertEquals("clipboard_protected", assertThrows(BridgeException.class, () -> ClipboardActivity.readFocused(service)).code);
    }

    @Test public void whatTheOwnerCopiedStaysPrivate() throws Exception {
        long before = System.currentTimeMillis() - 1000;
        begin();
        long during = System.currentTimeMillis();
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        copied("secret", during);
        agentsAreRefusedTheClip();
        copied("earlier", before);
        agentsRead("earlier");
        copied("later", during + 60000);
        agentsRead("later");
    }

    /** Until tsfunnel confirms a return by itself, the time is the owner's. */
    @Test public void whatTheOwnerCopiedStaysPrivateAfterAReturnByItself() throws Exception {
        installHome();
        long before = System.currentTimeMillis() - 1000;
        begin();
        service.afterAction = () -> show("test.home");
        long during = System.currentTimeMillis();
        assertTrue(call("take_idle_end", idleViewer()).getBoolean("ok"));
        for (boolean confirmed : new boolean[] {false, true}) {
            if (confirmed) TakeControl.confirmNotificationReturn(service, TakeControl.pendingNotificationReturn(service));
            copied("secret", during);
            agentsAreRefusedTheClip();
            copied("earlier", before);
            agentsRead("earlier");
        }
        copied("later", during + 60000);
        agentsRead("later");
    }

    /** The time of day goes on by itself here, whatever the phone's own clock does. */
    private static long after(long ms) throws Exception {
        for (long end = System.currentTimeMillis() + ms; System.currentTimeMillis() < end; ) Thread.sleep(1);
        return System.currentTimeMillis();
    }

    /** The confirmation can take a while to come. What was copied since the return is not the owner's private text. */
    @Test public void theReturnByItselfEndsThePrivateTimeAndNotItsConfirmation() throws Exception {
        installHome();
        begin();
        long during = after(5);
        after(5);
        service.afterAction = () -> show("test.home");
        assertTrue(call("take_idle_end", idleViewer()).getBoolean("ok"));
        long later = after(20);
        after(20);
        copied("later", later);
        agentsAreRefusedTheClip(); // nobody has confirmed it yet
        TakeControl.confirmNotificationReturn(service, TakeControl.pendingNotificationReturn(service));
        copied("secret", during);
        agentsAreRefusedTheClip();
        assertTrue(TakeControl.hideNotification(service, during));
        copied("later", later);
        agentsRead("later");
        assertFalse(TakeControl.hideNotification(service, later));
    }

    /** The owner has the phone again before anybody confirmed the return. All of that is private. */
    @Test public void aReturnThatWasNotConfirmedDoesNotCutTheNextPrivateTimeShort() throws Exception {
        installHome();
        begin();
        service.afterAction = () -> show("test.home");
        assertTrue(call("take_idle_end", idleViewer()).getBoolean("ok"));
        after(5);
        begin();
        long during = after(5);
        copied("secret", during);
        agentsAreRefusedTheClip();
        after(5);
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        long later = after(5);
        copied("secret", during);
        agentsAreRefusedTheClip();
        copied("later", later);
        agentsRead("later");
    }

    @Test public void passkeyOnlyAccountCanBeRevokedAndLocallyReleased() throws Exception {
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        try (FakeTsfunnel ts = new FakeTsfunnel()) {
            ts.status("{\"take_blocked\":true,\"passkey_count\":1,\"client_count\":0}");
            ControlClient.syncControl(TestApp.app());
            Screen s = Screen.launch(new Transcript(ts));
            String screen = ScreenDump.of(s.activity);
            assertTrue(screen.contains("Registered passkeys: 1"));
            assertTrue(screen.contains("End private session"));
            android.widget.Button revoke = ReflectionHelpers.getField(s.activity, "revokeButton");
            assertTrue(revoke.isEnabled());
            ts.answer("/control/take-end", 200, "{\"ok\":true}");
            ControlClient.endTakeControl();
            assertFalse(BridgeState.get().takeBlocked);
        }
    }
}
