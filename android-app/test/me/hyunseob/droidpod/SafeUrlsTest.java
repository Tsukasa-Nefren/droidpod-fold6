package me.hyunseob.droidpod;

final class SafeUrlsTest {
    static void run() {
        String[] good = {
            "https://login.tailscale.com/a/1a2B3c4D5e",
            "https://login.tailscale.com/admin/dns",
            "https://tailscale.com/kb/1223/funnel",
            "HTTPS://Login.Tailscale.com/a/abc",
        };
        for (String u : good) Check.that(SafeUrls.isTailscale(u), "must be accepted: " + u);

        String[] bad = {
            null, "", "login.tailscale.com/a/abc",
            "http://login.tailscale.com/a/abc",
            "https://login.tailscale.com.evil.example/a/abc",
            "https://evil.example/login.tailscale.com/a/abc",
            "https://eviltailscale.com/a/abc",
            "https://login.tailscale.com@evil.example/a/abc",
            "https://user:pw@login.tailscale.com/a/abc",
            "https://login.tailscale.com:8443/a/abc",
            "https://login.tailscale.com/a/abc\nhttps://evil.example/",
            "https://login.tailscale.com\\@evil.example/",
            "https://login.tailscale.com /a/abc",
            "intent://login.tailscale.com/#Intent;scheme=https;end",
            "javascript:alert(1)//.tailscale.com",
            "file:///data/data/me.hyunseob.droidpod/shared_prefs/droidpod.xml",
            "content://me.hyunseob.droidpod/x",
        };
        for (String u : bad) Check.that(!SafeUrls.isTailscale(u), "must be refused: " + u);
        Check.eq("", SafeUrls.tailscaleOrEmpty("https://evil.example/"), "tailscaleOrEmpty drops other links");

        String[][] logged = {
            {"TS_LOGIN_URL=https://login.tailscale.com/a/1a2B3c4D5e", "TS_LOGIN_URL=[hidden]"},
            {"TS_NEEDS_LOGIN=https://control.example/a/1a2B", "TS_NEEDS_LOGIN=[hidden]"},
            {"FUNNEL_HELP_URL=https://login.tailscale.com/f/funnel?node=nAbC", "FUNNEL_HELP_URL=https://login.tailscale.com/[hidden]"},
            {"[tsnet] or go to: HTTPS://Login.tailscale.com/a/1a2B, or https://login.tailscale.com/a/3c4D now",
                "[tsnet] or go to: HTTPS://Login.tailscale.com/[hidden] or https://login.tailscale.com/[hidden] now"},
        };
        for (String[] l : logged) Check.eq(l[1], SafeUrls.forLog(l[0]), "a sign-in link stays out of the log");
        for (String l : new String[] {"", "TS_ONLINE", "TS_OFFLINE=needs_login", "MCP_URL=https://droidpod.tail1234.ts.net/mcp",
                "see https://tailscale.com/s/dns-fight", "dial https://controlplane.tailscale.com: timeout", "[MCP] tools/list"}) {
            Check.eq(l, SafeUrls.forLog(l), "the rest of the log stays as it is");
        }

        String own = "https://droidpod.tail1234.ts.net/mcp";
        String[] ownPages = {
            "https://droidpod.tail1234.ts.net/manage",
            "https://DroidPod.Tail1234.TS.net./approve?id=x",
            "http://droidpod.tail1234.ts.net:443/oauth/authorize",
            "https://user@droidpod.tail1234.ts.net/",
            "https://evil.example@droidpod.tail1234.ts.net/manage",
            "https:\\\\droidpod.tail1234.ts.net\\manage",
            "https://droid\tpod.tail1234.ts.net/manage",
            "https://droidpod%2Etail1234.ts.net/manage",
            "//droidpod.tail1234.ts.net/manage",
            "droidpod.tail1234.ts.net/manage",
            "  https://droidpod.tail1234.ts.net/  ",
            "https:droidpod.tail1234.ts.net/manage",
            "https:droidpod.tail1234.ts.net/manage?u=https://example.com",
            "//droidpod.tail1234.ts.net/manage?u=https://example.com",
            "https://droidpod\u3002tail1234\u3002ts\u3002net/manage",
            "https://droidpod%EF%BC%8Etail1234.ts.net/manage",
            "https://droid\u00adpod.tail1234.ts.net/manage",
            "https://droid%C2%ADpod.tail1234.ts.net/manage",
            "https://x@\uff44roid%70od\uff61tail1234.ts.net:443/manage",
            "https://\ud835\udc1droidpod.tail1234.ts.net/manage",
            "https://droidpod.tail1234.t\u017f.net/manage",
            "https://droidpod.tail1234.ts.net\u3002/manage",
        };
        for (String u : ownPages) Check.that(SafeUrls.isOwnHost(u, own), "own page must be refused: " + u);
        String[] others = {
            "https://example.com/droidpod.tail1234.ts.net",
            "https://droidpod.tail1234.ts.net.evil.example/",
            "https://other.tail1234.ts.net/manage",
            "https://example.com/?u=https://droidpod.tail1234.ts.net",
            "mailto:me@droidpod.tail1234.ts.net",
            "droidpod.tail1234.ts.net.evil.example/?u=https://droidpod.tail1234.ts.net",
            "example.com/?u=https://droidpod.tail1234.ts.net/manage",
            "https://dr\u043eidpod.tail1234.ts.net/", // a Cyrillic letter: another host
            "https://droidpod-tail1234.ts.net/",
            "https://droidpodx.tail1234.ts.net.example.com/",
            "https://xn--droidpod-.tail1234.ts.net/",
            "https://%zz/",
            "https://%/",
            "https:///",
            "https:",
            "https://..",
            "how to reach droidpod.tail1234.ts.net",
            "",
            null,
        };
        for (String u : others) Check.that(!SafeUrls.isOwnHost(u, own), "not an own page: " + u);
        Check.that(!SafeUrls.isOwnHost("https://example.com/", ""), "no own URL yet: nothing is own");
        String mine = "https://droidpod-fold6.tail1234.ts.net/mcp";
        for (String u : new String[] {"https://droidpod.tail1234.ts.net/scripts", "https://DroidPod-1.tail1234.ts.net",
                "https:droidpod.tail1234.ts.net/scripts", "https://\uff44roidpod\u3002tail1234.ts.net/"}) {
            Check.that(SafeUrls.isOwnHost(u, mine), "another DroidPod's page must be refused: " + u);
        }
        for (String u : new String[] {"https://nas.tail1234.ts.net/", "https://droidpod.tail9.ts.net/", "https://droidpod.example.com/",
                "https://droidpod/", "droidpod"}) {
            Check.that(!SafeUrls.isOwnHost(u, mine), "nothing of this tailnet's DroidPods: " + u);
        }
        // What people open every day, in all the ways an address is written, and links into apps.
        for (String u : new String[] {"https://www.google.com/search?q=droidpod.tail1234.ts.net", "http://192.168.0.1/", "http://192.168.0.10:8080/a",
                "http://localhost:3000/", "http://127.0.0.1:8123/", "http://[::1]:3000/", "http://[fe80::1%25wlan0]/", "https://user:pw@example.com:8443/a?b#c",
                "https://\ud55c\uae00.\ud55c\uad6d/", "https://xn--bj0bj06e.xn--3e0b707e/", "https://b\u00fccher.example/", "https://a_b.example.com/",
                "https://example.com/%ED%95%9C%EA%B8%80", "https://ts.net/", "https://tail1234.ts.net/", "https://login.tailscale.com/a/1",
                "tel:01012345678", "geo:37.5665,126.9780?q=cafe", "mailto:a@example.com", "sms:010", "market://details?id=com.example",
                "kakaotalk://open", "nmap://route/public?dlat=37.5", "spotify:track:1", "about:blank", "\ub0a0\uc528"}) {
            Check.that(!SafeUrls.isOwnHost(u, own) && !SafeUrls.isOwnHost(u, mine), "an ordinary address: " + u);
        }
        Check.eq("xn--bj0bj06e.xn--3e0b707e", SafeUrls.hostOf("https://\ud55c\uae00.\ud55c\uad6d/"), "an international name in its plain form");
        Check.eq("[::1]", SafeUrls.hostOf("http://[::1]:3000/"), "an IPv6 address");
    }
}
