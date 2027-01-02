package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * phone_wait for a text to go that a web page draws anew: the page lacks it for 30 ms, and what the browser tells of the page for 140 to
 * 392 ms (measured in Samsung Internet). The clock goes on only while the service waits, by 10 ms at a time.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {WaitsAtOnce.class, CachingService.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class SteadyGoneTest {
    private static final String WEB = "com.sec.android.app.sbrowser", APP = "com.example.app";
    /** With plain text, with a selector, and with something that is there as well. */
    private static final String[] GONE = {"{\"text_gone\":\"Uploading\"}", "{\"text\":\"Uploading\",\"gone\":true}",
            "{\"text\":\"Uploading\",\"class\":\"TextView\",\"gone\":true}", "{\"text\":\"Photos\",\"text_gone\":\"Uploading\"}"};
    private static final int LONGEST = 400;
    /** When a change is reported: at once, as late as Chromium may, or never. */
    private static final int[] REPORTS = {0, 100, -1};

    private final A11y a = new A11y();
    private Node label, page;
    private JSONObject answer;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        PhoneAccessibilityService.instance = a.service;
    }

    @After public void quiet() {
        WaitsAtOnce.onTick = null;
    }

    private static Node view(String pkg, String cls, int top, int bottom) {
        return Node.of(pkg, cls, 0, top, 320, bottom);
    }

    private static Node chrome(Node n, String role) {
        n.info.getExtras().putCharSequence("AccessibilityNodeInfo.chromeRole", role);
        return n;
    }

    /** The view of a browser, and in it the page as a whole. */
    private static Node web(String pkg, int top, int bottom, Node... content) {
        return view(pkg, "android.webkit.WebView", top, bottom).add(chrome(view(pkg, "android.webkit.WebView", top, bottom), "rootWebArea").add(content));
    }

    /** A web page in a browser. */
    private void page() {
        label = chrome(view(WEB, "android.widget.TextView", 100, 140), "staticText");
        Node web = web(WEB, 40, 470, chrome(view(WEB, "android.widget.TextView", 40, 80).text("Photos"), "heading"), label);
        page = web.kids().get(0);
        a.clear().app(WEB, view(WEB, "android.widget.FrameLayout", 0, 470).add(view(WEB, "android.widget.TextView", 0, 40).text("example.com"), web));
    }

    /** An app without one. */
    private void app() {
        label = view(APP, "android.widget.TextView", 100, 140);
        a.clear().app(APP, view(APP, "android.widget.FrameLayout", 0, 470).add(view(APP, "android.widget.TextView", 40, 80).text("Photos"), label));
    }

    private void report() {
        AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        e.setPackageName(WEB);
        a.service.onAccessibilityEvent(e);
    }

    /**
     * Waits while the text is there at some times and not at others, in ms from the start.
     *
     * @param reported how long after each change Android reports it, or -1
     */
    private long waited(Runnable screen, String condition, int timeoutMs, int reported, LongPredicate there) throws Exception {
        return waited(screen, condition, timeoutMs, reported, there, t -> { }, 0);
    }

    private long waited(Runnable screen, String condition, int timeoutMs, int reported, LongPredicate there, int before) throws Exception {
        return waited(screen, condition, timeoutMs, reported, there, t -> { }, before);
    }

    /**
     * @param also what else happens, by the same clock
     * @param before how long an earlier part of the wait took
     */
    private long waited(Runnable screen, String condition, int timeoutMs, int reported, LongPredicate there, LongConsumer also, int before) throws Exception {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
        screen.run();
        long start = SystemClock.uptimeMillis();
        boolean[] is = {there.test(0)};
        label.text(is[0] ? "Uploading 3 of 9" : "");
        List<Long> reports = new ArrayList<>();
        WaitsAtOnce.onTick = () -> {
            long t = SystemClock.uptimeMillis() - start;
            if (there.test(t) != is[0]) {
                is[0] = !is[0];
                label.text(is[0] ? "Uploading 3 of 9" : "");
                if (reported >= 0) reports.add(t + reported);
            }
            also.accept(t);
            while (!reports.isEmpty() && reports.get(0) <= t) {
                reports.remove(0);
                report();
            }
        };
        try {
            answer = a.service.waitFor(new JSONObject(condition).put("timeout_ms", timeoutMs).put("return_tree", false), start + 15_000);
        } finally {
            quiet();
        }
        assertEquals(SystemClock.uptimeMillis() - start + before, answer.getLong("waited_ms"));
        return answer.getLong("waited_ms");
    }

    // ------------------------------------------------ what comes back

    /** Gone once for a while, early in the wait, later in it, and when a wait looks less often. */
    @Test public void aTextThatIsDrawnAnewIsNotGone() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) for (int gap = 30; gap <= LONGEST; gap += 37) for (int at = 300; at < 1400; at += 110) {
            int from = at, to = at + (gap > 390 ? LONGEST : gap);
            long took = waited(this::page, condition, 2500, reported, t -> t < from || t >= to);
            assertTrue(condition + " without it from " + from + " to " + to + ", reported after " + reported + ": " + answer, !answer.getBoolean("matched") && took == 2500);
        }
    }

    /** In between it is there again, and the look at that did not get all of the page: it has not been away since the first time. */
    @Test public void aTextThatCameBackUnreadIsNotGone() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) for (int first = 80; first < 400; first += 80) for (int unread = 200; unread <= 560; unread += 120) {
            int from = first, again = first + 80, off = again + unread, on = off + 100;
            boolean[] out = {false};
            waited(this::page, condition, 2500, reported, t -> t < from || t >= again && t < off || t >= on, t -> {
                boolean now = t >= again && t < off;
                if (now == out[0]) return;
                out[0] = now;
                // Android has no answer for one of the nodes, which is the one with the text.
                List<Object> kids = org.robolectric.util.ReflectionHelpers.getField(shadowOf(page.info), "children");
                kids.set(1, now ? null : label.info);
            }, 0);
            assertFalse(condition + " away at " + from + ", back unread at " + again + ", away at " + off + ", reported after " + reported + ": " + answer, answer.getBoolean("matched"));
        }
    }

    /** The page draws it anew every second until it is gone for good. */
    @Test public void aTextThatIsDrawnAnewAgainAndAgainIsNotGoneBeforeItIs() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) for (int gap : new int[] {140, 260, 392, LONGEST}) for (int first = 300; first < 1000; first += 130) {
            int from = first;
            long took = waited(this::page, condition, 9000, reported, t -> t < 4000 && (t < from || (t - from) % 1000 >= gap));
            assertTrue(condition + " first at " + first + " for " + gap + ", reported after " + reported + ": " + answer, answer.getBoolean("matched") && took >= 4000 && took <= 4000 + 750);
        }
    }

    /** The wait begins while the page is without it. */
    @Test public void aWaitThatBeginsInTheGapIsNotFooled() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) for (int gap : new int[] {20, 140, 260, LONGEST}) {
            waited(this::page, condition, 2000, reported, t -> t >= gap);
            assertFalse(condition + " back after " + gap + ", reported after " + reported + ": " + answer, answer.getBoolean("matched"));
        }
    }

    // ------------------------------------------------ what it costs

    /** Half a second more on a web page, and nothing in an app, however it is reported. */
    @Test public void aTextThatGoesForGoodIsToldOf() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) for (int at = 300; at < 1500; at += 70) {
            int gone = at;
            long took = waited(this::page, condition, 5000, reported, t -> t < gone) - at;
            assertTrue(condition + " page, " + at + ": " + answer, answer.getBoolean("matched") && took >= 500 && took <= 500 + 150);
            took = waited(this::app, condition, 5000, reported, t -> t < gone) - at;
            assertTrue(condition + " app, " + at + ": " + answer, answer.getBoolean("matched") && took <= 150);
        }
    }

    /** It can be looked for once, and is then told of at once. */
    @Test public void whoDoesNotWaitGetsAnAnswerAtOnce() throws Exception {
        for (String condition : GONE) {
            assertEquals(0, waited(this::page, condition, 0, 0, t -> false));
            assertTrue(condition + answer, answer.getBoolean("matched"));
            assertEquals(0, waited(this::app, condition, 5000, 0, t -> false));
            assertTrue(condition + answer, answer.getBoolean("matched"));
        }
    }

    /** A page with nothing left in it was watched for a second before, and is not watched for longer. */
    @Test public void anEmptyPageTakesNoLongerThanBefore() throws Exception {
        for (String condition : GONE) {
            if (condition.contains("Photos")) continue;
            Node[] rest = {null};
            long took = waited(() -> {
                page();
                label = rest[0] = chrome(view(WEB, "android.widget.TextView", 100, 140), "staticText");
                a.clear().app(WEB, view(WEB, "android.widget.FrameLayout", 0, 470).add(web(WEB, 40, 470, label)));
            }, condition, 5000, 0, t -> t < 1000, t -> {
                if (t >= 1000) rest[0].info.setVisibleToUser(false);
            }, 0) - 1000;
            assertTrue(condition + answer, answer.getBoolean("matched") && took >= 1000 && took <= 1200);
        }
    }

    /** An advertisement in an app is no reason to wait longer for what is not in it. */
    @Test public void aSmallPageInAnAppHoldsNothingUp() throws Exception {
        Runnable screen = () -> {
            app();
            Node ad = web(APP, 420, 470, chrome(view(APP, "android.widget.TextView", 420, 470).text("Buy"), "link"));
            a.clear().app(APP, view(APP, "android.widget.FrameLayout", 0, 470).add(view(APP, "android.widget.TextView", 40, 80).text("Photos"), label, ad));
        };
        for (String condition : GONE) {
            assertEquals(0, waited(screen, condition, 5000, 0, t -> false));
            long took = waited(screen, condition, 5000, 0, t -> t < 1000) - 1000;
            assertTrue(condition + answer, answer.getBoolean("matched") && took <= 150);
        }
    }

    /** Nor does one above a page keep that from counting. */
    @Test public void aPageBelowASmallOneCounts() throws Exception {
        Runnable screen = () -> {
            label = chrome(view(APP, "android.widget.TextView", 100, 140), "staticText");
            Node ad = web(APP, 0, 40, chrome(view(APP, "android.widget.TextView", 0, 40).text("Buy"), "link"));
            Node page = web(APP, 40, 470, chrome(view(APP, "android.widget.TextView", 40, 80).text("Photos"), "heading"), label);
            a.clear().app(APP, view(APP, "android.widget.FrameLayout", 0, 470).add(ad, page));
        };
        for (String condition : GONE) {
            waited(screen, condition, 2000, 0, t -> t >= LONGEST);
            assertFalse(condition + answer, answer.getBoolean("matched"));
        }
    }

    /** Nothing comes back to a page that is closed, or that another app is in front of. */
    @Test public void aPageThatIsClosedIsNotWaitedFor() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) {
            boolean[] closed = {false};
            long took = waited(this::page, condition, 5000, -1, t -> true, t -> {
                if (t < 1000 || closed[0]) return;
                closed[0] = true;
                a.clear().app(APP, view(APP, "android.widget.FrameLayout", 0, 470).add(view(APP, "android.widget.TextView", 40, 80).text("Photos")));
                if (reported >= 0) report();
            }, 0) - 1000;
            assertTrue(condition + answer, answer.getBoolean("matched") && took <= 150);
        }
    }

    // ------------------------------------------------ a text that came back once, anywhere

    /** In an app only what has come back before is doubted for that long. */
    @Test public void whatCameBackOnceIsWatchedForLonger() throws Exception {
        for (String condition : GONE) {
            // The first time it is away for 50 ms, and a report makes the wait see that.
            long took = waited(this::app, condition, 9000, 0, t -> t < 1000 || t >= 1050 && t < 2000 || t >= 2300 && t < 4000);
            assertTrue(condition + answer, answer.getBoolean("matched") && took >= 4000 && took <= 4000 + 650);
        }
    }

    // ------------------------------------------------ the end of the time

    @Test public void theTimeIsNeverExceeded() throws Exception {
        for (String condition : GONE) for (int reported : REPORTS) for (int timeout : new int[] {100, 450, 900, 2000}) for (int before = 10; before <= 700; before += 30) {
            int at = timeout - before;
            if (at <= 0) continue;
            long took = waited(this::page, condition, timeout, reported, t -> t < at);
            boolean matched = answer.getBoolean("matched");
            String what = condition + " gone " + before + " ms before the end of " + timeout + ": " + answer;
            assertTrue(what, took <= timeout);
            // Seen to go, and not for long enough: nobody knows.
            if (before < 500) assertTrue(what, !matched && took == timeout && answer.getBoolean("budget_exhausted"));
            if (before < 500 - 150) assertTrue(what, before < 150 || answer.optString("hint").contains("draws"));
            if (before >= 500 + 150) assertTrue(what, matched);
            if (condition.contains("gone\":true")) assertEquals(what, matched, answer.getBoolean("gone"));
        }
    }

    /** The rest of a wait in which the app did not answer for a while: the part before may have seen it. */
    @Test public void theRestOfAWaitDoesNotSayWhatItCannotKnow() throws Exception {
        for (String condition : GONE) {
            long took = waited(this::page, new JSONObject(condition).put("waited_ms", 1800).toString(), 2000, 0, t -> false, 1800);
            assertTrue(condition + answer, !answer.getBoolean("matched") && took == 2000 && answer.getString("hint").contains("draws"));
            took = waited(this::page, new JSONObject(condition).put("waited_ms", 1000).toString(), 2000, 0, t -> false, 1000);
            assertTrue(condition + answer, answer.getBoolean("matched") && took == 1500);
        }
    }

    /** It was not there in all the time that the caller gave, however short that was. */
    @Test public void whatWasNeverThereIsGoneAtTheEnd() throws Exception {
        for (String condition : GONE) for (int timeout : new int[] {1, 50, 300, 499}) {
            assertEquals(timeout, waited(this::page, condition, timeout, 0, t -> false));
            assertTrue(condition + answer, answer.getBoolean("matched"));
        }
        for (String condition : GONE) {
            assertEquals(500, waited(this::page, condition, 5000, 0, t -> false));
            assertTrue(condition + answer, answer.getBoolean("matched"));
        }
    }
}
