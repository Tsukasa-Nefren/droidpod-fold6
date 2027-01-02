package me.hyunseob.droidpod;

import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a list showed last before a scroll. A scroll may go further than the
 * list is high: a page that gets more rows at its end has that end somewhere
 * else by the time it is asked to go there. The rows between were on no
 * screen then, and nothing in what is on screen now says so. This tells it by
 * where things are, not by what they say, so rows that all look alike are no
 * trouble.
 *
 * <p>A web page keeps its nodes and tells where they are also when they are
 * out of view. Lists of an app use their views again for other rows, but
 * number them. Those of Compose do neither.
 */
final class LastSeen {
    /** So many things at the edge: bars that stay on the screen are among them and say nothing. */
    private static final int MARKS = 24;
    private static final int MAX_NODES = 400;
    private static final int ROWS = 3, ROW_NODES = 20;
    private static final long LOOK_MS = 300, POLL_MS = 50;
    private static final int SLACK = 4;
    /** So many things that moved are asked how far. */
    private static final int MOVERS = 8;
    /** So many nodes are asked for to find what came in behind the last thing that went along. */
    private static final int BEHIND = 120;
    /** A long article has some ten thousand nodes. */
    private static final int MAX_PAGE = 30_000;

    private final AccessibilityNodeInfo list;
    private final boolean forward, across, web;
    /** Where the edge was that the list goes to. */
    private int edge;
    /** What was at the edge the list goes to, the outermost first. */
    private final List<AccessibilityNodeInfo> marks = new ArrayList<>();
    /** What reaches over that edge and holds others: a row higher than the list moves though nothing it says is in view. */
    private final List<AccessibilityNodeInfo> holders = new ArrayList<>();
    /** What the outermost rows say of a list that does not number them. */
    private final Map<AccessibilityNodeInfo, List<String>> words = new HashMap<>();
    private PageBars bars;
    private boolean barsKnown;
    /** Where each of them was, and which node it is: one that is read anew can turn out to be another. */
    private final Map<AccessibilityNodeInfo, int[]> from = new IdentityHashMap<>();
    /** The number of the outermost row, or -1; and how many rows the list had. */
    private int row = -1, rows;
    /** Of the last look: how far the list went, 0 while nothing moved or nobody knows. */
    private int moved;
    /** The outermost thing that went along, or null. */
    private AccessibilityNodeInfo last;
    /** What the last look found. */
    private int joint = ListMerge.JOINED;
    /** Some of the marks are not on the page any more, as far as it tells. */
    private boolean lacks;

    private LastSeen(AccessibilityNodeInfo list, String dir) {
        this.list = list;
        forward = "down".equals(dir) || "right".equals(dir);
        across = "left".equals(dir) || "right".equals(dir);
        web = TouchPoint.ofChrome(list);
        if (web) mark();
        else if (!across && (row = outermost(forward)) < 0) markRows();
    }

    /**
     * The same for a page that the browser tells of anew, with other nodes: what says the same there stands for what was seen,
     * where neither has that twice. Nobody knows of the rest whether it moved.
     */
    private LastSeen(LastSeen was, AccessibilityNodeInfo page, Map<String, AccessibilityNodeInfo> says) {
        list = page;
        forward = was.forward;
        across = was.across;
        web = true;
        edge = was.edge;
        Map<String, Integer> times = new HashMap<>();
        for (AccessibilityNodeInfo n : was.from.keySet()) times.merge(key(n), 1, Integer::sum);
        Map<AccessibilityNodeInfo, AccessibilityNodeInfo> now = new IdentityHashMap<>();
        for (Map.Entry<AccessibilityNodeInfo, int[]> e : was.from.entrySet()) {
            String key = key(e.getKey());
            AccessibilityNodeInfo n = key == null || times.get(key) > 1 ? null : says.get(key);
            if (n == null) continue;
            now.put(e.getKey(), n);
            from.put(n, new int[] {e.getValue()[0], n.hashCode()});
        }
        for (AccessibilityNodeInfo n : was.marks) {
            if (now.containsKey(n)) marks.add(now.get(n));
            else lacks = true;
        }
    }

    /** What n says and what it is, or null for one without words. */
    private static String key(AccessibilityNodeInfo n) {
        if (TextUtils.isEmpty(n.getText()) && TextUtils.isEmpty(n.getContentDescription())) return null;
        return n.getText() + "\u0001" + n.getContentDescription() + "\u0001" + n.getViewIdResourceName() + "\u0001" + n.getClassName();
    }

