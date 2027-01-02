package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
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
import org.robolectric.util.ReflectionHelpers;

/**
 * phone_scroll and phone_read_list where the largest container says that it goes on and does not: the tabs of Samsung Internet, a grid
 * under a header that collapses. And where the list gets another size between the look at it and the scroll.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {WaitsAtOnce.class, StuckScrollTest.Live.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class StuckScrollTest {
    private static final String APP = "com.example.browser";
    private static final AccessibilityAction DOWN = AccessibilityAction.ACTION_SCROLL_FORWARD, UP = AccessibilityAction.ACTION_SCROLL_BACKWARD;

    /** Android reads a node anew from the app; Robolectric hands out copies that stay as they were. */
    @Implements(AccessibilityNodeInfo.class)
    public static final class Live extends ShadowAccessibilityNodeInfo {
        static final List<AccessibilityNodeInfo> views = new ArrayList<>();
        @RealObject private AccessibilityNodeInfo copy;

        @Implementation
        protected boolean refresh() {
            for (AccessibilityNodeInfo now : views) {
                if (now == copy || !now.equals(copy)) continue;
                List<AccessibilityNodeInfo> rows = ReflectionHelpers.getField(shadowOf(now), "children");
                ReflectionHelpers.setField(this, "children", new ArrayList<>(rows));
                Rect at = new Rect();
                now.getBoundsInScreen(at);
                copy.setBoundsInScreen(at);
                for (AccessibilityAction a : new AccessibilityAction[] {DOWN, UP}) offer(copy, now.getActionList().contains(a), a);
            }
            return true;
        }
    }

    @Before
    public void freshInstall() {
        TestApp.reset();
        A11y.reset();
        Live.views.clear();
        WaitsAtOnce.onTick = null;
        WaitsAtOnce.after(0, null);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
    }

    private static Node view(String cls, int l, int t, int r, int b) {
        return Node.of(APP, cls.contains(".") ? cls : "android.widget." + cls, l, t, r, b);
    }

    private static long deadline() {
        return android.os.SystemClock.uptimeMillis() + 45_000;
    }

    private static JSONObject json(String s) throws Exception {
        return new JSONObject(s);
    }

    private static void offer(AccessibilityNodeInfo n, boolean yes, AccessibilityAction action) {
        n.removeAction(action);
        if (yes) n.addAction(action);
    }

    private static void show(Node parent, List<Node> rows) {
        List<AccessibilityNodeInfo> old = ReflectionHelpers.getField(shadowOf(parent.info), "children");
        if (old != null) old.clear();
        parent.add(rows.toArray(new Node[0]));
        if (parent.info.getWindow() != null) for (Node row : rows) row.into(parent.info.getWindow());
    }

    /** A list of rows of 50, which goes by what it shows but for one row, and lays out what fits. */
    private static class Rows {
        static final int HIGH = 50;
        final Node list;
        final String word;
        final int count;
        int first, scrolls;

        Rows(String cls, String word, int count, int l, int t, int r, int b) {
            this.word = word;
            this.count = count;
            list = view(cls, l, t, r, b).scroll().id(APP + ":id/" + word.toLowerCase());
            Live.views.add(list.info);
            shadowOf(list.info).setOnPerformActionListener((action, args) -> {
                boolean down = action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
                if (!list.info.getActionList().contains(down ? DOWN : UP)) return false;
                scrolls++;
                standAt(first + (down ? fits() - 1 : 1 - fits()));
                return true;
            });
            standAt(0);
        }

        int fits() {
            Rect at = new Rect();
            list.info.getBoundsInScreen(at);
            return at.height() / HIGH;
        }

        void standAt(int row) {
            first = Math.max(0, Math.min(count - fits(), row));
            Rect at = new Rect();
            list.info.getBoundsInScreen(at);
            List<Node> on = new ArrayList<>();
            for (int i = 0; i < fits(); i++) {
                int y = at.top + i * HIGH;
                on.add(view("LinearLayout", at.left, y, at.right, y + HIGH).id(APP + ":id/row").click().add(
                        view("TextView", at.left, y, at.right, y + HIGH).text(word + " " + (first + i))));
            }
            show(list, on);
            offer(list.info, first > 0, UP);
            offer(list.info, first + fits() < count, DOWN);
        }

        void place(int top, int bottom) {
            Rect at = new Rect();
            list.info.getBoundsInScreen(at);
            list.info.setBoundsInScreen(new Rect(at.left, top, at.right, bottom));
            standAt(first);
        }

        List<String> all() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < count; i++) out.add(word + " " + i);
            return out;
        }
    }

    /**
     * The tabs of Samsung Internet on the unfolded phone: the outer view is a ScrollView by what it says, collapses its header with the
     * first two scrolls, and offers to go on for ever, as the header leaves a few pixels. It takes each scroll and nothing moves.
     */
    private static final class Tabs {
        final A11y a = new A11y();
        final Node outer = view("ScrollView", 0, 0, 320, 470).scroll().id(APP + ":id/tab_manager_coordinator_layout");
        final Node title = view("TextView", 0, 0, 320, 165).text("Tabs");
        final Rows tabs;
        /** Another list, beside the grid in the same window and not in what holds that. */
        final Rows beside = new Rows("ListView", "Group", 40, 320, 0, 400, 470);
        /** What is left of the header in the end. */
        final int left;
        int folded, sent, high = 165;
        /** It says that it does not go, and still offers it. */
        boolean refuses;

        Tabs(int count, int left) {
            this.left = left;
            tabs = new Rows("GridView", "Tab", count, 0, 165, 320, 470);
            outer.add(title, tabs.list);
            Live.views.add(outer.info);
            offer(outer.info, true, DOWN);
            shadowOf(outer.info).setOnPerformActionListener((action, args) -> {
                sent++;
                if (refuses) return false;
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && folded == 2) return true;
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) fold(folded + 1);
                else if (folded == 0 || tabs.first > 0) return false;
                else fold(folded - 1);
                return true;
            });
            a.app("Tabs", view("FrameLayout", 0, 0, 400, 470).add(outer, beside.list));
        }

        void fold(int steps) {
            folded = steps;
            int top = new int[] {high, high / 2, left}[steps];
            title.info.setBoundsInScreen(new Rect(0, 0, 320, top));
            title.info.setVisibleToUser(steps < 2);
            tabs.place(top, 470);
            offer(outer.info, steps > 0, UP);
        }

        JSONObject scroll(String args) throws Exception {
            return a.service.scroll(json(args), deadline());
        }

        int shown() {
            return tabs.first + tabs.fits() - 1;
        }
    }

    /** Little enough of the header is left to tell at once, and so much that only a scroll in vain tells it. */
    private static final int[] LEFT = {2, 20};

    /** Seen on the Fold6: after two scrolls the header was gone and every other one answered moved:false. */
    @Test
    public void theListInAContainerThatStandsStillGoesOn() throws Exception {
        for (int left : LEFT) {
            for (String more : new String[] {"", ",\"max_scrolls\":1", ",\"settle\":\"fast\""}) {
                Tabs t = new Tabs(40, left);
                for (int i = 1; i <= 2; i++) {
                    JSONObject r = t.scroll("{\"direction\":\"down\"" + more + "}");
                    assertEquals(more + r, 1, r.getInt("scrolls"));
                    assertEquals(more + r, i, t.folded);
                    assertEquals("the header goes first: " + more + r, 0, t.tabs.scrolls);
                }
                for (int i = 1; i <= 3; i++) {
                    int before = t.tabs.first;
                    JSONObject r = t.scroll("{\"direction\":\"down\"" + more + "}");
                    assertEquals("once, and no more: " + more + r, i, t.tabs.scrolls);
                    assertEquals(more + r, before + t.tabs.fits() - 1, t.tabs.first);
                    assertFalse(more + r, r.has("moved") || r.has("reached_end"));
                    assertEquals(more + r, "sent", r.getString("outcome"));
                    assertEquals("nothing goes out in vain where it can be told: " + more + r, left < 5 ? 1 : 2, r.getInt("scrolls"));
                }
                assertEquals("never the one beside it", 0, t.beside.scrolls);
            }
        }
    }

    /** What scroll() of a script sends, and settle none: nobody looks whether anything moved, so the right list has to be the first. */
    @Test
    public void theListGoesOnWhereNobodyLooksAfterTheScroll() throws Exception {
        for (String more : new String[] {",\"return_tree\":false", ",\"settle\":\"none\"", ",\"settle\":\"none\",\"return_tree\":false"}) {
            Tabs t = new Tabs(40, 2);
            for (int i = 1; i <= 4; i++) {
                long at = android.os.SystemClock.uptimeMillis();
                JSONObject r = t.scroll("{\"direction\":\"down\"" + more + "}");
                assertEquals(more + r, 1, r.getInt("scrolls"));
                assertEquals(more + r, Math.min(2, i), t.folded);
                assertEquals(more + r, Math.max(0, i - 2), t.tabs.scrolls);
                if (more.contains("return_tree")) assertEquals("not waited for", at, android.os.SystemClock.uptimeMillis());
            }
        }
        // A container that says at once that it does not go: that needs no wait either.
        Tabs t = new Tabs(40, 20);
        t.fold(2);
        t.refuses = true;
        long at = android.os.SystemClock.uptimeMillis();
        JSONObject r = t.scroll("{\"return_tree\":false}");
        assertEquals(r.toString(), 1, t.tabs.scrolls);
        assertFalse(r.toString(), r.has("moved"));
        assertEquals(at, android.os.SystemClock.uptimeMillis());
    }

    /** So many steps, and a text to look for: both go on in the list, through to its end, and do not come back to what stands still. */
    @Test
    public void stepsAndASearchGoOnInTheList() throws Exception {
        for (int left : LEFT) {
            Tabs t = new Tabs(40, left);
            JSONObject r = t.scroll("{\"max_scrolls\":5}");
            assertEquals(r.toString(), left < 5 ? 3 : 2, t.tabs.scrolls);
            assertFalse(r.toString(), r.has("moved") || r.has("reached_end"));

            // The last of its steps stood still: that is no answer.
            for (String more : new String[] {"", ",\"return_tree\":false"}) {
                if (!more.isEmpty() && left > 5) continue; // nobody looks there, and to look would take time
                t = new Tabs(40, left);
                r = t.scroll("{\"max_scrolls\":3" + more + "}");
                assertEquals(more + r, 1, t.tabs.scrolls);
                assertFalse(more + r, r.has("moved"));
            }

            t = new Tabs(40, left);
            r = t.scroll("{\"until_text\":\"Tab 30\",\"exact\":true}");
            assertTrue(r.toString(), r.getBoolean("found"));
            assertTrue(r.toString(), t.shown() >= 30 && t.tabs.first <= 30);

            for (String args : new String[] {"{\"until_text\":\"nowhere\",\"max_scrolls\":20}", "{\"max_scrolls\":20}", "{\"max_scrolls\":20,\"return_tree\":false}"}) {
                t = new Tabs(40, left);
                r = t.scroll(args);
                assertEquals(args + r, 39, t.shown());
                assertTrue(args + r, r.optBoolean("reached_end"));
                assertFalse(args + r, r.has("moved") || r.has("max_scrolls_reached"));
                assertEquals(args + r, 0, t.beside.scrolls);
                // And once more, from there.
                r = t.scroll("{}");
                assertTrue(args + r, r.optBoolean("reached_end"));
                assertFalse(args + r, r.has("moved"));
                assertEquals(args + r, 39, t.shown());
            }
        }
    }

    /** Up was no trouble, and stays as it was: the list first, then what holds it opens the header. */
    @Test
    public void upGoesAsBefore() throws Exception {
        for (int left : LEFT) {
            Tabs t = new Tabs(40, left);
            t.fold(2);
            t.tabs.standAt(12);
            offer(t.outer.info, false, UP);
            JSONObject r = t.scroll("{\"direction\":\"up\"}");
            assertEquals(r.toString(), 1, t.tabs.scrolls);
            assertEquals(r.toString(), 1, r.getInt("scrolls"));
            t.tabs.standAt(0);
            offer(t.outer.info, true, UP);
            r = t.scroll("{\"direction\":\"up\",\"max_scrolls\":5}");
            assertEquals(r.toString(), 0, t.folded);
            assertTrue(r.toString(), r.getBoolean("reached_end"));
        }
    }

    /** Whoever names what stands still means it. */
    @Test
    public void aNamedContainerIsNotLeft() throws Exception {
        for (int left : LEFT) {
            Tabs t = new Tabs(40, left);
            t.fold(2);
            String tree = t.a.service.getTree(json("{}")).getJSONObject("screen").getString("tree");
            JSONObject r = t.scroll("{\"node_id\":" + tree.replaceAll("(?s).*\\[(\\d+)\\] ScrollView.*", "$1") + "}");
            assertFalse(r.toString(), r.getBoolean("moved"));
            assertEquals(r.toString(), 0, t.tabs.scrolls);
        }
    }

    /** One scroll that is lost is tried again where it was, not in a small box that one of its rows has. */
    @Test
    public void aBoxInARowIsNotTheListToGoOnWith() throws Exception {
        for (String args : new String[] {"{}", "{\"max_scrolls\":3}", "{\"until_text\":\"nowhere\"}"}) {
            Tabs t = new Tabs(40, 20);
            t.fold(2);
            t.tabs.list.info.setBoundsInScreen(new Rect(0, 20, 320, 170));
            t.tabs.standAt(0);
            JSONObject r = t.scroll(args);
            assertFalse(args + r, r.getBoolean("moved"));
            assertEquals(args + r, 2, t.sent);
            assertEquals(args + r, 0, t.tabs.scrolls);
        }
    }

    /** A header higher than the list under it: reading begins with what holds both, and stopped where that stood still. */
    @Test
    public void readingGoesOnInTheListAsWell() throws Exception {
        for (int left : LEFT) {
            for (int high : new int[] {165, 320}) {
                Tabs t = new Tabs(40, left);
                t.high = high;
                t.fold(0);
                JSONObject r = t.a.service.readList(json("{\"max_scrolls\":30}"), deadline());
                List<String> texts = new ArrayList<>();
                JSONArray items = r.getJSONArray("items");
                for (int i = 0; i < items.length(); i++) texts.add(items.getJSONObject(i).getString("text"));
                texts.remove("Tabs");
                assertEquals(high + " " + r, t.tabs.all(), texts);
                assertTrue(high + " " + r, r.getBoolean("reached_end"));
                assertFalse(high + " " + r, r.getBoolean("truncated"));
                assertEquals(high + " " + r, 0, t.beside.scrolls);
            }
        }
    }
}
