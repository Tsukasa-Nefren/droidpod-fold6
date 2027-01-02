package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
@Config(shadows = {FindPartTest.Holes.class, WaitsAtOnce.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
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
        Holes.restsAfter.set(0);
        Holes.changesAfter.set(0);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        // An expression takes as long as it has to look, on a busy computer as well: 40 µs for each time it asks for the
        // time, once in 1,024 characters. a+9 on 1,000 times a takes 39 of its 50 ms.
        AtomicLong nanos = new AtomicLong();
        Selector.setClockForTest(() -> nanos.addAndGet(40_000));
    }

    @After
    public void realClock() {
        Selector.setClockForTest(null);
    }

    /** Nodes whose children the app lists and does not give. */
    @Implements(AccessibilityNodeInfo.class)
    public static class Holes extends ShadowAccessibilityNodeInfo {
        static final Set<AccessibilityNodeInfo> NODES = Collections.synchronizedSet(new HashSet<>());
        /** Asked for again, this node shows the screen as it is now: all of it. */
        static volatile AccessibilityNodeInfo closesWith;
        /** After so many questions for what is in such a node the screen has come to rest, and they have answers; 0 for never. */
        static final AtomicInteger restsAfter = new AtomicInteger();
        /** What happens to the screen after so many questions for what is in a node. */
        static final AtomicInteger changesAfter = new AtomicInteger();
        static volatile Runnable change;
        @RealObject private AccessibilityNodeInfo node;

        @Implementation
        @Override
        protected AccessibilityNodeInfo getChild(int index) {
            if (changesAfter.get() > 0 && changesAfter.decrementAndGet() == 0) change.run();
            if (!NODES.contains(node)) return super.getChild(index);
            if (restsAfter.get() > 0 && restsAfter.decrementAndGet() == 0) NODES.clear();
            return null;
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

    /** The same past the edge of the screen, where a page has most of what it holds. All of the screen itself was read. */
    @Test
    public void aPartBelowTheScreenThatDoesNotComeIsSaid() throws Exception {
        Node far = view("LinearLayout", 470, 470).invisible().add(view("Button", 470, 470).text("Archive").invisible());
        a.app("Files", screen(view("ScrollView", 40, 470).scroll().add(view("TextView", 40, 80).text("Files"), far)));
        assertTrue(find("{\"text\":\"Archive\"}").getString("hint").startsWith("It is further down"));
        isNotThere("{\"text\":\"Rename\"}");
        Holes.NODES.add(far.info);
        for (String text : new String[] {"Archive", "Rename"}) {
            JSONObject r = find("{\"text\":\"" + text + "\"}");
            assertEquals(r.toString(), 0, r.getInt("count"));
            assertTrue(r.toString(), r.optString("hint").contains("was looked through, so it may be there"));
            assertFalse(r.toString(), r.has("truncated"));
        }
    }

    private JSONObject waitFor(String condition, int timeoutMs) throws Exception {
        return a.service.waitFor(new JSONObject(condition).put("timeout_ms", timeoutMs).put("return_tree", false), SystemClock.uptimeMillis() + 20_000);
    }

    /** The ways to wait until Archive is gone: as a text, as a selector, in a container, and as what a row says in all. */
    private static final String[] GONE = {"{\"text\":\"Archive\",\"gone\":true}", "{\"text_gone\":\"Archive\"}",
            "{\"text_regex\":\"^Arch\",\"gone\":true}", "{\"class\":\"Button\",\"within\":\"Archive\",\"gone\":true}"};

    /** The ways to wait until it is there: as a text and as a selector. */
    private static final String[] COMES = {"{\"text\":\"Archive\"}", "{\"text\":\"Archive\",\"clickable\":true}", "{\"text_regex\":\"^Arch\"}"};

    /** What is in a part that did not come, or past the nodes one search looks at, is not gone: nobody has seen it go. */
    @Test
    public void whatWasNotReadIsNotGone() throws Exception {
        for (String why : new String[] {"did not come", "more than one search looks at"}) {
            a.clear();
            if (why.startsWith("did")) {
                Holes.NODES.add(list()[1].info);
            } else {
                Node root = screen();
                for (int i = 0; i <= PhoneAccessibilityService.MAX_VISIT; i++) root.add(view("View", 40, 80));
                a.app("Files", root.add(view("Button", 40, 80).text("Archive").click()));
            }
            for (String condition : GONE) {
                for (int timeout : new int[] {0, 300}) {
                    JSONObject r = waitFor(condition, timeout);
                    assertFalse(condition + r, r.getBoolean("matched") || r.optBoolean("gone"));
                    assertTrue(condition + r, r.optBoolean("truncated") && r.optString("hint").contains(why));
                    assertFalse(r.toString(), r.has("app_slow"));
                }
            }
            for (String condition : COMES) {
                for (int timeout : new int[] {0, 300}) {
                    JSONObject r = waitFor(condition, timeout);
                    assertFalse(r.toString(), r.getBoolean("matched"));
                    assertTrue("the same for what should come: " + condition + r, r.optBoolean("truncated") && r.optString("hint").contains(why));
                }
            }
        }
    }

    /** The screen changed while it was read: the next look gets all of it, also when the time for the wait is up. */
    @Test
    public void aWaitLooksAgainAtAScreenThatChanged() throws Exception {
        for (String condition : GONE) {
            for (boolean there : new boolean[] {true, false}) {
                Node[] n = list();
                if (!there) n[1].kids().get(0).text("Restore");
                Holes.NODES.add(n[1].info);
                Holes.restsAfter.set(2); // a walk asks once more by itself
                JSONObject r = waitFor(condition, 0);
                assertEquals(condition + r, !there, r.getBoolean("matched"));
                assertFalse(condition + r, r.has("truncated") || r.has("hint"));
                a.clear();
            }
        }
    }

    private void isGone(String condition) throws Exception {
        JSONObject r = waitFor(condition, 0);
        assertTrue(condition + r, r.getBoolean("matched") && r.optBoolean("gone", true));
        assertFalse(condition + r, r.has("truncated") || r.has("hint") || r.has("budget_exhausted"));
    }

    private void isNotSeenToGo(String condition, String why) throws Exception {
        for (int timeout : new int[] {0, 300}) {
            JSONObject r = waitFor(condition, timeout);
            assertFalse(condition + r, r.getBoolean("matched") || r.optBoolean("gone"));
            assertEquals(condition + r, why != null, r.optBoolean("truncated"));
            if (why != null) assertTrue(condition + r, r.optString("hint").contains(why));
            assertFalse(r.toString(), r.has("app_slow"));
        }
    }

    private static final String START = "start of a very long text", SLOW = "too slow";

    /** Android hands over 10,000 characters of a text, and what is to go can stand after them. */
    @Test
    public void whatCanBeInTheRestOfALongTextIsNotGone() throws Exception {
        String words = "word ".repeat(2000);
        a.app("Editor", screen(view("TextView", 0, 400).text(words).id("page"), view("Button", 400, 440).text("Save").id("save").click()));
        for (String condition : GONE) isNotSeenToGo(condition, START);
        isNotSeenToGo("{\"text\":\"Archive\",\"res_id\":\"page\",\"gone\":true}", START);
        isNotSeenToGo("{\"text\":\"Archive | Restore\",\"gone\":true}", START);
        // A row that has what is asked for can have the long text as its label.
        a.clear().app("Editor", screen(view("LinearLayout", 0, 400).id("row").click().add(view("TextView", 0, 400).text(words))));
        isNotSeenToGo("{\"text\":\"Archive\",\"res_id\":\"row\",\"gone\":true}", START);
        // It is there, and what was seen needs no reason.
        a.clear().app("Editor", screen(view("TextView", 0, 300).text(words), view("Button", 300, 400).text("Archive").click()));
        for (String condition : GONE) isNotSeenToGo(condition, null);
    }

    /** What is looked for can also be said by the container itself, and its text can be a long one. */
    @Test
    public void whatCanBeInTheRestOfTheContainersTextIsNotGone() throws Exception {
        for (int length : new int[] {10_000, 100_000}) {
            String words = "word ".repeat(length / 5);
            a.clear().app("Editor", screen(view("TextView", 0, 400).text(words).id("page"), view("Button", 400, 440).text("Save").id("save").click()));
            for (String within : new String[] {"{\"res_id\":\"page\"}", "\"#page\"", "\"word\"", "{\"class\":\"TextView\"}"}) {
                for (String words2 : new String[] {"\"text\":\"Archive\"", "\"text_regex\":\"^Arch\"", "\"text\":\"Archive\",\"class\":\"TextView\""}) {
                    String condition = "{" + words2 + ",\"within\":" + within + "}";
                    mayBeThere(condition, START);
                    isNotSeenToGo(condition.substring(0, condition.length() - 1) + ",\"gone\":true}", START);
                }
            }
            // The container is no button, has no such description, or says all it has to say.
            for (String condition : new String[] {"{\"text\":\"Archive\",\"class\":\"Button\",\"within\":\"#page\",\"gone\":true}",
                    "{\"text\":\"Archive\",\"desc\":\"Files\",\"within\":\"#page\",\"gone\":true}", "{\"class\":\"Button\",\"within\":\"#page\",\"gone\":true}",
                    "{\"text\":\"Archive\",\"within\":\"#page\",\"exact\":true,\"gone\":true}", "{\"text\":\"Archive\",\"within\":\"#save\",\"gone\":true}"}) isGone(condition);
            isNotThere("{\"text\":\"Archive\",\"within\":\"#save\"}");
            // It is in the part that came.
            a.clear().app("Editor", screen(view("TextView", 0, 400).text(("Archive " + words).substring(0, length)).id("page")));
            assertEquals(1, find("{\"text\":\"Archive\",\"within\":\"#page\"}").getInt("count"));
            isNotSeenToGo("{\"text\":\"Archive\",\"within\":\"#page\",\"gone\":true}", null);
            // What somebody writes does not count.
            a.clear().app("Editor", screen(view("EditText", 0, 400).text(words).edit().id("note")));
            isGone("{\"text\":\"Archive\",\"within\":\"#note\",\"gone\":true}");
        }
    }

    /** A wait on a page with a long text ends as before when that text cannot be what it waits for. */
    @Test
    public void aLongTextThatCannotBeItKeepsNoWaitOpen() throws Exception {
        String words = "word ".repeat(2000);
        a.app("Editor", screen(view("TextView", 0, 400).text("word ".repeat(1999)))); // all of it came
        for (String condition : GONE) isGone(condition);
        a.clear().app("Editor", screen(view("TextView", 0, 400).text(words).id("page"), view("Button", 400, 440).text("Save").id("save").click()));
        isGone("{\"res_id\":\"spinner\",\"gone\":true}");
        isGone("{\"desc\":\"Loading\",\"gone\":true}");
        isGone("{\"text\":\"Archive\",\"class\":\"Button\",\"gone\":true}");
        isGone("{\"text\":\"Archive\",\"res_id\":\"save\",\"gone\":true}");
        isGone("{\"text\":\"Archive\",\"clickable\":true,\"gone\":true}");
        isGone("{\"text_gone\":\"Archive\",\"exact\":true}");
        isGone("{\"text\":\"Archive\",\"exact\":true,\"gone\":true}");
        isGone("{\"class\":\"ImageView\",\"within\":\"Save\",\"gone\":true}");
        // What somebody writes does not count, unless the call asks for fields.
        a.clear().app("Editor", screen(view("EditText", 0, 400).text(words).edit().id("note")));
        isGone("{\"text_gone\":\"Archive\"}");
        isGone("{\"text\":\"Archive\",\"gone\":true}");
        isGone("{\"text_regex\":\"^Arch\",\"gone\":true}");
        isNotSeenToGo("{\"text\":\"Archive\",\"editable\":true,\"gone\":true}", START);
        isNotSeenToGo("{\"text\":\"Archive\",\"res_id\":\"note\",\"gone\":true}", START);
    }

    /** An expression is looked for in all of a long text before the wait says that it is gone. */
    @Test
    public void whatAnExpressionDidNotGetToIsNotGone() throws Exception {
        String words = "word ".repeat(600);
        a.app("Shop", screen(view("TextView", 0, 400).text(words + "Order 12345 is on its way.")));
        isNotSeenToGo("{\"text_regex\":\"Order \\\\d+\",\"gone\":true}", null);
        isNotSeenToGo("{\"class\":\"TextView\",\"text_regex\":\"Order \\\\d+\",\"gone\":true}", null);
        isGone("{\"text_regex\":\"Order [a-z]+\",\"gone\":true}");
        a.clear().app("Log", screen(view("TextView", 0, 400).text("a".repeat(90_000) + "9 done")));
        isNotSeenToGo("{\"text_regex\":\"a+9\",\"gone\":true}", SLOW);
        isNotSeenToGo("{\"class\":\"Button\",\"within\":{\"text_regex\":\"a+9\"},\"gone\":true}", SLOW);
        a.clear().app("Log", screen(view("TextView", 0, 400).text("a".repeat(900))));
        isGone("{\"text_regex\":\"a+9\",\"gone\":true}");
    }

    /** The long text goes while the wait is on: the next look finds nothing that could be it. */
    @Test
    public void aWaitEndsOnceTheLongTextHasGone() throws Exception {
        for (String condition : new String[] {"{\"text_gone\":\"Archive\"}", "{\"text_regex\":\"a+9\",\"gone\":true}"}) {
            a.clear().app("Log", screen(view("TextView", 0, 400).text(condition.contains("regex") ? "a".repeat(90_000) : "word ".repeat(2000))));
            Holes.change = () -> a.clear().app("Log", screen(view("TextView", 0, 400).text("Done")));
            Holes.changesAfter.set(4);
            JSONObject r = waitFor(condition, 5000);
            assertTrue(condition + r, r.getBoolean("matched"));
            assertFalse(condition + r, r.has("truncated") || r.has("hint"));
            assertTrue("the first look was enough: " + r, r.getLong("waited_ms") > 0);
        }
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

    /** Past the edge of the screen as well, but there it only leaves open what lies further down: all of the screen was read. */
    @Test
    public void aTextBelowTheScreenThatTakesTooLongIsNoUnreadPartOfTheScreen() throws Exception {
        Node far = view("TextView", 470, 470).text("a".repeat(90_000) + "9 done").invisible();
        Node list = view("ScrollView", 40, 470).scroll();
        a.app("Log", screen(list.add(view("TextView", 40, 80).text("Files"), far)));
        for (String regex : new String[] {"a+9", "a+8"}) {
            JSONObject r = find("{\"text_regex\":\"" + regex + "\"}");
            assertEquals(r.toString(), 0, r.getInt("count"));
            assertFalse(r.toString(), r.has("truncated"));
            assertTrue(r.toString(), r.optString("hint").contains("further down was looked through, so it may be there"));
        }
        // What is slow on the screen comes first.
        list.add(view("TextView", 80, 400).text("a".repeat(90_000)));
        mayBeThere("{\"text_regex\":\"a+9\"}", "too slow");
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