    /**
     * What this saw, on a page that the browser tells of anew; or null where that cannot be told in time.
     *
     * @param until the uptime until when it may look
     */
    LastSeen on(AccessibilityNodeInfo page, long until) {
        if (!web) return null;
        Map<String, AccessibilityNodeInfo> says = new HashMap<>();
        ArrayDeque<AccessibilityNodeInfo> left = new ArrayDeque<>();
        left.push(page);
        NodeBlocks nodes = new NodeBlocks(page);
        for (int reads = 0; !left.isEmpty(); reads++) {
            if (reads == MAX_PAGE || SystemClock.uptimeMillis() >= until) return null;
            AccessibilityNodeInfo n = left.pop();
            String key = n.getChildCount() > 0 ? null : key(n);
            if (key != null) says.put(key, says.containsKey(key) ? null : n);
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo k = nodes.child(n, i);
                if (k == null) return null; // it changes again
                if (!PhoneAccessibilityService.isProtectedNode(k)) left.push(k);
            }
        }
        LastSeen now = new LastSeen(this, page, says);
        now.look();
        return now;
    }

    /** To be asked for right before the scroll. */
    static LastSeen of(AccessibilityNodeInfo list, String dir) {
        return new LastSeen(list, dir);
    }

    private void mark() {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        Rect view = new Rect(), at = new Rect();
        list.getBoundsInScreen(view);
        edge = across ? forward ? view.right : view.left : forward ? view.bottom : view.top;
        if (!across) bars = new PageBars(list);
        PhoneAccessibilityService.walk(list, n -> {
            if (n.equals(list) || Visibility.isOffscreen(n)) return true;
            if (bars != null) bars.add(n);
            n.getBoundsInScreen(at);
            if (n.getChildCount() == 0) all.add(n);
            else if (across ? forward ? at.right >= view.right - SLACK : at.left <= view.left + SLACK
                    : forward ? at.bottom >= view.bottom - SLACK : at.top <= view.top + SLACK) holders.add(n);
            return all.size() < MAX_NODES;
        }, SystemClock.uptimeMillis() + LOOK_MS);
        for (AccessibilityNodeInfo n : all) note(n);
        for (AccessibilityNodeInfo n : holders) note(n);
        // Those with one edge in common keep their order on the page.
        outermostFirst(all);
        marks.addAll(all.subList(0, Math.min(MARKS, all.size())));
    }

    private void outermostFirst(List<AccessibilityNodeInfo> all) {
        Collections.sort(all, (a, b) -> forward ? place(b, true) - place(a, true) : place(a, false) - place(b, false));
    }

    private void markRows() {
        Rect at = new Rect();
        list.getBoundsInScreen(at);
        edge = forward ? at.bottom : at.top;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            AccessibilityNodeInfo k = Ask.child(list, i);
            if (k == null || !k.isVisibleToUser() || PhoneAccessibilityService.isProtectedNode(k)) continue;
            k.getBoundsInScreen(at);
            if (!at.isEmpty()) all.add(k);
        }
        outermostFirst(all);
        for (AccessibilityNodeInfo n : all.subList(0, Math.min(ROWS, all.size()))) {
            List<String> says = says(n);
            // Two that say the same could be told apart by nothing.
            if (says.isEmpty() || words.containsValue(says)) continue;
            marks.add(n);
            words.put(n, says);
            note(n);
        }
    }

    private void note(AccessibilityNodeInfo n) {
        from.put(n, new int[] {place(n, !forward), n.hashCode()});
    }

    /** Reads n anew. While a page gives way to the next one the browser can tell of another node in its place. */
    private boolean isThere(AccessibilityNodeInfo n) {
        return Ask.refresh(n) && n.hashCode() == from.get(n)[1];
    }

    /** Whether both say the same, as far as they are in view: a row that is cut off may lack some of it, before or now. */
    private static boolean isSame(List<String> before, List<String> now) {
        return !now.isEmpty() && (now.containsAll(before) || before.containsAll(now));
    }

    /** What a row says, also out of view: of one that is cut off by the edge that is often all there is. */
    private static List<String> says(AccessibilityNodeInfo row) {
        List<String> says = new ArrayList<>();
        ArrayDeque<AccessibilityNodeInfo> left = new ArrayDeque<>();
        left.push(row);
        for (int reads = 0; !left.isEmpty() && reads < ROW_NODES; reads++) {
            AccessibilityNodeInfo n = left.pop();
            for (CharSequence s : new CharSequence[] {n.getText(), n.getContentDescription()}) if (s != null) says.add(s.toString());
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo k = Ask.child(n, i);
                if (k != null && !PhoneAccessibilityService.isProtectedNode(k)) left.push(k);
            }
        }
        return says;
    }

    /** Where a node of a page starts or ends, also when it is cut off there or out of view. */
    private int place(AccessibilityNodeInfo n, boolean end) {
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        Bundle e = n.getExtras();
        return across ? end ? e.getInt(WebScroll.RIGHT, b.right) : e.getInt(WebScroll.LEFT, b.left)
                : end ? e.getInt(WebScroll.BOTTOM, b.bottom) : e.getInt(WebScroll.TOP, b.top);
    }

    /** The highest (or lowest) number of a row that the list has a view for, or -1. */
    private int outermost(boolean highest) {
        AccessibilityNodeInfo.CollectionInfo all = list.getCollectionInfo();
        rows = all == null ? 0 : all.getRowCount();
        int found = -1;
        Rect b = new Rect();
        for (int i = 0; i < list.getChildCount(); i++) {
            AccessibilityNodeInfo k = Ask.child(list, i);
            AccessibilityNodeInfo.CollectionItemInfo at = k == null ? null : k.getCollectionItemInfo();
            if (at == null || at.getRowIndex() < 0) continue;
            k.getBoundsInScreen(b);
            // One without a height is no row anybody could have seen last, but it does come between two others. One that is
            // only out of view, as a list may keep some beyond its edges, was not seen either way.
            if (b.isEmpty() && (highest == forward || hasHeight(k))) continue;
            found = found < 0 ? at.getRowIndex() : highest ? Math.max(found, at.getRowIndex()) : Math.min(found, at.getRowIndex());
        }
        return found;
    }

    @SuppressWarnings("deprecation") // the bounds on screen of a row that is out of view are empty, too
    private static boolean hasHeight(AccessibilityNodeInfo row) {
        Rect b = new Rect();
        row.getBoundsInParent(b);
        return b.height() > 0;
    }

    /**
     * Whether the list, as it is now, has passed rows that were on no screen: {@link ListMerge#JOINED},
     * {@link ListMerge#UNKNOWN} or {@link ListMerge#PASSED}.
     */
    int look() {
        moved = 0;
        last = null;
        return joint = web ? lookAtMarks() : lookAtRows();
    }

    private int lookAtMarks() {
        Rect view = new Rect();
        Ask.refresh(list);
        list.getBoundsInScreen(view);
        // The view may have another size by now, as after a keyboard: what was at its edge has to be in it still.
        int size = forward ? edge - (across ? view.left : view.top) : (across ? view.right : view.bottom) - edge;
        boolean gone = lacks;
        // The one that went furthest tells, not the outermost alone: rows that come in before a line at the end of a
        // page, such as "Loading more", push it on by their height.
        int most = 0, movers = 0;
        for (AccessibilityNodeInfo n : marks) {
            if (!isThere(n)) {
                gone = true;
                continue;
            }
            if (!went(n)) continue; // a bar, or nothing moved
            // The outermost of those that went along, which the page may move by fractions of a pixel.
            if (last == null || moved > most + SLACK) last = n;
            most = movers == 0 ? moved : Math.max(most, moved);
            if (most > size + SLACK || ++movers == MOVERS) break;
        }
        if (last != null) {
            moved = most;
            // Where all of them went the other way, none tells how far the list has come.
            return most > size + SLACK || most > 0 && isPassedBehind(last, view) ? ListMerge.PASSED : most > 0 ? ListMerge.JOINED : ListMerge.UNKNOWN;
        }
        // The innermost first: those around it may move for other reasons.
        for (int i = holders.size() - 1; i >= 0; i--) {
            AccessibilityNodeInfo n = holders.get(i);
            if (isThere(n) && went(n)) return moved <= size + SLACK ? ListMerge.JOINED : ListMerge.PASSED;
        }
        return gone || marks.isEmpty() ? ListMerge.UNKNOWN : ListMerge.JOINED;
    }

    /**
     * Whether there is something between n, the last thing of before that went along, and the view that was not there
     * before. What stood behind n then, a line such as "Loading more" or nothing at all, had its place in view, and rows
     * that come in go there: a page that goes on by less than its view passes them all the same.
     */
    private boolean isPassedBehind(AccessibilityNodeInfo n, Rect view) {
        int from = place(n, forward), to = across ? forward ? view.left : view.right : forward ? view.top : view.bottom;
        if (forward ? from >= to - SLACK : from <= to + SLACK) return false;
        int[] left = {BEHIND};
        for (AccessibilityNodeInfo at = n, in; !at.equals(list); at = in) {
            in = Ask.parent(at);
            // Android may still have it with the children of before.
            if (in == null || !Ask.refresh(in)) return false;
            // From the far end: what came in last is there, and a list may hold hundreds of rows before n.
            for (int i = 0, all = in.getChildCount(); i < all; i++) {
                AccessibilityNodeInfo k = Ask.child(in, forward ? all - 1 - i : i);
                if (k != null && k.equals(at)) break;
                if (left[0]-- <= 0) return true; // too many to tell
                if (k != null && isNewBetween(k, from, to, left)) return true;
            }
        }
        return false;
    }

    /** Whether n, or a part of it, lies in what the page has passed since, and was not in view before. */
    private boolean isNewBetween(AccessibilityNodeInfo n, int from, int to, int[] left) {
        int near = place(n, !forward), far = place(n, forward);
        if (Math.abs(far - near) <= SLACK || (forward ? near >= to - SLACK || far <= from + SLACK : near <= to + SLACK || far >= from - SLACK)) return false;
        if (n.getChildCount() == 0) {
            // What is partly in view has been read.
            if (forward ? far > to + SLACK : far < to - SLACK) return false;
            if (TextUtils.isEmpty(n.getText()) && TextUtils.isEmpty(n.getContentDescription())) return false;
            for (int[] known : this.from.values()) if (known[1] == n.hashCode()) return false;
            return true;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            if (left[0]-- <= 0) return true;
            AccessibilityNodeInfo k = Ask.child(n, i);
            if (k != null && isNewBetween(k, from, to, left)) return true;
        }
        return false;
    }

    private boolean went(AccessibilityNodeInfo n) {
        int was = from.get(n)[0], by = forward ? was - place(n, false) : place(n, true) - was;
        if (Math.abs(by) <= SLACK) return false;
        moved = by;
        return true;
    }

    /** How far what is on the page has moved on the screen, and whether across it (0) or down (1); null when nobody knows. */
    int[] went() {
        return joint == ListMerge.JOINED || moved != 0 ? new int[] {forward ? -moved : moved, across ? 0 : 1} : null;
    }

    /** Whether the page was told of anew since, and not all of it was found again: what was may stand for something else. */
    boolean isVague() {
        return lacks;
    }

    /** Whether a page has only gone back since, and shows nothing beyond what it showed then. */
    boolean isBehind() {
        if (!web || moved >= 0) return false;
        Rect view = new Rect();
        list.getBoundsInScreen(view);
        return forward ? (across ? view.right : view.bottom) <= edge + SLACK : (across ? view.left : view.top) >= edge - SLACK;
    }

    /**
     * A browser may take its time for a scroll that it accepted.
     *
     * @return whether it moved only while this waited for it
     */
    boolean awaitMove(long until) {
        if (!web || look() != ListMerge.JOINED || moved != 0) return false;
        while (SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(POLL_MS);
            if (look() != ListMerge.JOINED || moved != 0) return true;
        }
        return false;
    }

    /** Waits until a page has drawn what it shows now, see {@link PageBars#await}. */
    void await() {
        if (web && !across) PageBars.await(list);
    }

    /** The bars of a page that has moved since; null for anything else, or when nobody looked. */
    PageBars bars() {
        if (bars != null && !barsKnown) {
            barsKnown = true;
            bars.look();
        }
        return bars;
    }

    private int lookAtRows() {
        if (!Ask.refresh(list)) return ListMerge.UNKNOWN;
        if (row < 0) return isRowStillHere() ? ListMerge.JOINED : ListMerge.UNKNOWN;
        int before = rows, now = outermost(!forward);
        if (now < 0) return ListMerge.UNKNOWN;
        int beyond = forward ? now - row - 1 : row - now - 1;
        if (beyond <= 0) return ListMerge.JOINED;
        // Rows that came in above count the others anew.
        return beyond <= rows - before ? ListMerge.UNKNOWN : ListMerge.PASSED;
    }

    /** Whether a row of before is in view still, further on, if only in part: then nothing lies between. */
    private boolean isRowStillHere() {
        Rect view = new Rect(), at = new Rect();
        list.getBoundsInScreen(view);
        int size = forward ? edge - view.top : view.bottom - edge;
        boolean here = false;
        for (AccessibilityNodeInfo n : marks) {
            if (!isThere(n)) continue;
            // By its place: what little shows of it can lie behind the bar at the screen's edge.
            n.getBoundsInScreen(at);
            here = !at.isEmpty() && Rect.intersects(view, at) && went(n) && moved > 0 && moved <= size + SLACK && isSame(words.get(n), says(n));
            if (here) break;
        }
        moved = 0;
        return here;
    }

    /** Whether this tells by the place of things, and so for certain: a web page has one for each, also out of view. */
    boolean byPlace() {
        return web;
    }

    /**
     * Looks once more: whether the page stands where the last look found it, or where it was at first when there was none.
     * By less than a line of text it may have moved: no row gets out of view by that while the next one is read.
     */
    boolean stands() {
        int before = moved;
        look();
        return Math.abs(moved - before) < 24 * Resources.getSystem().getDisplayMetrics().density;
    }

    /** What the last look found, see {@link #look}. */
    int joint() {
        return joint;
    }

    /** How far the last look saw the list go its way, in pixels; 0 when it did not move or does not tell. */
    int moved() {
        return moved;
    }

    /** After {@link ListMerge#PASSED}: what to ask a page to show, to come back to where it was; the next call gives another one. */
    AccessibilityNodeInfo wayBack() {
        AccessibilityNodeInfo n = last;
        marks.remove(n);
        return n;
    }
}
