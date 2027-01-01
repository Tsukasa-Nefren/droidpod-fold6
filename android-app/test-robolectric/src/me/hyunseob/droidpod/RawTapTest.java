package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch;
import org.robolectric.shadows.ShadowDisplay;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** phone_click with raw: it goes through a window that covers the point, and past nothing else. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RawTapTest {
    private static final String APP = "example.canvas", BANK = "com.acme.bank";

    private A11y a;
    private RpcDispatcher rpc;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, BANK).commit();
        a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
        show(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, APP);
    }

    /** An app with a floating window of this type over 90, 130. */
    private void show(int cover, String app) {
        a.clear();
        cover(cover, 100, 160);
        a.app("App", Node.of(app, "View", 0, 0, 320, 470));
    }

    private AccessibilityWindowInfo cover(int type, int top, int bottom) {
        return a.window(type, "Controls", new Rect(40, top, 140, bottom), Node.of("example.float", "View", 40, top, 140, bottom));
    }

    private static JSONObject raw() throws Exception {
        return new JSONObject().put("x", 90).put("y", 130).put("raw", true);
    }

    private List<GestureDispatch> gestures() {
        return shadowOf(a.service).getGesturesDispatched();
    }

    private FutureTask<JSONObject> start(JSONObject params) throws Exception {
        params.put("return_tree", false);
        FutureTask<JSONObject> task = new FutureTask<>(
                () -> rpc.dispatch("click", params, SystemClock.uptimeMillis() + 10000, "test", 0));
        new Thread(task, "click").start();
        return task;
    }

    /** The answer of a click whose gestures are carried out. */
    private JSONObject finish(FutureTask<JSONObject> task) throws Exception {
        long end = System.currentTimeMillis() + 8000;
        for (int done = 0; !task.isDone() && System.currentTimeMillis() < end; Thread.sleep(2)) {
            if (gestures().size() <= done) continue;
            GestureDispatch g = gestures().get(done++);
            g.callback().onCompleted(g.description());
        }
        return task.get(1, TimeUnit.SECONDS);
    }

    private JSONObject click(JSONObject params) throws Exception {
        gestures().clear();
        return finish(start(params));
    }

    private void refused(String code, JSONObject r) throws Exception {
        assertEquals(r.toString(), code, r.optString("error_code"));
        assertEquals(r.toString(), "not_sent", r.optString("outcome"));
        assertEquals("touches", 0, gestures().size());
    }

    private void tapped(float x, float y, JSONObject r) throws Exception {
        assertEquals(r.toString(), "sent", r.optString("outcome"));
        assertEquals(r.toString(), "gesture_xy", r.getString("method"));
        assertEquals("touches", 1, gestures().size());
        GestureDescription g = gestures().get(0).description();
        assertEquals("fingers and taps", 1, g.getStrokeCount());
        RectF at = new RectF();
        g.getStroke(0).getPath().computeBounds(at, true);
        assertEquals(new RectF(x, y, x, y), at);
    }

    @Test public void onlyAnExplicitRawTapGoesThroughACoveringWindow() throws Exception {
        for (int cover : new int[] {AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, AccessibilityWindowInfo.TYPE_SYSTEM,
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER}) {
            show(cover, APP);
            refused("obscured", click(new JSONObject().put("x", 90).put("y", 130)));
            refused("obscured", click(raw().put("raw", false)));
            tapped(90, 130, click(raw().put("long_click", false).put("double_click", false)));
        }
    }

    @Test public void aRawTapTakesThePixelsOfAPicture() throws Exception {
        JSONObject caller = new JSONObject();
        Screenshot shot = Screenshot.create(320, 470, caller.put("max_width", 240), null);
        ReflectionHelpers.callInstanceMethod(a.service, "recordScreenshot",
                ClassParameter.from(JSONObject.class, caller), ClassParameter.from(Screenshot.class, shot));
        int[] at = shot.map(60, 90);
        assertTrue("the picture is smaller than the screen", at[0] > 60 && at[1] > 90);
        tapped(at[0], at[1], click(raw().put("x", 60).put("y", 90).put("coord_space", "screenshot").put("screenshot_id", shot.id)));
        refused("stale_screenshot", click(raw().put("coord_space", "screenshot").put("screenshot_id", "old")));
    }

    @Test public void rawIsOneTapAtXAndYOnTheWholeScreen() throws Exception {
        refused("invalid_args", click(raw().put("long_click", true)));
        refused("invalid_args", click(raw().put("double_click", true)));
        refused("invalid_args", click(new JSONObject().put("text", "Play").put("raw", true)));
        refused("invalid_args", click(new JSONObject().put("node_id", 1001).put("raw", true)));
        refused("invalid_args", click(new JSONObject().put("x", 90).put("raw", true)));
        refused("invalid_args", click(raw().put("raw", "true")));
        refused("out_of_bounds", click(raw().put("x", 100000)));
        // What lies over a window can be another client's, which the lock on one window does not keep out.
        for (Object window : new Object[] {APP, "full", a.service.getWindows().get(0).getId()}) {
            refused("invalid_args", click(raw().put("window", window)));
        }
    }

    /** A row that hears only a finger is pressed by an action for a plain tap; a raw one is always a touch. */
    @Test public void aRawTapIsNeverAnAction() throws Exception {
        int[] pressed = {0};
        Node row = Node.of(APP, "FrameLayout", 40, 100, 140, 160).text("report.pdf").click();
        row.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
        shadowOf(row.info).setOnPerformActionListener((action, args) -> ++pressed[0] > 0);
        a.clear().app("Files", Node.of(APP, "View", 0, 0, 320, 470).add(row));
        assertEquals("accessibility_action", click(new JSONObject().put("x", 90).put("y", 130)).optString("method"));
        assertEquals(1, pressed[0]);
        tapped(90, 130, click(raw()));
        assertEquals(1, pressed[0]);
    }

    // ---- Protected apps and DroidPod's own screen

    @Test public void aProtectedAppIsOutOfReachUnderACover() throws Exception {
        show(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, BANK);
        refused("blocked_app", click(raw()));
        show(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, BridgeService.PACKAGE);
        refused("protected_ui", click(raw()));
        Prefs.setSensitiveGuard(TestApp.app(), false);
        show(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, BANK);
        tapped(90, 130, click(raw()));
    }

    /** Such a bar leaves the rest of the screen usable, so that only the point tells. */
    @Test public void theBarOfAProtectedAppIsOutOfReachUnderACover() throws Exception {
        for (String pkg : new String[] {BANK, "com.example.notes"}) {
            a.clear();
            cover(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, 190, 300);
            a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Call", new Rect(0, 200, 320, 236),
                    Node.of(pkg, "android.widget.LinearLayout", 0, 200, 320, 236));
            a.app("Mail", Node.of(APP, "View", 0, 0, 320, 470));
            if (pkg.equals(BANK)) refused("blocked_app", click(raw().put("y", 218)));
            else tapped(90, 218, click(raw().put("y", 218)));
            tapped(90, 280, click(raw().put("y", 280)));
        }
    }

    /** It could be such a bar, or the shade with a protected app's notification. */
    @Test public void aWindowThatShowsNothingYetIsNotTouched() throws Exception {
        a.clear();
        a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "", new Rect(0, 100, 320, 136), null);
        a.app("App", Node.of(APP, "View", 0, 0, 320, 470));
        refused("obscured", click(raw()));
        tapped(90, 200, click(raw().put("y", 200)));
        Prefs.setSensitiveGuard(TestApp.app(), false);
        tapped(90, 130, click(raw()));
    }

    // ---- Pause and the lock screen

    @Test public void aPauseStopsARawTap() throws Exception {
        InputPauseGuard.setPaused(TestApp.app(), true);
        refused("paused", click(raw()));
        InputPauseGuard.setPaused(TestApp.app(), false);
        tapped(90, 130, click(raw()));
    }

    @Test public void aRawTapNeedsAnOpenPhone() throws Exception {
        KeyguardManager keyguard = TestApp.app().getSystemService(KeyguardManager.class);
        shadowOf(keyguard).setKeyguardLocked(true);
        refused("device_locked", click(raw()));
        shadowOf(keyguard).setKeyguardLocked(false);
        shadowOf(TestApp.app().getSystemService(PowerManager.class)).setIsInteractive(false);
        refused("screen_off", click(raw()));
    }

    /** What changes while a raw tap waits for its turn among the gestures. */
    private JSONObject afterWaiting(Runnable meanwhile) throws Exception {
        gestures().clear();
        ReentrantLock queue = ReflectionHelpers.getField(a.service, "gestureLock");
        FutureTask<JSONObject> task;
        queue.lock();
        try {
            task = start(raw());
            long end = System.currentTimeMillis() + 3000;
            while (!queue.hasQueuedThreads() && System.currentTimeMillis() < end) Thread.sleep(2);
            assertTrue("the tap waits", queue.hasQueuedThreads());
            meanwhile.run();
        } finally {
            queue.unlock();
        }
        return finish(task);
    }

    @Test public void everythingIsCheckedAgainWhenTheTurnComes() throws Exception {
        tapped(90, 130, afterWaiting(() -> { }));
        tapped(90, 130, afterWaiting(() -> show(AccessibilityWindowInfo.TYPE_SYSTEM, APP)));
        refused("blocked_app", afterWaiting(() -> show(AccessibilityWindowInfo.TYPE_SYSTEM, BANK)));
        show(AccessibilityWindowInfo.TYPE_SYSTEM, APP);
        refused("blocked_app", afterWaiting(() -> {
            a.clear();
            cover(AccessibilityWindowInfo.TYPE_SYSTEM, 90, 170);
            a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Call", new Rect(0, 110, 320, 146),
                    Node.of(BANK, "android.widget.LinearLayout", 0, 110, 320, 146));
            a.app("App", Node.of(APP, "View", 0, 0, 320, 470));
        }));
        show(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, APP);
        KeyguardManager keyguard = TestApp.app().getSystemService(KeyguardManager.class);
        refused("device_locked", afterWaiting(() -> shadowOf(keyguard).setKeyguardLocked(true)));
        shadowOf(keyguard).setKeyguardLocked(false);
        refused("paused", afterWaiting(() -> {
            InputPauseGuard.setPaused(TestApp.app(), true);
            InputPauseGuard.setPaused(TestApp.app(), false); // resumed at once: the tap is from before the pause
        }));
        refused("stale_screenshot", afterWaiting(() -> shadowOf(ShadowDisplay.getDefaultDisplay()).setRealWidth(280)));
    }

    // ---- One input at a time

    @Test public void aRawTapDoesNotGetInTheWayOfAnotherInput() throws Exception {
        InputLocks locks = ReflectionHelpers.getStaticField(RpcDispatcher.class, "inputLocks");
        try {
            assertTrue(locks.tryWindow(7, "type", "other").ok);
            refused("busy", click(raw()));
            locks.releaseWindow(7);
            assertTrue(locks.tryGlobal("scroll", "other").ok);
            refused("busy", click(raw()));
        } finally {
            locks.clear();
        }
        tapped(90, 130, click(raw()));
    }

    // ---- Coordinates from a screen that is no more

    private JSONObject seen(String layout, String apps) throws Exception {
        return raw().put(RpcDispatcher.PARAM_COORDS_LAYOUT, layout).put(RpcDispatcher.PARAM_COORDS_APPS, apps);
    }

    @Test public void oldCoordinatesAreOldForARawTapToo() throws Exception {
        String layout = ReflectionHelpers.callInstanceMethod(a.service, "layout"), apps = a.service.appsNow();
        tapped(90, 130, click(seen(layout, apps)));
        refused("stale_screenshot", click(seen("470x320@90", apps)));
        // The cover is as it was, and another app is under it.
        show(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "example.other");
        refused("stale_screenshot", click(seen(layout, apps)));
    }

    /** The keyboard opened after the client's last look. What floats over it may let the touch through to a key. */
    @Test public void aRawTapPressesNoKeyThatItsClientHasNotSeen() throws Exception {
        String layout = ReflectionHelpers.callInstanceMethod(a.service, "layout");
        a.clear();
        cover(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, 380, 420);
        a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard", new Rect(0, 300, 320, 470),
                Node.of("example.keyboard", "Keyboard", 0, 300, 320, 470));
        a.app("App", Node.of(APP, "View", 0, 0, 320, 470));
        JSONObject r = click(seen(layout, a.service.appsNow()).put("y", 400));
        refused("obscured", r);
        assertEquals("ime", r.getJSONObject("covered_by").getString("type"));
        tapped(90, 400, click(seen(layout + "+keyboard", a.service.appsNow()).put("y", 400)));
    }
}
