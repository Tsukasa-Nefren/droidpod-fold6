package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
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

/** find says that something is not there only after it got to see all of the screen; else it says that it did not. */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = FindPartTest.Holes.class)
public class FindPartTest {
    private static final String APP = "com.example.app", HOME = "com.sec.android.app.launcher";
    private static final int APPLICATION = AccessibilityWindowInfo.TYPE_APPLICATION;

    private final A11y a = new A11y();

    @Before
    public void freshInstall() {
        TestApp.reset();
        A11y.reset();
        Holes.NODES.clear();
        Holes.closesWith = null;
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        SlowApps.startClock(); // find waits a second for an empty page
    }

    @After
    public void stopClock() {
        SlowApps.stopClock();
    }

    /** Nodes whose children the app lists and does not give. */
    @Implements(AccessibilityNodeInfo.class)
    public static class Holes extends ShadowAccessibilityNodeInfo {
        static final Set<AccessibilityNodeInfo> NODES = Collections.synchronizedSet(new HashSet<>());
        /** Asked for again, this node shows the screen as it is now: all of it. */
        static volatile AccessibilityNodeInfo closesWith;
        @RealObject private AccessibilityNodeInfo node;

        @Implementation
        @Override
        protected AccessibilityNodeInfo getChild(int index) {
            return NODES.contains(node) ? null : super.getChild(index);
        }

        @Implementation(minSdk = 33)
        protected AccessibilityNodeInfo getChild(int index, int prefetchingStrategy) {
            return getChild(index);
        }

        @Implementation
        @Override
        protected boolean refresh() {
            if (node == closesWith) NODES.clear();
            return super.refresh();
        }
    }

    private static Node view(String cls, int top, int bottom) {
        return Node.of(APP, cls.contains(".") ? cls : "android.widget." + cls, 0, top, 320, bottom);
    }

    private static Node screen(Node... kids) {
        return view("FrameLayout", 0, 470).add(kids);
    }

    private JSONObject find(String selector) throws Exception {
        return a.service.find(new JSONObject(selector));
    }

    /** Nothing was found, and the answer leaves no doubt. */
    private void isNotThere(String selector) throws Exception {
        for (int max : new int[] {50, 1}) {
            JSONObject r = a.service.find(new JSONObject(selector).put("max", max));
            assertEquals(r.toString(), 0, r.getInt("count"));
            assertFalse(r.toString(), r.has("truncated") || r.has("hint") || r.has("app_slow"));
        }
    }

    /** Nothing was found, but it may be there; with max 1, as exists asks, as well. */
    private void mayBeThere(String selector, String why) throws Exception {
        for (int max : new int[] {50, 1}) {
            JSONObject r = a.service.find(new JSONObject(selector).put("max", max));
            assertEquals(r.toString(), 0, r.getInt("count"));
            assertTrue(r.toString(), r.optBoolean("truncated"));
            assertTrue(r.toString(), r.optString("hint").contains(why));
            assertFalse(r.toString(), r.has("app_slow"));
        }
    }

    @Test
    public void anAppWithoutContentIsNotAnEmptyScreen() throws Exception {
        a.window(AccessibilityWindowInfo.TYPE_SYSTEM, HOME, new Rect(0, 440, 320, 470),
                Node.of(HOME, "android.widget.Button", 200, 442, 300, 468).text("Recents"));
        isNotThere("{\"text\":\"Sunday\"}"); // without any app the bars are all there is
        a.window(APPLICATION, "Clock", new Rect(0, 0, 320, 470), null);
        mayBeThere("{\"text\":\"Sunday\"}", "nothing that can be read");
    }

    @Test
    public void aPageWithMoreNodesThanASearchLooksAtSaysSo() throws Exception {
        Node root = screen();
        for (int i = 0; i <= PhoneAccessibilityService.MAX_VISIT; i++) root.add(view("View", 40, 80));
        a.app("Files", root);
        mayBeThere("{\"text\":\"Archive\"}", "more than one search looks at");
    }

    /** A row is put together only down to some depth, while a label by itself is found at any. */
    @Test
    public void aRowTooDeepToBePutTogetherIsNotDenied() throws Exception {
        for (int depth : new int[] {5, 70}) {
            Node top = view("LinearLayout", 40, 100).click().add(
                    view("TextView", 40, 70).text("Wi-Fi"), view("TextView", 70, 100).text("Connected"));
            for (int i = 0; i < depth; i++) top = screen(top);
            a.clear().app("Settings", top);
            assertEquals(1, find("{\"text\":\"Wi-Fi\"}").getInt("count"));
            if (depth == 5) {
                assertEquals(1, find("{\"text\":\"Wi-Fi | Connected\"}").getInt("count"));
                isNotThere("{\"text\":\"Wi-Fi | Off\"}");
            } else {
                mayBeThere("{\"text\":\"Wi-Fi | Connected\"}", "more than one search looks at");
            }
        }
    }

