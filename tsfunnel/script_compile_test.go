package main

import (
	"strconv"
	"strings"
	"testing"
	"time"
)

// The engine works constants out before the script runs, where no time limit counts.
func TestScriptsWithTooMuchToPrepareAreRefused(t *testing.T) {
	app, b := newScriptApp(t, nil)
	for name, code := range map[string]string{
		"or":         "return " + strings.Repeat("0||", 20) + "0",
		"and":        "return " + strings.Repeat("1&&", 20) + "1",
		"coalesce":   "return " + strings.Repeat("null??", 20) + "0",
		"inside":     "const f = (x = " + strings.Repeat("0||", 20) + "0) => x; return 1",
		"mixed":      "return " + strings.Repeat("!(", 20) + "0" + strings.Repeat("||0)", 20),
		"power":      "return 3n ** 3000000n",
		"shift":      "return 1n << 9000000n",
		"both ways":  "return 1n >> (0n - 9000000n)",
		"worked out": "return 2n ** (3000n * 3000n)",
		"an error":   "let a; return " + strings.Repeat("(", 26) + "typeof (1n + 1) && a" + strings.Repeat(") || 0", 26),
		"no value":   "let a; return " + strings.Repeat("(", 26) + "void (1n + 1) ?? a" + strings.Repeat(") || 0", 26),
		"never used": "let a; return 1 || a[3n ** 3000000n]",
		"long power": "return 9n ** 99999999n",
		"minus two":  "return (-2n) ** 9000000n",
		"small base": "return (2n ** 60n + 2n - 2n ** 60n) ** 9000000n",
		"back left":  "return 2n >> -99999999n",
		"far left":   "return -2n << 9000000n",
		"twice back": "return 2n << -(-9000000n)",
	} {
		t.Run(name, func(t *testing.T) {
			out := runTestScript(t, app, fullCaller, "globalAction(\"home\");\n"+code, nil)
			if out["ok"] != false || out["error_code"] != "script_syntax_error" ||
				!strings.Contains(out["error"].(string), "constant calculations") || !strings.Contains(out["hint"].(string), "Nothing ran") {
				t.Fatalf("not refused: %v", out)
			}
		})
	}
	if n := len(b.list()); n != 0 {
		t.Fatalf("%d calls reached the phone", n)
	}
}

