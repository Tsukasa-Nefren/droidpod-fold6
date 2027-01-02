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
@Config(shadows = {StuckScrollTest.Glide.class, StuckScrollTest.Live.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class StuckScrollTest {
    private static final String APP = "com.example.browser";
    private static final AccessibilityAction DOWN = AccessibilityAction.ACTION_SCROLL_FORWARD, UP = AccessibilityAction.ACTION_SCROLL_BACKWARD;

    /** The cursor goes to what is scrolled first, which takes as long as a keyboard does to close. */
    @Implements(PhoneAccessibilityService.class)
    public static final class Glide extends WaitsAtOnce {
        /** What the phone does meanwhile. */
        static Runnable meanwhile;

        @Implementation
        protected void aimCursorAt(AccessibilityNodeInfo node, boolean keepIfInside, boolean waitForArrival) {
            if (meanwhile != null) meanwhile.run();
        }

        @Implementation
        protected void aimCursor(int x, int y, boolean waitForArrival) {
            if (meanwhile != null) meanwhile.run();
        }
    }

    /** Android reads a node anew from the app; Robolectric hands out copies that stay as they were. */
    @Implements(AccessibilityNodeInfo.class)
    public static final class Live extends ShadowAccessibilityNodeInfo {
        static final List<AccessibilityNodeInfo> views = new ArrayList<>();
        /** So many milliseconds the app takes to tell of one node. */
        static int takesMs;
        @RealObject private AccessibilityNodeInfo copy;

        @Implementation
        @Override
        protected AccessibilityNodeInfo getChild(int index) {
            if (takesMs > 0) ShadowSystemClock.advanceBy(Duration.ofMillis(takesMs));
            return super.getChild(index);
        }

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
                return true;
            }
            // A row that has left the screen is gone: the list shows others in its views.
            for (AccessibilityNodeInfo list : views) if (has(list, copy)) return true;
            return !rowsGo;
        }

        static boolean rowsGo;

        private static boolean has(AccessibilityNodeInfo in, AccessibilityNodeInfo n) {
            if (in.equals(n)) return true;
            for (int i = 0; i < in.getChildCount(); i++) if (has(in.getChild(i), n)) return true;
            return false;
        }
    }

    @Before
    public void freshInstall() {
        TestApp.reset();
        A11y.reset();
        Live.views.clear();
        Live.rowsGo = false;
        Live.takesMs = 0;
        Glide.meanwhile = null;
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
        /** When it was scrolled last. */
        long at;
        /** Whether it tells which row is which, as a RecyclerView does and a list of Compose may not. */
        boolean numbered;

        Rows(String cls, String word, int count, int l, int t, int r, int b) {
            this.word = word;
            this.count = count;
            list = view(cls, l, t, r, b).scroll().id(APP + ":id/" + word.toLowerCase());
            Live.views.add(list.info);
            shadowOf(list.info).setOnPerformActionListener((action, args) -> {
                boolean down = action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
                if (!list.info.getActionList().contains(down ? DOWN : UP)) return false;
                scrolls++;
                at = android.os.SystemClock.uptimeMillis();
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
                Node line = view("LinearLayout", at.left, y, at.right, y + HIGH).id(APP + ":id/row").click().add(
                        view("TextView", at.left, y, at.right, y + HIGH).text(word + " " + (first + i)));
                if (numbered) line.info.setCollectionItemInfo(AccessibilityNodeInfo.CollectionItemInfo.obtain(first + i, 1, 0, 1, false));
                on.add(line);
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

    /** The settings of an app under a keyboard, [60,210] of the screen, and [60,460] once that is closed. */
    private static final class Settings {
        final A11y a = new A11y();
        final Rows rows = new Rows("androidx.recyclerview.widget.RecyclerView", "Setting", 100, 0, 60, 320, 210);
        int glides;

        Settings() {
            a.app("Settings", view("FrameLayout", 0, 0, 320, 470).add(rows.list));
        }

        /** With each glide of the cursor the list grows by so much, until the keyboard has gone. */
        Settings growsBy(int step) {
            Glide.meanwhile = () -> {
                glides++;
                Rect at = new Rect();
                rows.list.info.getBoundsInScreen(at);
                if (at.bottom < 460) rows.place(60, Math.min(460, at.bottom + step));
            };
            return this;
        }

        JSONObject until(String text, String more) throws Exception {
            return a.service.scroll(json("{\"until_text\":\"" + text + "\",\"exact\":true" + more + "}"), deadline());
        }
    }

    /** Seen on the Fold6: the row stood where the keyboard had been, and the first scroll took it off the other edge. */
    @Test
    public void aRowThatComesIntoViewBeforeTheScrollIsSeen() throws Exception {
        for (String more : new String[] {"", ",\"return_tree\":false", ",\"settle\":\"fast\"", ",\"settle\":\"none\"", ",\"direction\":\"up\"", "node"}) {
            for (int step : new int[] {250, 50, 20}) {
                Settings s = new Settings();
                boolean up = more.contains("up");
                if (up) s.rows.standAt(50);
                String args = more;
                if (more.equals("node")) {
                    String tree = s.a.service.getTree(json("{}")).getJSONObject("screen").getString("tree");
                    args = ",\"node_id\":" + tree.replaceAll("(?s).*\\[(\\d+)\\] RecyclerView.*", "$1");
                }
                s.growsBy(step);
                int first = s.rows.first;
                JSONObject r = s.until("Setting " + (first + 4), args);
                assertTrue(more + step + r, r.getBoolean("found"));
                assertEquals("it is there already: " + more + step + r, step < 250 ? r.getInt("scrolls") : 0, r.getInt("scrolls"));
                assertFalse(more + step + r, r.has("max_scrolls_reached") || r.has("rows_skipped"));
                if (step == 250) {
                    assertEquals(more + r, "not_sent", r.getString("outcome"));
                    assertEquals(more + r, first, s.rows.first);
                }
            }
        }
    }

    /** What is further down is reached by as many scrolls as before, each going by what was looked at. */
    @Test
    public void aTextFurtherDownTakesNoMoreScrolls() throws Exception {
        Settings s = new Settings().growsBy(250);
        JSONObject r = s.until("Setting 20", "");
        assertTrue(r.toString(), r.getBoolean("found"));
        assertEquals(r.toString(), 2, r.getInt("scrolls")); // 0 to 7, 7 to 14, 14 to 21
        assertEquals("once more at the beginning", 3, s.glides);

        // Where nothing changes there is no second look, and no wait.
        s = new Settings();
        s.rows.place(60, 460);
        s.growsBy(0);
        r = s.until("Setting 20", "");
        assertEquals(r.toString(), 2, r.getInt("scrolls"));
        assertEquals(2, s.glides);

        // A list that gets smaller shows nothing new.
        Settings t = new Settings();
        t.rows.place(60, 460);
        int[] glides = {0};
        Glide.meanwhile = () -> {
            if (glides[0]++ == 0) t.rows.place(60, 210);
        };
        r = t.until("Setting 8", "");
        assertTrue(r.toString(), r.getBoolean("found"));
        assertEquals(r.toString(), r.getInt("scrolls"), glides[0]);
    }

    /** Something that never stops growing does not hold the call up. */
    @Test
    public void aListThatGrowsForEverIsScrolledAllTheSame() throws Exception {
        Settings s = new Settings();
        int[] high = {150};
        Glide.meanwhile = () -> s.rows.place(60, 60 + ++high[0]);
        JSONObject r = s.until("nowhere", ",\"max_scrolls\":3");
        assertEquals(r.toString(), 3, r.getInt("scrolls"));
        assertTrue(r.toString(), r.getBoolean("max_scrolls_reached"));
        assertTrue("looks: " + (high[0] - 150), high[0] - 150 <= 3 * 7);
    }

    /** Nor beyond its time. In an app that is slow to answer each look at what has grown takes seconds, and the scroll comes after all of them. */
    @Test
    public void aSlowAppWhoseListGrowsIsNotScrolledAfterTheTime() throws Exception {
        for (int takes : new int[] {30, 100, 150, 200}) {
            Settings s = new Settings().growsBy(1);
            Live.takesMs = takes;
            long end = android.os.SystemClock.uptimeMillis() + 15_000;
            JSONObject r = s.a.service.scroll(json("{\"until_text\":\"nowhere\",\"return_tree\":false}"), end);
            Live.takesMs = 0;
            long over = s.rows.at - end;
            assertTrue(takes + " " + r, r.getBoolean("budget_exhausted") && !r.getBoolean("found"));
            assertEquals(takes + " " + r, s.rows.scrolls, r.getInt("scrolls"));
            assertEquals(takes + " " + r, s.rows.scrolls > 0 ? "sent" : "not_sent", r.getString("outcome"));
            assertTrue(takes + " ms for each answer: scrolled " + over + " ms after the time: " + r, over <= 0);
        }
    }

    /** What is moved by a swipe only is looked at once more, too. */
    @Test
    public void aRowIsSeenBeforeASwipeAsWell() throws Exception {
        Settings s = new Settings();
        s.rows.place(60, 310);
        offer(s.rows.list.info, false, DOWN);
        Glide.meanwhile = () -> {
            s.rows.place(60, 460);
            offer(s.rows.list.info, false, DOWN);
        };
        JSONObject r = s.until("Setting 6", "");
        assertTrue(r.toString(), r.getBoolean("found"));
        assertEquals(r.toString(), 0, r.getInt("scrolls"));
    }

    /** Reading a list notices by itself what a scroll has passed, with and without numbers. */
    @Test
    public void readingMissesNothingWhenTheListGrows() throws Exception {
        Live.rowsGo = true;
        for (boolean numbered : new boolean[] {true, false}) {
            for (int step : new int[] {250, 50}) {
                // One that grows with every scroll, and does not number its rows: nothing is missing, but it says that it may be.
                if (!numbered && step == 50) continue;
                Live.views.clear();
                Settings s = new Settings();
                s.rows.numbered = numbered;
                s.rows.standAt(0);
                s.growsBy(step);
                JSONObject r = s.a.service.readList(json("{\"max_items\":30}"), deadline());
                JSONArray items = r.getJSONArray("items");
                List<String> texts = new ArrayList<>();
                for (int i = 0; i < items.length(); i++) texts.add(items.getJSONObject(i).getString("text"));
                assertEquals(numbered + " " + step + r, s.rows.all().subList(0, 30), texts);
                assertFalse(numbered + " " + step + r, r.has("rows_skipped"));
            }
        }
    }
}
