package main

import (
	"net/url"
	"strings"

	"golang.org/x/net/idna"
)

// isSelfHostURL reports whether a browser that opens raw ends up at DroidPod's own public host. SafeUrls.isOwnHost in the
// app reads an address the same way, and refuses other DroidPods of the tailnet too.
func (a *App) isSelfHostURL(raw string) bool {
	self := plainHost(hostOnly(a.publicBase))
	return self != "" && plainHost(addressHost(raw)) == self
}

// addressHost is the host in an address as it is written there, found the way a browser finds it: tabs and line breaks
// inside count for nothing, \ stands for /, http: and https: need no slashes, and without a scheme it begins with the host.
func addressHost(raw string) string {
	raw = strings.NewReplacer("\t", "", "\n", "", "\r", "", "\\", "/").Replace(raw)
	raw = strings.TrimFunc(raw, func(r rune) bool { return r <= ' ' })
	end := strings.IndexAny(raw, "/?#")
	if end < 0 {
		end = len(raw)
	}
	if scheme := strings.Index(raw, "://"); scheme >= 0 && scheme < end {
		raw = raw[scheme+3:]
	} else if name, rest, ok := strings.Cut(raw[:end], ":"); ok {
		if strings.EqualFold(name, "http") || strings.EqualFold(name, "https") {
			raw = raw[len(name)+1:]
		} else if rest == "" || rest[0] < '0' || rest[0] > '9' {
			return "" // mailto: and other links without a host; with a digit, a host and its port
		}
	}
	raw = strings.TrimLeft(raw, "/")
	if i := strings.IndexAny(raw, "/?#"); i >= 0 {
		raw = raw[:i]
	}
	raw = raw[strings.LastIndexByte(raw, '@')+1:]
	if !strings.HasPrefix(raw, "[") { // else an IPv6 address
		raw, _, _ = strings.Cut(raw, ":")
	}
	return raw
}

// webHosts maps a name the way browsers do (UTS 46), without the rules that only DNS has.
var webHosts = idna.New(idna.MapForLookup(), idna.StrictDomainName(false), idna.CheckHyphens(false), idna.BidiRule())

// sameHost undoes what idna keeps and a browser may not: the capital sharp s is ss there, and in older ones the small one
// too, which also drop the two joiners. HostNames in the app does the same.
var sameHost = strings.NewReplacer("\u00df", "ss", "\u1e9e", "ss", "\u200c", "", "\u200d", "")

// plainHost is the one form that all ways to write a host have in common, or "" for what is none.
func plainHost(host string) string {
	host, err := url.PathUnescape(host)
	if err != nil {
		return ""
	}
	if host, err = webHosts.ToASCII(sameHost.Replace(host)); err != nil {
		return ""
	}
	return strings.TrimRight(strings.ToLower(host), ".")
}
