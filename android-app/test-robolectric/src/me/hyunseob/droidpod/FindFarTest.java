package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import java.time.Duration;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * What lies past the edge of the screen is looked for only for a moment. An answer that had no time for all of a long page
 * must not read like one that got to see all of it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {SlowApps.Window.class, SlowApps.View.class, SlowApps.Service.class})
public class FindFarTest {
    private static final String APP = "com.example.browser", UNREAD = "was looked through, so it may be there";
    private static final int SHOWN = 10;

    private final A11y a = new A11y();
    private Node page;

    @Before
    public void freshInstall() {
        TestApp.reset();
        A11y.reset();
        SlowApps.reset();
        PhoneAccessibilityService.instance = a.service;
        // The clock stands still but for what the app takes to answer, however slow the computer is.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
    }

    @After
    public void freeWhoWaits() {
        SlowApps.reset();
    }

    private static Node web(String cls, int top, int bottom) {
        Node n = Node.of(APP, cls, 0, top, 320, bottom);
        n.info.getExtras().putCharSequence("AccessibilityNodeInfo.chromeRole", "x");
        return n;
    }

    /**
     * A page in a browser that stands at its start: some lines are on the screen, all others on its lower edge, as
     * Chromium tells of them.
     *
     * @param sections so many parts with lines in them come after the lines on the screen
     */
    private void show(int sections, int lines) {
        page = web("android.webkit.WebView", 0, 470).scroll().id("page");
        for (int i = 0; i < SHOWN; i++) page.add(web("android.widget.TextView", 40 * i, 40 * i + 40).text("Shown " + i));
        for (int s = 0; s < sections; s++) {
            Node section = web("android.view.View", 470, 470).invisible();
            for (int i = 0; i < lines; i++) section.add(web("android.widget.TextView", 470, 470).text("Line " + s + "." + i).invisible());
            page.add(section);
        }
        a.clear().app("Browser", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(page));
        offer(AccessibilityAction.ACTION_SCROLL_DOWN);
    }

    private void offer(AccessibilityAction way) {
        for (AccessibilityAction b : new AccessibilityAction[] {AccessibilityAction.ACTION_SCROLL_DOWN, AccessibilityAction.ACTION_SCROLL_UP}) {
            page.info.removeAction(b);
        }
        page.info.addAction(way);
    }

    private static JSONObject text(String s) throws Exception {
        return new JSONObject().put("text", s);
    }

    /** What find, phone_wait and phone_click say of something that is not on the screen; they say the same. */
    private String said(JSONObject selector) throws Exception {
        String s = selector.toString();
        JSONObject found = a.service.find(new JSONObject(s));
        assertEquals(found.toString(), 0, found.getInt("count"));
        // All of the screen itself was read: what this is true for, such as exists(), stays as it is.
        assertFalse(found.toString(), found.has("truncated") || found.has("app_slow"));
        String hint = found.optString("hint");
        JSONObject waited = a.service.waitFor(new JSONObject(s).put("timeout_ms", 0).put("return_tree", false), SystemClock.uptimeMillis() + 20_000);
        assertFalse(waited.toString(), waited.getBoolean("matched") || waited.has("truncated") || waited.has("app_slow"));
        assertEquals(hint, waited.optString("hint"));
        JSONObject click = new RpcDispatcher(a.service).dispatch("click", new JSONObject(s).put("return_tree", false), SystemClock.uptimeMillis() + 20_000, "test", 0);
        assertEquals(click.toString(), "no_match", click.getString("error_code"));
        assertEquals(hint, click.optString("hint"));
        return hint;
    }

    @Test
    public void whatThereWasNoTimeForIsNotCalledMissing() throws Exception {
        show(20, 50);
        // The browser answers at once, and all of the page is seen.
        assertTrue(said(text("Line 19.49")).startsWith("It is further down, off the screen"));
        assertEquals("", said(text("Nowhere")));

        // A millisecond for each part: the last ones are a second away.
        SlowApps.takes(APP, 1);
        for (String words : new String[] {"Line 19.49", "Nowhere"}) {
            String hint = said(text(words));
            assertTrue(words + ": " + hint, hint.contains(UNREAD) && hint.contains("scroll down, with until_text"));
        }
        assertTrue("what it does come to", said(text("Line 0.3")).startsWith("It is further down, off the screen"));
        String hint = said(new JSONObject("{\"res_id\":\"send\"}"));
        assertTrue(hint, hint.contains(UNREAD) && hint.endsWith("scroll down."));
        // exists() asks only for what is on the screen.
        JSONObject r = a.service.find(text("Line 19.49").put("max", 1));
        assertFalse(r.toString(), r.has("hint") || r.has("truncated"));
    }

    /** The same within a list that is named itself. */
    @Test
    public void aListThatIsNamedIsNotSaidToLackWhatWasNotRead() throws Exception {
        show(20, 50);
        JSONObject far = new JSONObject("{\"text\":\"Line 19.49\",\"within\":\"#page\"}");
        JSONObject nowhere = new JSONObject("{\"text\":\"Nowhere\",\"within\":\"#page\"}");
        assertTrue(said(far).startsWith("It is further down"));
        assertEquals("", said(nowhere));
        SlowApps.takes(APP, 1);
        for (JSONObject sel : new JSONObject[] {far, nowhere}) {
            String hint = said(sel);
            assertTrue(hint, hint.contains(UNREAD));
        }
    }

    /** Only what can still come into view is worth a word: a page at its end has closed menus there, and lines above. */
    @Test
    public void whatAPageAtItsEndKeepsThereIsNoReasonToScroll() throws Exception {
        show(0, 0);
        for (int i = 0; i < 200; i++) page.add(web("android.widget.TextView", 470, 470).text("Line " + i).invisible());
        a.clear().app("Browser", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(page));
        SlowApps.takes(APP, 1);
        String hint = said(text("Nowhere"));
        assertTrue(hint, hint.contains("further down " + UNREAD));
        offer(AccessibilityAction.ACTION_SCROLL_UP);
        assertEquals("", said(text("Nowhere")));
    }

    /** Pages side by side only go sideways themselves. The list in one of them goes down. */
    @Test
    public void aListInPagesSideBySideIsNotForgotten() throws Exception {
        show(20, 50);
        Node pages = Node.of(APP, "androidx.viewpager.widget.ViewPager", 0, 0, 320, 470).scroll().add(page);
        pages.info.addAction(AccessibilityAction.ACTION_SCROLL_RIGHT);
        Node root = Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(pages);
        for (int i = 0; i < 200; i++) root.add(Node.of(APP, "android.view.View", 0, 470, 320, 470).invisible());
        a.clear().app("Browser", root);
        SlowApps.takes(APP, 1);
        String hint = a.service.find(text("Nowhere")).optString("hint");
        assertTrue(hint, hint.contains("up or down " + UNREAD));
    }

    /** One more look at the page, and then no more than it has time for: to say so costs no question. */
    @Test
    public void aLongPageCostsAFindNoMoreTime() throws Exception {
        show(20, 50);
        a.service.find(text("Shown 1"));
        SlowApps.takes(APP, 1);
        SlowApps.asked(APP);
        a.service.find(text("Shown 1"));
        int there = SlowApps.asked(APP);
        a.service.find(text("Nowhere"));
        int missing = SlowApps.asked(APP);
        assertTrue(there + " questions, then " + missing, missing - there <= 160);
    }
}
