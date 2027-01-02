package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.time.Duration;
import java.util.Random;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * phone_wait with all that can happen to it at once: events that bring a look forward, parts of the screen that do not come, and
 * an app that takes its time for each answer. The clock goes on only while the service waits or asks the app.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {WaitsAtOnce.class, WaitOrderTest.App.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class WaitOrderTest {
    private static final String APP = "com.example.app";

    private final A11y a = new A11y();
    private Node list, label;

    /** An app that takes some time for each question, and a list of it that holds something and does not give it. */
    @Implements(AccessibilityNodeInfo.class)
    public static class App extends ShadowAccessibilityNodeInfo {
        static int takesMs;
        static AccessibilityNodeInfo withheld;
        private static boolean ticks;
        @RealObject private AccessibilityNodeInfo node;

        @Implementation
        @Override
        protected AccessibilityNodeInfo getChild(int index) {
            if (takesMs > 0) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(takesMs));
                tick();
            }
            return node.equals(withheld) ? null : super.getChild(index);
        }

        @Implementation(minSdk = 33)
        protected AccessibilityNodeInfo getChild(int index, int prefetchingStrategy) {
            return getChild(index);
        }

        static void tick() {
            if (WaitsAtOnce.onTick == null || ticks) return;
            ticks = true;
            WaitsAtOnce.onTick.run();
            ticks = false;
        }
    }

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        quiet();
    }

    @After public void quiet() {
        WaitsAtOnce.onTick = null;
        App.withheld = null;
        App.takesMs = 0;
    }

    private static Node view(String cls, int top, int bottom) {
        return Node.of(APP, "android.widget." + cls, 0, top, 320, bottom);
    }

    private void show() {
        quiet();
        PhoneAccessibilityService.instance = a.service;
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
        label = view("Button", 40, 80).text("Archive").click();
        list = view("LinearLayout", 40, 200).add(label);
        a.clear().app(APP, view("FrameLayout", 0, 470).add(view("TextView", 0, 40).text("Files"), list, view("TextView", 200, 240).text("End")));
    }

    private JSONObject waitFor(JSONObject condition, int timeoutMs) throws Exception {
        return a.service.waitFor(condition.put("timeout_ms", timeoutMs).put("return_tree", false), SystemClock.uptimeMillis() + 15_000);
    }

    private static JSONObject archive(boolean selector) throws Exception {
        JSONObject p = new JSONObject().put("text", "Archive");
        return selector ? p.put("clickable", true) : p;
    }

    /** The list does not come until the time is up. The one look more that this is worth has the time to find what is in it. */
    @Test public void whatComesWithTheLastLookIsFound() throws Exception {
        for (boolean selector : new boolean[] {false, true}) {
            show();
            App.withheld = list.info;
            App.takesMs = 3;
            long end = SystemClock.uptimeMillis() + 500;
            WaitsAtOnce.onTick = () -> {
                if (SystemClock.uptimeMillis() > end) App.withheld = null;
            };
            JSONObject r = waitFor(archive(selector), 500);
            assertTrue("selector " + selector + r, r.getBoolean("matched") && r.getLong("waited_ms") < 600);
        }
    }

    /**
     * A script has little time left, so its wait ends with the time of the call, and the last look has none. What the looks before it
     * could not rule out holds all the same: the button can stand in the rest of a long text, and nobody has seen it go.
     */
    @Test public void aWaitThatRunsOutOfTimeStillSaysWhatItCouldNotSee() throws Exception {
        for (String condition : new String[] {"{\"text\":\"Archive\",\"gone\":true}", "{\"text\":\"Archive\",\"clickable\":true,\"gone\":true}",
                "{\"text_regex\":\"^Arch\",\"gone\":true}", "{\"text_regex\":\"a+9\",\"gone\":true}", "{\"text_gone\":\"Archive\"}"}) {
            for (int left : new int[] {2000, 2500, 3500, 15_000}) {
                show();
                boolean slow = condition.contains("a+9");
                label.text(slow ? "a".repeat(90_000) : "word ".repeat(2000));
                for (int i = 0; i < 20; i++) list.add(view("TextView", 80, 90).text("Row " + i));
                App.takesMs = 3;
                JSONObject r = a.service.waitFor(new JSONObject(condition).put("timeout_ms", 5000).put("return_tree", false), SystemClock.uptimeMillis() + left);
                String what = condition + " with " + left + " ms left: " + r;
                assertFalse(what, r.getBoolean("matched") || r.has("app_slow"));
                assertTrue(what, r.optBoolean("truncated") && r.optString("hint").contains(slow ? "too slow" : "start of a very long text"));
            }
        }
        // A button that was seen each time needs no reason.
        show();
        label.text("Archive");
        App.takesMs = 3;
        JSONObject r = a.service.waitFor(archive(true).put("gone", true).put("timeout_ms", 5000).put("return_tree", false), SystemClock.uptimeMillis() + 2500);
        assertFalse("it was there all the time: " + r, r.getBoolean("matched") || r.has("truncated") || r.has("hint"));
    }

    /** A page with more nodes than one look gets to is worth none: that one would get no further. */
    @Test public void aPageWithTooManyNodesIsNotReadAgainForThat() throws Exception {
        for (boolean selector : new boolean[] {false, true}) {
            show();
            for (int i = 0; i < 24; i++) {
                Node part = view("LinearLayout", 200, 240);
                for (int k = 0; k < 90; k++) part.add(view("View", 200, 240));
                list.add(part);
            }
            label.text("Other");
            App.takesMs = 1;
            JSONObject r = waitFor(archive(selector), 3000);
            assertTrue(r.toString(), !r.getBoolean("matched") && r.optBoolean("truncated") && !r.has("app_slow"));
            long look = PhoneAccessibilityService.MAX_VISIT + 500; // ms, with what lies past the edge
            assertTrue("selector " + selector + r, r.getLong("waited_ms") < 3000 + look);
        }
    }

    /**
     * The button comes and goes, and so does the list as a whole, with and without an event, at times that differ with each round.
     * What the screen showed for the last 0.4 seconds is what the answer has to tell.
     */
    @Test public void anyOrderOfChangesGetsTheRightAnswer() throws Exception {
        for (int round = 0; round < 400; round++) {
            Random r = new Random(round);
            show();
            int timeout = new int[] {0, 100, 300, 700, 1500, 3000}[r.nextInt(6)], changes = r.nextInt(6);
            boolean selector = r.nextBoolean(), gone = r.nextBoolean();
            long[] at = new long[changes + 1];
            boolean[] there = new boolean[changes + 1], comes = new boolean[changes + 1], told = new boolean[changes + 1];
            for (int i = 0; i <= changes; i++) {
                if (i > 0) at[i] = at[i - 1] + 1 + r.nextInt(r.nextBoolean() ? 40 : timeout + 200);
                there[i] = r.nextBoolean();
                comes[i] = r.nextBoolean();
                told[i] = r.nextInt(4) > 0;
            }
            int beat = r.nextInt(3) == 0 ? 5 + r.nextInt(60) : Integer.MAX_VALUE;
            long start = SystemClock.uptimeMillis();
            int[] now = {-1};
            long[] beatAt = {start};
            WaitsAtOnce.onTick = () -> {
                long t = SystemClock.uptimeMillis();
                while (now[0] < changes && at[now[0] + 1] <= t - start) {
                    int i = ++now[0];
                    label.text(there[i] ? "Archive" : "Other");
                    App.withheld = comes[i] ? null : list.info;
                    if (told[i]) event();
                }
                if (t - beatAt[0] < beat) return;
                beatAt[0] = t;
                event();
            };
            App.tick();
            App.takesMs = new int[] {0, 1, 3, 10}[r.nextInt(4)];
            JSONObject p = archive(selector);
            if (gone) p = selector || r.nextBoolean() ? p.put("gone", true) : new JSONObject().put("text_gone", "Archive");
            JSONObject out = waitFor(p, timeout);
            long took = SystemClock.uptimeMillis() - start;
            String what = "round " + round + ": " + p + " after " + took + " ms " + out;
            assertTrue(what, took <= timeout + 500);
            int i = now[0], since = i;
            while (since > 0 && there[since - 1] == there[i] && comes[since - 1] == comes[i]) since--;
            if (took - at[since] <= 400) continue;
            assertEquals(what, comes[i] && there[i] != gone, out.getBoolean("matched"));
            assertEquals(what, !comes[i], out.optBoolean("truncated"));
            assertFalse(what, out.has("app_slow"));
        }
    }

    private void event() {
        AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        e.setPackageName(APP);
        a.service.onAccessibilityEvent(e);
    }
}
