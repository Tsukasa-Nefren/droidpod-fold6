package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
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
 * When phone_wait looks at the screen: as often as it always did, and once more now and then when something is reported. The clock goes
 * on only while the service waits, by 10 ms at a time.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {WaitsAtOnce.class, CachingService.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class WaitRhythmTest {
    private static final String APP = "com.example.app";
    private static final String[] CONDITIONS = {"{\"text\":\"Saved\"}", "{\"text\":\"Saved\",\"class\":\"TextView\"}"};
    private final A11y a = new A11y();
    private Node label;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        PhoneAccessibilityService.instance = a.service;
        label = Node.of(APP, "android.widget.TextView", 0, 40, 320, 80).text("Draft");
        a.app(APP, Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(label));
    }

    @After public void tearDown() {
        WaitsAtOnce.onTick = null;
        CachingService.onClear = () -> { };
    }

    private JSONObject answer;

    /**
     * Waits for a text, and says when the screen was looked at, in ms from the start.
     *
     * @param reports whether something else on the screen is reported at that time
     * @param shows whether the text is there then, which nothing reports
     */
    private List<Long> looks(String condition, int timeoutMs, LongPredicate reports, LongPredicate shows) throws Exception {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
        long start = SystemClock.uptimeMillis();
        label.text("Draft");
        WaitsAtOnce.onTick = () -> {
            long t = SystemClock.uptimeMillis() - start;
            label.text(shows.test(t) ? "Saved" : "Draft");
            if (!reports.test(t)) return;
            AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
            e.setPackageName(APP);
            a.service.onAccessibilityEvent(e);
        };
        List<Long> at = new ArrayList<>();
        // Each look starts without Android's old copies.
        CachingService.onClear = () -> at.add(SystemClock.uptimeMillis() - start);
        answer = a.service.waitFor(new JSONObject(condition).put("timeout_ms", timeoutMs).put("return_tree", false), start + 15_000);
        tearDown();
        return at;
    }

    private static LongPredicate never() {
        return t -> false;
    }

    /** A note that the app shows for 40 ms and does not report, right when the screen is due to be looked at. Something else was reported just before. */
    @Test public void aTextThatShowsForAMomentIsSeenAfterAnEarlyLook() throws Exception {
        for (String condition : CONDITIONS) {
            List<Long> quiet = looks(condition, 2000, never(), never());
            for (int i = quiet.size() - 5; i < quiet.size() - 1; i++) {
                long due = quiet.get(i);
                for (int before = 10; before <= 140; before += 10) {
                    long reported = due - before;
                    looks(condition, 2000, t -> t == reported, t -> t >= due - 5 && t <= due + 30);
                    assertTrue(condition + " due at " + due + ", something else reported " + before + " ms before: " + answer, answer.getBoolean("matched"));
                }
            }
        }
    }

    /** Whatever is reported, and whenever: each look that is due without it is there, at the same time. */
    @Test public void theRegularLooksKeepTheirTime() throws Exception {
        List<Long> quiet = looks(CONDITIONS[0], 3000, never(), never());
        assertEquals("" + quiet, 3000L, (long) quiet.get(quiet.size() - 1));
        for (int seed = 0; seed < 60; seed++) {
            Random random = new Random(seed);
            double often = new double[] {0.01, 0.05, 0.2, 1}[seed % 4];
            List<Long> looks = looks(CONDITIONS[seed % 2], 3000, t -> random.nextDouble() < often, never());
            assertTrue(seed + ": " + looks + " without " + quiet, looks.containsAll(quiet));
            assertTrue(seed + ": " + answer, !answer.getBoolean("matched") && answer.getLong("waited_ms") == 3000);
        }
    }

    /** What an early look finds ends the wait at once, as before. */
    @Test public void whatIsReportedIsFoundAtOnce() throws Exception {
        for (int at = 1000; at < 1300; at += 10) {
            long there = at;
            looks(CONDITIONS[0], 3000, t -> t == there, t -> t >= there);
            long took = answer.getLong("waited_ms") - there;
            assertTrue(there + ": " + answer, answer.getBoolean("matched") && took >= 0 && took <= 40);
        }
    }

    /** A video uses the early looks up. Once the screen has rested for a while there are some again. */
    @Test public void aScreenThatComesToRestIsLookedAtEarlyAgain() throws Exception {
        for (int at = 3000; at < 3150; at += 10) {
            long there = at;
            looks(CONDITIONS[0], 5000, t -> t < 2000 || t == there, t -> t >= there);
            long took = answer.getLong("waited_ms") - there;
            assertTrue(there + ": " + answer, answer.getBoolean("matched") && took >= 0 && took <= 40);
        }
    }

    /** A wait of 10 s on a screen that changes again and again, by how many ms lie between two reports. */
    @Test public void aScreenThatNeverRestsIsNotLookedAtMuchMoreOften() throws Exception {
        int quiet = looks(CONDITIONS[0], 10_000, never(), never()).size();
        for (int every : new int[] {10, 50, 100, 140, 160, 200, 250, 300, 400, 500, 1000, 3000}) {
            int looks = looks(CONDITIONS[0], 10_000, t -> t % every == 0, never()).size();
            // Eight more at first. Later a screen has to rest for one more.
            int most = every <= 140 ? quiet + 10 : quiet * 4 / 3 + 2;
            assertTrue(every + ": " + looks + " looks, " + quiet + " without a report", looks >= quiet && looks <= most);
        }
    }
}
