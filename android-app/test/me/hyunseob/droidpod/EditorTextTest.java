package me.hyunseob.droidpod;

import java.util.Arrays;

final class EditorTextTest {
    static void run() {
        words();
        sameField();
        shows();
        inserted();
        own();
        place();
        isAll();
        start();
    }

    private static void start() {
        Check.that(EditorText.start("Dear Anna one\n\nBye", "\n\nBye") == 13, "nothing without width");
        Check.that(EditorText.start("Dear Anna one\n\nBye", "\u200b\n\nBye") == 13, "the mark at the cursor is gone");
        Check.that(EditorText.start("Dear Anna one\u200b\n\nBye", "\n\nBye") == 13, "a mark came");
        Check.that(EditorText.start("Dear Anna one\u200b\n\nBye", "\u200b\n\nBye") == 13, "the mark stays");
        Check.that(EditorText.start("Dear Anna one\n\nBye", " \n\nBye") == 13, "the space at the cursor is gone");
        Check.that(EditorText.start("one one\n\none", " \n\none") == 7, "the line below is equal");
        Check.that(EditorText.start("Dear Anna", "") == 9 && EditorText.start("Dear Anna", "\u200b") == 9, "nothing behind the cursor");
        Check.that(EditorText.start("Dear one\ntwo\n\u00a0Anna", " Anna") == 13, "the page made another space of the one in front");
        Check.that(EditorText.start("Dear Anna one\n\ufffc\n", "\n\ufffc") == 13, "a line break came behind a picture at the end");
        Check.that(EditorText.start("Dear Anna, one\ntwo\n", "\u200b") == 19 && EditorText.start("Dear Anna, one\ntwo\n", " ") == 19, "the line break is the text's");
        Check.that(EditorText.start("", "") == 0 && EditorText.start("ye", "Bye") == 0, "less than there was");
    }

    private static void isAll() {
        String old = "The rooms are booked, the food is ordered and the invitations went out on Monday. See you there, and bring a friend along.";
        Check.that(EditorText.isAll("Hi\nsee you", "Hi\n\nsee  you\n", "Old"), "blank lines and spaces may be missing");
        Check.that(EditorText.isAll("Hi\nsee\nyou", "Hi\nsee you", "Old"), "a line may be folded");
        Check.that(!EditorText.isAll("Hisee you", "Hi\nsee you", "Old") && !EditorText.isAll("Hi see you", "Hi\nsee you", "Old"), "a line break is lost");
        Check.that(!EditorText.isAll("Hi", "Hi\nsee you", "Old"), "a part is missing");
        Check.that(EditorText.isAll("", "", "Old") && !EditorText.isAll("Old", "", "Old"), "emptied");
        Check.that(EditorText.isAll(old, "Dear Anna,\n" + old, "Other"), "an editor for code shows the end");
        Check.that(!EditorText.isAll(old, "Dear Anna,\n" + old, old), "only the old text is there");
        Check.that(!EditorText.isAll(old.replace("Monday. ", "Monday."), "Dear Anna,\n" + old.replace("Monday. ", "Monday.\n"), "Other"), "a line break is lost in the end");
    }

    private static void words() {
        Check.eq("[A,  brand,  new,  note.]", EditorText.words("A brand new note.").toString(), "a word at a time");
        Check.eq(Arrays.asList(" And", "\n\nTwo", "  three\n").toString(),
                EditorText.words(" And\n\nTwo  three\n").toString().replace("three, \n", "three\n"), "the space goes with the next word");
        Check.eq("[]", EditorText.words("").toString(), "nothing");
        // Korean and Japanese run on without spaces, and an emoji is one piece.
        String[] texts = {"가나다라마바사아자차카타파하".repeat(5), "👨‍👩‍👧‍👦".repeat(9), "a\n\n\nb   c\t", "x".repeat(41)};
        for (String s : texts) {
            Check.eq(s, String.join("", EditorText.words(s)), "nothing is lost");
            for (String w : EditorText.words(s)) {
                Check.that(w.length() <= 40, "no long piece: " + w.length());
                Check.that(!Character.isLowSurrogate(w.charAt(0)) && w.charAt(0) != 0x200d, "no half of a character");
            }
        }
    }

