package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityRecord;
import android.view.accessibility.AccessibilityWindowInfo;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.shadows.ShadowKeyguardManager;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/**
 * Which lock screens DroidPod opens, how it asks, and what it reports (LockScreen, LockScreenActivity).
 *
 * <p>LockScreen is instrumented here, so the time that it gives Android is that of the test's clock. That one goes on with each
 * look of the call at the lock screen and stands still while this class plays Android. On a busy computer the two seconds used
 * to be over before the activity was up.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = LockScreenTest.Keyguard.class, instrumentedPackages = "me.hyunseob.droidpod.LockScreen")
public class LockScreenTest {
    private static final String APP = "com.example.app";
    private static final long LEASE_MS = 30_000;
    private static final String BANK = "com.x8bit.bitwarden";

    private A11y a;
    private RpcDispatcher rpc;
    private ShadowKeyguardManager keyguard;
    private Application app;

    // What else happens on the phone during callWith.
    private Runnable whenAsked = () -> { };
    private Runnable whenSwiped = () -> { };
    private Runnable whenLocked = () -> { };
    private boolean wakes = true;

    @Before
    public void setup() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        a = new A11y();
        a.app("App", Node.of(APP, "View", 0, 0, 320, 470));
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
        app = TestApp.app();
        ShadowPowerManager.clearWakeLocks();
        keyguard = shadowOf(app.getSystemService(KeyguardManager.class));
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        while (shadowOf(app).getNextStartedActivity() != null) { }
    }

    /** The lock screen as Android lists it: a window of the system UI, and none of any app. */
    private void lockScreenIsUp() {
        a.clear();
        AccessibilityWindowInfo w = a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Lock screen",
                new Rect(0, 0, 320, 470), Node.of(PhoneAccessibilityService.SYSTEM_UI, "View", 0, 0, 320, 470));
        shadowOf(w).setActive(true);
    }

    /** Nobody has to prove anything, but the lock screen is up. */
    private void openToAll(boolean pinIsSet) {
        lockScreenIsUp();
        keyguard.setKeyguardLocked(true);
        keyguard.setIsDeviceSecure(pinIsSet);
        keyguard.setIsDeviceLocked(false);
    }

    private void lockedWithPin() {
        lockScreenIsUp();
        keyguard.setKeyguardLocked(true);
        keyguard.setIsDeviceSecure(true);
        keyguard.setIsDeviceLocked(true);
    }

    private JSONObject call(String action, JSONObject params) {
        return call(action, params, 10_000);
    }

    private JSONObject call(String action, JSONObject params, long budgetMs) {
        boolean owner = TakeControl.ACTIONS.contains(action);
        // On this thread nobody else moves the clock meanwhile.
        Keyguard.alone = Looper.myLooper() == Looper.getMainLooper();
        try {
            return rpc.dispatch(action, params, SystemClock.uptimeMillis() + budgetMs, owner ? "" : "test", owner ? 0 : LEASE_MS);
        } finally {
            Keyguard.alone = false;
        }
    }

    private void pause() {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
    }

    private static JSONObject global(String name) throws Exception {
        return new JSONObject().put("action", name).put("return_tree", false);
    }

    /** An app behind the lock screen has not lost what is no longer to be seen. */
    @Test
    public void aSearchOfTheLockScreenSaysThatItIsOne() throws Exception {
        for (boolean pin : new boolean[] {true, false}) {
            if (pin) lockedWithPin();
            else openToAll(false);
            String way = pin ? "Ask the user" : "wake";
            JSONObject in = new JSONObject().put("text", "Uploading").put("timeout_ms", 0).put("return_tree", false);
            for (JSONObject r : new JSONObject[] {a.service.find(new JSONObject().put("text", "Uploading")),
                    a.service.waitFor(in, SystemClock.uptimeMillis() + 10_000),
                    a.service.waitFor(new JSONObject(in.toString()).put("gone", true), SystemClock.uptimeMillis() + 10_000)}) {
                assertTrue(r.toString(), r.optString("hint").contains("lock screen") && r.optString("hint").contains(way));
            }
        }
        keyguard.setKeyguardLocked(false);
        assertFalse(a.service.find(new JSONObject().put("text", "Uploading")).has("hint"));
    }

    /** What Android does with the activity: shows it or not, and puts the lock screen away or not. */
    private enum Android { OPENS, REFUSES, NEVER_SHOWS_IT }

    /** How often this thread, which looks every 5 ms, may find a call waiting. None waits for half as long. */
    private static final int WAITS = 3000;
    /** How much work a call may be. The first one in a process is less than 2 s of it. */
    private static final long WORK_S = 20;

    /**
     * Runs one call while this thread plays Android. How long that takes says nothing: a busy computer can keep the call from
     * running. One that hangs waits all the time, or works all the time.
     */
    private JSONObject callWith(Android android, String action, JSONObject params) throws Exception {
        FutureTask<JSONObject> task = new FutureTask<>(() -> call(action, params));
        ShadowAccessibilityService service = shadowOf(a.service);
        int swipes = service.getGesturesDispatched().size();
        int locks = locksAsked();
        Thread caller = new Thread(task);
        caller.start();
        for (int waits = 0, looks = Keyguard.looks.get(); !task.isDone(); ) {
            if (caller.getState() != Thread.State.RUNNABLE) waits++;
            if (waits > WAITS || ManagementFactory.getThreadMXBean().getThreadCpuTime(caller.getId()) > TimeUnit.SECONDS.toNanos(WORK_S)) {
                AssertionError hangs = new AssertionError(action + " hangs");
                hangs.setStackTrace(caller.getStackTrace());
                throw hangs;
            }
            Intent started = shadowOf(app).peekNextStartedActivity();
            if (started != null && started.getComponent() != null
                    && LockScreenActivity.class.getName().equals(started.getComponent().getClassName())) {
                shadowOf(app).getNextStartedActivity();
                whenAsked.run();
                if (android != Android.NEVER_SHOWS_IT) show(android);
            }
            if (service.getGesturesDispatched().size() > swipes) {
                ShadowAccessibilityService.GestureDispatch d = service.getGesturesDispatched().get(swipes++);
                whenSwiped.run();
                d.callback().onCompleted(d.description());
            }
            if (wakeAsked()) {
                if (wakes) power().setIsInteractive(true);
                else ShadowSystemClock.advanceBy(Duration.ofMillis(50));
            }
            if (locksAsked() > locks) {
                locks++;
                whenLocked.run();
            }
            // One step at most, however long this thread has played Android.
            if (Keyguard.looks.get() > looks) {
                Keyguard.goOn();
                looks = Keyguard.looks.get();
            }
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        return task.get();
    }

    private ShadowPowerManager power() {
        return shadowOf(app.getSystemService(PowerManager.class));
    }

    private static boolean wakeAsked() {
        PowerManager.WakeLock lock = ShadowPowerManager.getLatestWakeLock();
        return lock != null && "DroidPod:WakeLock".equals(shadowOf(lock).getTag());
    }

    private int locksAsked() {
        return Collections.frequency(shadowOf(a.service).getGlobalActionsPerformed(),
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
    }

    private void show(Android android) {
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertFalse("closed before Android answered", c.get().isFinishing());
        if (android == Android.OPENS) {
            keyguard.setKeyguardLocked(false);
        } else {
            // What a system without an answer comes to: the activity gives up by itself.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("stayed over the lock screen", c.get().isFinishing());
        c.pause().stop().destroy();
    }

    private int swipes() {
        return shadowOf(a.service).getGesturesDispatched().size();
    }

    /** wake with a lock screen that Android does not open by itself, and that must not be swiped either. */
    private void assertWakeDoesNotSwipe(boolean credential) throws Exception {
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake"));
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.toString(), r.getBoolean("is_locked"));
        assertEquals(r.toString(), credential, r.getBoolean("credential_required"));
        assertEquals("it was swiped", 0, swipes());
    }

    private void assertOpened(JSONObject r) throws Exception {
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.toString(), r.getBoolean("is_locked"));
        assertFalse(r.toString(), r.getBoolean("credential_required"));
    }

    @Test
    public void wakeOpensASwipeLockScreen() throws Exception {
        openToAll(false);
        assertOpened(callWith(Android.OPENS, "global_action", global("wake")));
        assertEquals("no swipe was needed", 0, swipes());
    }

    @Test
    public void wakeOpensAPinLockScreenThatExtendUnlockHoldsOpen() throws Exception {
        openToAll(true);
        assertOpened(callWith(Android.OPENS, "global_action", global("wake")));
    }

    @Test
    public void wakeLeavesALockThatNeedsACredentialAlone() throws Exception {
        lockedWithPin();
        JSONObject r = call("global_action", global("wake"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("screen_on"));
        assertTrue(r.getBoolean("is_locked"));
        assertTrue(r.getBoolean("credential_required"));
        assertNull("Android was asked to open it", shadowOf(app).peekNextStartedActivity());
        assertTrue("it was swiped", shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    @Test
    public void aSimThatWaitsForItsPinIsACredentialToo() throws Exception {
        openToAll(false);
        keyguard.setIsKeyguardSecure(true);
        JSONObject r = call("global_action", global("wake"));
        assertTrue(r.getBoolean("is_locked"));
        assertTrue(r.getBoolean("credential_required"));
        assertNull("Android was asked to open it", shadowOf(app).peekNextStartedActivity());
        assertEquals("it was swiped", 0, swipes());
        keyguard.setKeyguardLocked(false);
        assertFalse("nothing is in the way", LockScreen.needsCredential(app));
    }

    @Test
    public void theActivityNeverAsksForACredential() {
        lockedWithPin();
        LockScreenActivity.open(app, new LockScreenActivity.Request());
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void theActivityAsksNothingWhilePaused() {
        openToAll(false);
        pause();
        LockScreenActivity.open(app, new LockScreenActivity.Request());
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void anActivityThatComesUpAfterTheCallOpensNothing() throws Exception {
        openToAll(false);
        callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake"));
        ActivityController<LockScreenActivity> late = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue("it asked Android", late.get().isFinishing());
        late.destroy();
    }

    @Test
    public void anActivityThatWasCreatedInTimeButShownAfterTheCallOpensNothing() {
        openToAll(false);
        LockScreenActivity.Request request = new LockScreenActivity.Request();
        LockScreenActivity.open(app, request);
        ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).create();
        LockScreenActivity.withdraw(request);
        c.start().resume();
        assertTrue("it asked Android", c.get().isFinishing());
        c.destroy();
    }

    @Test
    public void anActivityWithoutARequestDoesNotEndAnotherOnes() {
        openToAll(false);
        LockScreenActivity.Request request = new LockScreenActivity.Request();
        LockScreenActivity.open(app, request);
        ActivityController<LockScreenActivity> first = Robolectric.buildActivity(LockScreenActivity.class).setup();
        ActivityController<LockScreenActivity> second = Robolectric.buildActivity(LockScreenActivity.class).setup();
        assertTrue(second.get().isFinishing());
        second.pause().stop().destroy();
        assertEquals("the request ended early", 1, request.closed.getCount());
        assertFalse(first.get().isFinishing());

        keyguard.setKeyguardLocked(false);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(request.granted);
        first.pause().stop().destroy();
        assertEquals(0, request.closed.getCount());
    }

    @Test
    public void theActivityIsNotTakenForTheAppInFront() {
        PhoneAccessibilityService.lastPackage = APP;
        AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        e.setPackageName(BridgeService.PACKAGE);
        e.setClassName(LockScreenActivity.class.getName());
        a.service.onAccessibilityEvent(e);
        assertEquals(APP, PhoneAccessibilityService.lastPackage);
        e.setClassName(MainActivity.class.getName());
        a.service.onAccessibilityEvent(e);
        assertEquals(BridgeService.PACKAGE, PhoneAccessibilityService.lastPackage);
    }

    @Test
    public void swipesWhenAndroidDoesNotOpenIt() throws Exception {
        whenSwiped = () -> keyguard.setKeyguardLocked(false);
        for (Android android : new Android[] {Android.REFUSES, Android.NEVER_SHOWS_IT}) {
            openToAll(false);
            assertOpened(callWith(android, "global_action", global("wake")));
        }
        assertEquals(2, swipes());
        // Along the middle of the 320x470 screen.
        RectF path = new RectF();
        shadowOf(a.service).getGesturesDispatched().get(0).description().getStroke(0).getPath()
                .computeBounds(path, true);
        assertEquals(new RectF(160, 94, 160, 376), path);
    }

    /** Counts the looks at the lock screen. {@link #callWith} moves the clock on with them, and without it they do so themselves. */
    @Implements(KeyguardManager.class)
    public static class Keyguard extends ShadowKeyguardManager {
        static final AtomicInteger looks = new AtomicInteger();
        static volatile boolean alone;

        @Implementation
        protected boolean isKeyguardLocked() {
            looks.incrementAndGet();
            if (alone) goOn();
            return super.isKeyguardLocked();
        }

        /** LockScreen waits for so long between two looks. */
        static void goOn() {
            ShadowSystemClock.advanceBy(Duration.ofMillis(50));
        }
    }

    /** Keeps the callback, so that a test can let Android say yes before the lock screen is gone. */
    @Implements(KeyguardManager.class)
    public static class SlowKeyguard extends Keyguard {
        static KeyguardManager.KeyguardDismissCallback asked;

        @Implementation
        protected void requestDismissKeyguard(Activity activity, KeyguardManager.KeyguardDismissCallback callback) {
            asked = callback;
        }
    }

    @Test
    @Config(shadows = SlowKeyguard.class)
    public void waitsForALockScreenThatGoesAfterAndroidSaidYes() throws Exception {
        openToAll(false);
        whenAsked = () -> {
            ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
            SlowKeyguard.asked.onDismissSucceeded();
            c.pause().stop().destroy();
            // Longer than the call takes to notice that the activity is gone. It looks at the lock screen in every step.
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            for (int ms = 0; ms < 400; ms += 50) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(50));
                int seen = SlowKeyguard.looks.get();
                while (SlowKeyguard.looks.get() < seen + 2 && swipes() == 0 && System.nanoTime() < end) Thread.yield();
            }
            assertEquals("swiped after a yes", 0, swipes());
            keyguard.setKeyguardLocked(false);
        };
        assertOpened(callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake")));
        assertEquals("swiped after a yes", 0, swipes());
    }

    @Test
    public void neverSwipesWhatCoversTheLockScreen() throws Exception {
        openToAll(false);
        a.app("Incoming call", Node.of("com.android.dialer", "View", 0, 0, 320, 470));
        assertWakeDoesNotSwipe(false);
    }

    @Test
    public void neverSwipesWhenTheWindowsAreUnknown() throws Exception {
        openToAll(false);
        a.clear();
        assertWakeDoesNotSwipe(false);
    }

    @Test
    public void neverSwipesWithAProtectedAppUnderTheLockScreen() throws Exception {
        a.clear().app("Vault", Node.of(BANK, "View", 0, 0, 320, 470));
        assertEquals(BANK, a.service.sensitiveOnScreen());
        openToAll(false);
        assertWakeDoesNotSwipe(false);
    }

    // ---- The app that counts as the one in front while no app is listed

    /** Android's events of what is on the screen now: the app says itself that it came up, and the list of windows changed. */
    private void told(AccessibilityWindowInfo w, String pkg) {
        for (int type : new int[] {AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED}) {
            AccessibilityEvent e = AccessibilityEvent.obtain(type);
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) e.setPackageName(pkg);
            ReflectionHelpers.setField(AccessibilityRecord.class, e, "mSourceWindowId", w.getId());
            a.service.onAccessibilityEvent(e);
        }
    }

    private void front(String pkg) {
        a.clear();
        told(a.app(pkg, Node.of(pkg, "View", 0, 0, 320, 470)), pkg);
    }

    private static final String[] COVERS = {"PIN", "swipe", "shade", "dark"};

    /** What hides every app from the list; the owner's bank is under it or not. */
    private void cover(String by) {
        lockScreenIsUp();
        keyguard.setKeyguardLocked(!by.equals("shade"));
        keyguard.setIsDeviceSecure(by.equals("PIN"));
        keyguard.setIsDeviceLocked(by.equals("PIN"));
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(!by.equals("dark"));
        told(a.service.getWindows().get(0), PhoneAccessibilityService.SYSTEM_UI);
    }

    /** The bank comes up with no agent at work, and one meets it there or not. */
    private void bankInFront(boolean met) {
        keyguard.setKeyguardLocked(false);
        keyguard.setIsDeviceLocked(false);
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        front(APP);
        assertNull(a.service.sensitiveOnScreen());
        front(BANK);
        if (met) assertEquals(BANK, a.service.sensitiveOnScreen());
    }

    @Test
    public void aProtectedAppThatTheUserHasLeftIsNotUnderTheLockScreen() throws Exception {
        for (boolean met : new boolean[] {true, false}) {
            for (String by : COVERS) {
                bankInFront(met);
                front("com.example.home");
                cover(by);
                assertNull(by + " " + met, a.service.sensitiveOnScreen());
                assertNotEquals("blocked_app", call("find", new JSONObject().put("text", "x").put("settle", "none")).optString("error_code"));
            }
        }
    }

    /**
     * Neither the lock screen nor what comes beside it or over it makes the guard forget an app that is still there or
     * came back. One that nobody met is no more in the way than before.
     */
    @Test
    public void aProtectedAppThatIsStillThereStaysUnderTheLockScreen() throws Exception {
        String home = "com.example.home";
        for (boolean met : new boolean[] {true, false}) {
            for (String by : COVERS) {
                if (!met) {
                    bankInFront(false);
                    cover(by);
                    assertNull(by, a.service.sensitiveOnScreen());
                    continue;
                }
                for (String how : new String[] {"in front", "opened again", "beside", "opened again beside", "a new window without a name", "a call over the lock screen", "under a question of Android's",
                        "beside, and only the neighbour is still listed as the cover comes"}) {
                    bankInFront(true);
                    if (how.equals("opened again")) {
                        front(home);
                        front(BANK);
                    } else if (how.contains("beside")) {
                        if (how.startsWith("opened")) front(home);
                        a.clear();
                        AccessibilityWindowInfo w = a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Vault", new Rect(0, 0, 160, 470), Node.of(BANK, "View", 0, 0, 160, 470));
                        AccessibilityWindowInfo other = a.app("Home", Node.of(home, "View", 160, 0, 320, 470));
                        told(w, BANK);
                        told(other, home);
                    } else if (how.startsWith("a new window")) {
                        a.clear();
                        AccessibilityWindowInfo w = a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "New", new Rect(0, 0, 320, 470), null);
                        shadowOf(w).setActive(true);
                        told(w, null);
                    }
                    if (how.startsWith("under a question")) front("android"); // it is in front alone: the app below is no longer listed
                    if (how.endsWith("comes")) { // Android goes on listing the app that had the focus for a moment
                        a.clear();
                        AccessibilityWindowInfo over = a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Shade", new Rect(0, 0, 320, 470), null);
                        a.app("Home", Node.of(home, "View", 160, 0, 320, 470));
                        told(over, null);
                    }
                    cover(by);
                    if (how.startsWith("a call") && !by.equals("shade")) {
                        front("com.example.phone");
                        cover(by);
                    }
                    assertEquals(how + ", " + by, BANK, a.service.sensitiveOnScreen());
                    assertEquals("blocked_app", call("find", new JSONObject().put("text", "x").put("settle", "none")).optString("error_code"));
                }
            }
        }
    }

    @Test
    public void neverSwipesOnceACredentialIsDue() throws Exception {
        openToAll(true);
        whenAsked = () -> keyguard.setIsDeviceLocked(true);
        assertWakeDoesNotSwipe(true);
    }

    @Test
    public void aPauseMeanwhileStopsEverything() throws Exception {
        openToAll(false);
        whenAsked = this::pause;
        JSONObject woken = callWith(Android.NEVER_SHOWS_IT, "global_action", global("wake"));
        assertEquals(woken.toString(), "paused", woken.getString("error_code"));
        assertEquals(woken.toString(), BridgeException.SENT, woken.getString("outcome"));
        assertEquals("it was swiped", 0, swipes());

        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
        JSONObject url = new JSONObject().put("url", "https://example.com").put("return_tree", false);
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "open_url", url);
        assertEquals(r.toString(), "paused", r.getString("error_code"));
        assertNull("the link was opened", shadowOf(app).peekNextStartedActivity());
        assertEquals("it was swiped", 0, swipes());
    }

    @Test
    public void nothingIsOpenedOrLockedWhilePaused() throws Exception {
        openToAll(false);
        pause();
        for (String action : new String[] {"wake", "lock"}) {
            assertEquals(action, "paused", call("global_action", global(action)).getString("error_code"));
        }
        assertNull(shadowOf(app).peekNextStartedActivity());
        assertEquals(0, locksAsked());
    }

    @Test
    public void reportsALockScreenThatStays() throws Exception {
        openToAll(false);
        JSONObject r = callWith(Android.REFUSES, "global_action", global("wake"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("is_locked"));
        assertFalse(r.getBoolean("credential_required"));
    }

    @Test
    public void openUrlOpensTheLockScreenFirst() throws Exception {
        openToAll(true);
        JSONObject url = new JSONObject().put("url", "https://example.com").put("return_tree", false);
        JSONObject r = callWith(Android.OPENS, "open_url", url);
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertEquals("https://example.com", shadowOf(app).getNextStartedActivity().getDataString());
    }

    @Test
    public void openUrlIsRefusedWhileACredentialIsDue() throws Exception {
        lockedWithPin();
        JSONObject r = call("open_url", new JSONObject().put("url", "https://example.com").put("return_tree", false));
        assertEquals("device_locked", r.getString("error_code"));
        assertTrue(r.getBoolean("credential_required"));
        assertNull(shadowOf(app).peekNextStartedActivity());
    }

    @Test
    public void otherInputsAreRefusedAndSayWhetherWakeWouldHelp() throws Exception {
        JSONObject tap = new JSONObject().put("x", 10).put("y", 10).put("return_tree", false);
        openToAll(true);
        JSONObject r = call("click", tap);
        assertEquals("device_locked", r.getString("error_code"));
        assertFalse(r.getBoolean("credential_required"));
        lockedWithPin();
        r = call("click", tap);
        assertEquals("device_locked", r.getString("error_code"));
        assertTrue(r.getBoolean("credential_required"));
    }

    @Test
    public void aCoordinateSwipePassesOnlyWhenNoCredentialIsDue() throws Exception {
        JSONObject swipe = new JSONObject().put("x1", 160).put("y1", 400).put("x2", 160).put("y2", 100)
                .put("return_tree", false);
        lockedWithPin();
        assertEquals("device_locked", call("scroll", swipe).getString("error_code"));
        openToAll(true);
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "scroll", swipe);
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
    }

    @Test
    public void lockReportsTheStateAfterwards() throws Exception {
        // Android has done both by the time performGlobalAction returns, as far as this test can tell.
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        lockedWithPin();
        JSONObject r = call("global_action", global("lock"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.getBoolean("screen_on"));
        assertTrue(r.getBoolean("is_locked"));
        assertTrue(r.getBoolean("credential_required"));
        assertEquals(1, locksAsked());
    }

    @Test
    public void lockLetsGoOfTheScreenForGood() throws Exception {
        Prefs.setShowOverlay(app, false);
        BridgeState.update(e -> e.serviceRunning = true);
        assertEquals(BridgeException.SENT, callWith(Android.NEVER_SHOWS_IT, "global_action", global("home"))
                .getString("outcome"));
        assertTrue("an input keeps the screen on", ShadowPowerManager.getLatestWakeLock().isHeld());
        // Even on a phone that stays on and open, where a new hold would be allowed.
        whenLocked = () -> shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
        JSONObject r = callWith(Android.NEVER_SHOWS_IT, "global_action", global("lock"));
        assertEquals(r.toString(), BridgeException.SENT, r.getString("outcome"));
        assertTrue(r.getBoolean("screen_on"));
        assertFalse("the screen is still held on", ShadowPowerManager.getLatestWakeLock().isHeld());
    }

    /** A system that turns global actions down. */
    @Implements(AccessibilityService.class)
    public static class RefusingService extends ShadowAccessibilityService {
        @Implementation
        protected boolean performGlobalAction(int action) {
            return false;
        }
    }

    @Test
    @Config(shadows = RefusingService.class)
    public void lockSaysWhenTheSystemRefuses() throws Exception {
        JSONObject r = call("global_action", global("lock"));
        assertEquals(BridgeException.NOT_SENT, r.getString("outcome"));
        assertEquals("global_action_failed", r.getString("error_code"));
    }

    @Test
    public void aLoopStoppedByTheLockScreenSaysWhichOneItIs() throws Exception {
        for (boolean credential : new boolean[] {true, false}) {
            if (credential) lockedWithPin();
            else openToAll(true);
            JSONObject out = new JSONObject();
            PhoneAccessibilityService.putStop(out, "device_locked", null);
            assertEquals("device_locked", out.getString("error_code"));
            assertEquals(credential, out.getBoolean("credential_required"));
        }
    }

    @Test
    public void lockDoesNotClaimALockScreenThePhoneDoesNotHave() throws Exception {
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        JSONObject r = call("global_action", global("lock"));
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertFalse(r.getBoolean("is_locked"));
        assertFalse(r.getBoolean("credential_required"));
    }

    @Test
    public void nothingOutsideTheAppCanOpenTheActivity() throws Exception {
        ActivityInfo info = app.getPackageManager().getActivityInfo(
                new android.content.ComponentName(app, LockScreenActivity.class), 0);
        assertFalse(info.exported);
    }

    // ---- The owner in Take Control

    private static JSONObject viewer() throws Exception {
        return new JSONObject().put("session", "one");
    }

    private void dark() {
        power().setIsInteractive(false);
        ShadowPowerManager.clearWakeLocks();
    }

    /** Control as it is once the display went off in the middle of it. */
    private void inControlInTheDark() throws Exception {
        assertTrue(call("take_begin", viewer().put("keep_dark", true)).getBoolean("ok"));
        dark();
    }

    private static void assertRefused(JSONObject r, String code, Boolean credential) {
        assertEquals(r.toString(), code, r.optString("error_code"));
        assertEquals(r.toString(), credential, r.opt("credential_required"));
    }

    private void assertLeftAlone(String what) {
        assertFalse(what + ": it was woken", wakeAsked());
        assertNull(what + ": Android was asked to open it", shadowOf(app).peekNextStartedActivity());
        assertEquals(what + ": it was swiped", 0, swipes());
    }

    private void assertOpen(String what) {
        assertTrue(what + ": dark", a.service.isScreenOn());
        assertFalse(what + ": locked", LockScreen.isShowing(app));
    }

    @Test
    public void takingControlWakesThePhoneAndOpensALockScreenThatAsksForNothing() throws Exception {
        BridgeState.update(e -> e.serviceRunning = true);
        for (boolean extendUnlock : new boolean[] {false, true}) {
            for (boolean button : new boolean[] {false, true}) {
                String what = "Extend Unlock " + extendUnlock + ", button " + button;
                openToAll(extendUnlock);
                if (button) {
                    inControlInTheDark();
                    assertRefused(call("take_frame", viewer()), "screen_off", false);
                } else {
                    dark();
                }
                JSONObject r = callWith(Android.OPENS, button ? "take_wake" : "take_begin", viewer());
                assertTrue(what + r, r.optBoolean("ok"));
                assertOpen(what);
                PowerManager.WakeLock hold = ShadowPowerManager.getLatestWakeLock();
                assertTrue(what, hold.isHeld() && "DroidPod:Control".equals(shadowOf(hold).getTag()));
                assertTrue(call("take_end", viewer()).getBoolean("ok"));
            }
        }
        assertEquals("no swipe was needed", 0, swipes());
    }

    /** What keeps agents out of an app does not keep the owner out. */
    @Test
    public void theOwnersPhoneIsSwipedOpenWhateverIsUnderTheLockScreen() throws Exception {
        bankInFront(true);
        openToAll(false);
        dark();
        whenSwiped = () -> keyguard.setKeyguardLocked(false);
        assertTrue(callWith(Android.REFUSES, "take_begin", viewer()).optBoolean("ok"));
        assertOpen("swiped");
        assertEquals(1, swipes());
    }

    @Test
    public void aPhoneThatWantsAPinIsNeitherWokenNorOpenedForTheOwner() throws Exception {
        for (boolean sim : new boolean[] {false, true}) {
            for (boolean on : new boolean[] {false, true}) {
                String what = "SIM " + sim + ", display on " + on;
                if (sim) {
                    openToAll(false);
                    keyguard.setIsKeyguardSecure(true);
                } else {
                    lockedWithPin();
                }
                dark();
                power().setIsInteractive(on);
                String code = on ? "device_locked" : "screen_off";
                assertTrue(what, call("take_begin", viewer()).getBoolean("ok"));
                assertRefused(call("take_frame", viewer()), code, true);
                JSONObject r = call("take_wake", viewer());
                assertTrue(what + r, r.optBoolean("credential_required") && !r.optBoolean("ok"));
                assertLeftAlone(what);
                assertEquals(what, on, a.service.isScreenOn());
                assertTrue(call("take_end", viewer()).getBoolean("ok"));
                keyguard.setIsKeyguardSecure(false);
            }
        }
    }

    @Test
    public void onlyTheViewerInControlCanWakeThePhone() throws Exception {
        openToAll(false);
        dark();
        assertEquals("owner_control", call("take_wake", viewer()).optString("error_code"));
        call("take_watch", new JSONObject());
        assertLeftAlone("nobody is in control");

        inControlInTheDark();
        assertLeftAlone("a claim that only undoes another");
        for (JSONObject p : new JSONObject[] {new JSONObject(), viewer().put("session", "two"), viewer().put("_caller_id", "agent")}) {
            assertEquals(p.toString(), "owner_control", call("take_wake", p).optString("error_code"));
        }
        for (String action : new String[] {"take_frame", "take_watch", "take_input"}) call(action, viewer());
        assertLeftAlone("no wake of the viewer");
        pause();
        for (String action : new String[] {"take_wake", "take_begin"}) {
            assertEquals(action, "paused", call(action, viewer()).optString("error_code"));
        }
        assertLeftAlone("paused");
    }

    /** An activity that Android brings up late must not open the phone that the owner has just shut. */
    @Test
    public void whatStopsTheOwnersSessionStopsTheOpeningToo() throws Exception {
        boolean[] revoke = {false};
        whenAsked = () -> {
            if (revoke[0]) TakeControl.freeze();
            else pause();
            ActivityController<LockScreenActivity> c = Robolectric.buildActivity(LockScreenActivity.class).setup();
            assertTrue("it asked Android", c.get().isFinishing());
            c.destroy();
        };
        for (int i = 0; i < 2; i++) {
            revoke[0] = i == 1;
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
            openToAll(false);
            inControlInTheDark();
            JSONObject r = callWith(Android.NEVER_SHOWS_IT, "take_wake", viewer());
            assertEquals(r.toString(), revoke[0] ? "owner_control" : "paused", r.optString("error_code"));
            assertTrue("it was opened", LockScreen.isShowing(app));
            assertEquals("it was swiped", 0, swipes());
        }
    }

    @Test
    public void aPinThatComesDueMeanwhileStopsTheOwnersWake() throws Exception {
        openToAll(true);
        inControlInTheDark();
        whenAsked = () -> keyguard.setIsDeviceLocked(true);
        assertRefused(callWith(Android.NEVER_SHOWS_IT, "take_wake", viewer()), "device_locked", true);
        assertEquals("it was swiped", 0, swipes());
    }

    /** A swipe on a call answers or declines it. */
    @Test
    public void theOwnersWakeNeverSwipesACall() throws Exception {
        openToAll(false);
        a.app("Incoming call", Node.of("com.android.dialer", "View", 0, 0, 320, 470));
        inControlInTheDark();
        assertRefused(callWith(Android.REFUSES, "take_wake", viewer()), "device_locked", false);
        assertEquals("it was swiped", 0, swipes());
    }

    @Test
    public void theOwnerLearnsThatTheScreenStaysOff() throws Exception {
        wakes = false;
        openToAll(false);
        dark();
        assertTrue("control must not depend on it", callWith(Android.OPENS, "take_begin", viewer()).optBoolean("ok"));
        ShadowPowerManager.clearWakeLocks();
        assertEquals("wake_failed", callWith(Android.OPENS, "take_wake", viewer()).optString("error_code"));
        assertNull("nothing can show it", shadowOf(app).peekNextStartedActivity());
    }

    /** tsfunnel gives up on a late answer, and must not find the phone opened after that. */
    @Test
    public void nothingIsOpenedWithoutTheTimeForIt() throws Exception {
        openToAll(false);
        assertTrue(call("take_begin", viewer().put("keep_dark", true)).getBoolean("ok"));
        for (String action : new String[] {"take_wake", "take_begin"}) {
            JSONObject r = call(action, viewer(), 7000);
            if (action.equals("take_wake")) assertRefused(r, "device_locked", false);
            else assertTrue(r.toString(), r.getBoolean("ok"));
            assertLeftAlone(action);
        }
    }

    /** Android's own question is on the screen. The owner answers it at the phone. */
    @Test
    public void theOwnersWakeWaitsForACaptureConsent() throws Exception {
        openToAll(false);
        inControlInTheDark();
        long consent = LegacyScreenCapture.beginConsent();
        try {
            assertEquals("protected_ui", call("take_wake", viewer()).optString("error_code"));
            assertLeftAlone("consent pending");
        } finally {
            LegacyScreenCapture.cancelConsent(consent);
        }
    }
}
