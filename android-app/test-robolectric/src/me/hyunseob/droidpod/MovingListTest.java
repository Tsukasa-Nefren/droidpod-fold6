package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityNodeInfo.CollectionInfo;
import android.view.accessibility.AccessibilityNodeInfo.CollectionItemInfo;
import android.view.accessibility.AccessibilityRecord;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONArray;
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
import org.robolectric.util.ReflectionHelpers;

/**
 * Whole lists, read from one end to the other while they glide, get lower or higher, and say the same in many rows. Each is
 * made from a number, the same one each time. An answer that says it has the end, and not that rows are missing, holds
 * every row once.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {MovingListTest.Live.class, WaitsAtOnce.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class MovingListTest {
    private static final String APP = "com.example.moving", ID = "test.id";
    private static final int WIDTH = 400, TOP = 60, GLIDE = 30;

    /** A RecyclerView numbers its rows and uses their views again, a list of Compose does neither, a ListView can go to a row. */
    private enum Kind { RECYCLER, COMPOSE, LIST_VIEW }

    /** What happens later, and when. */
    private static final PriorityQueue<Object[]> later = new PriorityQueue<>((a, b) -> Long.compare((Long) a[0], (Long) b[0]));
    private static boolean busy;

    /** A sleep moves the clock at once, so whoever looks at a node hears first what is due. */
    private static void hear() {
        if (busy) return;
        busy = true;
        try {
            while (!later.isEmpty() && (Long) later.peek()[0] <= SystemClock.uptimeMillis()) ((Runnable) later.poll()[1]).run();
        } finally {
            busy = false;
        }
    }

    private static void in(long ms, Runnable what) {
        later.add(new Object[] {SystemClock.uptimeMillis() + ms, what});
    }

    @Before
    public void freshInstall() {
        TestApp.reset();
        forget();
    }

    private static void forget() {
        A11y.reset();
        Live.all.clear();
        later.clear();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
        WaitsAtOnce.onTick = MovingListTest::hear;
    }

    @After
    public void stopClock() {
        WaitsAtOnce.onTick = null;
    }

    /** A copy of a node is the same node, and is read anew; one that the list has no use for is gone. */
    @Implements(AccessibilityNodeInfo.class)
    public static final class Live extends ShadowAccessibilityNodeInfo {
        static final Map<Integer, Node> all = new HashMap<>();
        @RealObject private AccessibilityNodeInfo copy;

        @Implementation
        @Override
        protected AccessibilityNodeInfo getChild(int index) {
            hear();
            List<AccessibilityNodeInfo> kids = ReflectionHelpers.getField(this, "children");
            return kids == null || index >= kids.size() ? null : super.getChild(index);
        }

        @Implementation
        protected boolean refresh() {
            hear();
            Node n = all.get(copy.getExtras().getInt(ID));
            if (n == null) return copy.getExtras().getInt(ID) == 0;
            if (n.info == copy) return true;
            Rect b = new Rect();
            n.info.getBoundsInScreen(b);
            copy.setBoundsInScreen(b);
            n.info.getBoundsInParent(b);
            copy.setBoundsInParent(b);
            copy.setVisibleToUser(n.info.isVisibleToUser());
            copy.setText(n.info.getText());
            copy.setCollectionItemInfo(n.info.getCollectionItemInfo());
            List<AccessibilityNodeInfo> kids = ReflectionHelpers.getField(shadowOf(n.info), "children");
            ReflectionHelpers.setField(this, "children", kids == null ? null : new ArrayList<>(kids));
            for (AccessibilityAction a : new ArrayList<>(copy.getActionList())) copy.removeAction(a);
            for (AccessibilityAction a : n.info.getActionList()) copy.addAction(a);
            return true;
        }

        @Implementation
        @Override
        public boolean equals(Object o) {
            int id = copy.getExtras().getInt(ID);
            return o == copy || id > 0 && o instanceof AccessibilityNodeInfo && ((AccessibilityNodeInfo) o).getExtras().getInt(ID) == id;
        }

        @Implementation
        @Override
        public int hashCode() {
            return copy.getExtras().getInt(ID);
        }
    }

    private static final class MovingList {
        final A11y a = new A11y();
        final Random any;
        final Kind kind;
        final boolean glides;
        /** What each row says, in one line or two, and how high it is. */
        final List<String[]> rows = new ArrayList<>();
        final List<Integer> heights = new ArrayList<>();
        /** The view that each row has, and those that are free. */
        final Map<Integer, Integer> views = new TreeMap<>();
        final ArrayDeque<Integer> free = new ArrayDeque<>();
        final List<String> did = new ArrayList<>();
        AccessibilityWindowInfo window;
        int bottom, offset, made = 100;
        /** So many rows beyond each edge have a view as well. */
        final int beyond;

        MovingList(int seed, Kind kind, boolean alike, boolean glides) {
            any = new Random(seed);
            this.kind = kind;
            this.glides = glides;
            bottom = 400 + any.nextInt(460);
            beyond = kind == Kind.COMPOSE ? 0 : any.nextInt(2);
            for (int i = 0, n = 18 + any.nextInt(50); i < n; i++) {
                int t = any.nextInt(10);
                String says = alike && t < 5 ? t < 3 ? "OK" : "Photo" : "Row " + i;
                rows.add(any.nextInt(3) > 0 ? new String[] {says} : new String[] {says, alike && any.nextBoolean() ? "12:30" : "sub " + i});
                heights.add(new int[] {40, 50, 70, 120}[any.nextInt(4)]);
            }
            show();
        }

        /** Its lower edge goes up and down, as with a keyboard. */
        MovingList thatChangesItsHeight() {
            for (int i = 0; i < 4; i++) {
                in(any.nextInt(9000), () -> {
                    bottom = 300 + any.nextInt(560);
                    did.add("bottom " + bottom);
                    show();
                    tell();
                });
            }
            return this;
        }

        int end() {
            return Math.max(0, place(rows.size()) - (bottom - TOP));
        }

        private int place(int row) {
            int y = 0;
            for (int i = 0; i < row; i++) y += heights.get(i);
            return y;
        }

        private Node node(String cls, int id) {
            Node n = Node.of(APP, cls.contains(".") ? cls : "android.widget." + cls, 0, TOP, WIDTH, bottom);
            n.info.getExtras().putInt(ID, id);
            Live.all.put(id, n);
            return n;
        }

        /** Android cuts the bounds off at the edge, but not those in the parent. */
        private void put(Node n, int top, int bottom, int left) {
            Rect b = new Rect(left, Math.max(top, TOP), WIDTH - left, Math.min(bottom, this.bottom));
            n.info.setBoundsInScreen(b);
            n.info.setBoundsInParent(new Rect(0, 0, b.width(), bottom - top));
            n.info.setVisibleToUser(b.height() > 0);
        }

        private void show() {
            offset = Math.max(0, Math.min(end(), offset));
            Node list = node(kind == Kind.RECYCLER ? "androidx.recyclerview.widget.RecyclerView"
                    : kind == Kind.LIST_VIEW ? "ListView" : "android.view.View", 1).scroll();
            boolean numbers = kind != Kind.COMPOSE;
            list.info.setCollectionInfo(CollectionInfo.obtain(numbers ? rows.size() : -1, 1, false));
            if (offset < end()) list.info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD);
            if (offset > 0) list.info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD);
            if (kind == Kind.LIST_VIEW) list.info.addAction(AccessibilityAction.ACTION_SCROLL_TO_POSITION);
            int first = 0, last = rows.size() - 1;
            while (place(first + 1) <= offset) first++;
            while (place(last) >= offset + bottom - TOP) last--;
            first = Math.max(0, first - beyond);
            last = Math.min(rows.size() - 1, last + beyond);
            for (Iterator<Map.Entry<Integer, Integer>> it = views.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Integer, Integer> e = it.next();
                if (e.getKey() >= first && e.getKey() <= last) continue;
                if (kind != Kind.COMPOSE) free.add(e.getValue());
                for (int i = 0; i < 3; i++) Live.all.remove(e.getValue() + i);
                it.remove();
            }
            for (int i = first; i <= last; i++) {
                if (!views.containsKey(i)) views.put(i, !free.isEmpty() && (free.size() > 2 || any.nextBoolean()) ? free.poll() : (made += 10));
                int top = TOP + place(i) - offset, height = heights.get(i), view = views.get(i);
                Node row = node("LinearLayout", view).click();
                put(row, top, top + height, 0);
                String[] says = rows.get(i);
                for (int k = 0; k < says.length; k++) {
                    Node text = node("TextView", view + 1 + k).text(says[k]);
                    put(text, top + height * k / 2 + 2 - k, top + height * (k + 1) / 2 - 1 - k, 10);
                    row.add(text);
                }
                if (numbers) row.info.setCollectionItemInfo(CollectionItemInfo.obtain(i, 1, 0, 1, false));
                list.add(row);
            }
            shadowOf(list.info).setOnPerformActionListener(this::act);
            Node root = node("FrameLayout", 2).add(list);
            if (window == null) {
                window = a.app("Moving", root);
            } else {
                shadowOf(window).setRoot(root.info);
                root.into(window);
                shadowOf(a.service).setRootInActiveWindow(root.info);
            }
        }

        private boolean act(int action, Bundle args) {
            int view = bottom - TOP, by;
            if (action == android.R.id.accessibilityActionScrollToPosition) {
                int row = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_ROW_INT), top = place(row), end = place(row + 1);
                by = top < offset ? top - offset : Math.max(0, end - offset - view);
            } else if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && offset < end()) {
                by = view;
            } else if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD && offset > 0) {
                by = -view;
            } else {
                return false;
            }
            did.add(by + " at " + offset);
            int steps = glides ? 8 + any.nextInt(12) : Math.abs(by) / GLIDE + 1;
            for (int i = 1; i <= steps; i++) {
                int part = by * i / steps - by * (i - 1) / steps;
                Runnable step = () -> {
                    offset += part;
                    show();
                    if (glides) tell();
                };
                if (glides) in(16L * i, step);
                else step.run();
            }
            if (!glides) tell();
            return true;
        }

        private void tell() {
            AccessibilityEvent e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED);
            e.setPackageName(APP);
            ReflectionHelpers.setField(AccessibilityRecord.class, e, "mSourceWindowId", window.getId());
            a.service.onAccessibilityEvent(e);
        }

        /** Reads all of it and adds to bad what the answer does not say of itself. */
        void read(boolean up, String which, List<String> bad) throws Exception {
            if (up) {
                offset = end();
                show();
            }
            JSONObject r = a.service.readList(new JSONObject("{\"max_scrolls\":30,\"max_items\":500,\"direction\":\"" + (up ? "up" : "down") + "\"}"),
                    SystemClock.uptimeMillis() + 45_000);
            List<String> read = new ArrayList<>(), want = new ArrayList<>();
            JSONArray items = r.getJSONArray("items");
            for (int i = 0; i < items.length(); i++) read.add(items.getJSONObject(i).getString("text"));
            for (String[] row : rows) want.add(String.join(" | ", row));
            if (r.getBoolean("reached_end") && !r.has("rows_skipped") && !read.equals(want)) bad.add("\n" + which + ": " + read + " of " + want + " " + did);
            if (!r.getBoolean("reached_end")) open++;
        }

        /** How many answers did not claim the end. */
        static int open;
    }

    private static void readAll(Kind kind, boolean alike, boolean glides, boolean changes, boolean up, int... seeds) throws Exception {
        List<String> bad = new ArrayList<>();
        MovingList.open = 0;
        for (int seed : seeds) {
            forget();
            MovingList list = new MovingList(seed, kind, alike, glides);
            if (changes) list.thatChangesItsHeight();
            list.read(up, "list " + seed, bad);
        }
        assertTrue(bad.toString(), bad.isEmpty());
        assertEquals("read to the end", 0, MovingList.open);
    }

    /** A list of Compose goes on by exactly what it shows, and two of its screens may share no row: "OK" at both edges is two rows. */
    @Test
    public void rowsAtBothEdgesThatSayTheSameAreTwo() throws Exception {
        readAll(Kind.COMPOSE, true, false, false, false, 27, 60, 83, 95);
        readAll(Kind.COMPOSE, true, false, false, true, 78);
    }

    /** Where that list gets lower or higher meanwhile, rows come again that were told. */
    @Test
    public void rowsOfAListThatChangesItsHeightAreToldOnce() throws Exception {
        readAll(Kind.COMPOSE, false, true, true, false, 3, 8, 12, 42, 61, 93);
        readAll(Kind.COMPOSE, true, true, true, false, 3, 15, 41, 97);
    }

    /** Going up, a ListView ends with the row above the one that was first, of which there may have been an empty strip only. */
    @Test
    public void aRowWithOnlyAStripInViewIsReadGoingUp() throws Exception {
        readAll(Kind.LIST_VIEW, false, false, false, true, 5, 35, 72, 91);
        readAll(Kind.LIST_VIEW, false, true, true, true, 7, 63, 83);
    }

    /** The same where a RecyclerView got lower: a row that it keeps out of view was not seen. */
    @Test
    public void aRowKeptOutOfViewIsReadGoingUp() throws Exception {
        readAll(Kind.RECYCLER, false, true, true, true, 34, 45, 50, 88);
    }

    /** What is left of a row at the edge says "OK", and so do others: its number tells which one it is. */
    @Test
    public void aPartOfARowIsNoOtherRow() throws Exception {
        readAll(Kind.RECYCLER, true, true, true, false, 315);
    }

    /** Lists that stand still between two scrolls are read as before. */
    @Test
    public void listsThatStandStillAreReadInFull() throws Exception {
        for (Kind kind : Kind.values()) {
            for (boolean up : new boolean[] {false, true}) readAll(kind, false, false, false, up, 1, 2);
        }
    }
}
