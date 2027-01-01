package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Rect;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/** phone_wait and what Android reports meanwhile: an event brings the next look forward, and changes nothing else. */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = WaitEventsTest.Looks.class)
public class WaitEventsTest {
    private static final String APP = "com.example.app", OTHER = "com.example.other", VAULT = "com.example.vault";
    private static final int APPLICATION = AccessibilityWindowInfo.TYPE_APPLICATION;
    private final Rect SCREEN = new Rect(0, 0, 320, 470), LEFT = new Rect(0, 0, 158, 470), RIGHT = new Rect(162, 0, 320, 470);
    private A11y a;
    private RpcDispatcher rpc;
    private Thread clock;
    /** What the phone does with time, after each step of the clock. */
    private volatile Runnable onTick;

    /** Counts how often the screen is looked at: each look starts without Android's old copies. */
    @Implements(AccessibilityService.class)
    public static final class Looks extends ShadowAccessibilityService {
        static final AtomicInteger COUNT = new AtomicInteger();

        @Implementation(minSdk = 33)
        protected boolean clearCache() {
            COUNT.incrementAndGet();
            return true;
        }
    }

    @Before public void setup() {
        TestApp.reset();
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).putString(Prefs.KEY_GUARD_APPS, VAULT).commit();
        A11y.reset();
        a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
        clock = new Thread(() -> {
            long at = System.nanoTime();
            try {
                while (true) {
                    Thread.sleep(5);
                    long t = System.nanoTime();
                    ShadowSystemClock.advanceBy(Duration.ofNanos(t - at));
                    at = t;
                    Runnable tick = onTick;
                    if (tick != null) tick.run();
                }
            } catch (InterruptedException over) {
            }
        });
        clock.start();
    }

    @After public void stopClock() throws Exception {
        onTick = null;
        clock.interrupt();
        clock.join();
        InputPauseGuard.setPaused(TestApp.app(), false);
    }

    private JSONObject dispatch(String params) throws Exception {
        return rpc.dispatch("wait", new JSONObject(params).put("return_tree", false), SystemClock.uptimeMillis() + 15_000, "test", 0);
    }

    private void event(int type) {
        AccessibilityEvent e = AccessibilityEvent.obtain(type);
        e.setPackageName(APP);
        a.service.onAccessibilityEvent(e);
    }

    private static Node view(String pkg, String text, Rect r) {
        return Node.of(pkg, "android.widget.Button", r.left, r.top, r.right, r.top + 40).text(text).click();
    }

    private void app(String pkg, String text) {
        a.app(pkg, Node.of(pkg, "android.widget.FrameLayout", 0, 0, 320, 470).add(view(pkg, text, SCREEN)));
    }

    private AccessibilityWindowInfo half(String pkg, String text, Rect r) {
        return a.window(APPLICATION, pkg, r, Node.of(pkg, "android.widget.FrameLayout", r.left, r.top, r.right, r.bottom).add(view(pkg, text, r)));
    }

    private void divider() {
        a.window(AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER, "Divider", new Rect(158, 0, 162, 470), null);
    }

    /** How often a wait of so many ms looks at an app that reports nothing, at the most. */
    private static int polls(long ms) {
        return 2 + (int) (Math.min(ms, 800) / 80 + Math.max(0, ms - 800) / 150);
    }

    /** Does something once, so many ms after a look. The next one is due 150 ms after the last by then. */
    private Runnable afterALook(long start, int ms, Runnable what) {
        long[] lookAt = {0};
        int[] looks = {0};
        boolean[] done = {false};
        return () -> {
            long t = SystemClock.uptimeMillis();
            int n = Looks.COUNT.get();
            if (n != looks[0]) lookAt[0] = t;
            looks[0] = n;
            if (done[0] || t - start < 1000 || t - lookAt[0] < ms || t - lookAt[0] > ms + 10) return;
            done[0] = true;
            what.run();
        };
    }

    // ------------------------------------------------ sooner

    /** @return how long the wait took from the change on, at best: a busy computer can be late, but never makes it sooner */
    private long react(Runnable before, String params, int type, int ms, Runnable change, long enough) throws Exception {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 4 && best >= enough; i++) {
            a.clear();
            before.run();
            long[] changedAt = {0};
            onTick = afterALook(SystemClock.uptimeMillis(), ms, () -> {
                changedAt[0] = SystemClock.uptimeMillis();
                change.run();
                event(type);
            });
            JSONObject r = dispatch(params);
            long took = SystemClock.uptimeMillis() - changedAt[0];
            onTick = null;
            assertTrue(params + r, r.optBoolean("matched") && changedAt[0] != 0);
            best = Math.min(best, took);
        }
        return best;
    }

    private void done() {
        a.clear();
        app(APP, "Done");
    }

    private void besideNothing() {
        half(OTHER, "Other", RIGHT);
        divider();
    }

    private static final int CONTENT = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, WINDOWS = AccessibilityEvent.TYPE_WINDOWS_CHANGED;

    /** Without the event the next look comes 100 ms later. */
    @Test public void whatComesUpIsFoundWithTheEvent() throws Exception {
        for (String params : new String[] {"{\"text\":\"Done\"}", "{\"text\":\"Done\",\"clickable\":true}", "{\"text\":\"Done\",\"package\":\"" + APP + "\"}"}) {
            long took = react(() -> app(APP, "Loading"), params, CONTENT, 40, this::done, 70);
            assertTrue(params + " took " + took, took < 70);
        }
        String window = "{\"text\":\"Next\",\"window\":\"left\"}";
        long took = react(this::besideNothing, window, WINDOWS, 40, () -> half(APP, "Next", LEFT), 70);
        assertTrue(window + " took " + took, took < 70);
    }

    /** What may only be the middle of a change has to stay for 80 ms. Without the event the next look comes 130 ms later. */
    @Test public void whatIsGoneIsKnownSoonerToo() throws Exception {
        for (String params : new String[] {"{\"text_gone\":\"Loading\"}", "{\"text\":\"Loading\",\"gone\":true}",
                "{\"text\":\"Loading\",\"class\":\"Button\",\"gone\":true}", "{\"package\":\"" + OTHER + "\"}"}) {
            long took = react(() -> app(APP, "Loading"), params, CONTENT, 5, () -> {
                a.clear();
                app(OTHER, "Done");
            }, 120);
            assertTrue(params + " took " + took, took < 120);
        }
    }

    /** The look has read the text already when that changes, and the app reports it before the look is over. */
    @Test public void aChangeDuringALookIsNotLost() throws Exception {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 4 && best >= 70; i++) {
            a.clear();
            Node label = view(APP, "Loading", SCREEN), last = view(APP, "", SCREEN);
            long start = SystemClock.uptimeMillis();
            long[] changedAt = {0};
            last.info.setText(new CharSequence() {
                @Override public int length() { return 0; }
                @Override public char charAt(int i) { throw new IndexOutOfBoundsException(); }
                @Override public CharSequence subSequence(int from, int to) { return ""; }
                @Override public String toString() {
                    if (changedAt[0] == 0 && SystemClock.uptimeMillis() - start >= 1000) {
                        changedAt[0] = SystemClock.uptimeMillis();
                        label.text("Done");
                        event(CONTENT);
                    }
                    return "";
                }
            });
            a.app(APP, Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(label, last));
            assertTrue(dispatch("{\"text\":\"Done\"}").optBoolean("matched"));
            best = Math.min(best, SystemClock.uptimeMillis() - changedAt[0]);
        }
        assertTrue("took " + best, best < 70);
    }

    /** Events of something else, and then none when it happens. */
    @Test public void anAppThatReportsNothingIsStillLookedAt() throws Exception {
        for (int eventsUntil : new int[] {0, 90, 900}) {
            a.clear();
            app(APP, "Loading");
            long start = SystemClock.uptimeMillis();
            long[] changedAt = {0};
            onTick = () -> {
                long t = SystemClock.uptimeMillis() - start;
                if (t < eventsUntil) event(CONTENT);
                if (t < 1000 || changedAt[0] != 0) return;
                changedAt[0] = SystemClock.uptimeMillis();
                done();
            };
            Looks.COUNT.set(0);
            JSONObject r = dispatch("{\"text\":\"Done\"}");
            long took = SystemClock.uptimeMillis() - changedAt[0];
            assertTrue(r.toString(), r.optBoolean("matched") && r.getLong("waited_ms") >= 1000);
            assertTrue(eventsUntil + " took " + took, took < 500);
            if (eventsUntil == 0) assertTrue("" + Looks.COUNT.get(), Looks.COUNT.get() <= polls(1000) + 1);
        }
    }

    // ------------------------------------------------ not much more often

    /** Events all the time, in bursts, and one by one with just enough time between them. */
    @Test public void aScreenThatNeverRestsIsNotLookedAtMuchMoreOften() throws Exception {
        for (int[] beat : new int[][] {{3000, 3000}, {100, 300}, {40, 200}, {5, 100}, {5, 140}, {5, 200}}) {
            a.clear();
            app(APP, "Video");
            long start = SystemClock.uptimeMillis();
            AtomicInteger events = new AtomicInteger();
            long[] burst = {-1};
            onTick = () -> {
                long t = SystemClock.uptimeMillis() - start;
                if (beat[0] == 5 ? t / beat[1] == burst[0] : t % beat[1] >= beat[0]) return;
                burst[0] = t / beat[1];
                event(CONTENT);
                events.incrementAndGet();
            };
            Looks.COUNT.set(0);
            JSONObject r = dispatch("{\"text\":\"Done\",\"timeout_ms\":3000}");
            int looks = Looks.COUNT.get();
            assertTrue(r.toString(), !r.getBoolean("matched") && r.getLong("waited_ms") >= 3000);
            // At most one early look for each that was due, and the first few. An event for each look would make it about 100.
            int most = 2 * polls(3000) + 8;
            assertTrue(Arrays.toString(beat) + ": " + looks + " looks for " + events, looks <= most && events.get() > 10);
        }
    }

    @Test public void whatComesUpOnSuchAScreenIsFoundAsSoonAsBefore() throws Exception {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 4 && best >= 250; i++) {
            a.clear();
            app(APP, "Video");
            long start = SystemClock.uptimeMillis();
            long[] changedAt = {0};
            onTick = () -> {
                if (changedAt[0] == 0 && SystemClock.uptimeMillis() - start >= 1500) {
                    changedAt[0] = SystemClock.uptimeMillis();
                    done();
                }
                event(CONTENT);
            };
            assertTrue(dispatch("{\"text\":\"Done\"}").getBoolean("matched"));
            best = Math.min(best, SystemClock.uptimeMillis() - changedAt[0]);
        }
        assertTrue("took " + best, best < 250);
    }

    // ------------------------------------------------ the same answers

    /**
     * For 15 ms the screen is in the middle of a change, where no look is due. A computer that is too busy to keep to that
     * proves nothing, so one right answer in four is enough: an early look that goes by it is wrong each time.
     */
    private void notFooled(String params, Runnable before, Runnable change, Runnable back) throws Exception {
        JSONObject r = null;
        for (int i = 0; i < 4 && (r == null || r.optBoolean("matched")); i++) {
            a.clear();
            before.run();
            long[] changedAt = {0};
            Runnable changes = afterALook(SystemClock.uptimeMillis(), 40, () -> {
                changedAt[0] = SystemClock.uptimeMillis();
                change.run();
                event(WINDOWS);
            });
            onTick = () -> {
                changes.run();
                if (changedAt[0] <= 0 || SystemClock.uptimeMillis() - changedAt[0] < 15) return;
                changedAt[0] = -1;
                back.run();
                event(WINDOWS);
            };
            r = dispatch(params);
            onTick = null;
            assertTrue(params + r, changedAt[0] != 0);
        }
        assertFalse(params + r, r.optBoolean("matched"));
    }

    @Test public void theMiddleOfAChangeIsNoAnswer() throws Exception {
        // The app in front shows nothing for a moment, and Android names the one beside it.
        AccessibilityWindowInfo[] front = {null};
        AccessibilityNodeInfo[] root = {null};
        Runnable split = () -> {
            half(OTHER, "Other", RIGHT);
            divider();
            front[0] = half(APP, "Loading", LEFT);
            shadowOf(front[0]).setActive(true);
            shadowOf(front[0]).setFocused(true);
            shadowOf(a.service).setRootInActiveWindow(root[0] = front[0].getRoot());
        };
        for (String params : new String[] {"{\"text_gone\":\"Loading\",\"timeout_ms\":1500}", "{\"text\":\"Loading\",\"gone\":true,\"timeout_ms\":1500}",
                "{\"text\":\"Other\",\"timeout_ms\":1500}", "{\"text\":\"Other\",\"clickable\":true,\"timeout_ms\":1500}",
                "{\"package\":\"" + OTHER + "\",\"timeout_ms\":1500}"}) {
            notFooled(params, split, () -> {
                shadowOf(front[0]).setRoot(null);
                shadowOf(a.service).setRootInActiveWindow(null);
            }, () -> {
                shadowOf(front[0]).setRoot(root[0]);
                shadowOf(a.service).setRootInActiveWindow(root[0]);
            });
        }
        // A second window of the app that the call names stands in for its page.
        for (String params : new String[] {"{\"text_gone\":\"Loading\",\"window\":\"" + APP + "\",\"timeout_ms\":1500}",
                "{\"text\":\"Loading\",\"gone\":true,\"window\":\"" + APP + "\",\"timeout_ms\":1500}"}) {
            notFooled(params, () -> {
                app(APP, "Loading");
                front[0] = a.service.getWindows().get(0);
                root[0] = front[0].getRoot();
                half(APP, "Chat", new Rect(200, 300, 300, 400));
            }, () -> shadowOf(front[0]).setRoot(null), () -> shadowOf(front[0]).setRoot(root[0]));
        }
        // A list is filled anew.
        Node[] label = {null};
        for (String params : new String[] {"{\"text_gone\":\"Loading\",\"timeout_ms\":1500}", "{\"text\":\"Loading\",\"gone\":true,\"timeout_ms\":1500}"}) {
            notFooled(params, () -> a.app(APP, Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(label[0] = view(APP, "Loading", SCREEN))),
                    () -> label[0].text(""), () -> label[0].text("Loading"));
        }
    }

    /** The half in front shows no content at all, as a game does, so that the one beside it is searched. Each look takes 40 ms. */
    @Test public void whatComesJustBeforeTheEndIsFound() throws Exception {
        for (int i = 0; i < 12; i++) {
            int before = 50 + 10 * (i / 3);
            a.clear();
            shadowOf(a.window(APPLICATION, APP, LEFT, null)).setFocused(true);
            Node label = view(OTHER, "Loading", RIGHT), slow = view(OTHER, "", RIGHT);
            int[] look = {-1};
            slow.info.setText(new CharSequence() {
                @Override public int length() { return 0; }
                @Override public char charAt(int i) { throw new IndexOutOfBoundsException(); }
                @Override public CharSequence subSequence(int from, int to) { return ""; }
                @Override public String toString() {
                    try {
                        if (Thread.currentThread() != clock && look[0] != (look[0] = Looks.COUNT.get())) Thread.sleep(40);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "";
                }
            });
            a.window(APPLICATION, OTHER, RIGHT, Node.of(OTHER, "android.widget.FrameLayout", 162, 0, 320, 470).add(slow, label));
            long start = SystemClock.uptimeMillis();
            boolean[] ran = {false};
            onTick = () -> {
                if (ran[0] || SystemClock.uptimeMillis() - start < 700 - before) return;
                ran[0] = true;
                label.text("Done");
                event(CONTENT);
            };
            // A busy computer can be too late with the text, but not three times.
            if (dispatch("{\"text\":\"Done\",\"timeout_ms\":700}").optBoolean("matched")) i = i / 3 * 3 + 2;
            else assertTrue(before + " ms before the end", i % 3 < 2);
        }
    }

    /** What a caller reads in an answer, without the time it took. */
    private static String told(JSONObject r) throws Exception {
        Map<String, Object> told = new LinkedHashMap<>();
        for (String k : new String[] {"matched", "gone", "error_code", "budget_exhausted", "app_slow", "hint"}) if (r.has(k)) told.put(k, r.get(k));
        if (r.has("match")) told.put("match", r.getJSONObject("match").opt("text"));
        return told.toString();
    }

    /** One call while the phone does that after ms, and with or without a flood of events. */
    private JSONObject answer(Runnable before, String params, int ms, Runnable meanwhile, boolean flood) throws Exception {
        a.clear();
        before.run();
        // What earlier calls learned about a page that stays empty is forgotten by then.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
        long start = SystemClock.uptimeMillis();
        boolean[] ran = {false};
        onTick = () -> {
            if (!ran[0] && SystemClock.uptimeMillis() - start >= ms) {
                ran[0] = true;
                meanwhile.run();
            }
            if (flood) event(CONTENT);
        };
        try {
            return dispatch(params);
        } finally {
            onTick = null;
            shadowOf(TestApp.app().getSystemService(PowerManager.class)).setIsInteractive(true);
            InputPauseGuard.setPaused(TestApp.app(), false);
        }
    }

    /** What the call is for, how it is answered, and when at the soonest and at the latest. */
    private void same(String what, Runnable before, String params, int ms, Runnable meanwhile, String says, int soonest, int latest) throws Exception {
        String quiet = null;
        for (boolean flood : new boolean[] {false, true}) {
            long at = SystemClock.uptimeMillis();
            JSONObject r = answer(before, params, ms, meanwhile, flood);
            long took = SystemClock.uptimeMillis() - at - 20_000;
            String told = told(r);
            assertTrue(what + flood + told, told.contains(says));
            assertTrue(what + flood + told + " took " + took, took >= soonest && took <= latest);
            if (quiet == null) quiet = told;
            assertEquals(what, quiet, told);
        }
    }

    @Test public void theAnswersAreTheSameWhileEventsPourIn() throws Exception {
        Runnable loading = () -> app(APP, "Loading"), nothing = () -> { };
        same("not there", loading, "{\"text\":\"Done\",\"timeout_ms\":600}", 0, nothing, "matched=false", 600, 1400);
        same("no such view", loading, "{\"text\":\"Loading\",\"class\":\"EditText\",\"timeout_ms\":600}", 0, nothing, "matched=false", 600, 1400);
        same("still there", loading, "{\"text\":\"Loading\",\"gone\":true,\"timeout_ms\":600}", 0, nothing, "gone=false", 600, 1400);
        same("another app", loading, "{\"package\":\"" + OTHER + "\",\"timeout_ms\":600}", 0, nothing, "matched=false", 600, 1400);
        same("found", loading, "{\"text\":\"Done\",\"clickable\":true}", 500, () -> {
            done();
        }, "match=Done", 500, 1200);

        same("the other half comes", this::besideNothing, "{\"text\":\"Next\",\"window\":\"left\"}", 500, () -> half(APP, "Next", LEFT), "match=Next", 500, 1200);
        same("the other half never comes", this::besideNothing, "{\"text\":\"Next\",\"window\":\"left\",\"timeout_ms\":600}", 0, nothing, "error_code=window_not_found", 600, 1500);
        same("its window goes for good", () -> {
            half(APP, "Deleting", new Rect(40, 100, 280, 300));
            half(OTHER, "Other", SCREEN);
        }, "{\"text\":\"Deleting\",\"gone\":true,\"window\":\"floating\",\"timeout_ms\":6000}", 300, () -> {
            a.clear();
            app(OTHER, "Other");
        }, "error_code=window_not_found", 1300, 2600);

        same("the display goes off", loading, "{\"text\":\"Done\",\"timeout_ms\":4000}", 400,
                () -> shadowOf(TestApp.app().getSystemService(PowerManager.class)).setIsInteractive(false), "error_code=screen_off", 400, 1200);
        same("the owner pauses", loading, "{\"text\":\"Done\",\"timeout_ms\":4000}", 400,
                () -> InputPauseGuard.setPaused(TestApp.app(), true), "error_code=paused", 400, 1200);
        same("a protected app comes up", loading, "{\"text\":\"Done\",\"timeout_ms\":4000}", 400, () -> {
            a.clear();
            app(VAULT, "Done");
        }, "error_code=blocked_app", 400, 1200);
    }

    /** A web page without content is no proof that something is gone, until it has stayed so for a second. */
    @Test public void anEmptyWebPageIsWaitedForAllTheSame() throws Exception {
        for (boolean back : new boolean[] {true, false}) {
            List<AccessibilityNodeInfo> all = new ArrayList<>();
            List<List<AccessibilityNodeInfo>> kids = new ArrayList<>();
            Runnable page = () -> {
                Node web = Node.of(APP, "android.webkit.WebView", 0, 0, 320, 470).add(view(APP, "Loading", SCREEN));
                a.app(APP, Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(web));
                kids.clear();
                kids.add(ReflectionHelpers.getField(shadowOf(web.info), "children"));
                all.clear();
                all.addAll(kids.get(0));
            };
            long[] emptyAt = {0};
            Runnable empty = () -> {
                kids.get(0).clear();
                emptyAt[0] = SystemClock.uptimeMillis();
                if (!back) return;
                Runnable tick = onTick;
                onTick = () -> {
                    if (kids.get(0).isEmpty() && SystemClock.uptimeMillis() - emptyAt[0] >= 400) kids.get(0).addAll(all);
                    if (tick != null) tick.run();
                };
            };
            for (String params : new String[] {"{\"text_gone\":\"Loading\",\"timeout_ms\":2000}", "{\"text\":\"Loading\",\"gone\":true,\"timeout_ms\":2000}"}) {
                if (back) same("comes back", page, params, 400, empty, "matched=false", 2000, 3200);
                else same("stays empty", page, params, 400, empty, "matched=true", 1400, 2400);
            }
        }
    }

    /** An app that does not answer is given as much time, and named as one. */
    @Test
    @Config(shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
    public void anAppThatHangsIsNamedAllTheSame() throws Exception {
        SlowApps.reset();
        try {
            for (String params : new String[] {"{\"text\":\"Done\",\"timeout_ms\":3000}", "{\"text\":\"Loading\",\"gone\":true,\"timeout_ms\":3000}"}) {
                String quiet = null;
                for (boolean flood : new boolean[] {false, true}) {
                    SlowApps.takes(APP, 0);
                    JSONObject r = answer(() -> app(APP, "Loading"), params, 300, () -> SlowApps.takes(APP, SlowApps.NEVER), flood);
                    String told = told(r);
                    assertTrue(params + flood + r, told.contains("matched=false") && told.contains("app_slow=true") && r.getLong("waited_ms") < 9000);
                    if (quiet == null) quiet = told;
                    assertEquals(params, quiet, told);
                }
            }
        } finally {
            SlowApps.reset();
        }
    }
}
