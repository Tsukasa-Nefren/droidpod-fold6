package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * A page of which the browser tells nothing but the page itself, while all of its lines are on the screen (measured in Samsung Internet 31):
 * one WebView with the title that scrolls and has the focus, without children, in views that are no WebView, beside a SurfaceView and without a
 * ProgressBar. {@link UntoldPageTest} has the pages with empty parts.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {WaitsAtOnce.class, CachingService.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class UntoldWholePageTest {
    private static final String WEB = "com.sec.android.app.sbrowser", APP = "com.example.app";
    private static final String LEFT_OUT = "text that the browser left out", RELOAD = "reload the page", PICTURE = "phone_screenshot";
    private static final String[] GONE = {"{\"text_gone\":\"Line 7\"}", "{\"text\":\"Line 7\",\"gone\":true}",
            "{\"text\":\"Line 7\",\"class\":\"TextView\",\"gone\":true}", "{\"text_regex\":\"^Line 7\",\"gone\":true}",
            "{\"package\":\"" + WEB + "\",\"text_gone\":\"Line 7\"}"};

    /** A wait that ends by itself does so at one of its first looks. A text of a web page may have to be away for half a second. */
    private static final int SOON_MS = 1000;

    private final A11y a = new A11y();

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        PhoneAccessibilityService.instance = a.service;
        IntentFilter pages = new IntentFilter(Intent.ACTION_MAIN);
        pages.addCategory(Intent.CATEGORY_APP_BROWSER);
        pages.addCategory(Intent.CATEGORY_DEFAULT);
        ComponentName main = new ComponentName(WEB, WEB + ".Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(main);
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(main, pages);
    }

    @After public void quiet() {
        WaitsAtOnce.onTick = null;
    }

    private static Node view(String cls, int top, int bottom) {
        return Node.of(WEB, cls.contains(".") ? cls : "android.widget." + cls, 0, top, 320, bottom);
    }

    private static Node in(String role, String cls, int top, int bottom) {
        Node n = view(cls, top, bottom);
        n.info.getExtras().putCharSequence("AccessibilityNodeInfo.chromeRole", role);
        return n;
    }

    private static Node line(int i, int top) {
        return in("staticText", "TextView", top, top + 20).text("Line " + i);
    }

    private static Node page(String title, int bottom, Node... parts) {
        return in("rootWebArea", "android.webkit.WebView", 40, bottom).text(title).scroll().focus().add(parts);
    }

    /** The bar of the browser, the picture of the page, and what it tells of the page. */
    private static Node browser(Node... page) {
        return view("FrameLayout", 0, 470).add(view("Button", 0, 40).text("Reload").click(), view("android.view.SurfaceView", 40, 470),
                view("FrameLayout", 40, 470).add(page));
    }

    private static Node measured() {
        return browser(page("120 lines", 470));
    }

    private static Map<String, Node> untold() {
        Map<String, Node> all = new LinkedHashMap<>();
        all.put("as measured", measured());
        Node still = page("Two lines", 470);
        still.info.setScrollable(false);
        all.put("no longer than the view", browser(still));
        all.put("without a title", browser(page("", 470)));
        all.put("with a view around it that is a WebView as well, as in other browsers", browser(view("android.webkit.WebView", 40, 470).add(page("120 lines", 470))));
        Node ad = in("rootWebArea", "android.webkit.WebView", 40, 60).text("Buy"), other = in("rootWebArea", "android.webkit.WebView", 450, 470).text("Buy");
        all.put("with advertisements above and below", browser(ad, page("120 lines", 470), other));
        Node says = in("rootWebArea", "android.webkit.WebView", 440, 470).text("Offers").add(in("link", "TextView", 440, 470).text("Buy now").click());
        all.put("with an advertisement over it that says something", browser(page("120 lines", 470), says));
        Node first = in("rootWebArea", "android.webkit.WebView", 40, 70).text("Offers").add(in("link", "TextView", 40, 70).text("Buy now").click());
        all.put("with one that comes first and says something", browser(first, page("120 lines", 470)));
        all.put("with empty parts below the screen", browser(page("120 lines", 470, in("genericContainer", "android.view.View", 470, 470).invisible())));
        return all;
    }

    /** The browser has the same for one without a text, or nobody can tell which page it is. */
    private static Map<String, Node> alike() {
        Map<String, Node> all = new LinkedHashMap<>();
        Node tab = page("", 470), blank = page("about:blank", 470);
        tab.info.setScrollable(false);
        all.put("an empty tab", browser(tab));
        all.put("about:blank", browser(blank));
        all.put("a page that loads", measured().add(view("ProgressBar", 38, 42)));
        all.put("words below the screen", browser(page("120 lines", 470, line(90, 470).invisible())));
        return all;
    }

    private void show(Node root) {
        // A page that stayed blank is not waited for again so soon.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
        a.clear().app(WEB, root);
    }

    private JSONObject waitFor(String condition, int timeoutMs) throws Exception {
        return a.service.waitFor(new JSONObject(condition).put("timeout_ms", timeoutMs).put("return_tree", false), SystemClock.uptimeMillis() + 15_000);
    }

    private static void saysWhy(String what, JSONObject r) {
        String hint = r.optString("hint");
        assertTrue(what + r, hint.contains(LEFT_OUT) && hint.contains(RELOAD) && hint.contains(PICTURE));
    }


    // ------------------------------------------------ a page that was left out

    @Test public void whatIsOnAPageThatWasLeftOutIsNotGone() throws Exception {
        for (Map.Entry<String, Node> page : untold().entrySet()) for (String condition : GONE) for (int timeout : new int[] {0, 700, 3000}) {
            show(page.getValue());
            JSONObject r = waitFor(condition, timeout);
            String what = page.getKey() + " " + condition + " ";
            assertFalse(what + r, r.getBoolean("matched") || r.optBoolean("gone"));
            assertTrue(what + r, r.optBoolean("truncated") && r.optBoolean("budget_exhausted") && !r.has("app_slow"));
            assertEquals(what, timeout, r.getInt("waited_ms"));
            saysWhy(what, r);
        }
    }

    @Test public void whatIsOnAPageThatWasLeftOutIsNotDenied() throws Exception {
        for (Map.Entry<String, Node> page : untold().entrySet()) {
            String what = page.getKey() + " ";
            boolean around = what.contains("a WebView as well");
            for (String condition : new String[] {"{\"text\":\"Line 7\"}", "{\"text\":\"Line 7\",\"class\":\"TextView\"}"}) for (int timeout : new int[] {0, 300}) {
                show(page.getValue());
                JSONObject r = waitFor(condition, timeout);
                assertTrue(what + r, !r.getBoolean("matched") && r.optBoolean("truncated") && r.optString("hint").contains("nothing to read"));
            }
            // exists asks for one match, and throws partly_read for truncated.
            for (int max : new int[] {50, 1}) {
                show(page.getValue());
                JSONObject r = a.service.find(new JSONObject("{\"text\":\"Line 7\"}").put("max", max));
                assertTrue(what + r, r.getInt("count") == 0 && r.optBoolean("truncated"));
                if (around) assertTrue(what + r, r.optString("hint").contains("nothing to read"));
                else saysWhy(what, r);
            }
            for (boolean type : new boolean[] {false, true}) {
                show(page.getValue());
                JSONObject r = refused(type);
                if (around) assertTrue(what + r, r.optString("hint").contains("nothing to read"));
                else saysWhy(what, r);
            }
            // What is there is found as always.
            JSONObject r = a.service.find(new JSONObject("{\"text\":\"Reload\"}"));
            assertTrue(r.toString(), r.getInt("count") == 1 && !r.has("truncated") && !r.has("hint"));
        }
    }

    private JSONObject refused(boolean type) throws Exception {
        try {
            if (type) a.service.typeText(new JSONObject("{\"target\":\"Line 7\",\"text\":\"Hello\"}"), SystemClock.uptimeMillis() + 15_000);
            else a.service.click(new JSONObject("{\"target\":\"Line 7\"}"));
        } catch (BridgeException e) {
            assertEquals("no_match", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
            return e.toJson(true);
        }
        fail("sent");
        return null;
    }

    /** The text comes late, or the page is read again. */
    @Test public void theWaitGoesOnUntilThePageTells() throws Exception {
        for (Map.Entry<String, Node> page : untold().entrySet()) for (String condition : GONE) for (boolean there : new boolean[] {false, true}) {
            show(page.getValue());
            WaitsAtOnce.after(900, () -> a.clear().app(WEB, browser(page("120 lines", 470, line(there ? 7 : 3, 50)))));
            JSONObject r = waitFor(condition, 3000);
            String what = page.getKey() + " " + condition + r;
            assertEquals(what, !there, r.getBoolean("matched"));
            assertFalse(what, r.has("hint") || r.has("truncated"));
            assertTrue(what, there ? r.getInt("waited_ms") == 3000 : r.getInt("waited_ms") >= 900 && r.getInt("waited_ms") < 900 + SOON_MS);
        }
    }

    /** It was there, and then the browser leaves it out. That happens to a page that is loaded anew, too. */
    @Test public void aPageThatStopsTellingHasNotLostItsText() throws Exception {
        for (String condition : GONE) for (boolean loads : new boolean[] {false, true}) {
            show(browser(page("120 lines", 470, line(7, 50))));
            Node bare = measured();
            if (loads) bare.add(view("ProgressBar", 38, 42));
            WaitsAtOnce.after(300, () -> change(bare));
            JSONObject r = waitFor(condition, 3000);
            assertTrue(condition + r, !r.getBoolean("matched") && r.getInt("waited_ms") == 3000);
            saysWhy(condition, r);
        }
    }

    /** In the same window, as a browser does. */
    private void change(Node root) {
        int id = a.service.getWindows().get(0).getId();
        a.clear();
        AccessibilityWindowInfo w = a.app(WEB, root);
        shadowOf(w).setId(id);
        root.into(w);
    }

    /** What was in an advertisement beside the page is gone with that, whatever the browser tells of the page. */
    @Test public void whatWasOnAnotherPageBesideItGoes() throws Exception {
        for (String condition : GONE) {
            Node offer = in("link", "TextView", 440, 455).text("Line 7 is on sale"), other = in("link", "TextView", 455, 470).text("Buy now");
            show(browser(page("120 lines", 470), in("rootWebArea", "android.webkit.WebView", 440, 470).text("Offers").add(offer, other)));
            WaitsAtOnce.after(300, () -> offer.text(""));
            ends(condition, waitFor(condition, 5000), 300);
        }
    }

    /** With the keyboard open, a page that takes up what is left is no small one. */
    @Test public void theKeyboardMakesThePageNoSmallerPartOfItsWindow() throws Exception {
        for (String condition : GONE) for (boolean keys : new boolean[] {true, false}) {
            show(view("FrameLayout", 0, 470).add(view("Button", 0, 40).text("Reload").click(), page("120 lines", 240)));
            if (keys) a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard", new Rect(0, 240, 320, 470), null);
            JSONObject r = waitFor(condition, 3000);
            assertEquals(condition + r, !keys, r.getBoolean("matched"));
        }
    }

    // ------------------------------------------------ what has to end

    private static void ends(String what, JSONObject r, int after) throws Exception {
        assertTrue(what + r, r.getBoolean("matched") && !r.has("truncated") && r.getInt("waited_ms") < after + SOON_MS);
    }

    @Test public void whatNobodyCanTellApartEndsAndGetsTheHint() throws Exception {
        for (Map.Entry<String, Node> page : alike().entrySet()) {
            String what = page.getKey() + " ";
            for (String condition : GONE) {
                show(page.getValue());
                JSONObject r = waitFor(condition, 5000);
                ends(what + condition, r, 0);
                saysWhy(what + condition, r);
            }
            for (int max : new int[] {50, 1}) {
                show(page.getValue());
                JSONObject r = a.service.find(new JSONObject("{\"text\":\"Line 7\"}").put("max", max));
                assertTrue(what + "exists() says false: " + r, r.getInt("count") == 0 && !r.has("truncated"));
                saysWhy(what, r);
            }
            show(page.getValue());
            assertTrue(what, refused(false).has("hint"));
        }
    }

    /** An app lays clear pages over its own views, and has no button to reload them. */
    @Test public void aPageInAnAppThatIsNoBrowserEndsAndGetsTheHint() throws Exception {
        for (Map.Entry<String, Node> page : untold().entrySet()) {
            rename(page.getValue());
            show(page.getValue());
            JSONObject r = waitFor(GONE[0], 5000);
            // A WebView that holds nothing but the page was waited for before, for a second.
            ends(page.getKey(), r, 1000);
            assertTrue(page.getKey() + r, r.optString("hint").contains("nothing to read"));
        }
    }

    private static void rename(Node n) {
        n.info.setPackageName(APP);
        for (Node k : n.kids()) rename(k);
    }

    @Test public void aSmallPageChangesNothing() throws Exception {
        for (String condition : GONE) {
            show(view("FrameLayout", 0, 470).add(view("TextView", 0, 40).text("Downloads"), page("Buy", 100)));
            JSONObject r = waitFor(condition, 5000);
            ends(condition, r, 0);
            assertFalse(condition + r, r.has("hint"));
            r = a.service.find(new JSONObject("{\"text\":\"Line 7\"}"));
            assertFalse(r.toString(), r.has("truncated") || r.has("hint"));
        }
    }

    /** It was seen outside of the page, which says nothing of it then. Nor does it of a view that the app itself has named. */
    @Test public void whatIsNoPartOfThePageGoesAsBefore() throws Exception {
        for (String condition : GONE) {
            Node bar = view("TextView", 0, 40).text("Line 7 of 9 is saved");
            show(measured().add(bar));
            WaitsAtOnce.after(300, () -> bar.text(""));
            JSONObject r = waitFor(condition, 3000);
            ends(condition, r, 300);
            assertFalse(condition + r, r.has("hint"));
        }
        show(measured());
        JSONObject r = waitFor("{\"res_id\":\"" + WEB + ":id/snackbar\",\"gone\":true}", 3000);
        ends("a view of the browser ", r, 0);
        show(measured());
        r = waitFor("{\"res_id\":\"snackbar\",\"gone\":true}", 3000);
        assertFalse("a page can have that, too " + r, r.getBoolean("matched"));
    }

    /** The page that it was on is not there any more, whatever is there instead. */
    @Test public void aPageThatWasLeftIsNotWaitedFor() throws Exception {
        Map<String, Runnable> next = new LinkedHashMap<>();
        next.put("another page without a text", () -> change(browser(page("All files", 470))));
        next.put("another page that loads", () -> change(browser(page("All files", 470)).add(view("ProgressBar", 38, 42))));
        next.put("an empty tab", () -> change(alike().get("an empty tab")));
        next.put("about:blank", () -> change(alike().get("about:blank")));
        next.put("another page with a text", () -> change(browser(page("All files", 470, line(3, 50)))));
        next.put("a screen of the browser", () -> change(view("FrameLayout", 0, 470).add(view("TextView", 0, 40).text("Downloads"))));
        next.put("another window of the browser", () -> a.clear().app(WEB, measured()));
        next.put("another app", () -> {
            Node app = view("FrameLayout", 0, 470).add(view("TextView", 0, 40).text("Chats"));
            rename(app);
            a.clear().app(APP, app);
        });
        for (Map.Entry<String, Runnable> n : next.entrySet()) for (String condition : GONE) {
            if (condition.contains("package") && n.getKey().equals("another app")) continue;
            show(browser(page("120 lines", 470, line(7, 50))));
            WaitsAtOnce.after(300, n.getValue());
            ends(n.getKey() + " " + condition, waitFor(condition, 5000), 300);
        }
    }

    // ------------------------------------------------ what it costs

    /** No search waits for such a page, and the tree comes as fast as ever. */
    @Test public void nothingWaitsForThePageUnasked() throws Exception {
        for (int i = 0; i < 4; i++) {
            show(measured());
            long at = SystemClock.uptimeMillis();
            if (i == 0) a.service.find(new JSONObject("{\"text\":\"Line 7\"}"));
            if (i == 1) refused(false);
            if (i == 2) a.service.getTree(new JSONObject("{\"settle\":\"none\"}"));
            if (i == 3) waitFor("{\"text\":\"Line 7\"}", 0);
            assertEquals("" + i, 0, SystemClock.uptimeMillis() - at);
        }
    }
}
