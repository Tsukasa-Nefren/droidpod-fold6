package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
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
 * A page whose text is on the screen and not in what the browser tells of it: the tree has the page, an empty View, an empty ListView and
 * the input fields (measured in Samsung Internet 31 and Chrome 148). What nobody can read is not gone. What looks the same and is another
 * thing keeps its answer.
 */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = {WaitsAtOnce.class, CachingService.class}, instrumentedPackages = WaitsAtOnce.SERVICE)
public class UntoldPageTest {
    private static final String WEB = "com.sec.android.app.sbrowser", APP = "com.example.app";
    private static final String LEFT_OUT = "text that the browser left out", RELOAD = "reload the page", PICTURE = "phone_screenshot";
    private static final String[] GONE = {"{\"text_gone\":\"Uploading\"}", "{\"text\":\"Uploading\",\"gone\":true}",
            "{\"text\":\"Uploading\",\"class\":\"TextView\",\"gone\":true}", "{\"text_regex\":\"^Upl\",\"gone\":true}",
            "{\"package\":\"" + WEB + "\",\"text_gone\":\"Uploading\"}"};
    private static final String[] COMES = {"{\"text\":\"Uploading\"}", "{\"text\":\"Uploading\",\"class\":\"TextView\"}"};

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

    /** Where it really begins and ends, in view or not. */
    private static Node from(Node n, int top, int bottom) {
        n.info.getExtras().putInt(WebScroll.TOP, top);
        n.info.getExtras().putInt(WebScroll.BOTTOM, bottom);
        return n;
    }

    private static Node box(int top, int bottom) {
        return in("genericContainer", "android.view.View", top, bottom);
    }

    private static Node list(int top, int bottom) {
        return in("list", "ListView", top, bottom);
    }

    private static Node says(String text, int top) {
        return in("staticText", "TextView", top, top + 20).text(text);
    }

    private static Node field(int top) {
        return in("textField", "EditText", top, top + 30).edit().hint("Add a comment");
    }

    private static Node browser(Node... page) {
        return view("FrameLayout", 0, 470).add(view("Button", 0, 40).text("Reload").click(),
                view("android.webkit.WebView", 40, 470).add(in("rootWebArea", "android.webkit.WebView", 40, 470).text("My files").add(page)));
    }

    private static Map<String, Node> untold() {
        Map<String, Node> all = new LinkedHashMap<>();
        all.put("as measured", browser(box(40, 200), list(200, 420), field(430)));
        all.put("without a field", browser(list(40, 300), box(300, 470)));
        all.put("one part of some lines", browser(box(40, 80), list(80, 470)));
        all.put("a list higher than the screen, with words around it", browser(says("Files", 40), from(list(60, 470), 60, 900), says("Help", 42)));
        Node[] below = new Node[400];
        for (int i = 0; i < below.length; i++) below[i] = box(470, 470).invisible();
        all.put("with many empty parts below the screen", browser(box(40, 200), list(200, 470), box(470, 470).invisible().add(below)));
        return all;
    }

    /** With the same hint. The browser has the same nodes for a part that was left out. */
    private static Map<String, Node> alike() {
        Map<String, Node> all = new LinkedHashMap<>();
        all.put("no results", browser(field(50), says("0 results", 90), list(120, 470)));
        all.put("no results, and nobody says so", browser(field(50), list(90, 470)));
        all.put("no results, and a part that is filled later", browser(box(40, 200), list(200, 420), says("0 results", 430)));
        all.put("a canvas", browser(box(40, 470)));
        all.put("a long picture", browser(from(box(40, 470), -900, 4000), says("Buy", 445)));
        all.put("a large picture with the words below the screen", browser(box(40, 300), list(300, 470), says("Our story", 470).invisible()));
        Node loading = browser(box(40, 200), list(200, 420), field(430));
        all.put("still loading", loading.add(view("ProgressBar", 38, 42)));
        return all;
    }

