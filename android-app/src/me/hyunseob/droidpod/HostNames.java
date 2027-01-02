package me.hyunseob.droidpod;

import java.io.ByteArrayOutputStream;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;

/** Host names the way a browser compares them: what it takes for one host has one form here. */
final class HostNames {
    private HostNames() {
    }

    /**
     * The plain form of a host: escapes decoded, characters that show nothing dropped, other forms of a letter, a digit or a
     * dot replaced by the plain one, international names in Punycode, lower case, no dot at the end. What no browser would
     * open comes back with what could be done, so that it still compares. Not for IPv6 addresses.
     */
    static String plain(String host) {
        String name = visible(Normalizer.normalize(visible(percentDecode(host)), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
        // The ideographic full stop and its half-width form. NFKC has made the full-width one plain.
        name = Normalizer.normalize(name, Normalizer.Form.NFKC).replace('\u3002', '.').replace('\uff61', '.');
        try {
            name = IDN.toASCII(name, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException | IndexOutOfBoundsException noHost) {
            // Such as an empty label, or one that is too long.
        }
        int end = name.length();
        while (end > 0 && name.charAt(end - 1) == '.') end--;
        return name.substring(0, end);
    }

    private static String visible(String s) {
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().filter(c -> !ignorable(c)).forEach(out::appendCodePoint);
        return out.toString();
    }

    /** What Unicode calls default ignorable: a browser drops it from a host, or refuses the host. */
    private static boolean ignorable(int c) {
        return c == 0x00ad || c == 0x034f || c == 0x061c || c == 0x115f || c == 0x1160 || c == 0x17b4 || c == 0x17b5
                || c >= 0x180b && c <= 0x180f || c >= 0x200b && c <= 0x200f || c >= 0x202a && c <= 0x202e
                || c >= 0x2060 && c <= 0x206f || c == 0x3164 || c >= 0xfe00 && c <= 0xfe0f || c == 0xfeff
                || c == 0xffa0 || c >= 0xfff0 && c <= 0xfff8 || c >= 0x1bca0 && c <= 0x1bca3
                || c >= 0x1d173 && c <= 0x1d17a || c >= 0xe0000 && c <= 0xe0fff;
    }

    /** Decodes the escapes as UTF-8. One that is none stays as it is written. */
    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            int hi = in[i] == '%' && i + 2 < in.length ? Character.digit((char) (in[i + 1] & 0xff), 16) : -1;
            int lo = hi < 0 ? -1 : Character.digit((char) (in[i + 2] & 0xff), 16);
            if (lo < 0) {
                out.write(in[i]);
                continue;
            }
            out.write(hi * 16 + lo);
            i += 2;
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
