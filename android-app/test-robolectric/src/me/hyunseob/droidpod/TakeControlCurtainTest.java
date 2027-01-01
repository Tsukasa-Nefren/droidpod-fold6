package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/** Take Control together with the black screen, protected apps and a pause: whose the phone is, and what the other side sees of it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TakeControlCurtainTest {
    private static final String SECRET = "com.private.app";
    private static final int RED = 0xffcc0000, BLUE = 0xff0000cc;

    private BlackScreenTest.Service service;
    private RpcDispatcher rpc;
    private A11y windows;
    private int ids = 1;

    @Before public void connect() {
        TestApp.reset();
        A11y.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, SECRET).putBoolean(Prefs.KEY_AGENT_BLACK_SCREEN, true).commit();
        BridgeState.update(e -> e.serviceRunning = true);
        service = Robolectric.buildService(BlackScreenTest.Service.class).create().get();
        front("com.example.app", RED);
        service.onServiceConnected();
        rpc = new RpcDispatcher(service);
    }

    @After public void disconnect() {
        service.onDestroy();
        idle();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    /** Another app comes to the front, in a window of its own. */
    private void front(String pkg, int color) {
        windows = new A11y();
        ReflectionHelpers.setField(windows, "nextWindowId", ids += 10);
        AccessibilityWindowInfo w = windows.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Front", new Rect(0, 0, 320, 470),
                Node.of(pkg, "View", 0, 0, 320, 470));
        shadowOf(w).setActive(true);
        shadowOf(w).setFocused(true);
        shadowOf(windows.service).setRootInActiveWindow(w.getRoot());
        service.colors.put(w.getId(), color);
        publish();
    }

    private void publish() {
        shadowOf(service).setWindows(windows.service.getWindows());
        shadowOf(service).setRootInActiveWindow(windows.service.getRootInActiveWindow());
    }

    private JSONObject owner(String action, JSONObject p) throws Exception {
        JSONObject out = rpc.dispatch(action, p.put("session", "one"), SystemClock.uptimeMillis() + 5000, "", 0);
        idle();
        return out;
    }

    private JSONObject agent(String action, String... args) throws Exception {
        JSONObject p = new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "client");
        for (int i = 0; i < args.length; i += 2) p.put(args[i], args[i + 1]);
        if (action.equals("click")) p.put("return_tree", false); // the clock stands still here
        JSONObject out = rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5000, "Agent", 0);
        idle();
        return out;
    }

    private void take() throws Exception {
        JSONObject out = owner("take_begin", new JSONObject());
        assertTrue(out.toString(), out.optBoolean("ok"));
    }

    private void giveBack() throws Exception {
        assertTrue(owner("take_end", new JSONObject()).optBoolean("ok"));
    }

    private JSONObject frame() throws Exception {
        ShadowSystemClock.advanceBy(Duration.ofMillis(400));
        return owner("take_frame", new JSONObject());
    }

    private static int pixel(JSONObject frame, int x, int y) throws Exception {
        assertTrue(frame.toString(), frame.has("base64"));
        byte[] jpeg = Base64.decode(frame.getString("base64"), Base64.DEFAULT);
        Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        return b.getPixel(x * b.getWidth() / 320, y * b.getHeight() / 470);
    }

    private static void shows(int color, int pixel) {
        assertTrue(Integer.toHexString(pixel), Math.abs(Color.red(color) - Color.red(pixel)) < 24
                && Math.abs(Color.green(color) - Color.green(pixel)) < 24 && Math.abs(Color.blue(color) - Color.blue(pixel)) < 24);
    }

    private static void refused(String code, JSONObject reply) {
        assertEquals(reply.toString(), code, reply.optString("error_code"));
        assertFalse(reply.toString(), reply.has("base64") || reply.has("screen"));
    }

    private JSONObject tap(int x, int y, long seq) throws Exception {
        JSONObject f = frame();
        JSONObject p = new JSONObject().put("action", "tap").put("x", x * f.getInt("image_width") / 320)
                .put("y", y * f.getInt("image_height") / 470).put("seq", seq).put("screenshot_id", f.getString("screenshot_id"));
        int before = shadowOf(service).getGesturesDispatched().size();
        FutureTask<JSONObject> task = new FutureTask<>(() -> rpc.dispatch("take_input", p.put("session", "one"),
                SystemClock.uptimeMillis() + 5000, "", 0));
        new Thread(task).start();
        for (int i = 0; i < 600 && !task.isDone() && shadowOf(service).getGesturesDispatched().size() == before; i++) {
            idle();
            Thread.sleep(5);
        }
        if (shadowOf(service).getGesturesDispatched().size() > before) {
            GestureDispatch d = shadowOf(service).getGesturesDispatched().get(before);
            d.callback().onCompleted(d.description());
        }
        for (int i = 0; i < 600 && !task.isDone(); i++) {
            idle();
            Thread.sleep(5);
        }
        return task.get(1, TimeUnit.SECONDS);
    }

    private void display(boolean on) {
        shadowOf(service.getSystemService(PowerManager.class)).setIsInteractive(on);
        if (on) PhoneAccessibilityService.displayCameOn();
        else PhoneAccessibilityService.displayWentOffNow();
        idle();
    }

    // ------------------------------------------------------------ behind the black screen

    /** Whoever started it: the room sees nothing of what the owner does from afar, and nobody has to start it again. */
    @Test public void aHandoffLeavesTheBlackScreenAsItIs() throws Exception {
        for (boolean byAgent : new boolean[] {false, true}) {
            if (byAgent) assertEquals("on", agent("black_screen", "action", "on").optString("state"));
            else assertTrue(service.startBlackScreen());
            idle();
            BlackScreen screen = service.blackScreen;
            take();
            shows(RED, pixel(frame(), 100, 300));
            assertSame(screen, service.blackScreen);
            giveBack();
            assertSame(screen, service.blackScreen);
            assertEquals(byAgent, screen.byAgent);
            service.dismissBlackScreen(screen);
        }
    }

    /** The keyboard and a dialog are windows of their own: the owner could not type or answer without seeing them. */
    @Test public void theOwnerSeesEveryWindowBehindIt() throws Exception {
        windows.clear(); // Android lists the topmost first
        AccessibilityWindowInfo keys = windows.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard", new Rect(0, 350, 320, 470),
                Node.of("com.example.keyboard", "View", 0, 350, 320, 470));
        service.colors.put(keys.getId(), BLUE);
        windows.app("Front", Node.of("com.example.app", "View", 0, 0, 320, 470)); // red unless said otherwise
        publish();
        service.startBlackScreen();
        idle();
        take();
        JSONObject f = frame();
        shows(RED, pixel(f, 100, 100));
        shows(BLUE, pixel(f, 100, 420));
    }

    @Test public void aProtectedAppIsTheOwnersToSeeAndTouchBehindIt() throws Exception {
        service.startBlackScreen();
        idle();
        front(SECRET, BLUE);
        take();
        shows(BLUE, pixel(frame(), 100, 100));
        JSONObject sent = tap(100, 100, 1);
        assertEquals(sent.toString(), "sent", sent.optString("outcome"));
        assertEquals(1, sent.length());
        assertNotNull(service.blackScreen);
        for (String action : new String[] {"screenshot", "get_tree", "find", "get_pixels", "ocr", "wait", "same_window"}) {
            refused("owner_control", agent(action));
        }
        giveBack();
        // It is as closed to agents as before, although the owner has just used it.
        refused("blocked_app", agent("screenshot"));
        refused("blocked_app", agent("click", "text", "Go"));
    }

    /** It takes a moment to let a touch through. What scrolled under the finger meanwhile is not what the owner saw. */
    @Test public void whatMovesWhileItOpensIsNotTouched() throws Exception {
        service.startBlackScreen();
        idle();
        take();
        service.duringWait = () -> service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED));
        JSONObject late = tap(100, 100, 1);
        refused("stale_screenshot", late);
        assertEquals(late.toString(), "not_sent", late.optString("outcome"));
        assertEquals(0, shadowOf(service).getGesturesDispatched().size());
        service.duringWait = null;
        assertEquals("sent", tap(100, 100, 2).optString("outcome"));
    }

    @Test public void agentsNeitherStartNorEndItMeanwhile() throws Exception {
        take();
        refused("owner_control", agent("black_screen", "action", "on"));
        assertNull(service.blackScreen);
        giveBack();
        assertEquals("on", agent("black_screen", "action", "on").optString("state"));
        take();
        refused("owner_control", agent("black_screen", "action", "off"));
        assertNotNull(service.blackScreen);
    }

    /** One that comes or goes during a capture leaves a picture of the wrong side of it. */
    @Test public void aPictureTakenAsItEndsIsNotShown() throws Exception {
        service.startBlackScreen();
        idle();
        take();
        service.dismissDuringCapture = true;
        refused("stale_screenshot", frame());
    }

    @Test @Config(sdk = 33) public void withoutAWayBehindItTheViewerWaits() throws Exception {
        service.startBlackScreen();
        idle();
        BlackScreen screen = service.blackScreen;
        take();
        refused("screenshot_failed", frame());
        assertSame("never lifted for a picture", screen, service.blackScreen);
        service.dismissBlackScreen(screen);
        assertTrue(frame().has("base64"));
    }

    @Test public void itComesBackWithTheDisplayDuringAHandoff() throws Exception {
        service.startBlackScreen();
        idle();
        take();
        display(false);
        refused("screen_off", frame());
        display(true);
        assertNotNull(service.blackScreen);
        shows(RED, pixel(frame(), 100, 100));
        KeyguardManager lock = service.getSystemService(KeyguardManager.class);
        shadowOf(lock).setKeyguardLocked(true);
        shadowOf(lock).setIsDeviceLocked(true);
        refused("device_locked", frame());
    }

    // ------------------------------------------------------------ a pause

    @Test public void aPauseStopsTheOwnerTooAndGivesTheAgentsNothing() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":true,\"client_count\":0,\"take_blocked\":true}")) {
            service.startBlackScreen();
            idle();
            take();
            assertTrue(frame().has("base64"));
            BridgeService.setPaused(service, true);
            idle();
            assertNull("the phone shows itself, as for every pause", service.blackScreen);
            refused("paused", frame());
            assertEquals("paused", agent("get_tree").optString("error_code").replace("owner_control", "paused"));
            BridgeService.setPaused(service, false);
            idle();
            assertNull(service.blackScreen);
            refused("owner_control", frame()); // the old viewer has ended
            refused("owner_control", agent("get_tree"));
            refused("owner_control", agent("click", "text", "Go"));
            take();
            assertTrue(frame().has("base64"));
            giveBack();
            assertFalse(agent("get_tree").has("error_code"));
            TestApp.settle();
        }
    }

    // ------------------------------------------------------------ what stays the owner's

    @Test public void whatAgentsKnewOfTheScreenEndsWithAHandoff() throws Exception {
        windows.clear().app("Front", Node.of("com.example.app", "View", 0, 0, 320, 470)
                .add(Node.of("com.example.app", "Button", 10, 20, 100, 80).text("Go").click()));
        publish();
        String id = agent("screenshot").optString("screenshot_id");
        assertFalse(id.isEmpty());
        JSONObject tree = agent("get_tree");
        assertFalse(tree.toString(), tree.has("error_code"));
        take();
        giveBack();
        JSONObject p = new JSONObject().put("node_id", 1).put("return_tree", false).put(RpcDispatcher.PARAM_CALLER_ID, "client");
        refused("stale_node", rpc.dispatch("click", p, SystemClock.uptimeMillis() + 5000, "Agent", 0));
        p = new JSONObject().put("x", 20).put("y", 30).put("return_tree", false).put("coord_space", "screenshot").put("screenshot_id", id).put(RpcDispatcher.PARAM_CALLER_ID, "client");
        refused("no_screenshot", rpc.dispatch("click", p, SystemClock.uptimeMillis() + 5000, "Agent", 0));
    }

    @Test public void aMessageOfThatTimeIsNotToldLater() throws Exception {
        ToastLog.Watch watch = ToastLog.begin("client", "com.example.app", true);
        take();
        AccessibilityEvent toast = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED);
        toast.setPackageName("com.example.app");
        toast.setClassName("android.widget.Toast");
        toast.getText().add("The owner's own message");
        service.onAccessibilityEvent(toast);
        idle();
        giveBack();
        JSONObject answer = new JSONObject();
        ToastLog.end(service, watch, "com.example.app", answer, true);
        assertFalse(answer.toString(), answer.has("messages"));
    }

    /** With apps side by side a tap moves only the focus. The next one, made from the same picture, still counts. */
    @Test public void onlyAChangeOfWhatIsWhereMakesAPictureOld() {
        long layout = service.ownerLayout();
        AccessibilityEvent focus = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED);
        ReflectionHelpers.callInstanceMethod(focus, "setWindowChanges", ReflectionHelpers.ClassParameter.from(int.class,
                AccessibilityEvent.WINDOWS_CHANGE_ACTIVE | AccessibilityEvent.WINDOWS_CHANGE_FOCUSED));
        service.onAccessibilityEvent(focus);
        assertEquals(layout, service.ownerLayout());
        AccessibilityEvent bounds = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED);
        ReflectionHelpers.callInstanceMethod(bounds, "setWindowChanges", ReflectionHelpers.ClassParameter.from(int.class,
                AccessibilityEvent.WINDOWS_CHANGE_BOUNDS));
        service.onAccessibilityEvent(bounds);
        assertNotEquals(layout, service.ownerLayout());
    }
}