    private static void sameField() {
        String draft = "Dear Anna,\n\nthe meeting moves  to Monday.\n\n- Rooms\n- Food\n\nBen";
        String shown = "Dear Anna,\nthe meeting moves to Monday.\nRooms\nFood\nBen";
        Check.that(EditorText.sameField(shown, draft, false), "blank lines, spaces and marks may be missing");
        Check.that(EditorText.sameField("1. Milk 2. Eggs", "Milk\n\nEggs", false), "so may a list's numbers");
        Check.that(!EditorText.sameField(shown, "The meeting", false), "the subject is another field");
        Check.that(!EditorText.sameField("Lunch on Friday", "Lunch", false), "also when the text begins like it");
        Check.that(!EditorText.sameField("Lunch", "", false) && !EditorText.sameField("", "Lunch", false), "an empty field is another one");
        Check.that(EditorText.sameField("", "\n", false), "both empty");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) sb.append("Line number ").append(Integer.toString(i, 36)).append(" of the note. ");
        String all = sb.toString(), start = all.substring(0, 2000), end = all.substring(all.length() - 3000);
        Check.that(EditorText.sameField(start, all, false) && EditorText.sameField(all, end, false), "a part of it");
        Check.that(!EditorText.sameField(start, "x".repeat(5000), false), "a long text without a common part");
        Check.that(EditorText.sameField(start, "x".repeat(5000), true), "unless both are cut");
    }

    /** What Monaco 0.58 gave the keyboard in Chromium 158, before and after a text was typed: one line, or without EditContext one word. */
    private static void inserted() {
        String[][] lines = {
            // before and after the cursor, typed, before and after the cursor then
            {"const a = 1;", "", "\n// one\n// two", "// two", "\n// one\n// two", "null"},
            {"// two", "\n// one\n// two", "\n// three\n// four", "// four", "\n// three\n// four\n// one\n// two", "null"},
            {"const", " a = 1;", "\n// one\n// two", "// two", " a = 1;\n// two a = 1;", "null"},
            {"const a = 1;", "", "\n// one\n", "", "\n// one\n", "null"},
            {"", "", "\n// one\n// two\n// 셋", "// 셋", "\n// one\n// two\n// 셋", "null"},
            {"\talert(\"Hello world!\");", "", "\n// one\n// two", "\t// two", "\n// one\n// two", "false"},
            {"const a = 1;", "", "\nif (a) {\n  b();\n}", "  }", "\nif (a) {\n  b();\n}", "false"},
            {"const a = 1;", "", " // x", "const a = 1; // x", " // x", "true"},
            {"const a = 1; // x", " // x", " y", "const a = 1; // x y", " y // x", "true"},
            {"const", " a = 1;", " q", "const q", " a = 1;1;", "true"},
            {"co", "nst q a = 1;1;", "foo", "cofoo", "nst q a = 1; 1;1;", "true"},
            {"const a = 1;", "", " foo(", "const a = 1; foo(", ") foo(", "false"},
            {"const a = 1; x", " x", " foo(", "const a = 1; x foo(", ") foo( x", "false"},
            {"", "", "foo(", "foo(", ")foo(", "false"},
            {"", "foo(\nfoo(", "foo(", "foo(", ")foo(foo(\nfoo(", "false"},
            // All of the text, with the cursor moved to its end or a space of another kind.
            {"let a;\nif (a) {", "", "\nfoo(", "let a;\nif (a) {\nfoo()", "", "false"},
            {"let a;\nif (a) {", "", " foo(", "let a;\nif (a) {\u00a0foo(", ")", "false"},
            {"let a;\nif (a) {", "", "\nb();", "let a;\nif (a) {\n    b();", "", "false"},
            {"let a;\nif (a) {", "", "\nb();\n", "let a;\nif (a) {\nb();\n\u00a0", "", "true"},
            {"let a;\nif (a) {", "", "\nfoo()", "let a;\nif (a) {\nfoo()", "", "true"},
            {"let a;", "", " thank", "let a; thank", " you all", "null"},
            {"let a;\nfoo(bar", ")", "(", "let a;\nfoo(bar(", "))", "false"},
            // One word. What the editor added is not to be seen there.
            {"", "", "\n// one\n// two", "two", "", "null"},
            {"const", "", "\n// one\n// two", "two", "", "null"},
            {"x", "", " y", "y", "", "null"},
            {"", "", " foo(", "", "", "null"},
            {"", "", "\n x", "x", "", "null"},
            {"y", "", "z", "yz", "", "true"},
            {"co", "nst", "foo", "cofoo", "nst", "true"},
            // Not from Monaco: the text did not arrive, went in without its line breaks or as another word, or the cursor stayed behind.
            {"const a = 1;", "", "\n// one\n// two", "const a = 1;", "", "false"},
            {"", "", "two words", "", "", "false"},
            {"", "", "two words", "twowords", "", "true"},
            {"", "", "teh", "the", "teh", "false"},
            {"Dear Anna", "", "\none\ntwo", "Dear Anna two", "", "false"},
            {"Dear Anna", "", "\none\ntwo", "Dear Anna\none\ntwo", "\n", "true"},
            {"Dear Anna", "", "\none\ntwo", "Dear Anna", "\none\ntwo", "true"},
            {"", "", "a\na", "a", "\na", "true"},
        };
        for (String[] l : lines) {
            Boolean is = EditorText.inserted(l[0], l[2], l[1], l[3], l[4], EditorText.around(l[0], l[2], l[1]), l[0] + l[1]);
            Check.eq(l[5], "" + is, String.join("|", l));
        }
    }

    private static void own() {
        String rest = "\n--\nBen Miller, Mill Lane 12, and all the others of the house";
        String[][] shown = {
            // before the cursor, typed, behind it, what shows now, what showed before
            {"a\nb", " foo(", "", "a\nb foo(", "a\nb", "NONE"},
            {"a\nb", " foo(", "", "a\nb foo()", "a\nb", "MARKS"},
            {"a\nb", " <p>", "", "a\nb <p></p>", "a\nb", "MARKS"},
            {"a\nb", " foo(", "", "a\nb foo( bar", "a\nb", "WORDS"},
            {"a\nb", " foo(", "", "a\nb foo(\n2 words", "a\nb\n2 words", "NONE"},
            {"a\nb", " foo(", "", "a\nb foo()\n2 words", "a\nb\n2 words", "MARKS"},
            {"a(", "b(", ")", "a(b()", "a()", "NONE"},
            {"a(", "b(", ")", "a(b())", "a()", "MARKS"},
            {"a", " foo(", rest, "a foo(" + rest + " more", "a" + rest, "NONE"},
            {"a", " foo(", rest, "a foo()" + rest, "a" + rest, "MARKS"},
            {"a", " foo", rest, "a foo bar" + rest, "a" + rest, "WORDS"},
            {"a\nb", " foo(", "", "a\nb", "a\nb", "UNSEEN"},
            {"", "((", "", "((", "", "NONE"},
            {"(", "(", "", "(((", "(", "NONE"}, // one more of the same: there is no telling
            {"", "", "", "", "", "UNSEEN"},
            // What the field shows further down changes with the text.
            {"a\nb", " foo(", "", "a\nb foo(" + rest + "6", "a\nb" + rest + "1", "NONE"},
            {"a\nb", " foo(", "", "a\nb foo()" + rest + "6", "a\nb" + rest + "1", "MARKS"},
            {"a\nb", " foo(", "", "a\nb foo(\nSaved *", "a\nb\nSaved", "NONE"},
            {"a\nb", " foo(", "", "a\nb foo(\nLine 10", "a\nb\nLine 1", "NONE"},
            {"a\nb", " foo(", "", "a\nb foo(\nLine 6", "a\nb\nLine 1", "WORDS"},
            {"a(", "(", ")", "a(())", "a()", "MARKS"},
            // An empty field that showed what belongs into it.
            {"", "foo(", "", "foo()", "Write (optional)", "MARKS"},
            {"", "foo(", "", "foo(", "Write (optional)", "NONE"},
            {"", "foo(", "", "foo(", "", "NONE"},
            {"", "<b>", "", "<b></b>", "such as <b>x</b>", "MARKS"},
            {"", "say \"hi", "", "say \"hi\"", "Say \"something\"", "MARKS"},
            {"", "foo", "", "foo*", "Name*", "WORDS"}, // it may have stood there all the time
            {"", "foo()", "", "foo())", "(optional)", "WORDS"},
            {"", "foo(", "", "foo(\n(none)", "\n(none)", "NONE"},
            {"", "foo(", "", "foo()\n(none)", "\n(none)", "MARKS"},
            {"", "foo(", "", "foo( Send (beta)", "Write Send (beta)", "NONE"},
            {"", "foo(", "", "1 foo()", "1 )", "NONE"},
        };
        String line = "word ".repeat(40) + "(";
        Check.eq("MARKS", "" + EditorText.own("if (x) {", "\n" + line, "", "  " + line, "\n" + line), "the indent of the only line there is");
        Check.eq("UNSEEN", "" + EditorText.own("if (x) {", "\n" + line, "", line, "\n" + line), "the same without one: the rest is not to be seen");
        Check.eq("MARKS", "" + EditorText.own("if (x) {", "\n" + line, "", line, ")\n" + line), "the copy has no bracket");
        String[][] indents = {
            // before the cursor, typed, what stands before the cursor now
            {"", "foo();", "  foo();", "MARKS"}, {"", "foo();", "\tfoo();", "MARKS"}, {"  ", "foo();", "    foo();", "MARKS"}, {"{\n", "foo();", "{\n  foo();", "MARKS"},
            {"{\n  ", "foo();\nbar();", "{\n    foo();\nbar();", "MARKS"}, {"{\n", " foo();", "{\n  foo();", "MARKS"},
            {"", "foo();", "foo();", "NONE"}, {"  ", "foo();", "  foo();", "NONE"}, {"  ", "foo();", "foo();", "NONE"}, {"{\n", "  foo();", "{\n  foo();", "NONE"},
            {"  ", "foo();", "\u00a0 foo();", "NONE"}, {"{\n\n  ", "foo();", "{\n  foo();", "NONE"},
            // The line was there before, and how it stands is not about the text.
            {"b", " foo", "  b foo", "NONE"}, {"{\nb", " foo", "{\n  b foo", "NONE"}, {"", "foo", "{\n  foo", "NONE"}, {"b", "  ", "b    ", "NONE"},
        };
        for (String[] l : indents) Check.eq(l[3], "" + EditorText.own(l[0], l[1], "", l[2], ""), String.join("|", l));
        String two = "foo();\nbar();";
        Check.eq("MARKS", "" + EditorText.atEnd("", two, "{\n  " + two, true), "the keyboard gets lines: the space is new");
        Check.eq("UNSEEN", "" + EditorText.atEnd("", two, "{\n  " + two, false), "it may get one word only: the space may be older");
        Check.eq("MARKS", "" + EditorText.atEnd("  ", two, "{\n    " + two, false), "a space was there, and now there are more");
        for (String[] l : new String[][] {{"", "{\n"}, {"", ""}, {"  ", "{\n  "}, {"  ", "{\n"}, {"b ", "{\n  let b "}, {"b", "{\n  b"}, {"{\n", "{\n"}}) {
            Check.eq("NONE", "" + EditorText.atEnd(l[0], two, l[1] + two, true), String.join("|", l));
        }
        for (String[] l : shown) Check.eq(l[5], "" + EditorText.added(l[0], l[1], l[2], l[3], l[4]), String.join("|", l));
    }

    private static void shows() {
        String before = "Dear Anna,\n\nthe meeting moves.", around = EditorText.around(before, "\n\nSee you there.", "");
        Check.that(EditorText.shows("Dear Anna,\nthe meeting moves.\nSee you there.\n", around), "spaces do not count");
        Check.that(!EditorText.shows("Dear Anna,\nthe meeting moves.", around), "nothing arrived");
        Check.that(!EditorText.shows("See you there.", around), "the old text is gone");
        Check.that(!EditorText.shows("Dear Anna, See you there. the meeting moves.", around), "at another place");
        around = EditorText.around("Dear Anna,\n\nthe meeting ", "", " today.");
        Check.that(EditorText.shows("Dear Anna,\nthe meeting  today.", around), "a part is gone");
        Check.that(!EditorText.shows("Dear Anna,\nthe meeting moves today.", around), "it is still there");
        String text = "0123456789".repeat(100) + "end";
        around = EditorText.around("old", text, "");
        Check.that(EditorText.shows(text.substring(850), around) && EditorText.shows(text.substring(900), around), "only the last lines are on screen");
        Check.that(!EditorText.shows("end", around), "too little to tell");
        // A line of dashes shows ten more of them before they are typed.
        String line = "-".repeat(60), more = "-".repeat(10);
        around = EditorText.around(line, more, "");
        Check.that(EditorText.shows(line, around) && !EditorText.shows(line, around, line + "\n"), "nothing changed");
        Check.that(EditorText.shows(line + more, around, line) && EditorText.shows(line, around, null), "it grew, or was not to change");
    }

    private static void place() {
        String before = "Dear Anna,\n\n", text = "see you there.", after = "\n--\nBen", around = EditorText.around(before, text, after);
        Check.eq(before.length(), EditorText.place(before + text + after, around, text, after), "where the text begins");
        Check.eq("Dear Anna,\n".length(), EditorText.place("Dear Anna,\nsee you there.\n--\nBen", around, text, after), "also when a blank line is not shown");
        Check.eq(-1, EditorText.place(before + after, around, text, after), "it is not there");
        around = EditorText.around("", "abc", "");
        Check.eq(0, EditorText.place("abc", around, "abc", ""), "the only text");
        // The text behind the cursor is only compared for a part of it.
        String rest = "0123456789".repeat(100);
        Check.eq(4, EditorText.place("one two" + rest, EditorText.around("one ", "two", rest), "two", rest), "before a long rest");
        Check.eq(rest.length(), EditorText.place(rest + "two", EditorText.around(rest, "two", ""), "two", ""), "behind a long text");
    }
}
