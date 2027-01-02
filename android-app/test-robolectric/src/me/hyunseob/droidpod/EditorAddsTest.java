package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/** phone_type into an editor of a web page that puts in something of its own with the text, such as a closing bracket. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {33, 35}, shadows = WaitsAtOnce.class, instrumentedPackages = WaitsAtOnce.SERVICE)
public class EditorAddsTest {
    private static final String APP = "com.example.browser";
    private static final String CODE = "let total = 0;\nfor (const order of orders) {\n  total += order.price;\n}\nif (total) {";
    private A11y a;
    private RpcDispatcher rpc;
    private Editor editor;
    private Node field;

    /** The editor behind the keyboard's connection. It changes what it is given, and the tree shows what it holds and a little more. */
    private final class Editor implements ImeEditor.Connection {
        /** What it makes of a text, or null to take it as it is; what it puts behind the cursor then; and what shows below it all the time. */
        String instead, adds = "", below = "";
        String text;
        int start, end;
        boolean deafLater, deaf;
        /** The keyboard gets only the line of the cursor, or only the word there, until something is selected; the tree shows the same. */
        boolean line, word;
        /** What shows in place of an empty text, and is none to the keyboard; and what becomes of the lines below once something is typed. */
        String advice, belowThen;
        final List<String> typed = new ArrayList<>();

        public SurroundingText read(int limit) {
            if (deaf) return null;
            if (!line && !word) return new SurroundingText(text, start, end, 0);
            int a = start, z = end;
            while (a > 0 && inside(text.charAt(a - 1))) a--;
            while (z < text.length() && inside(text.charAt(z))) z++;
            return new SurroundingText(text.substring(a, z), start - a, end - a, 0);
        }
        private boolean inside(char c) {
            return word ? " ,.;\n".indexOf(c) < 0 : c != '\n';
        }
        public void selectAll() {
            if (!line && !word) selectAllByKey();
        }
        private void selectAllByKey() {
            start = 0;
            end = text.length();
        }
        public void select(int s, int e) {
            start = s;
            end = e;
        }
        public void commit(String s) {
            typed.add(s);
            String in = instead == null ? s : instead;
            text = text.substring(0, start) + in + adds + text.substring(end);
            start = end = start + in.length();
            if (belowThen != null) below = belowThen;
            show();
            deaf = deafLater;
        }
        public void submit(int action) { }
        public void sendKey(KeyEvent e) {
            if (e.getAction() != KeyEvent.ACTION_DOWN) return;
            if (e.getKeyCode() == KeyEvent.KEYCODE_MOVE_END) start = end = text.length();
            if (e.getKeyCode() == KeyEvent.KEYCODE_A && e.isCtrlPressed()) selectAllByKey();
            if (e.getKeyCode() != KeyEvent.KEYCODE_DEL) return;
            text = text.substring(0, start) + text.substring(end);
            end = start;
            show();
        }
        void show() {
            field.text(advice != null && text.isEmpty() ? advice : line || word ? "" + read(0).getText() : text + below);
        }
    }

    @Before public void setup() throws Exception {
        TestApp.reset();
        A11y.reset();
        a = new A11y(KeyboardInsertTest.Service.class);
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
    }

    @After public void tearDown() {
        KeyboardInsertTest.Service.focused = null;
    }

    /** @param parts the tree shows what the editor is made of, as of every one but a textarea */
    private Editor editor(boolean parts, String text, int cursor) {
        field = Node.of(APP, "android.widget.EditText", 0, 0, 320, 400).edit().focus();
        field.info.setMultiLine(true);
        field.info.getExtras().putCharSequence("AccessibilityNodeInfo.chromeRole", "textField");
        if (parts) field.add(Node.of(APP, "android.widget.TextView", 0, 0, 320, 60).text("let"));
        shadowOf(field.info).setOnPerformActionListener((action, args) -> true);
        editor = new Editor();
        editor.text = text;
        editor.start = editor.end = cursor;
        editor.show();
        a.clear().app("Code", field);
        KeyboardInsertTest.Service.focused = field.info;
        EditorInfo info = new EditorInfo();
        info.packageName = APP;
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
        ReflectionHelpers.setField(a.service, "currentEditor", new ImeEditor(info, () -> InputPauseGuard.beforeInput(a.service), editor));
        return editor;
    }

    private JSONObject type(JSONObject p) throws Exception {
        JSONObject r = rpc.dispatch("type", p.put("return_tree", false).put("submit", true), SystemClock.uptimeMillis() + 20_000, "test", 0);
        assertEquals(p + " " + r, "sent", r.getString("outcome"));
        assertEquals(p + " " + r, "ime_insert", r.getString("method"));
        assertEquals("the text went out once", 1, editor.typed.size());
        return r;
    }

    private static JSONObject text(String text, String how) throws Exception {
        return new JSONObject().put("text", text).put(how, how.equals("replace") ? "END" : Boolean.TRUE);
    }

    /** The text is in, and more than that: no match, and nobody may type it again for that. */
    private void added(JSONObject p, String all) throws Exception {
        JSONObject r = type(p);
        String told = p + " " + r;
        assertEquals(told, all, editor.text);
        assertEquals(told, false, r.opt("value_matches"));
        assertEquals(told, all + editor.below, r.getString("value"));
        assertTrue(told, r.getString("hint").contains("Do not type it again"));
        assertEquals(told, "value_mismatch", r.getString("submit_reason"));
    }

    /** Monaco closes what is open at the end of any text: " foo(" becomes " foo()". CodeMirror does it with a bracket that comes alone. */
    @Test public void aBracketThatTheEditorClosesIsNoMatch() throws Exception {
        for (boolean parts : new boolean[] {false, true}) {
            for (String how : new String[] {"append", "at_cursor", "replace"}) {
                for (String[] c : new String[][] {{" foo(", ")"}, {"(", ")"}, {" x = \"hi", "\""}, {" {", "}"}, {" [[", "]]"}, {" <div>", "</div>"}, {"\nfoo(", ")"}}) {
                    String doc = how.equals("replace") ? CODE + "END" : CODE;
                    editor(parts, doc, doc.length()).adds = c[1];
                    added(text(c[0], how), CODE + c[0] + c[1]);
                }
            }
        }
    }

    @Test public void anIndentOfTheEditorIsNoMatch() throws Exception {
        for (String how : new String[] {"append", "at_cursor"}) {
            for (String[] c : new String[][] {{"\nfoo();", "\n    foo();"}, {"\nfoo();", "\n\tfoo();"}, {"\nif (a) {\n  b();", "\n  if (a) {\n    b();"}}) {
                editor(false, CODE, CODE.length()).instead = c[1];
                added(text(c[0], how), CODE + c[1]);
            }
        }
    }

    @Test public void aBracketInsideALineIsNoMatch() throws Exception {
        editor(true, CODE, CODE.indexOf(" of orders")).adds = ")";
        added(text("(", "at_cursor"), CODE.replace(" of orders", "() of orders"));
        // The keyboard gets "))" behind the cursor then, which can also be a bracket that was there and the rest of an older text.
        for (String doc : new String[] {"foo(bar)", CODE + "\nfoo(bar)"}) {
            editor(true, doc, doc.length() - 1).adds = ")";
            added(text("(", "at_cursor"), doc.substring(0, doc.length() - 1) + "())");
        }
    }

    /** The keyboard is gone right after the text, so that only the tree can tell. */
    @Test public void theTreeAloneShowsTheBracketToo() throws Exception {
        for (String below : new String[] {"", "\n2 problems"}) {
            Editor e = editor(true, CODE, CODE.length());
            e.adds = ")";
            e.below = below;
            e.deafLater = true;
            e.show();
            added(text(" foo(", "append"), CODE + " foo()");
        }
    }

    /** Words behind the cursor can be a suggestion, which is in no text yet. The tree and the keyboard get both alike. */
    @Test public void wordsBehindTheCursorAreNeitherRightNorWrong() throws Exception {
        for (boolean parts : new boolean[] {false, true}) {
            for (int at : new int[] {CODE.length(), CODE.indexOf("\n}"), CODE.length() - 1}) {
                editor(parts, CODE, at).adds = " your help";
                JSONObject r = type(text(" thank you for", "at_cursor"));
                assertTrue(at + " " + r, r.has("value_matches") && r.isNull("value_matches"));
                assertTrue(at + " " + r, r.getString("hint").contains("Do not type the text again"));
                assertEquals(at + " " + r, "value_unverified", r.getString("submit_reason"));
            }
        }
    }

    /** What only looks different, or was there before, is no change of the editor. */
    @Test public void aTextThatIsInAsGivenIsRight() throws Exception {
        for (boolean parts : new boolean[] {false, true}) {
            for (String how : new String[] {"append", "at_cursor"}) {
                // What is typed, what the keyboard and the tree get for it or null, and what the tree shows below it all the time.
                for (String[] c : new String[][] {{"\n  foo();\n}", null, ""}, {" b() + \"c\"", null, ""}, {")", null, ""}, {" foo(", null, ""}, {"plain", null, ""},
                        {" foo(", "\u00a0foo(", ""}, {"\n  foo(", "\n\u00a0 foo(", ""}, {"\n\nfoo(", "\nfoo(", ""}, {"\nfoo(", "\n\u200bfoo(", ""},
                        {"\nfoo(\n", "\nfoo(\n\u00a0", ""}, {" foo(", null, "\n2 problems"}, {" foo(", null, ")"}}) {
                    Editor e = editor(parts, CODE, CODE.length());
                    e.instead = c[1];
                    e.below = c[2];
                    e.show();
                    JSONObject r = type(text(c[0], how));
                    assertEquals(how + String.join("|", c[0], "" + c[1], c[2]) + r, true, r.opt("value_matches"));
                }
            }
        }
    }

    /** What a field shows below its text can change with it, such as the place of the cursor: nothing of that stands behind the text. */
    @Test public void aStatusLineThatGoesOnIsNotFromTheEditor() throws Exception {
        String status = "\n0 problems | UTF-8 | LF | TypeScript | Spaces: 2 | Ln 5, Col ";
        for (String how : new String[] {"append", "at_cursor"}) {
            for (boolean adds : new boolean[] {false, true}) {
                for (String[] c : new String[][] {{status + 1, status + 6}, {status + 9, status + 10}, {"\nSaved", "\nSaved *"}}) {
                    Editor e = editor(true, CODE, CODE.length());
                    e.below = c[0];
                    e.belowThen = c[1];
                    e.adds = adds ? ")" : "";
                    e.deafLater = true;
                    e.show();
                    if (adds && c[1].endsWith("*")) {
                        // Too little stays the same to tell what of it is from where.
                        assertFalse(Boolean.TRUE.equals(type(text(" foo(", how)).opt("value_matches")));
                    } else if (adds) {
                        added(text(" foo(", how), CODE + " foo()");
                    } else {
                        JSONObject r = type(text(" foo(", how));
                        assertEquals(how + r, true, r.opt("value_matches"));
                        assertFalse(how + r, r.optString("hint").contains("added"));
                    }
                }
            }
        }
    }

    /** All of the text is written anew, and the editor puts an indent in. */
    @Test public void anIndentInATextThatReplacesAllIsNoMatch() throws Exception {
        for (boolean parts : new boolean[] {false, true}) {
            for (String[] c : new String[][] {{"if (a) {\nfoo();\n}", "if (a) {\n  foo();\n}"}, {"a {\nb: c\n}", "a {\n\tb: c\n}"}, {"foo(", "foo()"}}) {
                Editor e = editor(parts, CODE, CODE.length());
                e.instead = c[1];
                added(new JSONObject().put("text", c[0]), c[1]);
                // As it was given, with spaces of another kind, and without a blank line.
                for (String is : new String[] {c[0], c[0].replace(' ', '\u00a0'), c[0].replace("{\n", "{\n\n")}) {
                    e = editor(parts, CODE, CODE.length());
                    e.instead = is;
                    JSONObject r = type(new JSONObject().put("text", c[0]));
                    assertEquals(is + r, true, r.opt("value_matches"));
                }
            }
        }
    }

    /** An empty editor can show what belongs into it. That is gone with the first letter, and so is the bracket at its end. */
    @Test public void aBracketOfThePlaceholderIsNotTheOneBehindTheText() throws Exception {
        for (String advice : new String[] {"Write a script (optional)", "e.g. foo()", "{ \"name\": \"value\" }"}) {
            for (String how : new String[] {"append", "at_cursor"}) {
                String typed = advice.endsWith(")") ? "foo(" : "{", closes = advice.endsWith(")") ? ")" : "}";
                Editor e = editor(true, "", 0);
                e.advice = advice;
                e.adds = closes;
                e.show();
                added(text(typed, how), typed + closes);
                // Nothing is added, and what shows below the empty editor stays there.
                for (String below : new String[] {"", "\n(none)"}) {
                    e = editor(true, "", 0);
                    e.below = below;
                    if (below.isEmpty()) e.advice = advice;
                    e.show();
                    JSONObject r = type(text(typed, how));
                    assertEquals(advice + how + below + r, true, r.opt("value_matches"));
                }
            }
        }
    }

    /** Monaco with format on type: the text goes into the blank line at the end, and the editor moves it to the right. The keyboard gets one line only. */
    @Test public void anIndentOfTheFirstLineIsNoMatch() throws Exception {
        for (boolean line : new boolean[] {true, false}) {
            for (String blank : new String[] {"", "  "}) {
                for (String text : new String[] {"foo();", "foo();\nlet a = 2;", "return 1;\n}"}) {
                    String doc = CODE + "\n" + blank;
                    Editor e = editor(false, doc, 3);
                    e.line = line;
                    e.instead = "  " + text;
                    e.show();
                    JSONObject r = type(text(text, "append"));
                    String told = line + "|" + blank + "|" + text + r;
                    // With "}" alone in sight the keyboard may just as well get no more than the word there.
                    boolean unclear = line && blank.isEmpty() && text.endsWith("}");
                    assertEquals(told, unclear ? JSONObject.NULL : false, r.opt("value_matches"));
                    assertTrue(told, r.getString("hint").contains("Do not type it again"));
                    e = editor(false, doc, 3);
                    e.line = line;
                    e.show();
                    r = type(text(text, "append"));
                    assertEquals(told + r, true, r.opt("value_matches"));
                }
            }
        }
    }

    /** The keyboard gets the word at the cursor alone: the spaces in front of the text can have been there all the time. */
    @Test public void spacesThatNobodySawBeforeAreNoIndent() throws Exception {
        for (String blank : new String[] {"", "    "}) {
            String doc = CODE + "\n" + blank;
            Editor e = editor(false, doc, 3);
            e.word = true;
            e.show();
            JSONObject r = type(text("return 1;\n}", "append"));
            assertEquals(blank + r, blank.isEmpty() ? true : JSONObject.NULL, r.opt("value_matches"));
            assertTrue(blank + r, blank.isEmpty() || r.getString("hint").contains("Do not type it again"));
        }
    }
}