    /** As before: there is nothing to say of these. */
    private static Map<String, Node> others() {
        Map<String, Node> all = new LinkedHashMap<>();
        all.put("an ordinary page", browser(says("Files", 50), list(80, 470).add(says("One", 90), says("Two", 120))));
        all.put("a canvas with a text for old browsers", browser(in("canvas", "Image", 40, 470)));
        all.put("a video", browser(in("video", "android.view.View", 40, 300), says("Comments", 310)));
        all.put("a photo that says it is a decoration", browser(in("figure", "android.view.View", 40, 300), says("Comments", 310)));
        all.put("a map in a frame", browser(in("iframe", "android.view.View", 40, 300), list(300, 302), says("How to find us", 310)));
        all.put("a map that has a name", browser(box(40, 300).desc("Map"), says("How to find us", 310)));
        all.put("small empty parts", browser(box(40, 80), list(80, 110), says("Files", 120)));
        all.put("a closed part", browser(says("More", 50), box(70, 70).invisible(), list(470, 470).invisible()));
        Node closed = box(70, 400);
        closed.info.getExtras().putBoolean("AccessibilityNodeInfo.offscreen", true);
        all.put("a closed part that calls itself visible", browser(says("More", 50), closed));
        all.put("an app with an empty list", view("FrameLayout", 0, 470).add(view("TextView", 0, 40).text("Files"), view("android.view.View", 40, 200),
                view("ListView", 200, 470)));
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

    @Test public void whatTheBrowserLeftOutIsNotGone() throws Exception {
        for (Map.Entry<String, Node> page : untold().entrySet()) for (String condition : GONE) for (int timeout : new int[] {0, 700}) {
            show(page.getValue());
            JSONObject r = waitFor(condition, timeout);
            String what = page.getKey() + " " + condition + " ";
            assertFalse(what + r, r.getBoolean("matched") || r.optBoolean("gone"));
            assertTrue(what + r, r.optBoolean("truncated") && r.optBoolean("budget_exhausted") && !r.has("app_slow"));
            assertEquals(what, timeout, r.getInt("waited_ms"));
            saysWhy(what, r);
        }
    }

    @Test public void whatTheBrowserLeftOutIsNotDenied() throws Exception {
        for (Map.Entry<String, Node> page : untold().entrySet()) {
            for (String condition : COMES) for (int timeout : new int[] {0, 300}) {
                show(page.getValue());
                JSONObject r = waitFor(condition, timeout);
                assertTrue(page.getKey() + r, !r.getBoolean("matched") && r.optBoolean("truncated"));
                saysWhy(page.getKey(), r);
            }
            // exists asks for one match, and throws partly_read for truncated.
            for (int max : new int[] {50, 1}) {
                show(page.getValue());
                JSONObject r = a.service.find(new JSONObject("{\"text\":\"Uploading\"}").put("max", max));
                assertTrue(page.getKey() + r, r.getInt("count") == 0 && r.optBoolean("truncated"));
                saysWhy(page.getKey(), r);
            }
            saysWhy(page.getKey(), click(page.getValue()));
            // What is there is found as always.
            JSONObject r = a.service.find(new JSONObject("{\"text\":\"Reload\"}"));
            assertTrue(r.toString(), r.getInt("count") == 1 && !r.has("truncated") && !r.has("hint"));
        }
    }

    private JSONObject click(Node page) throws Exception {
        show(page);
        try {
            a.service.click(new JSONObject("{\"target\":\"Uploading\"}"));
        } catch (BridgeException e) {
            assertEquals("no_match", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
            return e.toJson(true);
        }
        fail("clicked");
        return null;
    }

    /** The page is read again, by a reload or by itself, and then the wait knows. */
    @Test public void theWaitGoesOnUntilThePageTells() throws Exception {
        for (String condition : GONE) for (boolean there : new boolean[] {false, true}) {
            show(untold().get("as measured"));
            WaitsAtOnce.after(900, () -> a.clear().app(WEB, browser(says(there ? "Uploading 3 of 9" : "All is done", 50), field(430))));
            JSONObject r = waitFor(condition, 3000);
            assertEquals(condition + r, !there, r.getBoolean("matched"));
            assertFalse(condition + r, r.has("hint") || r.has("truncated"));
            assertTrue(condition + r, there ? r.getInt("waited_ms") == 3000 : r.getInt("waited_ms") >= 900 && r.getInt("waited_ms") < 900 + SOON_MS);
        }
    }

    /** It was seen outside of the page, which says nothing of it then. */
    @Test public void whatIsNoPartOfThePageGoesAsBefore() throws Exception {
        for (String condition : GONE) {
            Node root = untold().get("as measured"), bar = view("TextView", 0, 40).text("Uploading a file");
            show(root.add(bar));
            WaitsAtOnce.after(300, () -> bar.text(""));
            JSONObject r = waitFor(condition, 3000);
            assertTrue(condition + r, r.getBoolean("matched") && !r.has("hint") && r.getInt("waited_ms") < 300 + SOON_MS);
        }
    }

    // ------------------------------------------------ what only looks like it

    private void keepsItsAnswer(Map<String, Node> pages, boolean hint) throws Exception {
        for (Map.Entry<String, Node> page : pages.entrySet()) {
            String what = page.getKey() + " ";
            for (String condition : GONE) {
                show(page.getValue());
                JSONObject r = waitFor(condition, 5000);
                assertTrue(what + condition + r, r.getBoolean("matched") && r.getInt("waited_ms") < SOON_MS && !r.has("truncated"));
                if (hint) saysWhy(what + condition, r);
                else assertFalse(what + condition + r, r.has("hint"));
            }
            for (String condition : COMES) {
                show(page.getValue());
                JSONObject r = waitFor(condition, 300);
                assertFalse(what + r, r.getBoolean("matched") || r.has("truncated"));
                assertEquals(what + r, hint, r.optString("hint").contains(LEFT_OUT));
            }
            for (int max : new int[] {50, 1}) {
                show(page.getValue());
                JSONObject r = a.service.find(new JSONObject("{\"text\":\"Uploading\"}").put("max", max));
                assertTrue(what + "exists() says false: " + r, r.getInt("count") == 0 && !r.has("truncated"));
                assertEquals(what + r, hint, r.optString("hint").contains(LEFT_OUT));
            }
            JSONObject r = click(page.getValue());
            assertEquals(what + r, hint, r.optString("hint").contains(LEFT_OUT));
        }
    }

    @Test public void whatNobodyCanTellApartOnlyGetsTheHint() throws Exception {
        keepsItsAnswer(alike(), true);
    }

    @Test public void nothingIsSaidOfAPageThatIsAllThere() throws Exception {
        keepsItsAnswer(others(), false);
    }

    /** An app lays pages that are clear in most places over its own views, and has no button to reload them. */
    @Test public void aPageInAnAppThatIsNoBrowserOnlyGetsTheHint() throws Exception {
        for (Node page : untold().values()) {
            rename(page);
            show(page);
            JSONObject r = waitFor(GONE[0], 5000);
            assertTrue(r.toString(), r.getBoolean("matched") && r.getInt("waited_ms") < SOON_MS);
            saysWhy("", r);
        }
    }

    private static void rename(Node n) {
        n.info.setPackageName(APP);
        for (Node k : n.kids()) rename(k);
    }

    /** A page without any part, as a game or one that the browser still reads: it is waited for, and the answer is as it was. */
    @Test public void aPageThatTellsNothingAtAllIsSaidToBeBlank() throws Exception {
        for (String condition : GONE) {
            show(view("FrameLayout", 0, 470).add(view("Button", 0, 40).text("Reload").click(), view("android.webkit.WebView", 40, 470)));
            JSONObject r = waitFor(condition, 5000);
            assertTrue(condition + r, r.getBoolean("matched") && r.getInt("waited_ms") < 1000 + SOON_MS);
            assertTrue(condition + r, r.optString("hint").startsWith("The web page still has nothing to read"));
        }
    }

    // ------------------------------------------------ the tree

    @Test public void anEmptyListOfAPageIsNamed() throws Exception {
        String mark = "ListView [0,120,320,400] (nothing to read in it: phone_screenshot shows what is there; if that is text, reload the page)";
        for (String what : new String[] {"empty", "small", "with rows", "with a name", "words over it", "an app's own"}) {
            Node list = what.equals("an app's own") ? view("ListView", 120, 400) : list(120, what.equals("small") ? 160 : 400);
            if (what.equals("with rows")) list.add(says("One", 130));
            if (what.equals("with a name")) list.desc("Files");
            show(browser(says("Files", 50), list));
            if (what.equals("words over it")) show(browser(says("Files", 50), list, says("Nothing here yet", 240)));
            String tree = a.service.captureScreen(new JSONObject()).getString("tree");
            assertEquals(what + ": " + tree, what.equals("empty"), tree.contains(mark));
            assertEquals(what + ": " + tree, what.equals("empty"), tree.contains("nothing to read in it"));
        }
        show(untold().get("as measured"));
        String tree = a.service.captureScreen(new JSONObject()).getString("tree");
        assertEquals(tree, 3, tree.split("nothing to read in it", -1).length);
    }
}