// What people write has many more parts than that, but little to work out.
func TestScriptsWithOrdinaryConstantsAreNotRefused(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	for name, tc := range map[string]struct {
		code string
		want any
	}{
		"many choices":      {"const a = 199; return " + choices(200), true},
		"many names":        {"let a, b = 7; return " + strings.Repeat("a || ", 300) + "b", 7.0},
		"many conditions":   {"const a = 1; return " + strings.Repeat("a === 1 && ", 300) + "a", 1.0},
		"true at the start": {"const a = 1; return true && " + strings.Repeat("a && ", 50) + "a", 1.0},
		"empty default":     {"let a; return '' || " + strings.Repeat("a || ", 50) + "'x'", "x"},
		"null at the start": {"let a; return null ?? " + strings.Repeat("a ?? ", 50) + "'x'", "x"},
		"few constants":     {"return 0 || '' || false || null || 0 || '' || false || null || 5", 5.0},
		"long text":         {"return (''" + strings.Repeat("\n + 'a line of a longer text\\n'", 700) + ").length", 700 * 24.0},
		"long sum":          {"let n = 1; return " + strings.Repeat("n + ", 2000) + "n", 2001.0},
		"big numbers":       {"return String(((1n << 64n) - 1n) & (2n ** (64n - 1n)))", "9223372036854775808"},
		"bigger number":     {"return String(2n ** 4096n).length", 1234.0},
		"small bases":       {"return String(0n ** 2n + 1n ** 9000000n)", "1"},
		"minus one":         {"return String([(-1n) ** 9000000n, (-1n) ** 9000001n, (3n - 4n) ** 9000001n, (~0n) ** 9000000n])", "1,-1,-1,1"},
		"zero":              {"return String([0n ** 9000000n, (5n % 5n) ** 9000000n, 0n << 9000000n, (1n >> 9n) << (9000000n / 1n), (1n << 9000n) ** 0n])", "0,0,0,0,1"},
		"to the right":      {"return String([2n >> 9000000n, -2n >> 9000000n, 1024n >> 9n, -1025n >> 9n])", "0,-1,2,-3"},
		"less than nothing": {"return String([2n << -9n, -2n << -9000000n, 1024n << -9n, 2n >> -9n])", "0,-1,2,1024"},
		"long to the right": {"return String([(1n << 100000n) >> 99999n, (1n << 100000n) << -9000000n])", "2,0"},
		"only an error":     {"try { return 2n ** -9000000n } catch (e) { return e.name }", "RangeError"},
		"kinds of values":   {"let a; return typeof 1n && typeof 'x' && void 0 || " + strings.Repeat("a || ", 50) + "'x'", "x"},
		"keys":              {"const a = {b: {c: 7}}; return a['b']['c'] + " + strings.Repeat("a['b']['c'] * ", 300) + "0", 7.0},
		"count at run time": {"const n = 9000000n; const f = x => x << 9000000n; return String(n)", "9000000"},
		"time":              {"return 24 * 60 * 60 * 1000", 86400000.0},
		"evaluated code":    {"const a = 2; return eval('a + 1 || 0') + Function('b', 'return b * 2 || 0')(5) + new Function('return 0 || 0 || 3')()", 16.0},
	} {
		t.Run(name, func(t *testing.T) {
			if out := runTestScript(t, app, fullCaller, tc.code, nil); out["ok"] != true || out["result"] != tc.want {
				t.Fatalf("got %v, want %v", out, tc.want)
			}
		})
	}
}

func choices(n int) string {
	var all []string
	for i := range n {
		all = append(all, "a === "+strconv.Itoa(i))
	}
	return strings.Join(all, " || ")
}

// A saved script was written down earlier and goes the same way.
func TestASavedScriptIsPreparedWithinTheSameBounds(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	app.setScriptPolicy(scriptPolicyFull, false)
	save := func(name, code string) {
		t.Helper()
		if text, isErr := callTool(t, app, withCaller(t.Context(), fullCaller), "phone_scripts",
			map[string]any{"action": "save", "name": name, "code": code}); isErr {
			t.Fatal(text)
		}
	}
	save("plain", "return eval('args.n * 2') || 0")
	save("large", "return "+strings.Repeat("0||", 20)+"0")
	text, _ := callTool(t, app, withCaller(t.Context(), fullCaller), "phone_run_script", map[string]any{"name": "plain", "args": map[string]any{"n": 21}})
	if out := decode(t, text); out["ok"] != true || out["result"] != 42.0 {
		t.Fatalf("an ordinary saved script: %v", out)
	}
	text, _ = callTool(t, app, withCaller(t.Context(), fullCaller), "phone_run_script", map[string]any{"name": "large"})
	if out := decode(t, text); out["error_code"] != "script_syntax_error" {
		t.Fatalf("a saved script with too much to prepare: %v", out)
	}
}

// The estimate has to keep up with the engine: what it lets through is ready soon.
func TestWhatIsLetThroughIsPreparedSoon(t *testing.T) {
	for name, code := range map[string]string{
		"chain": "return " + strings.Repeat("0||", 18) + "0",
		"sum":   "return a" + strings.Repeat("+a", 5000),
		"signs": "return " + strings.Repeat("- ", 5000) + "0",
		"power": "return String(3n ** 600000n)",
		"keys":  "return {" + strings.Repeat("[1n << 100000n]: 0,", 50) + "}",
	} {
		start := time.Now()
		if _, err := compileScript("(function(){" + code + "})()"); err != nil {
			t.Errorf("%s: %v", name, err)
		}
		// About a third of a second without the race detector, and some times that with it on a busy computer.
		if took := time.Since(start); took > 20*time.Second {
			t.Errorf("%s took %s", name, took)
		}
	}
}
