package me.hyunseob.droidpod;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;

/**
 * Comparing and cutting up text for an editor that shows Android less than it
 * holds: a web page's field leaves out blank lines and marks, or every line
 * that is not on screen. Plain strings only, so it is tested without Android.
 */
final class EditorText {
    /** So many characters in a row are in two texts only when they are the same. */
    private static final int PROOF = 40;
    /** An app can take a longer piece for a paste. */
    private static final int PIECE = 20;

    private EditorText() {
    }

    /** Whether c shows as something. A line break an editor needs at the end, or one that a picture stands for, is no text. */
    private static boolean counts(char c) {
        return !Character.isWhitespace(c) && !Character.isSpaceChar(c) && !noWidth(c) && c != '\ufffc';
    }

    /** A space of any kind, but no line break. */
    private static boolean isSpace(char c) {
        return Character.getType(c) == Character.SPACE_SEPARATOR;
    }

    private static boolean noWidth(char c) {
        return c == '\u200b' || c == '\ufeff';
    }

    /** s without anything that shows as space, or as nothing. */
    static String bare(CharSequence s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            if (counts(s.charAt(i))) sb.append(s.charAt(i));
        }
        return sb.toString();
    }

    static boolean blank(CharSequence s) {
        return bare(s).isEmpty();
    }

    private static String letters(CharSequence s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) sb.append(s.charAt(i));
        }
        return sb.toString();
    }

    private static String head(String s) {
        return s.substring(0, Math.min(PROOF, s.length()));
    }

    private static String tail(String s) {
        return s.substring(Math.max(0, s.length() - PROOF));
    }

    /**
     * Whether an editor whose text is given can be the field that shows shown. Either may be only a part of
     * the text, and only letters count: a list's numbers, spaces and marks can be in one and not in the other.
     *
     * @param cut both are known to lack something, so that they need not have a part in common
     */
    static boolean sameField(CharSequence shown, CharSequence given, boolean cut) {
        if (blank(shown) || blank(given)) return blank(shown) && blank(given);
        String a = letters(shown), b = letters(given);
        if (a.length() < PROOF || b.length() < PROOF) {
            String s = a.length() < b.length() ? a : b, l = s == a ? b : a;
            return l.contains(s) && s.length() * 5 >= l.length() * 4;
        }
        return b.contains(head(a)) || b.contains(tail(a)) || a.contains(head(b)) || a.contains(tail(b)) || cut;
    }

    /**
     * What an editor shows once text stands between before and after: the end of it and a little of what is
     * around it, since the lines further up may not be on screen any more.
     */
    static String around(String before, String text, String after) {
        String b = bare(tail(before) + text), a = bare(after);
        return b.substring(Math.max(0, b.length() - 3 * PROOF)) + head(a);
    }

    /** Whether shown has the text of {@link #around}, or is a part of it because the editor shows no more. Spaces do not count. */
    static boolean shows(CharSequence shown, String around) {
        String a = bare(shown);
        return a.contains(around) || (a.length() >= 2 * PROOF && around.contains(a));
    }

    /** Where in shown the text begins that {@link #around} was made of, together with text and after; -1 when it is not in there. */
    static int place(CharSequence shown, String around, String text, String after) {
        int skip = bare(shown).lastIndexOf(around);
        if (skip < 0) return -1;
        skip = Math.max(0, skip + around.length() - head(bare(after)).length() - bare(text).length());
        for (int i = 0; i < shown.length(); i++) {
            if (counts(shown.charAt(i)) && skip-- == 0) return i;
        }
        return shown.length();
    }

    /** Whether two texts look the same. Spaces do not count. */
    static boolean same(CharSequence a, CharSequence b) {
        return bare(a).equals(bare(b));
    }

    /**
     * Where after begins in all, which ends with it. A page can have a space or a character without width at the cursor that is
     * gone once something is typed there, so what shows is counted, and before that only as much space as there is. A page can
     * also make another kind of space of one, and put a line break behind a picture at the very end.
     */
    static int start(CharSequence all, CharSequence after) {
        int i = all.length(), lead = 0;
        while (lead < after.length() && !counts(after.charAt(lead))) lead++;
        for (int j = after.length() - 1; j >= lead; j--) {
            if (!counts(after.charAt(j))) continue;
            while (i > 0 && !counts(all.charAt(i - 1))) i--;
            if (i == 0) return 0;
            i--;
        }
        if (lead > 0 && lead == after.length() && after.charAt(lead - 1) == '\ufffc') {
            while (i > 0 && all.charAt(i - 1) == '\n') i--;
        }
        for (int j = lead - 1; j >= 0; j--) {
            if (noWidth(after.charAt(j))) continue;
            while (i > 0 && noWidth(all.charAt(i - 1))) i--;
            if (i == 0 || all.charAt(i - 1) != after.charAt(j) && !(isSpace(all.charAt(i - 1)) && isSpace(after.charAt(j)))) break;
            i--;
        }
        while (i > 0 && noWidth(all.charAt(i - 1))) i--;
        return i;
    }

    /** Whether whole has part in it. Spaces do not count. */
    static boolean holds(CharSequence whole, CharSequence part) {
        return bare(whole).contains(bare(part));
    }

    /**
     * Whether shown is all of text with its line breaks, or a good part up to its end where an editor for code shows no more. Spaces
     * and blank lines do not count.
     *
     * @param was what was there before: the same again is no such part, also when text ends with it
     */
    static boolean isAll(CharSequence shown, CharSequence text, CharSequence was) {
        String a = bare(shown), b = bare(text);
        return (a.equals(b) || a.length() >= 2 * PROOF && b.endsWith(a) && !same(shown, was)) && keepsLines(shown, text);
    }

    /** Whether there is a line break in shown wherever text has one, for a shown that is text or its end. It may have more of them. */
    private static boolean keepsLines(CharSequence shown, CharSequence text) {
        int i = shown.length() - 1, j = text.length() - 1;
        for (boolean first = true; ; first = false) {
            boolean is = false, has = false;
            for (; i >= 0 && !counts(shown.charAt(i)); i--) is |= shown.charAt(i) == '\n';
            for (; j >= 0 && !counts(text.charAt(j)); j--) has |= text.charAt(j) == '\n';
            if (i < 0 || j < 0) return true;
            if (has && !is && !first) return false;
            i--;
            j--;
        }
    }

    /**
     * {@link #shows} for a text that may repeat itself, such as a line of dashes: it can have the new part
     * in it before that is typed.
     *
     * @param was what the same editor showed before, or null when no difference can be expected
     */
    static boolean shows(CharSequence shown, String around, CharSequence was) {
        return shows(shown, around) && (was == null || !same(shown, was));
    }

    /**
     * Whether text is in where the cursor was. An editor for code gives the keyboard only the line of the cursor, or only the word there,
     * and the line can have a copy of what was typed behind it, which is in no document.
     *
     * @param before what the editor gave before the cursor right before text was typed, and after what it gave behind it
     * @param seen what it gives before the cursor now, and behind what it gives behind it
     * @param around what {@link #around} makes of the first three
     * @param was see {@link #shows}
     * @return null when what the editor gives is as it should be, and the rest of text is not to be seen
     */
    static Boolean inserted(String before, String text, String after, String seen, String behind, String around, CharSequence was) {
        String whole = before + text, last = text.substring(text.lastIndexOf('\n') + 1);
        boolean copy = !behind.equals(after) && isCopy(behind, text, after), rest = copy || behind.equals(after);
        // What else comes behind the cursor is from the editor, such as a closing bracket.
        if (seen.equals(whole)) return rest || head(bare(behind)).equals(head(bare(after)));
        boolean word = behind.equals(after) && isWord(before + after) && isWord(seen) && endsWithWord(whole, seen);
        boolean begins = bare(whole).startsWith(bare(seen)), line = false;
        if (text.indexOf('\n') >= 0 && seen.indexOf('\n') < 0) {
            // Nothing but the last line stands before the cursor, and perhaps an indent.
            line = !begins || same(seen, last);
            if (line && (word || rest && seen.equals(last))) return null;
        }
        // What is in the copy only says nothing of the document.
        boolean other = copy ? line || !begins : line && !same(seen + behind, whole + after);
        if (!other && shows(seen + behind, around, was)) return true;
        return word ? null : false;
    }

    /** Whether behind is what follows the cursor in its line, and then the end of what stood there before the editor made one line of it. */
    private static boolean isCopy(String behind, String text, String after) {
        String all = text + after;
        if (behind.length() != all.length()) return false;
        int same = 0;
        while (same < after.length() && behind.charAt(same) == after.charAt(same)) same++;
        return behind.startsWith(all.substring(same), same);
    }

    private static boolean isWord(String s) {
        return s.chars().noneMatch(Character::isWhitespace);
    }

    /** Whether word, which can be none, is what stands at the end of s as a word. */
    private static boolean endsWithWord(String s, String word) {
        int from = s.length() - word.length();
        return s.endsWith(word) && from > 0 && !Character.isLetterOrDigit(s.charAt(from - 1));
    }

    /** text in the pieces a keyboard would send: a word at a time, with the space or line break before it. */
    static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        BreakIterator characters = BreakIterator.getCharacterInstance();
        characters.setText(text);
        int start = 0;
        for (int i = 1; i < text.length(); i++) {
            boolean word = Character.isWhitespace(text.charAt(i)) && !Character.isWhitespace(text.charAt(i - 1));
            if (!word && (i - start < PIECE || LongText.inside(text, i, characters))) continue;
            out.add(text.substring(start, i));
            start = i;
        }
        if (start < text.length()) out.add(text.substring(start));
        return out;
    }
}
