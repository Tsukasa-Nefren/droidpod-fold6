# 폴드6 확인 실행 목록

PC의 에이전트가 DroidPod MCP 도구로 실제 폴드6에서 차례로 돌리는 목록입니다. 기준은 `duet/integration-next`의 181576a이고, 1.0.16(7a976b5) 뒤에 바뀐 것을 봅니다.

- **1부**는 에이전트 혼자 합니다. 위험이 큰 수정부터 놓았습니다.
- **2부**는 폰 주인의 손이 필요합니다.
- 아래의 "기대하는 답"은 코드와 시험에서 나온 값입니다. 이 목록으로 실제 폰을 돌려 본 적은 아직 없습니다. 무엇을 어디까지 돌려 봤는지는 [여기서 돌려 본 것](#여기서-돌려-본-것)에 있습니다.
- `duet/take-page`(3518bba)는 181576a에 들어 있지 않아 그 브랜치의 확인 12개를 뺐습니다. 같은 페이지에서 다시 넘겨받기, `phone_release`가 초대를 거두는 것, 브라우저 하나만 로그아웃하기, PIN 없는 잠금 화면 열기가 그것입니다.
- 2027년 1월 2일 12시 29분에 `duet/integration-next`가 f49d0d6으로 나아갔습니다. `duet/take-page`와 `duet/small-ports`가 거기에 들어 있고, 두 브랜치의 확인은 이 목록에 없습니다. f49d0d6을 깔아도 1부는 쓸 수 있습니다. 모든 호출과 스크립트가 f49d0d6의 서버에서도 똑같이 통과했습니다.

## 시작하기 전에 폰 주인이 할 일

1. 181576a를 빌드해서 지금 앱 위에 깝니다. 같은 키로 서명해야 설정과 페어링이 남습니다. 1.0.16 APK는 보관합니다.

   ```sh
   git fetch origin && git checkout --detach 181576a
   (cd tsfunnel && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o libtsfunnel.so .)
   cd android-app
   EDITION=fold6 KEYSTORE_PATH=... KEYSTORE_PASS=... KEY_ALIAS=... KEY_PASS=... ./build.sh
   adb install -r build/droidpod.apk
   ```

   속도까지 비교하려면 깔기 전에 지금 앱에서 A17을 먼저 돌려 둡니다.
2. PC에서 이 브랜치를 받아 시험 페이지를 엽니다. 폴더의 페이지만 나가며, 확인이 끝나면 Ctrl+C로 끕니다. 공용 Wi-Fi에서는 아래의 USB 방법을 씁니다.

   ```sh
   git fetch origin && git worktree add ../phone-checks origin/duet/phone-checks
   cd ../phone-checks
   python3 -m http.server 8008 --directory fold6-pages   # Windows: py -m http.server 8008 --directory fold6-pages
   ```
3. 폰이 페이지에 닿는 길을 고르고, 그 주소를 에이전트에게 알려 줍니다. 아래에서 `<기준 주소>`가 이것입니다.
   - **같은 Wi-Fi:** `http://<PC의 IPv4 주소>:8008`. 방화벽이 물으면 개인 네트워크만 허용합니다.
   - **USB:** `adb reverse tcp:8008 tcp:8008`을 실행하고 `http://localhost:8008`을 씁니다. 끝나면 `adb reverse --remove tcp:8008`로 풉니다.
4. 폰의 브라우저로 `<기준 주소>/index.html`을 한 번 엽니다. "이 글이 보이면 폰이 PC의 페이지에 닿은 것입니다."가 보이면 됩니다. 그 탭은 닫습니다.
5. 폰을 펼쳐서 잠금을 풀고 충전기에 꽂습니다. 화면 자동 꺼짐을 10분으로 늘립니다.
6. DroidPod에서 접근성 서비스와 알림 접근 권한을 켜고, 설정 → 스크립트 → 정책을 "실행은 자유, 저장은 승인"으로 둡니다. 보호하는 앱에 삼성 인터넷, Chrome, 설정, 시계, 계산기가 있으면 그 확인은 `blocked_app`으로 끝납니다.
7. 기본 브라우저를 삼성 인터넷으로 둡니다. 1부를 마치면 Chrome으로 바꿔 A1~A8을 한 번 더 돌립니다.
8. 도는 동안 폰을 만지지 않습니다. 다 끝나면 페이지를 내보내던 명령을 끄고, 화면 자동 꺼짐과 기본 브라우저를 되돌립니다.

## 에이전트가 지킬 것

- 1부는 A0부터 순서대로 합니다. A0이 다르면 시작하지 말고 폰 주인에게 말합니다.
- 시험 페이지와, 각 항목에 적힌 앱만 씁니다. 사용자의 탭을 누르거나 닫지 않습니다. 메시지, 파일, 계정, 클립보드를 건드리지 않고 `phone_update`를 부르지 않습니다.
- 결과에는 항목 번호와 답만 적습니다. 사용자의 탭 제목이나 화면의 글은 옮기지 않습니다.
- 답이 `unknown`이면 같은 입력을 다시 보내지 않습니다. `phone_status`의 `last_actions`와 화면을 보고, 그 항목을 실패로 적습니다.
- `owner_control`이나 `paused`가 나오면 폰 주인이 멈춘 것입니다. 거기서 멈추고 기다립니다.
- `app_slow`, `busy`, `screen_off`로 끝난 항목은 원인이 없어진 뒤 한 번만 다시 합니다.
- 스크립트는 한 번에 1분 안팎 걸립니다. 클라이언트가 그 전에 호출을 끊으면 `args`의 `rounds`나 `seconds`를 줄입니다.
- 스크립트의 답은 `result`에 있고 `result.pass`가 판정입니다. `false`면 `result` 전체를 남깁니다.

### 정리 스크립트

"정리"라고 적힌 곳에서 부릅니다. 제목이 "F6 시험"으로 시작하는 탭이 앞에 있을 때만 `back`으로 닫고, 다른 탭이 보이면 멈춥니다.

`phone_script`, `args`: `{}`

```js
// 정리: 제목이 "F6 시험"인 탭이 앞에 있을 때만 back을 눌러 닫는다. 다른 탭이 보이면 바로 멈춘다.
const ours = () => { try { return exists({text_regex: "^F6 시험", class: "WebView"}); } catch (e) { return false; } };
const web = ours() ? status().foreground_package : null;
let closed = 0;
while (web && closed < 12) {
  if (!ours()) {
    // 탭을 닫으면 홈 화면이 나올 수 있다. 브라우저를 다시 열어 남은 시험 탭이 있는지 본다.
    if (status().foreground_package === web) break;
    openApp(web, {return_tree: false, settle: "normal"});
    sleep(1000);
    if (!ours()) break;
  }
  sleep(700);
  if (!ours()) continue;
  globalAction("back", {return_tree: false, settle: "normal"});
  closed++;
  sleep(1000);
}
return {backs: closed, left: ours(), front: status().foreground_package};
```

`left`가 `false`면 됩니다. `true`면 같은 스크립트를 한 번 더 돌립니다. 그래도 남으면 그대로 두고 폰 주인에게 알립니다.

### 결과 적는 표

| 항목 | 브라우저, 화면 | 통과 / 실패 / 못 함 | 답 (`result` 또는 `error_code`) |
| --- | --- | --- | --- |
| A1 line | 삼성 인터넷, 펼침 | | |

# 1부. 에이전트 혼자 할 수 있는 것

스크립트 항목의 호출은 모두 `phone_script`입니다. `code`에는 그 항목의 코드 블록을 그대로, `args`에는 적힌 값을 넣고 `timeout_ms`는 120000으로 합니다. `되돌리기`가 "정리"면 위의 정리 스크립트를 부릅니다.

## A0. 시작해도 되는지

- **호출:**
  1. `phone_status {}`
  2. `phone_open_url {"url": "<기준 주소>/index.html"}`
- **기대하는 답:**
  1. `accessibility_enabled: true`, `screen_on: true`, `is_locked: false`, `notification_listener_enabled: true`, `issues`에 막는 것이 없음, `scripts.effective_policy`가 `run_approve_save`나 `full`. `panel`은 `inner`(펼침)나 `cover`(접음)이니 적어 둡니다.
  2. 트리에 "이 글이 보이면 폰이 PC의 페이지에 닿은 것입니다."
  3. 도구 목록에서 `phone_click`의 입력에 `raw`가 있습니다. 버전 이름이 1.0.16 그대로라서 새 앱인지는 이것으로 압니다.
- **실패로 볼 답:** `raw`가 없으면 옛 앱이거나 클라이언트가 옛 도구 목록을 들고 있는 것입니다. 클라이언트를 다시 연결하고 한 번 더 봅니다. 페이지가 안 열리면 `<기준 주소>`나 방화벽이 잘못된 것입니다.
- **되돌리기:** 정리

## A1. 여러 줄이 한 번만 들어가고, 편집기가 바꾼 글을 맞다고 하지 않는지

- **고친 커밋:** 15398df, 32818e4, 2b04183, f8103d2
- **준비:** 없음. 시험 편집기에만 넣습니다.
- **호출:** 아래 코드를 `args`만 바꿔 세 번 부릅니다.
  1. `{"base": "<기준 주소>", "mode": "line"}`: 괄호를 자동으로 닫고, 지금 줄만 알려 주는 편집기 (Monaco와 비슷함)
  2. `{"base": "<기준 주소>", "mode": "area"}`: 괄호를 자동으로 닫는 글 칸
  3. `{"base": "<기준 주소>", "mode": "chat"}`: 줄바꿈 키가 전송인 채팅 입력칸. 보낸 횟수만 세고 어디로도 보내지 않습니다.
- **기대하는 답:** `pass: true`. 모든 `cases`에서 `right: true`, `sent: 0`. 괄호가 닫힌 경우의 `value_matches`는 `false`이고, `line`에서는 `null`도 맞습니다.
- **실패로 볼 답:** `right: false`면 `got`에 실제로 들어간 글이 있습니다. 같은 글이 두 번 있으면 가장 먼저 알려야 합니다. 괄호가 닫혔는데 `value_matches: true`, `chat`에서 `sent`가 1 이상, `outcome: "unknown"`도 실패입니다.
- **되돌리기:** 정리

```js
// A1. 여러 줄이 한 번만 들어가는지, 편집기가 바꾼 글을 맞다고 하지 않는지
const START = "first();\n  second();\nthird();";
const AT = {at_cursor: true}, END = {append: true, ime_fallback: true};
const CASES = {
  line: [
    ["여러 줄, 들여 쓴 줄 끝", "second();", "\nbar();\n", AT, "first();\n  second();\nbar();\n\nthird();", [null, true]],
    ["세 줄과 한글", "first();", "\n// one\n// two\n// 셋", AT, "first();\n// one\n// two\n// 셋\n  second();\nthird();", [null, true]],
    ["괄호가 닫힘", "first();", " foo(", AT, "first(); foo()\n  second();\nthird();", [false, null]],
    ["한 낱말", "first();", " x", AT, "first(); x\n  second();\nthird();", [true, null]],
    ["맨 뒤에 두 줄", "first();", "\nfour();\nfive();", END, START + "\nfour();\nfive();", [true, null]]
  ],
  area: [
    ["여러 줄", "third();", "\nbar();\n", AT, null, [true]],
    ["괄호가 닫힘", "third();", " foo(", AT, null, [false]],
    ["전체 바꾸기", "third();", "one;\ntwo;", {}, "one;\ntwo;", [true]]
  ],
  chat: [
    ["세 줄, 보내지 않음", "", "첫 줄\n둘째 줄\n셋째 줄", AT, "첫 줄\n둘째 줄\n셋째 줄", [true]]
  ]
}[args.mode];
const truth = () => JSON.parse(readField({text_regex: "^TRUTH "}, {max_chars: 20000}).slice(6));
const count = (all, part) => all.split(part).length - 1;

openUrl(args.base + "/editor.html?mode=" + args.mode, {return_tree: false, settle: "normal"});
wait({text_regex: "^TRUTH "}, {timeout_ms: 10000});
const out = [];
for (const [name, line, text, opts, want, allowed] of CASES) {
  click("다시 시작", {return_tree: false, settle: "normal"});
  sleep(700);
  // 커서가 있는 줄은 숨은 글 칸에도 같은 글이 있어서, 그려진 줄의 자리를 누른다.
  const spots = args.mode === "line" ? find({text: line, editable: false}).matches.filter(m => m.text.trim() === line) : find({class: "EditText", within: {class: "WebView"}}).matches;
  const b = spots[0].bounds;
  click({x: Math.round((b[0] + b[2]) / 2), y: Math.round((b[1] + b[3]) / 2)}, {return_tree: false, settle: "normal"});
  sleep(700);
  const r = type(Object.assign({text: text, return_tree: false}, opts));
  sleep(700);
  const t = truth();
  // area에서는 누른 자리에 따라 커서가 달라지므로 넣은 글이 한 번만 있는지 본다.
  const whole = want === null ? count(t.text, text.trim()) === 1 : t.text === want;
  const lie = r.value_matches === true && allowed.indexOf(true) < 0;
  const item = {name: name, right: whole && t.sent === 0, value_matches: r.value_matches, method: r.method, sent: t.sent};
  item.pass = item.right && !lie && allowed.indexOf(r.value_matches) >= 0;
  if (!item.pass) item.got = t.text;
  out.push(item);
}
return {check: "A1", mode: args.mode, pass: out.every(c => c.pass), cases: out};
```

## A2. 가려진 자리와 raw 탭

- **고친 커밋:** 839368e
- **준비:** 삼성 키보드가 화면 아래에 붙어 있어야 합니다. 떠 있는 키보드면 결과를 쓰지 않습니다.
- **호출:** `{"base": "<기준 주소>"}`
- **기대하는 답:** `pass: true`. 보통 탭과 `raw` 탭이 "칸 5"를 한 번씩 누르고, `raw`를 길게 누르기, 두 번 누르기, 글로 고르기, `window`와 함께 쓰면 모두 `invalid_args`입니다. 마지막으로 본 화면에 키보드가 없었다면 키보드 자리는 두 가지 탭 모두 `obscured`이고, 화면을 다시 본 뒤에는 한 글자가 들어갑니다.
- **실패로 볼 답:** `keyboard.typed_then`이 0보다 크면 보지 않은 키보드를 누른 것입니다. `raw`의 탭 수가 둘 이상이어도 실패입니다. `keyboard: null`이면 키보드가 안 뜬 것이니 "못 함"으로 적습니다.
- **되돌리기:** 정리

```js
// A2. raw 탭과 가려진 자리. 시험 페이지와 그 위의 키보드만 누른다.
const truth = () => JSON.parse(readField({text_regex: "^TRUTH "}).slice(6));
const code = f => { try { const r = f(); return r.outcome || "sent"; } catch (e) { return e.code; } };
const quiet = {return_tree: false, settle: "normal"};
openUrl(args.base + "/tap.html", quiet);
wait({text_regex: "^TRUTH "}, {timeout_ms: 10000});
const b = find("칸 5").matches[0].bounds, x = Math.round((b[0] + b[2]) / 2), y = Math.round((b[1] + b[3]) / 2);
const start = truth().taps;
const plain = code(() => click({x: x, y: y}, quiet)); sleep(300);
const one = truth();
const raw = code(() => click({x: x, y: y, raw: true}, quiet)); sleep(300);
const two = truth();
const refused = [
  code(() => click({x: x, y: y, raw: true, double_click: true}, quiet)),
  code(() => click({x: x, y: y, raw: true, long_click: true}, quiet)),
  code(() => click({text: "칸 5", raw: true}, quiet)),
  code(() => click({x: x, y: y, raw: true, window: status().foreground_package}, quiet))
];
// 키보드 자리는, 마지막으로 본 화면에 키보드가 있었을 때만 눌린다. raw도 같다. 눌린 글쇠는 시험 페이지의 글자 칸에만 들어간다.
const keyboard = () => status().windows.filter(w => w.type === "ime")[0];
const openKeyboard = () => { click({class: "EditText", within: {class: "WebView"}}, {return_tree: false}); sleep(1500); };
const blind = opts => { // 키보드가 없는 화면을 본 다음, 키보드가 떴다는 답을 받기 전에 누른다
  if (keyboard()) globalAction("back", quiet);
  read();
  openKeyboard();
  return code(() => click(opts, quiet));
};
openKeyboard();
const ime = keyboard();
let keys = null;
if (ime) {
  const k = ime.bounds, at = {x: Math.round(k[0] + (k[2] - k[0]) * 0.25), y: Math.round(k[1] + (k[3] - k[1]) * 0.5)};
  const was = truth().typed;
  keys = {plain: blind(at), raw: blind(Object.assign({raw: true}, at))};
  keys.typed_then = truth().typed - was;
  read(); // 이제 키보드가 뜬 화면을 봤다
  keys.press = code(() => click(at, quiet));
  sleep(300);
  keys.typed = truth().typed - was;
  globalAction("back", quiet);
}
return {
  check: "A2",
  pass: plain === "sent" && raw === "sent" && one.taps === start + 1 && two.taps === start + 2 && two.button === "칸 5" && refused.every(c => c === "invalid_args")
    && keys !== null && keys.plain === "obscured" && keys.raw === "obscured" && keys.typed_then === 0 && keys.press === "sent" && keys.typed === 1,
  plain: plain, raw: raw, button: two.button, refused: refused, keyboard: keys
};
```

## A3. 목록을 읽을 때 빠진 줄을 말없이 넘기지 않는지

- **고친 커밋:** 0630101
- **준비:** 없음
- **호출:** 아래 코드를 다섯 번 부릅니다. 페이지의 줄은 모두 84개입니다.
  1. `{"base": "<기준 주소>", "mode": "more", "rounds": 3}`: 끝에 닿으면 늘어남
  2. `{"base": "<기준 주소>", "mode": "self", "rounds": 3}`: 저절로 늘어남
  3. `{"base": "<기준 주소>", "mode": "up", "rounds": 3}`: 위로 읽는 동안 위에 붙음
  4. `{"base": "<기준 주소>", "mode": "still", "rounds": 3}`: 움직이지 않음
  5. `{"base": "<기준 주소>", "mode": "banner", "rounds": 3}`: 배너가 계속 돌아감
- **기대하는 답:** `pass: true`이고 모든 `rounds`에서 `silent_loss: false`. `still`과 `banner`에서는 `rows: 84`, `rows_skipped: false`, `reached_end: true`여야 합니다.
- **실패로 볼 답:** `silent_loss: true`. `missing`에 있는 줄이 빠졌는데 `rows_skipped`로 알리지 않은 것입니다. `still`이나 `banner`에서 `rows_skipped: true`가 되풀이되면 헛경고입니다. `more`, `self`, `up`에서 가끔 나오는 `rows_skipped: true`는 정직한 답이니 횟수만 적습니다.
- **되돌리기:** 정리

```js
// A3. 목록을 읽을 때 빠진 줄을 말없이 넘기지 않는지. 줄은 001부터 084까지다.
const up = args.mode === "up", first = up ? "줄 084" : "줄 001";
const end = Date.now() + (args.seconds || 40) * 1000;
const out = [];
openUrl(args.base + "/feed.html?mode=" + args.mode, {return_tree: false, settle: "normal"});
do {
  if (out.length) click("다시 시작", {return_tree: false, settle: "normal"});
  wait(first, {timeout_ms: 10000});
  sleep(500);
  const from = Date.now();
  const r = readList({direction: up ? "up" : "down", max_scrolls: 30, max_items: 300});
  const rows = r.items.map(i => /^줄 (\d{3})/.exec(i.text || "")).filter(Boolean).map(m => Number(m[1]));
  const seen = new Set(rows), low = Math.min(...rows), high = Math.max(...rows), missing = [];
  // 끝까지 읽었다고 하면 84줄이 모두 있어야 하고, 아니면 읽은 사이에 빈 곳이 없어야 한다.
  for (let n = r.reached_end ? 1 : low; n <= (r.reached_end ? 84 : high); n++) if (!seen.has(n)) missing.push(n);
  out.push({
    rows: seen.size, twice: rows.length - seen.size, missing: missing, reached_end: r.reached_end, stopped_by: r.stopped_by,
    rows_skipped: r.rows_skipped === true, scrolls: r.scrolls, ms: Date.now() - from,
    silent_loss: missing.length > 0 && r.rows_skipped !== true
  });
} while (out.length < (args.rounds || 3) && Date.now() < end);
return {check: "A3", mode: args.mode, pass: out.every(r => !r.silent_loss && r.rows > 0), full: out.filter(r => r.rows === 84).length, rounds: out};
```

## A4. 아주 긴 글에서 못 본 것을 "사라졌다"고 하지 않는지

- **고친 커밋:** 269e3c5, e11303a, 92cd8c3
- **준비:** 없음
- **호출:** `{"base": "<기준 주소>"}`
- **기대하는 답:** `pass: true`. 12만 자 글의 끝에 있는 낱말을 `gone`으로 기다리면 `code: "partly_read"`이고, 그 글이 가질 수 없는 클래스를 함께 주면 바로 `answer: true`입니다. 6만 자 글은 `read.same: true`, 곧 끝까지 똑같이 읽힙니다.
- **실패로 볼 답:** `gone.answer: true`(아직 있는 글을 사라졌다고 함), `there.answer: false`(있는 글을 없다고 함), `read.same: false`
- **되돌리기:** 정리

```js
// A4. 아주 긴 글에서 못 본 것을 "사라졌다", "없다"고 하지 않는지
const tell = f => { const t = Date.now(); try { return {answer: f(), ms: Date.now() - t}; } catch (e) { return {code: e.code, hint: e.hint, ms: Date.now() - t}; } };
openUrl(args.base + "/long.html?kind=one&size=120000", {return_tree: false, settle: "normal"});
wait({text_regex: "^TRUTH "}, {timeout_ms: 10000});
sleep(1000);
const gone = tell(() => waitGone("F6TAIL", {timeout_ms: 2000}));
const other = tell(() => waitGone({text: "F6TAIL", class: "Button"}, {timeout_ms: 4000}));
const there = tell(() => exists("F6TAIL"));

openUrl(args.base + "/long.html?kind=one&size=60000", {return_tree: false, settle: "normal"});
wait({text_regex: "^TRUTH .*60000"}, {timeout_ms: 10000});
const want = JSON.parse(readField({text_regex: "^TRUTH "}).slice(6));
let text = "", part;
do {
  part = readField({text_regex: "^바람0 나무1 "}, {max_chars: 20000, offset: text.length});
  text += part;
} while (part.length === 20000 && text.length < 200000);
let sum = 0;
for (let i = 0; i < text.length; i++) sum = (sum * 31 + text.charCodeAt(i)) % 1000003;
const whole = text.length === want.length && sum === want.sum;
return {
  check: "A4", pass: gone.answer !== true && there.answer !== false && other.answer === true && other.ms < 2500 && whole,
  gone: gone, other: other, there: there, read: {length: text.length, want: want.length, same: whole}
};
```

## A5. 기다리기가 글을 놓치거나 너무 일찍 끝나지 않는지

- **고친 커밋:** b0efa5b, 9984c2e, 269e3c5
- **준비:** 없음
- **호출:** `{"base": "<기준 주소>", "rounds": 2, "seconds": 45}`
- **기대하는 답:** `pass: true`. `late_ms`는 글이 나타나거나 사라진 때부터 답까지 걸린 시간입니다. 보통 몇백 ms이고 Chrome은 조금 더 걸릴 수 있습니다.
- **실패로 볼 답:** `leave`나 `flicker`에서 `late_ms`가 음수면 사라지기 전에 사라졌다고 한 것입니다. `appear`나 `brief`가 `wait_timeout`이면 나타난 글을 놓친 것입니다. `late_ms`가 늘 2000을 넘으면 `pass`와 상관없이 적습니다.
- **되돌리기:** 정리

```js
// A5. 기다리기: 나타난 글을 놓치지 않는지, 사라지기 전에 사라졌다고 하지 않는지
const ACTS = {
  appear: ["늦게 나타나기", () => wait("나타난 글", {timeout_ms: 8000})],
  brief: ["잠깐 나타나기", () => wait("잠깐 글", {timeout_ms: 8000})],
  leave: ["사라지기", () => wait({text_gone: "불러오는 중"}, {timeout_ms: 8000})],
  flicker: ["깜박이다 사라지기", () => wait({text_gone: "깜박이는 글"}, {timeout_ms: 8000})],
  edge: ["막판 단추", () => wait({text: "막판 단추 나옴", clickable: true}, {timeout_ms: 3000})]
};
const truth = () => JSON.parse(readField({text_regex: "^TRUTH "}).slice(6));
const end = Date.now() + (args.seconds || 40) * 1000, out = [];
openUrl(args.base + "/late.html", {return_tree: false, settle: "normal"});
wait({text_regex: "^TRUTH "}, {timeout_ms: 10000});
let n = truth().n;
for (let round = 0; round < (args.rounds || 2) && Date.now() < end; round++) for (const name of args.acts || Object.keys(ACTS)) {
  const [button, waiting] = ACTS[name], goes = name === "leave" || name === "flicker";
  click({text_regex: "^" + button + "$"}, {return_tree: false});
  if (goes) wait(name === "leave" ? "불러오는 중" : "깜박이는 글", {timeout_ms: 3000});
  const from = Date.now();
  let code = "matched";
  try { waiting(); } catch (e) { code = e.code; }
  const at = Date.now();
  for (let i = 0; i < 30 && truth().n === n; i++) sleep(300);
  const t = truth();
  n = t.n;
  const when = goes ? t.off : t.on, r = {act: name, code: code, late_ms: at - when};
  // 막판 단추는 기다림이 끝나기 0.5초 전까지 나왔을 때만 놓친 것으로 본다.
  const due = name !== "edge" || when <= from + 2500;
  r.pass = code === "matched" ? at >= when : !due;
  out.push(r);
}
return {check: "A5", pass: out.length > 0 && out.every(r => r.pass), runs: out};
```

## A6. 긴 페이지에서 화면 밖의 글을 "없다"로 끝내지 않는지

- **고친 커밋:** e11303a, 9984c2e, 92cd8c3, 0fdb148
- **준비:** 없음. 문단이 3,000개인 페이지라 여는 데 몇 초 걸립니다.
- **호출:** `{"base": "<기준 주소>"}`
- **기대하는 답:** `pass: true`. 끝에 있는 글은 열 번 모두 찾거나 `hint`가 붙습니다. `until_text`는 그 글까지 가고, 반대쪽으로 찾으면 위로 가 보라고 합니다. 짧은 페이지에 없는 글은 힌트 없이 0개이고 `exists`는 `false`입니다.
- **실패로 볼 답:** `each`에서 `false`인 것. `far`가 `false`면 있는 글을 힌트 없이 0개라고 한 것입니다.
- **되돌리기:** 정리

```js
// A6. 긴 페이지에서 찾기가 화면 밖의 글을 "없다"로 끝내지 않는지
const look = q => { const t = Date.now(), f = find(q); return {count: f.count, hint: f.hint, truncated: f.truncated === true, ms: Date.now() - t}; };
const go = (kind, ready) => { openUrl(args.base + "/long.html?kind=" + kind, {return_tree: false, settle: "normal"}); wait(ready, {timeout_ms: 10000}); sleep(1000); };
const scrollTo = o => { try { const r = scroll(Object.assign({return_tree: false}, o)); return {found: r.found, scrolls: r.scrolls, reached_end: r.reached_end === true, hint: r.hint}; } catch (e) { return {found: false, code: e.code, reached_end: e.code === "reached_end", error: String(e.message), hint: e.hint}; } };

go("paras", "F6HEAD");
const far = [];
for (let i = 0; i < 10; i++) far.push(look("F6END"));
const down = scrollTo({direction: "down", until_text: "F6END", max_scrolls: 30});
const wrongWay = scrollTo({direction: "down", until_text: "F6HEAD", max_scrolls: 3});
const back = scrollTo({direction: "up", until_text: "F6HEAD", max_scrolls: 30});

go("below", "앞 문단 1");
const slow = look({text_regex: "x+F6Y"});

go("short", "짧은 문단 1");
const none = look("F6NONE"), not = exists("F6NONE");

const pass = {
  far: far.every(f => f.count === 0 ? !!f.hint : f.count === 1),
  down: down.found === true,
  wrongWay: wrongWay.found === false && /up/.test((wrongWay.error || "") + (wrongWay.hint || "")),
  back: back.found === true,
  slow: slow.count === 0 && !slow.truncated && /down/.test(slow.hint || ""),
  short: none.count === 0 && !none.hint && !none.truncated && not === false
};
return {check: "A6", pass: Object.keys(pass).every(k => pass[k]), each: pass, far: far[0], far_ms: far.map(f => f.ms), down: down, wrongWay: wrongWay, back: back, slow: slow, none: none};
```

## A7. 한 화면에 다 볼 수 없을 만큼 칸이 많을 때

- **고친 커밋:** 9984c2e, 92cd8c3
- **준비:** 펼친 화면에서 합니다. 커버 화면에는 2,000개가 다 들어가지 않을 수 있습니다.
- **호출:** `{"base": "<기준 주소>"}`
- **기대하는 답:** `pass: true`. 없는 글을 찾으면 0개와 함께 `truncated: true`와 `hint`가 오고, `exists`는 `partly_read`입니다. 기다리기도 같은 말을 하며 2초에 한 번 더 볼 시간 안에 끝납니다.
- **실패로 볼 답:** `exists.answer: false`, 또는 `truncated` 없이 0개. 단, `find.truncated`가 `false`이고 나머지 답이 모두 "없다"로 같으면, 브라우저가 화면에 보이는 칸만 내준 것일 수 있습니다. 그때는 `phone_get_tree {"only_interactive": false, "max_nodes": 300}`의 답과 함께 "못 함"으로 적습니다.
- **되돌리기:** 정리

```js
// A7. 한 화면에 칸이 2600개일 때, 다 보지 못했다고 말하는지
const tell = f => { const t = Date.now(); try { return {answer: f(), ms: Date.now() - t}; } catch (e) { return {code: e.code, hint: e.hint, truncated: (e.result || {}).truncated === true, ms: Date.now() - t}; } };
openUrl(args.base + "/many.html", {return_tree: false, settle: "normal"});
wait({text_regex: "^F6 시험", class: "WebView"}, {timeout_ms: 10000});
sleep(1500);
const t = Date.now(), f = find({text_regex: "^F6NONE$"}), found = {count: f.count, truncated: f.truncated === true, hint: f.hint, ms: Date.now() - t};
const not = tell(() => exists("F6NONE"));
const byDesc = tell(() => wait({desc: "F6NONE"}, {timeout_ms: 2000}));
const byRegex = tell(() => wait({text_regex: "^F6NONE$"}, {timeout_ms: 2000}));
const told = r => r.code === "wait_timeout" && r.truncated && !!r.hint || r.code === "app_slow";
const pass = {
  find: found.count === 0 && found.truncated && !!found.hint,
  exists: not.code === "partly_read" || not.code === "app_slow",
  byDesc: told(byDesc), byRegex: told(byRegex),
  // 2초에 한 번 더 보는 시간까지
  time: byDesc.ms <= 2000 + 2 * found.ms + 1500 && byRegex.ms <= 2000 + 2 * found.ms + 1500
};
return {check: "A7", pass: Object.keys(pass).every(k => pass[k]), each: pass, find: found, exists: not, byDesc: byDesc, byRegex: byRegex};
```

## A8. 키보드를 닫자마자 찾는 글을 지나치지 않는지

- **고친 커밋:** 0fdb148
- **준비:** 없음. 원래 확인은 Claude Duet의 설정 화면이었는데, 같은 모양의 시험 페이지로 바꿨습니다.
- **호출:** `{"base": "<기준 주소>", "rounds": 10, "seconds": 45}`
- **기대하는 답:** `pass: true`, `keyboard_opened: true`. `near_without_scroll`은 대부분이 밀지 않고 찾았다는 뜻으로 `10/10`에 가까워야 합니다.
- **실패로 볼 답:** `found: false`가 하나라도 있음. `keyboard_opened: false`면 키보드가 안 뜬 것이니 "못 함"입니다.
- **되돌리기:** 정리

```js
// A8. 키보드를 닫자마자 찾는 글을 지나치지 않는지
const end = Date.now() + (args.seconds || 45) * 1000, out = [];
openUrl(args.base + "/keys.html", {return_tree: false, settle: "normal"});
wait("보통 줄 1", {timeout_ms: 10000});
for (const text of ["가려진 줄", "먼 줄"]) for (let i = 0; i < (text === "먼 줄" ? 2 : args.rounds || 10) && Date.now() < end; i++) {
  scroll({direction: "up", max_scrolls: 25, return_tree: false});
  click({class: "EditText", within: {class: "WebView"}}, {return_tree: false, settle: "normal"});
  for (let k = 0; k < 10 && !status().ime_visible; k++) sleep(200);
  const open = status().ime_visible;
  globalAction("back", {return_tree: false});
  const r = scroll({until_text: text, return_tree: false});
  out.push({text: text, keyboard: open, found: r.found === true, scrolls: r.scrolls, max_scrolls_reached: r.max_scrolls_reached === true});
}
const near = out.filter(r => r.text === "가려진 줄");
return {check: "A8", pass: near.length > 0 && out.every(r => r.found), keyboard_opened: out.every(r => r.keyboard), near_without_scroll: near.filter(r => r.scrolls === 0).length + "/" + near.length, runs: out};
```

## A9. 화면이 필요 없는 스크립트가 화면을 잡지 않는지

- **고친 커밋:** d85ff65, a9fefe0, 024e13a, 9984c2e
- **준비:** `phone_release {}`를 먼저 부릅니다. 다른 에이전트가 쓰고 있지 않아야 합니다.
- **호출:** `{"seconds": 20}`. 없는 앱 이름으로 알림을 걸러서 사용자의 알림은 읽지 않습니다.
- **기대하는 답:** `pass: true`. `held: 0`, `gone: "notification_gone"`.
- **실패로 볼 답:** `held`가 1 이상이면 알림만 읽는 스크립트가 화면을 잡은 것이라 다른 에이전트가 막힙니다. `held_before: true`면 준비를 다시 하고 돌립니다. 없는 알림을 연 뒤에도 화면이 비었는지는 스크립트가 끝난 바로 다음에 `phone_status {}`로 봅니다. `screen_lease`에 `mine: true`가 있으면 실패입니다.
- **되돌리기:** 없음

```js
// A9. 화면이 필요 없는 스크립트가 화면을 잡지 않는지. 알림은 없는 앱 이름으로 걸러서 내용을 읽지 않는다.
const mine = () => { const l = status().screen_lease; return !!l && l.mine === true; };
const before = mine(), end = Date.now() + (args.seconds || 20) * 1000, held = [];
let loops = 0, items = 0;
while (Date.now() < end) {
  items += notifications({package_filter: "f6.no.such.app", limit: 1}).notifications.length;
  held.push(mine());
  loops++;
  sleep(1000);
}
// 이미 없는 알림을 여는 것도 화면을 잡은 채로 남으면 안 된다.
let gone = null;
try { notificationAction({notification_key: "f6-no-such-key", action: "open", return_tree: false}); } catch (e) { gone = e.code; }
return {check: "A9", pass: !before && held.every(h => !h) && items === 0 && gone === "notification_gone", held_before: before, held: held.filter(Boolean).length, loops: loops, gone: gone};
```

## A10. 화면 분할에서 기다리기와 경계선 누르기

- **고친 커밋:** b0efa5b, 15398df
- **준비:** 화면을 나누지 않은 상태에서 시작합니다. 설정 앱을 옆에 띄우지만 밀기만 하고 누르지 않습니다.
- **호출:** `{"base": "<기준 주소>"}`
- **기대하는 답:** `pass: true`. `gone.code: "matched"`이고 `gone.late_ms`가 0 이상, `divider: "obscured"`. `restored: true`면 분할도 풀렸습니다.
- **실패로 볼 답:** `gone.late_ms`가 음수(사라지기 전에 끝남), `divider: "sent"`(경계선 자리를 눌러 버림). `split`이 `true`가 아니면 이 브라우저나 화면에서 나눌 수 없는 것이니 "못 함"입니다.
- **되돌리기:** `restored: false`면 `phone_global_action {"action": "home"}`을 부르고 폰 주인에게 분할 화면이 남았다고 알립니다. 그다음 정리.

```js
// A10. 화면 분할: 창을 정한 기다리기와 찾기, 경계선 가까이 누르기. 끝나면 분할을 풀고 시험 페이지만 남긴다.
const quiet = {return_tree: false, settle: "normal"}, out = {check: "A10"};
const truth = w => JSON.parse(readField({text_regex: "^TRUTH "}, {window: w}).slice(6));
openUrl(args.base + "/late.html", quiet);
wait({text_regex: "^TRUTH "}, {timeout_ms: 10000});
const web = status().foreground_package;
const s = openApp("com.android.settings", {beside: web, return_tree: false});
out.split = s.split;
if (s.split !== true) return Object.assign(out, {pass: false, note: "화면이 나뉘지 않았다"});
sleep(1000);
const halves = status().windows.filter(w => w.type === "app");
const pane = halves.filter(w => w.package === web)[0].bounds, other = halves.filter(w => w.package !== web)[0].bounds;

// 1. 옆 앱이 움직이는 동안에도 글이 정말 사라진 뒤에 끝나야 한다.
click({text_regex: "^깜박이다 사라지기$"}, {window: web, return_tree: false});
wait("깜박이는 글", {window: web, timeout_ms: 3000});
scroll({direction: "down", window: "com.android.settings", return_tree: false});
let code = "matched";
try { wait({text_gone: "깜박이는 글"}, {window: web, timeout_ms: 8000}); } catch (e) { code = e.code; }
const at = Date.now();
sleep(1500);
out.gone = {code: code, late_ms: at - truth(web).off};

// 2. 경계선은 그냥 누르면 거절된다. 설정 쪽에는 아무것도 누르지 않는다.
status();
const side = pane[0] !== other[0], gap = side ? [Math.round((Math.min(pane[2], other[2]) + Math.max(pane[0], other[0])) / 2), Math.round((pane[1] + pane[3]) / 2)]
  : [Math.round((pane[0] + pane[2]) / 2), Math.round((Math.min(pane[3], other[3]) + Math.max(pane[1], other[1])) / 2)];
try { out.divider = click({x: gap[0], y: gap[1]}, quiet).outcome; } catch (e) { out.divider = e.code; }

// 3. 설정 쪽 끝으로 경계선을 끌어 분할을 끝낸다.
const size = status().screen_size, first = side ? other[0] < pane[0] : other[1] < pane[1];
drag({x1: gap[0], y1: gap[1], x2: side ? (first ? 2 : size[0] - 3) : gap[0], y2: side ? gap[1] : (first ? 2 : size[1] - 3), duration_ms: 2000, return_tree: false});
sleep(1500);
const apps = status().windows.filter(w => w.type === "app");
out.after = apps.map(w => w.package + " " + w.slot);
out.restored = apps.length === 1 && apps[0].package === web;
out.pass = out.gone.code === "matched" && out.gone.late_ms >= 0 && out.divider === "obscured";
return out;
```

## A11. 삼성 인터넷의 탭 목록이 끝까지 움직이는지

- **고친 커밋:** 9dfa735
- **준비:** 펼친 화면, 탭 20개 이상. 적어도 탭을 새로 열지 않습니다. 탭을 누르거나 닫지 않고 목록을 밀기만 하며, 제목은 답에 나오지 않습니다.
- **호출:** `{}`
- **기대하는 답:** `pass: true`, `enough: true`. 머리글이 접히는 첫 한두 번 뒤에 `down`이 `scrolls: 1`씩 가고, 마지막에 `reached_end: true`입니다.
- **실패로 볼 답:** `pass: false`. 특히 `down`에 `moved: false`인데 `reached_end: false`인 것은 고치기 전의 증상입니다. `pass: null`이나 `enough: false`는 탭 목록이 안 열렸거나 탭이 적은 것이니 "못 함"입니다.
- **되돌리기:** 스크립트가 목록을 맨 위로 올리고 닫습니다. `pass: null`이면 아무것도 더 누르지 말고 폰 주인에게 알립니다.

```js
// A11. 삼성 인터넷의 탭 목록이 끝까지 움직이는지. 탭을 누르거나 닫지 않고, 제목은 답에 넣지 않는다.
const opts = {return_tree: false, settle: "normal"};
const step = o => { try { const r = scroll(Object.assign({settle: "normal"}, o)); return {moved: r.moved !== false, scrolls: r.scrolls, reached_end: r.reached_end === true, found: r.found}; } catch (e) { return {moved: false, scrolls: 0, reached_end: e.code === "reached_end", code: e.code}; } };
openApp("com.sec.android.app.sbrowser", opts);
click({res_id: "action_tabs"}, opts);
sleep(1000);
// 웹페이지가 그대로 보이면 탭 목록이 열리지 않은 것이다. 그때 back을 누르면 사용자의 탭이 닫힐 수 있으므로 여기서 끝낸다.
const inTabs = () => !exists({class: "WebView"});
if (!inTabs()) return {check: "A11", pass: null, note: "탭 목록이 열리지 않았다"};
const down = [], up = [];
for (let i = 0; i < 40; i++) { const r = step({direction: "down"}); down.push(r); if (r.reached_end || !r.moved) break; }
for (let i = 0; i < 40; i++) { const r = step({direction: "up"}); up.push(r); if (r.reached_end || !r.moved) break; }
const list = readList({max_scrolls: 30, max_items: 300});
// 아래쪽 탭 하나의 제목으로 찾아간다. 제목은 이 스크립트 안에만 있다.
const named = list.items.filter(i => i.text && i.text.length > 5);
let search = null;
if (named.length > 20) {
  step({direction: "up", max_scrolls: 30});
  search = step({direction: "down", until_text: named[named.length - 2].text.split(" | ")[0].slice(0, 60), max_scrolls: 30});
}
step({direction: "up", max_scrolls: 30});
if (inTabs()) globalAction("back", opts);
const last = a => a[a.length - 1];
return {
  check: "A11", enough: down.length >= 4, // 거짓이면 탭이 적어 이 확인은 뜻이 없다
  pass: last(down).reached_end && last(up).reached_end && list.reached_end === true && (search === null || search.found === true),
  down: down, up: up.length, rows: list.count, stopped_by: list.stopped_by, search: search && search.found
};
```

## A12. 머리글이 접히는 보통 목록은 전처럼 가는지

- **고친 커밋:** 9dfa735
- **준비:** 없음. 밀기만 하고 누르지 않습니다.
- **호출:**
  1. `{}`: Android 설정
  2. `{"app": "com.sec.android.app.myfiles"}`: 내 파일의 첫 화면. 파일 이름은 답에 나오지 않습니다.
- **기대하는 답:** `pass: true`. `down`이 한 번에 `scrolls: 1`씩 가고 끝에서 `reached_end: true`, `rows_skipped: false`.
- **실패로 볼 답:** 설정에서 `pass: false`. 내 파일의 첫 화면이 짧아 첫 `down`부터 `moved: false`면 볼 것이 없으니 "못 함"입니다.
- **되돌리기:** `phone_global_action {"action": "home"}`

```js
// A12. 머리글이 접히는 보통 목록(설정)은 전처럼 한 번에 한 걸음씩 가는지. 화면을 밀기만 하고 아무것도 누르지 않는다.
const step = o => { try { const r = scroll(Object.assign({settle: "normal"}, o)); return {moved: r.moved !== false, scrolls: r.scrolls, reached_end: r.reached_end === true}; } catch (e) { return {moved: false, scrolls: 0, reached_end: e.code === "reached_end", code: e.code}; } };
const app = args.app || "com.android.settings";
openApp(app, {start_page: app === "com.android.settings", return_tree: false, settle: "normal"});
wait({package: app}, {timeout_ms: 5000});
sleep(500);
const down = [], up = [];
for (let i = 0; i < 25; i++) { const r = step({direction: "down"}); down.push(r); if (r.reached_end || !r.moved) break; }
for (let i = 0; i < 25; i++) { const r = step({direction: "up"}); up.push(r); if (r.reached_end || !r.moved) break; }
const list = readList({max_scrolls: 30});
const texts = list.items.map(i => i.text).filter(Boolean);
step({direction: "up", max_scrolls: 25});
const last = a => a[a.length - 1];
return {
  check: "A12", app: app, pass: last(down).reached_end && last(up).reached_end && list.reached_end === true && down.every(r => r.reached_end || r.scrolls === 1),
  down: down, up: up.length, rows: list.count, twice: texts.length - new Set(texts).size, scrolls: list.scrolls, rows_skipped: list.rows_skipped === true
};
```

## A13. 기본 앱에서 없는 것을 없다고 답하는지

- **고친 커밋:** 92cd8c3, 269e3c5, e11303a, b0efa5b
- **준비:** 없음. 설정, 시계, 계산기를 열어 보기만 합니다. 폰 주인이 매일 쓰는 앱을 더 보려면 `args`에 `{"apps": ["패키지 이름"]}`으로 줍니다. 은행, 결제, 메신저, 쇼핑 앱은 넣지 않습니다.
- **호출:** `{}`
- **기대하는 답:** `pass: true`. 앱마다 `exists.answer: false`, `gone.answer: true`. 막 열린 때의 `early`에는 `truncated: true`가 붙어도 됩니다.
- **실패로 볼 답:** `exists.code: "partly_read"`가 다시 해도 같은 앱. 그 앱에서는 `exists()`를 쓸 수 없다는 뜻이니 앱 이름을 적습니다. `gone.code: "partly_read"`도 같습니다.
- **되돌리기:** `phone_global_action {"action": "home"}`

```js
// A13. 기본 앱에서 없는 것을 없다고 답하는지. 앱을 열어 보기만 하고, 화면의 글은 답에 넣지 않는다.
const tell = f => { const t = Date.now(); try { return {answer: f(), ms: Date.now() - t}; } catch (e) { return {code: e.code, ms: Date.now() - t}; } };
const out = [];
for (const app of args.apps || ["com.android.settings", "com.sec.android.app.clockpackage", "com.sec.android.app.popupcalculator"]) {
  const r = {app: app};
  out.push(r);
  try { openApp(app, {return_tree: false, settle: "none"}); } catch (e) { r.code = e.code; continue; }
  // 막 열린 화면이라 truncated가 붙어도 된다.
  r.early = tell(() => { const f = find("F6NONE"); return {count: f.count, truncated: f.truncated === true}; });
  r.opened = tell(() => wait({package: app}, {timeout_ms: 5000}).matched);
  sleep(1500);
  r.exists = tell(() => exists("F6NONE"));
  r.gone = tell(() => waitGone("F6NONE", {timeout_ms: 4000}));
  r.pass = r.opened.answer === true && r.exists.answer === false && r.gone.answer === true && r.gone.ms < 2500;
}
const seen = out.filter(r => r.code !== "app_not_found");
return {check: "A13", pass: seen.length > 0 && seen.every(r => r.pass === true), apps: out};
```

## A14. 허용하지 않은 것을 거절하는지

- **고친 커밋:** 99681fb, c73e331, f34f00f
- **준비:** `phone_status {}`의 `agent_black_screen`이 `false`여야 합니다. `true`면 2번과 3번을 건너뛰고 "못 함"으로 적습니다. 켜져 있으면 화면이 실제로 검어집니다.
- **호출:**
  1. `phone_status {}`
  2. `phone_black_screen {"action": "on"}`
  3. `phone_black_screen {"action": "off"}`
  4. `phone_status {}`
- **기대하는 답:** 2번과 3번은 `not_sent` / `black_screen_agents_off`. 4번에 `black_screen`이 없습니다. 1번의 `update.available`이 `false`면 `update.release_url`도 없습니다.
- **실패로 볼 답:** 2번이 `sent`. 더 새 릴리스가 없는데 `release_url`이 있음.
- **되돌리기:** 2번이 잘못 켜졌다면 3번이 끕니다. 그래도 검으면 폰 주인이 화면을 두 번 탭합니다.

## A15. 쉬었다 불러도 연결이 이어지는지

- **고친 커밋:** 5c6feb8, 805fa48
- **준비:** 없음
- **호출:** `phone_status {}`를 다섯 번, 사이마다 PC에서 25초를 쉽니다.
- **기대하는 답:** 다섯 번 모두 평소의 답
- **실패로 볼 답:** `unknown`, `bridge_interrupted`, 끊긴 연결. 몇 번째였는지 적습니다.
- **되돌리기:** 없음

## A16. 오래 걸리는 호출의 답이 돌아오는지

- **고친 커밋:** c80590e
- **준비:** 클라이언트의 도구 제한 시간이 100초보다 길어야 합니다. 짧으면 `seconds`를 그보다 10초 짧게 줍니다.
- **호출:** `{"seconds": 90}`
- **기대하는 답:** `pass: true`
- **실패로 볼 답:** 클라이언트의 제한 시간이 남았는데 답 없이 끊김
- **되돌리기:** 없음

```js
// A16. 오래 걸리는 호출의 답이 돌아오는지
const end = Date.now() + args.seconds * 1000;
let n = 0;
while (Date.now() < end) { status(); n++; sleep(5000); }
return {check: "A16", pass: n > 0, calls: n, seconds: args.seconds};
```

## A17. 폰 안에서 걸리는 시간

- **고친 커밋:** 5c6feb8, e11303a, b0efa5b
- **준비:** 옛 앱에서 잰 값이 있으면 같은 화면(펼침이나 접음)과 같은 브라우저로 잽니다. 두 번 돌려 둘째 값을 씁니다.
- **호출:** `{"base": "<기준 주소>"}`
- **기대하는 답:** `pass: true`, `taps: 20`. 시간에는 합격선이 없습니다. `ms`의 `median`을 적어 둡니다.
- **실패로 볼 답:** `taps`가 20이 아님. 옛 앱보다 어느 `median`이 두 번 모두 눈에 띄게 늘었으면 두 값을 함께 적습니다.
- **되돌리기:** 정리

```js
// A17. 폰 안에서 잰 시간. 네트워크 시간은 들어가지 않는다.
const truth = () => JSON.parse(readField({text_regex: "^TRUTH "}).slice(6));
const time = (n, f) => { const a = []; for (let i = 0; i < n; i++) { const t = Date.now(); f(i); a.push(Date.now() - t); } a.sort((p, q) => p - q); return {n: n, median: a[Math.floor(n / 2)], min: a[0], max: a[n - 1]}; };
openUrl(args.base + "/tap.html", {return_tree: false, settle: "normal"});
wait({text_regex: "^TRUTH "}, {timeout_ms: 10000});
sleep(1000);
const before = truth().taps;
const r = {
  status: time(20, () => status()),
  click: time(10, i => click("칸 " + (i % 9 + 1), {return_tree: false})),
  click_tree: time(10, i => click("칸 " + (i % 9 + 1))),
  find_here: time(20, () => find("칸 9")),
  find_none: time(20, () => find("F6NONE"))
};
sleep(500);
const taps = truth().taps - before;
return {check: "A17", pass: taps === 20, taps: taps, panel: status().panel, ms: r};
```

## A18. 진짜 편집기의 데모

- **고친 커밋:** f5b1d73, 2b04183, 32818e4, 15398df, f8103d2
- **준비:** 인터넷에 있는 공개 데모입니다. 로그인하지 않고, 저장이나 공유 단추를 누르지 않습니다. 이 목록을 만든 컴퓨터에서는 이 주소들을 브라우저로 열 수 없었습니다. 화면이 적힌 것과 다르면 억지로 맞추지 말고 "못 함"으로 적습니다.
- **호출:** 아래 표의 주소마다 차례로 부릅니다. `<편집기>`와 `<줄 끝>`은 바로 앞 답에서 읽은 번호와 좌표입니다.
  1. `phone_open_url {"url": "<표의 주소>"}`
  2. `phone_get_tree {"only_interactive": false, "max_nodes": 300}`
  3. `phone_click {"node_id": <편집기>}`. 글이 있는 줄이 보이면 `phone_click {"x": <줄 끝>, "y": <줄 끝>}`으로 그 줄을 누릅니다.
  4. `phone_key {"key": "move_end"}`
  5. `phone_type {"text": "\n// one\n// two\n// 셋", "at_cursor": true}`
  6. `phone_type {"text": " x", "at_cursor": true}`
  7. `phone_type {"text": " foo(", "at_cursor": true}`
  8. `phone_type {"text": "\nlast 1\n\nlast 2", "append": true, "ime_fallback": true}`
  9. `phone_screenshot {}`
  10. `phone_type {"text": "one;\ntwo;"}`. 시험 글 전체를 새 글로 바꿉니다.
  11. `phone_screenshot {}`
- **기대하는 답:** 넣은 글이 순서대로 한 번씩만 있고 이미 있던 줄이 남아 있습니다. 10번 뒤에는 `one;`과 `two;`만 남습니다. `value_matches`는 표와 같습니다. 화면에 없는 줄은 `phone_scroll {"direction": "down"}`으로 더 봅니다.
- **실패로 볼 답:** 같은 줄이 두 번 있음. 화면의 글이 다른데 `value_matches: true`. 편집기가 바꾸지 않은 글을 바꿨다고 `false`로 답함.
- **되돌리기:** 데모 페이지가 앞에 있을 때 `phone_global_action {"action": "back"}`을 한 번 부릅니다. 아직 데모가 보이면 한 번 더 부르고, 다른 화면이 보이면 멈춥니다. 페이지를 떠나도 되는지 묻는 창이 뜨면 떠나기를 고릅니다.

| 편집기 | 주소 | `value_matches`와 따로 볼 것 |
| --- | --- | --- |
| Monaco | `https://microsoft.github.io/monaco-editor/playground.html` | 5번은 `null`, 6번은 `true`나 `null`, 7번은 `)`가 붙었으면 `false`나 `null`. 10번은 커서가 빈 줄이면 한 번 거절하고 방법을 알려 줄 수 있습니다. 들여쓰기가 더해졌으면 `true`가 아니어야 합니다. 트리에 편집 칸이 있으면 `phone_type {"node_id": <편집기>, "text": "\nlast 3", "append": true, "ime_fallback": true}`도 `false`가 아니어야 합니다. |
| CodeMirror 6 | `https://codemirror.net/try/` | 5번과 6번은 `true`. 30줄을 한 번에 넣고, 그 마지막 20줄을 `at_cursor`로 다시 넣으면 그 20줄이 두 번씩 있고 세 번은 아닙니다. 실행 단추는 누르지 않습니다. |
| Lexical | `https://playground.lexical.dev` | 5번과 8번은 `true`. 줄 맨 앞은 `phone_key {"key": "move_home"}` 뒤에 5번을 다시 불러서 봅니다. 줄 가운데에 넣을 때 커서 앞의 글이 없어지는 것은 Lexical의 알려진 문제이고, 그때 답이 `false`면 통과입니다. |
| Slate | `https://www.slatejs.org/examples/richtext` | 줄 가운데에 `phone_type {"text": "하나\n둘\n", "at_cursor": true}`를 넣으면 "둘"과 뒤에 있던 글이 다른 줄에 있습니다. |
| ProseMirror | `https://prosemirror.net/examples/basic` | 전처럼 5번과 8번이 `true` |
| Quill | `https://quilljs.com/playground/snow` | 전처럼 5번과 8번이 `true` |

## A19. 진짜 긴 웹페이지

- **고친 커밋:** e11303a, 92cd8c3
- **준비:** 인터넷에 있는 한국어 위키백과 "대한민국" 문서를 읽기만 합니다. 이 목록을 만든 컴퓨터에서는 열 수 없었습니다.
- **호출:**
  1. `phone_open_url {"url": "https://ko.wikipedia.org/wiki/%EB%8C%80%ED%95%9C%EB%AF%BC%EA%B5%AD", "return_tree": false}`
  2. `phone_script`, `args`: `{}`, 아래 코드
  3. `phone_scroll {"direction": "down", "until_text": "각주", "max_scrolls": 30, "return_tree": false}`. `max_scrolls_reached`면 같은 호출을 세 번까지 더 합니다.
- **기대하는 답:** 2번은 `find`와 `regex` 모두 `count`가 1 이상이거나 `hint`가 있습니다. 3번은 `found: true`이거나, 아직이면 `hint`가 남은 방향을 말합니다.
- **실패로 볼 답:** 힌트 없이 `count: 0`, 또는 `reached_end: true`인데 "각주"가 더 아래에 있음
- **되돌리기:** 위키백과가 앞에 있을 때 `phone_global_action {"action": "back"}`을 한 번 부릅니다.

```js
// A19. 화면 밖의 글을 두 가지 방법으로 찾는다. 위키백과의 글 말고는 답에 나오지 않는다.
const look = q => { const t = Date.now(), f = find(q, {max: 5, max_chars: 40}); return {count: f.count, hint: f.hint, truncated: f.truncated === true, ms: Date.now() - t}; };
const r = {find: look("각주"), regex: look({text_regex: "각주"})};
return {check: "A19", pass: [r.find, r.regex].every(f => f.count > 0 || !!f.hint), find: r.find, regex: r.regex};
```

# 2부. 폰 주인의 손이 필요한 것

폰 주인이 손으로 할 일과, 그때 에이전트가 부를 것을 나눠 적었습니다. 순서는 위험한 것부터입니다. B1부터 B14까지와 B19 중 하나라도 다르면 거기서 멈추고 보관한 1.0.16으로 돌아가는 것이 좋습니다.

- **검은 화면에서 빠져나오는 법:** 두 번 탭, 볼륨 낮추기 두 번. 둘 다 안 되면 전원과 볼륨 낮추기를 길게 눌러 다시 시작합니다.
- **시간이 없으면:** B1, B2, B7, B9, B12, B13만 먼저 봅니다.
- **에이전트 둘:** B21~B24에는 따로 페어링한 연결 두 개가 필요합니다. 아래에서 A와 B라고 부릅니다.
- **보호 앱:** 시험용으로 넣은 앱 하나를 말합니다. 실제 은행 앱은 B7에서 폰 주인이 여는 것 말고는 쓰지 않습니다.

## 가. 검은 화면

에이전트가 켜고 끄려면 먼저 DroidPod의 설정 → 디스플레이에서 "에이전트의 블랙 스크린 사용 허용"을 켭니다.

### B1. 푸는 법

- **폰 주인:** 직접 켠 검은 화면과 에이전트가 켠 검은 화면에서 각각 두 번 탭, 볼륨 낮추기 두 번
- **에이전트:** `phone_black_screen {"action": "on"}`, 푼 뒤마다 `phone_status {}`
- **정상:** 두 번 탭은 풀리기만 합니다. 볼륨 두 번은 풀리고 에이전트가 `paused`를 받습니다.

### B2. 검은 화면과 알람, 전화

- **폰 주인:** 검은 화면에서 삼성 시계 알람, 타이머, 전화를 차례로 받습니다. 전원으로 화면을 끈 사이에 울리게 한 뒤 울리는 채로 켜 보고, 시계 앱의 알림과 DroidPod의 알림 접근 권한을 끈 채로도 한 번씩 합니다.
- **에이전트:** 끝날 때마다 `phone_status {}`
- **정상:** 울리는 화면이 보이고, 끝난 뒤에도 검은 화면이 돌아오지 않습니다.

### B3. 울리는 동안 에이전트가 켜기

- **폰 주인:** 알람(진동만인 것도), 타이머, 걸려 온 전화, 통화 중, 다른 앱의 통화를 차례로 만듭니다. 마지막에 음악을 틉니다.
- **에이전트:** 그때마다 `phone_black_screen {"action": "on"}`
- **정상:** 음악 말고는 모두 `black_screen_failed`이고 울리는 화면이 그대로 보입니다. 진동만인 알람은 소리가 없어 덮일 수 있으니 결과를 적습니다. 음악 중에는 평소처럼 덮입니다.

### B4. 한 번 풀면 다시 덮이지 않는지

- **폰 주인:** 에이전트가 덮는 순간 두 번 탭하기를 다섯 번, 같은 순간 일시정지하기를 몇 번 합니다. 두 번 탭, 볼륨 두 번, 일시정지로 끝낸 뒤 화면을 껐다 켭니다.
- **에이전트:** `phone_black_screen {"action": "on"}`을 폰 주인의 신호에 맞춰 부릅니다. 풀린 뒤에는 다시 부르지 않습니다.
- **정상:** 같은 요청으로 다시 검어지지 않고, 껐다 켜도 돌아오지 않습니다.

### B5. 앱이 멈출 때

- **폰 주인:** 검은 화면에서 PC로 `adb shell am force-stop me.hyunseob.droidpod.fold6`. 이 명령이 접근성 서비스를 끄므로 끝나면 다시 켭니다.
- **정상:** 화면이 바로 보이고, DroidPod을 다시 켜도 검은 화면이 돌아오지 않습니다.

### B6. 누가 켰는지와 허용 설정

- **폰 주인:** 직접 켠 뒤 에이전트에게 끄게 하고, 화면을 껐다 켠 뒤에도 끄게 합니다. 에이전트가 켠 것으로도 똑같이 합니다. 끝나면 허용 설정을 원래대로 돌립니다.
- **에이전트:** `phone_black_screen {"action": "off"}`, `phone_black_screen {"action": "on"}`
- **정상:** 직접 켠 것에는 끄기가 `black_screen_by_user`, 켜기가 `changed: false`입니다. 에이전트가 켠 것은 껐다 켠 뒤에도 에이전트가 끌 수 있습니다. 허용을 끄면 둘 다 `black_screen_agents_off`입니다.

### B7. 보호 앱과 은행 앱

- **폰 주인:** 검은 화면을 켜고 보호 앱을 앞에 둡니다. 화면 분할의 한쪽에도 둡니다. 은행 앱은 직접 열어 첫 화면만 보고, 에이전트에게는 아무것도 시키지 않습니다.
- **에이전트:** 보호 앱이 앞에 있을 때 `phone_get_tree {}`, `phone_screenshot {}`, `phone_click {"x": 300, "y": 1200}`, `phone_black_screen {"action": "on"}`
- **정상:** 검은 화면은 그대로이고 네 가지가 모두 `blocked_app`입니다. 은행 앱이 접근성 서비스나 화면 덮기를 경고하는지 적습니다.

### B8. 접기, 화면 분할, 껐다 켜기

- **폰 주인:** 펼친 채 켜고 접기, 접은 채 켜고 펼치기, 반쯤 접기, 돌리기. 화면 분할, 팝업 창, 태스크바를 띄운 채로도 합니다. 잠금 없음, 밀기, PIN, 지문으로 각각 껐다 켜고, 잠금 없음에서는 전원을 빠르게 두 번 누르기를 다섯 번 합니다.
- **에이전트:** 시험 페이지에서 `phone_open_url {"url": "<기준 주소>/tap.html"}`, 자세를 바꿀 때마다 `phone_click {"text": "칸 5"}`
- **정상:** 비치는 곳이 없고 탭 기록이 하나씩 늡니다. 잠금 화면은 덮지 않고, 잠금이 풀리면 돌아옵니다. 분할이 그대로 남습니다.

## 나. 직접 조작 (Take Control)

PC 브라우저에서 `https://<DroidPod 주소>/take`를 열고 로그인합니다.

### B9. 에이전트가 막히고, 일하던 것이 빨리 넘어오는지

- **폰 주인:** "직접 조작하기"를 누르고 누르기, 밀기, 글 입력, 뒤로, 홈, 최근 앱을 해 본 뒤 돌려줍니다. 아래 호출이 도는 중에도 넘겨받습니다. 초대 주소는 로그인하지 않은 브라우저에서 엽니다.
- **에이전트:**
  1. 시험 페이지를 앞에 두고, 넘겨받은 동안 `phone_get_tree {}`, `phone_click {"x": 300, "y": 1200}`
  2. 없는 글 기다리기: `phone_wait {"text": "F6NONE", "timeout_ms": 10000}`. 화면 분할에서 `window`를 준 것도 한 번
  3. 긴 목록 읽기: `phone_open_url {"url": "<기준 주소>/feed.html?mode=self&rows=500"}` 다음 `phone_read_list {"max_scrolls": 30, "max_items": 500}`
  4. 화면이 필요 없는 스크립트: A9의 코드
  5. 초대: `phone_request_control {}`
- **정상:** 기다리기는 1초쯤, 목록은 몇 초 안에 넘어옵니다. 에이전트는 `owner_control`을 받고, 막 들어온 호출도 `unknown`이 아니라 `not_sent`입니다. 최근 활동에도 `revoked`가 아니라 `owner_control`로 남습니다. 돌려준 뒤에는 다시 페어링하지 않고 이어 가며, 첫 탭 전에 화면을 다시 봐야 합니다. 로그인 전에는 폰 화면이 보이지 않습니다.

### B10. 보호 앱과 그동안 온 알림

- **폰 주인:** 넘겨받아 보호 앱을 열고 눌러 봅니다. 그동안 메시지 하나를 받고, 보호 앱을 띄운 채 돌려줍니다. 나중에 그 알림에서 직접 답장하고, 같은 대화의 알림이 갱신되게 합니다.
- **에이전트:** 돌려준 뒤 `phone_get_tree {}`, 답장과 갱신 뒤에 한 번씩 `phone_notifications {}`. 내용은 적지 않고, 그 알림이 있는지만 적습니다.
- **정상:** 브라우저에서는 보호 앱이 보이고 눌립니다. 돌려준 뒤 에이전트는 `blocked_app`이고, 제어 중에 온 메시지는 끝까지 에이전트에게 보이지 않습니다.

### B11. 일시정지, 다시 시작, 연결 해제

- **폰 주인:** 넘겨받은 채로 차례로 합니다. 볼륨 낮추기 두 번 뒤 다시 시작하기, DroidPod 서버를 멈췄다 켜고 앱에서 "직접 조작 중 · 종료하기" 누르기, 앱에서 연결된 에이전트 하나 해제하기. 해제한 에이전트는 다시 페어링해야 합니다.
- **에이전트:** 그때마다 `phone_status {}`
- **정상:** 볼륨 두 번에 화면과 입력이 바로 멈춥니다. 다시 시작해도 돌려주거나 종료하기 전까지 에이전트는 막혀 있습니다. 해제하면 브라우저가 바로 폰을 잃습니다. 앱이 아무것도 해제되지 않았다고 하면 브라우저는 서버가 돌아온 뒤 이어지거나 다시 넘겨받겠냐고 묻습니다.

### B12. 복사한 글이 새지 않는지

- **폰 주인:** 넘겨받아 시험용 글을 복사하고 돌려줍니다. 삼성 키보드를 열었다 닫습니다. 새 글을 복사합니다. 마지막으로 글을 복사하고, 넘겨받아 아무것도 복사하지 않고 돌려줍니다.
- **에이전트:** 네 단계마다 `phone_clipboard {"action": "read"}`
- **정상:** 앞의 두 번은 `clipboard_protected`, 뒤의 두 번은 글이 읽힙니다. 두 번째에 글이 읽히면 삼성 키보드가 클립보드를 새로 쓴 것이라 더 고쳐야 합니다.

### B13. 서둘러 닫아도 에이전트가 막힌 채로 남지 않는지

- **폰 주인:** "직접 조작하기"를 누르고 바로 탭 닫기를 열 번, "반환"을 누르는 순간 탭 닫기를 몇 번 합니다. 느린 모바일 데이터에서도 한 번 합니다. 닫은 직후 다시 넘겨받고, 그동안 알림 하나를 받습니다.
- **에이전트:** 닫을 때마다 몇 초 뒤 `phone_get_tree {}`
- **정상:** 매번 몇 초 뒤 답이 옵니다. 다시 넘겨받은 동안에는 `owner_control`이고, 그사이 온 알림은 보이지 않습니다.

### B14. 5분 뒤 혼자 돌려주기

- **폰 주인:** 보호 앱을 하나 둔 상태에서 넘겨받아 다른 앱을 열고 글을 복사한 뒤, 브라우저를 닫고 5분 넘게 둡니다. 급하면 첫 줄만 합니다.
  - 펼친 채 태스크바가 있는 홈에서, 그리고 커버 화면에서
  - 화면이 꺼졌지만 잠기지 않은 채로, 그리고 잠근 채로
  - 탭을 다시 열고 연결되는 중에 또 닫기
  - 검은 화면을 켠 채로
  - 설정에서 One UI 홈의 메모리를 지운 직후, 그리고 홈으로 가자마자 최근 앱을 손으로 열기
  - 5분이 되기 직전에 보호 앱이 짧은 안내 문구(토스트)를 띄우게 하기
- **에이전트:** 그동안 10초마다 `phone_get_tree {}`, 돌아온 뒤 `phone_clipboard {"action": "read"}`
- **정상:** 홈 화면이 확인된 뒤에만 답이 옵니다. 홈이 느리거나 토스트가 떠 있으면 몇 초 늦게 옵니다. 잠겨 있거나 최근 앱이 열려 있으면 계속 막혀 있습니다. 첫 답이 온 뒤로는 `owner_control`이 나오지 않습니다. 복사한 글은 `clipboard_protected`이고, 켜 둔 검은 화면은 그대로입니다. 홈이 보이기 전에 에이전트가 풀리면 바로 멈추고 알립니다.

### B15. 뒤로 가기와 빠른 탭

- **폰 주인:** 글 칸을 눌러 키보드를 열고, 폰에서 키보드를 숨기자마자 브라우저에서 뒤로 누르기를 다섯 번 합니다. 천천히도 한 번 합니다. 느린 페이지를 여는 링크를 빠르게 두 번 누릅니다. 앱 두 개를 나란히 두고 한쪽이 불러오는 동안 누르기, 밀기, 홈을 합니다.
- **정상:** 급한 뒤로에는 페이지가 그대로 있고, 입력이 안 됐다고 나올 수 있습니다. 천천히 하면 처음은 키보드만, 다음은 페이지가 닫힙니다. 탭과 밀기는 모두 들어갑니다.

### B16. 검은 화면, 접기, 분할과 함께

- **폰 주인:** 검은 화면을 켠 채 넘겨받아 키보드와 대화 상자를 띄우고, 화면을 껐다 켭니다. 접었다 펴고, 화면 분할과 팝업 창에서도 누릅니다.
- **정상:** 폰은 계속 검고 브라우저에는 다 보입니다. 누르기와 밀기가 겨눈 자리에 들어갑니다. 돌려줄 때 검은 화면이 켜지거나 꺼지지 않습니다.

### B17. 부드러운 영상

- **폰 주인:** 접근 및 보호 → "Take Control 부드러운 영상"을 켜고 Android 창에서 전체 화면을 허용합니다. 다른 기기의 `/take`에서 "휴대폰 화면 보기"를 누릅니다. 이어서 넘겨받기, 뒤로를 누르고 바로 탭하기, 접고 펴기, 검은 화면 켜기, 잠갔다 풀기, 보는 중에 일시정지하기, 조작 중에 영상 끄기를 합니다. 앱 두 개를 나란히 두고 한쪽이 불러올 때도 누릅니다. 비밀번호 칸이 있는 페이지를 영상을 켠 채와 끈 채로 하나씩 띄웁니다. 비밀번호는 넣지 않습니다.
- **에이전트:** 보는 동안 A5를 돌립니다. 비밀번호 칸이 떠 있을 때마다 `phone_screenshot {}`
- **정상:** 영상이 부드럽고 A5의 `late_ms`가 1부와 비슷합니다. 접고 펴면 1~2초 안에 새 화면이 나오고 탭이 맞습니다. 뒤로 직후의 탭은 새 화면을 기다렸다 들어가거나 거절됩니다. 끄거나 일시정지하면 화면 공유 표시가 사라져 돌아오지 않습니다. 접기가 폰을 잠그는지, 그 뒤에 영상이 꺼져 있는지, 두 캡처에서 비밀번호 칸이 다르게 나오는지 적습니다.

### B18. 패스키

- **폰 주인:** `/take`에서 패스키를 저장하고 로그아웃한 뒤, PC와 다른 폰에서 그 패스키로 로그인합니다.
- **정상:** 둘 다 됩니다. 앱을 바꾸기 전에 열어 둔 창은 한 번 실패할 수 있으니 새로 고칩니다.

## 다. 일시정지와 글 입력

### B19. 에이전트가 일하는 중에 볼륨 두 번

- **폰 주인:** 에이전트가 연달아 누르는 동안 볼륨 낮추기 두 번, 잠시 뒤 다시 시작합니다. Monaco 데모의 글을 통째로 바꾸는 도중에도 합니다.
- **에이전트:** A17의 코드를 돌리고, 다시 시작한 뒤 탭 기록을 봅니다. Monaco는 A18의 10번입니다.
- **정상:** 바로 `paused`로 끝나고, 멈추기 전에 보낸 탭이 나중에 들어가지 않습니다. Monaco의 글이 모두 선택된 채로 남지 않습니다. 남았으면 키를 누르지 말고 화면을 눌러 선택을 풉니다.

### B20. 조합 중인 글, 채팅 입력칸, 메일 초안

- **폰 주인:** Lexical 데모에서 삼성 키보드로 단어를 치다 만(밑줄이 보이는) 상태를 만듭니다. 나와의 채팅이나 빈 Gmail 새 메일처럼 받는 사람이 없는 입력칸을 열고, 시험이 끝나면 글을 지웁니다.
- **에이전트:** 그 칸이 앞에 있을 때만 `phone_type {"text": "하나\n둘\n셋", "at_cursor": true}`를 두 번 이어서 부릅니다. 전송 단추는 누르지 않고 `submit`을 쓰지 않습니다. Lexical은 화면 분할에서도 한 번 합니다.
- **정상:** 두 번째 글이 첫 번째 바로 뒤에 이어지고, 빠지거나 겹치는 글자가 없습니다. 아무것도 전송되지 않습니다. 확실하지 않으면 답이 `unknown`입니다.

## 라. 에이전트 둘

### B21. 화면이 필요 없는 스크립트와 함께 일하기

- **폰 주인:** 에이전트 둘을 붙입니다. 마지막에 화면을 끄고 새 메시지를 하나 받습니다.
- **에이전트:** A가 A17을 되풀이하는 동안 B가 A9를 돌립니다. 그다음 B가 알림을 읽고 화면을 보는 스크립트를 돌립니다. `phone_script {"code": "notifications({limit: 1}); return status().panel + find('F6').count;"}`. A가 `phone_release {}`를 부른 뒤 다시 돌립니다. 화면이 꺼졌을 때는 `phone_script {"code": "return notifications({limit: 5}).notifications.length;"}`
- **정상:** A도 B도 첫 단계에서 `busy`를 받지 않습니다. 둘째 스크립트는 화면을 보는 데서 `busy`로 끝나고, A가 놓은 뒤에는 통과합니다. 화면이 꺼져 있어도 새 알림이 세어집니다.

### B22. 화면을 절반씩

- **폰 주인:** 시험 페이지와 설정을 나란히 띄웁니다. 에이전트가 잠그기를 되풀이하는 동안 넘겨받았다가 돌려줍니다.
- **에이전트:** A는 `phone_lock {"action": "acquire", "window": {"slot": "left"}, "ttl_ms": 60000}`을 10초마다, B는 오른쪽에서 `phone_scroll {"direction": "down", "window": {"slot": "right"}}`. 돌려준 뒤 B가 `phone_scroll {"direction": "down", "window": {"slot": "left"}}`. 끝나면 A가 `phone_lock {"action": "release"}`
- **정상:** 서로의 절반이 움직이지 않습니다. 돌려준 뒤에는 잠금이 풀려 B가 왼쪽을 쓸 수 있고 A는 다시 잠가야 합니다. 최근 활동에 `owner_control`로 남고 `revoked`는 없습니다. A는 다시 페어링하지 않습니다.

### B23. 알림 열기

- **폰 주인:** 시험용 알림 두 개를 만듭니다. 에이전트가 읽은 뒤 하나를 손으로 지웁니다.
- **에이전트:** A가 `phone_notifications {"limit": 30}`으로 두 키를 읽고, 지운 것에 `phone_notification_action {"notification_key": "<키>", "action": "open"}`. B가 바로 `phone_global_action {"action": "home"}`. 남은 것으로도 똑같이 합니다. 지운 알림을 `try`와 `catch`로 감싸 여는 스크립트로도 한 번 합니다.
- **정상:** 지운 것은 `notification_gone`이고 B가 바로 됩니다. 남은 것은 앱이 열리고 B는 30초까지 `busy`입니다.

### B24. 알림에 답장하기

- **폰 주인:** 메시지가 실제로 가므로 폰 주인이 받는 사람과 글을 정하고, 에이전트에게 그 알림 하나에만 답하라고 직접 말합니다. 나와의 채팅이나 미리 말해 둔 사람이 좋습니다.
- **에이전트:** 말한 그 알림에만, 스크립트의 `replyNotification()`을 한 번 부릅니다. 인자는 `phone_script` 설명서(`droidpod://script-api`)에 있습니다. `unknown`이면 다시 보내지 않습니다.
- **정상:** 알림에 `replyable: true`가 있고, 답장이 한 번 가며, 다른 에이전트가 쓰던 앱 위로 메신저가 뜨지 않습니다.

### B25. raw 탭의 나머지

- **폰 주인:** 대화 거품이 시험 페이지를 가리게 둡니다. 블루라이트 필터를 켭니다. 보호 앱의 통화 막대와 알림을 띄웁니다. 직접 조작 중, 일시정지 중, 검은 화면, 다른 에이전트가 옆 절반을 쓰는 중을 차례로 만듭니다.
- **에이전트:** 그때마다 `phone_click {"x": <x>, "y": <y>}`, `phone_click {"x": <x>, "y": <y>, "raw": true}`
- **정상:** 거품 위는 그냥 누르면 `obscured`, `raw`면 눌립니다(누가 받았는지 적습니다). 필터가 켜진 채 그냥 눌러도 아래 페이지가 눌립니다. 보호 앱은 `blocked_app`과 `blocked_notification`, 직접 조작과 일시정지 중에는 거절, 다른 에이전트가 쓰는 중에는 `busy`입니다. 검은 화면에서는 겨눈 자리가 눌립니다.

### B26. 기다리는 동안 접기와 영상

- **폰 주인:** 에이전트가 기다리는 동안 접었다 폅니다. 다음에는 전체 화면 영상을 틉니다.
- **에이전트:** 시험 페이지에서 `phone_open_url {"url": "<기준 주소>/late.html"}`, `phone_click {"text": "깜박이다 사라지기"}`, `phone_wait {"text_gone": "깜박이는 글", "timeout_ms": 10000}`. 영상이 나오는 동안 `phone_wait {"text": "F6NONE", "timeout_ms": 10000}`
- **정상:** 글이 정말 사라지기 전에는 끝나지 않습니다. 영상이 끊기지 않고 옛 앱보다 뜨거워지지 않습니다.

## 마. 네트워크와 오래 두기

### B27. 네트워크가 바뀔 때

- **폰 주인:** Wi-Fi 끄기, 켜기, 비행기 모드 5초, 비행기 모드 5분, 일시정지한 채 네트워크를 바꾸고 다시 시작하기, DroidPod 다시 시작하기. 공유기의 인터넷 선을 1분 뽑았다 꽂습니다. 설정 → 네트워크 → 연결 진단 → "Public Funnel 자가진단"도 누릅니다.
- **에이전트:** 그때마다 `phone_status {}`
- **정상:** 폰에서 더 누르지 않아도 답이 돌아옵니다. `unknown`이나 `bridge_interrupted`가 이어지지 않습니다. 진단에 IPv4 줄이 있고, IPv6 주소가 있으면 IPv6 줄도 있습니다.

### B28. 오래 꺼 둔 뒤

- **폰 주인:** 충전기를 빼고 검은 화면에서 저절로 꺼지게 둡니다. 30분 뒤, 1시간 뒤, 다음 날 아침에 봅니다.
- **에이전트:** 화면이 꺼진 채로 `phone_status {}`, 켠 뒤 한 번 더
- **정상:** 늦어도 켠 뒤 1분쯤 안에 답이 옵니다. 잠금을 풀면 검은 화면이 돌아옵니다. 밤사이 알람이 울렸다면 돌아오지 않는 것이 맞습니다.

### B29. 모바일 데이터로 30분

- **폰 주인:** 모바일 데이터로 직접 조작을 10분 넘게 쓰고 30분까지 켜 둡니다. 부드러운 영상으로 보기만 하는 것도 10분 합니다. 같은 Wi-Fi에서도 잠깐 엽니다.
- **정상:** 화면이 끊기지 않습니다. 발열과 배터리가 줄어든 양을 적습니다.

### B30. 큰 파일

- **폰 주인:** 느린 모바일 데이터로 둡니다. 시험용으로 만든 8 MiB 가까운 파일을 PC에서 `POST /files`로 올리고, 받은 번호로 `GET /files/{id}`를 부릅니다. 접근 토큰이 드는 호출이라 에이전트가 토큰을 볼 수 없으면 폰 주인이 합니다.
- **정상:** 파일이 끝까지 오고 `X-Sha256`이 맞습니다. 최근 활동에 둘 다 보냄으로 남습니다.

### B31. 하루 배터리

- **폰 주인:** 에이전트를 연결해 둔 채 하루 쓰고 하룻밤 둡니다.
- **정상:** DroidPod의 배터리 사용량이 1.0.16 때와 비슷합니다.

### B32. 접은 화면에서 한 번 더

- **폰 주인:** 폰을 접고 커버 화면을 켭니다.
- **에이전트:** A0의 `panel`이 `cover`인지 보고 A1~A6, A8, A11을 다시 돌립니다.
- **정상:** 1부와 같습니다. 화면 분할의 한쪽에서 A11을 보는 것은 폰 주인이 나눠 놓은 뒤에 합니다.

### B33. 옛 앱과 견주기

- **폰 주인:** 1.0.16이 깔려 있을 때 시험 페이지를 열 수 있게 해 둡니다.
- **에이전트:** 옛 앱에서 A17과 A3의 `still`, 새 앱에서 같은 것
- **정상:** `median`과 `ms`, `scrolls`가 비슷합니다. 클라우드에서 잰 차이는 호출마다 0.1~0.2 ms라 느끼지 못할 수 있습니다.

## 바. 마지막에 할 것

### B34. 모두 해제

- **폰 주인:** 검은 화면을 에이전트가 켠 채 PC에서 넘겨받아, 브라우저 화면으로 DroidPod을 열고 "모두 해제"를 누릅니다. 화면을 껐다 켭니다. 모든 연결과 패스키가 지워지므로 끝나면 다시 페어링합니다.
- **정상:** 검은 화면이 풀리고 돌아오지 않습니다. 브라우저가 로그아웃되고 옛 패스키가 통하지 않습니다. 새로 페어링한 클라이언트는 전처럼 연결됩니다.

### B35. 다음 릴리스가 나왔을 때

지금은 볼 수 없습니다. 이 빌드가 깔린 채로 더 새 릴리스가 나오면 봅니다.

- **폰 주인:** 설정 → 업데이트에서 확인을 누르고 에이전트에게 아무 일이나 시킵니다. 아니라고 답하고, 다음 날과 폰을 다시 켠 뒤에 또 시킵니다. 다른 에이전트에게는 허락합니다. Android 창에서 거절하는 것과, 에이전트의 업데이트를 끄는 것도 한 번씩 합니다.
- **에이전트:** 허락을 받은 뒤에만 `phone_update {}`. 설치되는 동안 한 번 더. 그 뒤 `phone_status {}`
- **정상:** 에이전트마다 한 번만, 이 저장소의 릴리스 주소와 함께 먼저 묻습니다. 한 번 설치되고 `update.current`가 새 버전입니다. 설치 중에는 `update_running`, 거절하면 `update_declined`이고 아무도 그 버전을 다시 권하지 않습니다. 끈 채로는 `update_agents_off`입니다.

# 뺀 것

- **시험만 바꾼 커밋 여섯 개**(ccb7471, 75418d9, 410b027, c520d20, 64e07ee, 9c1e0ab): 폰에서 달라지는 것이 없습니다.
- **9984c2e의 6번:** `android-app/test-robolectric.sh`를 PC에서 돌리는 일입니다.
- **메신저 답장, 메일 초안, 보호 앱, 실제 알림:** 메시지가 가거나 남의 글이 보일 수 있어 1부에 넣지 않고 2부에서 폰 주인이 정하게 했습니다.
- **9dfa735의 갤러리와 Play 스토어:** 사진과 결제가 있는 앱이라 뺐습니다. 같은 모양은 A12의 설정과 내 파일로 봅니다.
- **0630101의 쇼핑 페이지, 0fdb148의 Claude Duet 설정 화면:** 같은 모양의 시험 페이지(A3, A8)로 바꿨습니다.

# 뒤 커밋이 바꾼 것

옛 확인에 적힌 답 가운데 지금 코드와 다른 것입니다. 이 목록은 오른쪽을 따릅니다.

| 옛 확인 | 지금 |
| --- | --- |
| e11303a: 긴 글에서 `gone`이 바로 끝난다 | 269e3c5부터 못 본 끝부분에 있을 수 있으면 사라졌다고 하지 않습니다. |
| a9fefe0: 없는 알림을 직접 열 때만 화면을 놓는다 | 024e13a와 9984c2e부터 스크립트 안에서 열어도, `catch`로 잡아도 놓습니다. |
| 9344b2c: 보호 앱의 토스트가 뜨거나 홈이 느리면 혼자 돌려주기가 실패하고, 에이전트가 막힌 채 남는다 | 65c09ed와 4a43848부터 몇 초 더 기다렸다 돌려줍니다. 끝내 홈을 확인하지 못하면 전처럼 막아 둡니다. |
| 0630101 앞의 목록 읽기: 저절로 움직인 페이지에서 줄이 말없이 빠질 수 있다 | 빠진 것이 있으면 `rows_skipped: true`가 붙습니다. |
| f5b1d73: Lexical은 글의 끝에서만 여러 줄이 된다 | 2b04183부터 줄의 처음과 가운데도 됩니다. |
| 2b04183: Monaco의 줄 안에 넣은 글은 확인할 수 없어 `unknown` | 32818e4와 15398df부터 보이는 줄이 맞으면 `null`, 괄호나 들여쓰기가 더해졌으면 `false`입니다. |
| 5b42a97 앞의 호출: 넘겨받는 순간의 호출이 `unknown` | 96c718c부터 도구가 돌기 전에 막힌 호출은 `not_sent`입니다. |
| 옛 Take Control 목록의 `phone_get_ui_tree`, `protected_app` | `phone_get_tree`, `blocked_app`입니다. |

# 여기서 돌려 본 것

이 목록은 클라우드 컴퓨터에서 만들었습니다.

| 무엇 | 어떻게 | 결과 |
| --- | --- | --- |
| 도구와 인자 | 이 파일의 모든 호출을 181576a의 `contract/mcp-tools.json`과, 서버가 실제로 쓰는 인자 검사에 넣음 | 호출과 인자 124개 모두 맞음 |
| 스크립트 | 이 파일에서 꺼낸 코드를 저장소의 스크립트 엔진(`tsfunnel`)에서 실행. 폰 자리에는 진짜 Chromium으로 시험 페이지를 여는 가짜 폰을 둠. 펼친 크기와 커버 크기에서 한 번씩 | 스크립트 17개(정리 포함)를 45번 돌려 모두 통과. 정리 뒤에는 늘 사용자 탭만 남음 |
| 스크립트가 고장을 잡는지 | 가짜 폰에 고장을 하나씩 심음: 두 번 입력, 거짓 `true`, 빠진 줄, 이른 `gone`, 힌트 없음 등 | 16가지 모두 `pass: false`이거나 오류로 멈춤 |
| 시험 페이지 | Chromium에서 펼친 크기와 커버 크기로 염. 바깥 요청이 없는지도 봄 | 38가지 모두 맞음. 페이지 오류와 바깥 요청 없음 |
| 편집기 페이지 | 앱의 입력 코드 `ImeEditor.java`로 직접 입력 | A1의 세 모드에서 모든 글이 한 번씩 들어가고, `value_matches`가 A1에 적은 값과 같음 |

가짜 폰의 탭 목록과 설정은 흉내입니다. 그래서 A11과 A12는 문법과 판정만 확인했고, One UI에서 탭 목록 단추의 이름(`action_tabs`)이 맞는지는 모릅니다.

**돌리지 못한 것:** 실제 폴드6, Android의 Chrome과 삼성 인터넷, APK 빌드, A18과 A19의 인터넷 페이지(A19의 스크립트는 시험 페이지에서만 돌림), A0, A14, A15처럼 도구만 부르는 항목, 2부 전체.

# 어느 확인이 어디로 갔는지

`7a976b5..181576a`의 커밋 가운데 "To check on the Fold6"가 있는 44개입니다. 나머지는 합치기 커밋과 fae26bc(설명만), 96c718c(B9, B14에 넣음)입니다.

| 커밋 | 번호: 여기 |
| --- | --- |
| 0630101 | 1~2: A3; 3: A3, B33; 4: A3 |
| 0fdb148 | 1~3: A8; 4: A6 |
| 9dfa735 | 1~5: A11; 6: A11, B32; 7: A12 |
| 9984c2e | 1: A7; 2: A5; 3: A6; 4: A9, B23; 5: B22; 6: 뺌 |
| 269e3c5 | 1: A4; 2: A5, A13 |
| 4a43848 | 1~3: B14 |
| 65c09ed | 1: B14 |
| 5265bcf | 1~2: B11 |
| 024e13a | 1: A9, B23; 2: B23 |
| a9fefe0 | 1: A9, B23; 2: B23; 3: B30; 4~6: B35 |
| e11303a | 1: A6; 2: A19; 3~4: A6; 5: A17, B33; 6: A5, A13 |
| 9344b2c | 1~2: B14; 3~4: B13; 5: B11 |
| 15398df | 1~2: A1, A18; 3~5: A18; 6: A10, B25 |
| dd56113 | 1: B17; 2: B9; 3: B13; 4: B17; 5: B14 |
| ed7e274 | 1~2: B9; 3~4: B22; 5: B31 |
| b0efa5b | 1: A5; 2: B26; 3: A10; 4: B26; 5: A13 |
| 01cc246 | 1: B17 |
| 92cd8c3 | 1: A13; 2: A6; 3: A13; 4: A19 |
| e07247b | 1: B14; 2~3: B15; 4: B10; 5: B20 |
| 9a900ea | 1~8: B17; 9: B29 |
| d85ff65 | 1: A9, B21; 2: B24; 3: B21; 4: B22; 5: B9; 6: B21 |
| f34f00f | 1: A14; 2~6: B35 |
| f8faff4 | 1: B12, B14; 2~4: B12 |
| 32818e4 | 1~3: A1, A18; 4: A18; 5: A1, A18 |
| 805fa48 | 1~3: B27; 4: B28; 5~6: B27; 7: B31 |
| 5b42a97 | 1~2: B9 |
| 2ca7f7c | 1: B14 |
| 58eb62f | 1~2: B15 |
| 839368e | 1: A2, B25; 2~4: B25; 5: A2, B25; 6: B25 |
| f8103d2 | 1: B14; 2: A18; 3: B16; 4: B10 |
| 9ce9eb0 | 1: B34 |
| c80590e | 1: B18; 2: B29; 3: B30; 4: A16 |
| 2b04183 | 1: A18, B20; 2: A1, B20; 3: A18; 4: A18, B19; 5: B20; 6: A18 |
| ae7d28e | 1: B9; 2: B16; 3: B10; 4: B11; 5: B14; 6: B16; 7: B18, B29 |
| 5c6feb8 | 1: A17, B33; 2: A15, B27, B28; 3: B19; 4: B31 |
| c73e331 | 1~2: B3; 3: B4; 4: B4, B34; 5: B8; 6: B2 |
| f5b1d73 | 1~5: A18; 6~7: B20; 8: A1, B20; 9: A18, B20 |
| 99681fb | 1: A14, B6; 2~3: B8; 4: B7; 5: B8; 6: B4; 7: B5 |
| ccb7471 | 뺌 |
| 75418d9 | 뺌 |
| 410b027 | 뺌 |
| c520d20 | 뺌 |
| 64e07ee | 뺌 |
| 9c1e0ab | 뺌 |

`duet/*` 브랜치의 FOLD6-CHECK*.md는 저장소에 올라온 적이 없고 작업 폴더에만 있습니다. 그것들을 합친 64개짜리 목록(a9fe2e0)의 번호는 여기로 옮겼습니다. 그 목록의 3부는 B35입니다. `duet/long-page`의 다섯 개는 A3에 있습니다.

| 합친 목록 | 여기 |
| --- | --- |
| 1~8 | 1: B1; 2: B2; 3: B3; 4: B2; 5: B4; 6: B5; 7: A14, B6; 8: B6 |
| 9~16 | 9: B7; 10: B9; 11: B10; 12: B11; 13: B11; 14: B9; 15: B19; 16: A18 |
| 17~24 | 17: A1, B20; 18: B20; 19: A18; 20: B19; 21: A18; 22: A18, B20; 23: B8; 24: B8 |
| 25~32 | 25: B8; 26: B4; 27: B7; 28: B3; 29: B16; 30: B16; 31: B18; 32: A15, B27 |
| 33~40 | 33: B15; 34: B12; 35: B13; 36: B9; 37: B15; 38: B10; 39: B11; 40: B17 |
| 41~48 | 41: B17; 42: B17; 43: B17; 44: B24; 45: A9, B21; 46: B22; 47: A9, B23; 48: A2, A10, B25 |
| 49~56 | 49: A13, A19; 50: A6, A19; 51: A4; 52: A5, A13; 53: A10, B26; 54: A1, A18; 55: A1, A18; 56: A18, B20 |
| 57~64 | 57: B27; 58: B34; 59: B14; 60: B29; 61: A16, B30; 62: B28; 63: A17, B33; 64: B31 |