    private Node[] list() {
        Node list = view("LinearLayout", 40, 200).add(view("Button", 40, 80).text("Archive").click());
        Node root = screen(view("TextView", 0, 40).text("Files"), list);
        a.app("Files", root);
        return new Node[] {root, list};
    }

    /** The screen changed while it was read: the search starts over on the one that is there now. */
    @Test
    public void aScreenThatChangesUnderTheSearchIsSearchedAgain() throws Exception {
        Node[] n = list();
        isNotThere("{\"text\":\"Rename\"}");
        Holes.NODES.add(n[1].info);
        Holes.closesWith = n[0].info;
        JSONObject r = find("{\"text\":\"Archive\"}");
        assertEquals(r.toString(), 1, r.getInt("count"));
        assertFalse(r.toString(), r.has("truncated"));
    }

    @Test
    public void aPartThatDoesNotComeIsSaid() throws Exception {
        Holes.NODES.add(list()[1].info);
        mayBeThere("{\"text\":\"Archive\"}", "did not come");
        JSONObject some = find("{\"text\":\"Files\"}");
        assertEquals(some.toString(), 1, some.getInt("count"));
        assertTrue("there may be more of them: " + some, some.optBoolean("truncated"));
    }

    /** What a page that has nothing to read shows, as a game does or one that still loads, nobody knows. An advertisement is no page. */
    @Test
    public void aWebPageWithNothingToReadIsNotEmpty() throws Exception {
        a.app("Browser", screen(view("Button", 0, 40).text("Reload").click(), view("android.webkit.WebView", 40, 470)));
        mayBeThere("{\"text\":\"Play\"}", "nothing to read");
        assertFalse(find("{\"text\":\"Reload\"}").has("truncated"));
        a.clear().app("News", screen(view("Button", 0, 40).text("Reload").click(), view("android.webkit.WebView", 420, 470)));
        isNotThere("{\"text\":\"Play\"}");
    }

    /** An expression is looked for in the whole of a long text, as words are. */
    @Test
    public void anExpressionIsLookedForInAllOfALongText() throws Exception {
        String text = "word ".repeat(600) + "Order 12345 is on its way.";
        a.app("Shop", screen(view("LinearLayout", 60, 120).click().add(
                Node.of(APP, "android.widget.TextView", 10, 60, 200, 120).text(text),
                Node.of(APP, "android.widget.Button", 220, 70, 310, 110).text("Track").click())));
        for (String words : new String[] {"\"text\":\"Order 12345\"", "\"text_regex\":\"Order \\\\d+\""}) {
            assertEquals(words, 1, find("{" + words + "}").getInt("count"));
            assertEquals(words, 1, find("{\"text\":\"Track\",\"within\":{" + words + "}}").getInt("count"));
        }
        isNotThere("{\"text_regex\":\"Order [a-z]+\"}");
        isNotThere("{\"text_regex\":\"^Order \\\\d+\"}");
    }

    /** An expression that is slow on every part of a long text is given up after a while. The rest of the text is not known then. */
    @Test
    public void theRestOfATextThatTakesTooLongIsNotDenied() throws Exception {
        String text = "a".repeat(90_000);
        a.app("Log", screen(view("TextView", 0, 400).text(text + "9 done")));
        mayBeThere("{\"text_regex\":\"a+9\"}", "too slow");
        mayBeThere("{\"class\":\"Button\",\"within\":{\"text_regex\":\"a+9\"}}", "too slow");
        assertEquals(1, find("{\"text_regex\":\"9 done\"}").getInt("count"));
        a.clear().app("Log", screen(view("TextView", 0, 400).text("a".repeat(900))));
        isNotThere("{\"text_regex\":\"a+9\"}");
    }

    /** Android hands over 10,000 characters of a field in a web page. What comes after them is not known. */
    @Test
    public void theRestOfATextThatAndroidCutsIsNotDenied() throws Exception {
        a.app("Editor", screen(view("TextView", 0, 400).text("word ".repeat(2000))));
        mayBeThere("{\"text\":\"Signature\"}", "start of a very long text");
        assertFalse(find("{\"text\":\"word\"}").has("truncated"));
        isNotThere("{\"res_id\":\"signature\"}");
        a.clear().app("Editor", screen(view("TextView", 0, 400).text("word ".repeat(1999))));
        isNotThere("{\"text\":\"Signature\"}");
    }
}
