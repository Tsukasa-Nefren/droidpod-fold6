package main

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"testing"
	"time"
)

// A zone can only be set as main does it, before anything else runs: every
// timer reads time.Local, also one that an earlier test has left. So each zone
// gets a process of its own.
func TestPhoneZone(t *testing.T) {
	const script = `var d = new Date(Date.UTC(2026, 6, 23, 23, 30));
return [d.getTimezoneOffset(), d.getHours(), d.getDate(), new Date(2026, 6, 24, 8, 30) - d].join() + " " + d.toJSON();`
	if os.Getenv("DROIDPOD_TEST_CHILD") == "1" {
		time.Local = phoneZone(os.Getenv("DROIDPOD_TIME_ZONE"), os.Getenv("DROIDPOD_UTC_OFFSET_MIN"))
		app, _ := newScriptApp(t, nil)
		fmt.Printf("script says %v\n", runTestScript(t, app, fullCaller, script, nil)["result"])
		return
	}
	const home = "-540,8,24,0 2026-07-23T23:30:00.000Z"
	for _, c := range []struct{ name, minutes, want string }{
		{"Asia/Seoul", "540", home},
		{"Asia/Seoul", "", home},
		{"America/New_York", "-300", "240,19,23,46800000 2026-07-23T23:30:00.000Z"}, // summer time by itself
		{"GMT+09:00", "540", home},
		{"No/Such", "540", home},
		{"", "540", home},
		{"UTC", "0", "0,23,23,32400000 2026-07-23T23:30:00.000Z"},
		{"", "", ""},
		{"No/Such", "", ""},
		{"No/Such", "x", ""},
		{"No/Such", "5000", ""},
	} {
		loc := phoneZone(c.name, c.minutes)
		if (loc == nil) != (c.want == "") {
			t.Errorf("%s %s: %v", c.name, c.minutes, loc)
		}
		if loc == nil {
			continue
		}
		t.Run(c.name+" "+c.minutes, func(t *testing.T) {
			t.Parallel()
			cmd := exec.CommandContext(t.Context(), os.Args[0], "-test.run=^TestPhoneZone$")
			cmd.Env = append(os.Environ(), "DROIDPOD_TEST_CHILD=1", "DROIDPOD_TIME_ZONE="+c.name, "DROIDPOD_UTC_OFFSET_MIN="+c.minutes)
			out, err := cmd.CombinedOutput()
			if err != nil || !bytes.Contains(out, []byte("script says "+c.want+"\n")) {
				t.Errorf("%v, want %s: %s", err, c.want, out)
			}
		})
	}
}

// main itself takes the zone. It ends at a wrong mode, with a line of the log
// that begins with the local time.
func TestMainTakesThePhonesZone(t *testing.T) {
	if os.Getenv("DROIDPOD_TEST_CHILD") == "1" {
		main()
		return
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestMainTakesThePhonesZone$")
	cmd.Env = append(os.Environ(), "DROIDPOD_TEST_CHILD=1", "TS_MODE=none", "TS_STATE_DIR="+t.TempDir(),
		"DROIDPOD_TIME_ZONE=No/Such", "DROIDPOD_UTC_OFFSET_MIN=345")
	out, err := cmd.CombinedOutput()
	m := regexp.MustCompile(`(?m)^(\d{4}/\d\d/\d\d \d\d:\d\d:\d\d) MODE_ERROR=`).FindSubmatch(out)
	if err == nil || m == nil {
		t.Fatalf("%v: %s", err, bytes.TrimSpace(out))
	}
	at, err := time.ParseInLocation("2006/01/02 15:04:05", string(m[1]), time.FixedZone("", 345*60))
	if err != nil || time.Since(at).Abs() > time.Minute {
		t.Errorf("the log says %s, %v from now: %v", m[1], time.Since(at), err)
	}
}
