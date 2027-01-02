// node --test take_view.test.mjs
// Run the embedded module with deterministic network and clock stand-ins.
// No credentials, phone, network access or third-party browser package needed.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {runInNewContext} from 'node:vm';

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8');
const source = read('assets/take.js');
const strings = read('i18n/en.json');
const flush = () => new Promise(resolve => setImmediate(resolve));
const frame = {image_width: 900, image_height: 1800, base64: 'mock', screenshot_id: 'seen'};
const event = (clientX, clientY, timeStamp = 0, pointerId = 1) => ({clientX, clientY, timeStamp, pointerId, button: 0});

function binaryRecord({base64, ...record}, jpeg = base64 ? Buffer.from(base64) : Buffer.alloc(0)) {
  const json = Buffer.from(JSON.stringify(record));
  const header = Buffer.alloc(8);
  header.writeUInt32BE(json.length, 0);
  header.writeUInt32BE(jpeg.length, 4);
  return Buffer.concat([header, json, jpeg]);
}

async function viewer(hash = '#invitation', replies = {}, rtc) {
  const calls = [], el = {}, events = {}, timers = new Map();
  const blobs = [], revoked = [], draws = [], patience = [];
  for (const [, id] of read('assets/take.html').matchAll(/id="(\w+)"/g)) {
    const classes = new Set();
    el[id] = {
      classes,
      style: {}, classList: {toggle() {}, add: name => classes.add(name), remove: name => classes.delete(name)}, setAttribute(key, value) { this[key] = value; }, focus() {},
      removeAttribute(k) { delete this[k]; }, setPointerCapture() {},
      getBoundingClientRect: () => ({left: 50, top: 0, right: 350, bottom: 600, width: 300, height: 600}),
      clientWidth: 400, clientHeight: 600, offsetWidth: 300, offsetHeight: 600,
      showModal() { this.open = true; }, close() { this.open = false; },
    };
  }
  const addEventListener = (name, fn) => { events[name] = fn; };
  const canvas = () => ({
    set width(w) { this.w = w; delete this.src; }, get width() { return this.w; },
    getContext() { return {drawImage: (image, x, y) => { this.src = image.src; draws.push([x,y]); }}; },
  });
  Object.defineProperties(el.screen, Object.getOwnPropertyDescriptors(canvas()));
  const document = {createElement: canvas, body: {dataset: {labels: strings}}, getElementById: id => el[id], querySelectorAll: () => [], addEventListener};
  const publicKey = {};
  const navigator = {credentials: {}};
  const api = {
    status: {state: 'pending', client: 'Pickle'}, claim: {session: 'first', client: 'Pickle'}, frame, ...replies,
  };
  let controller;
  function push(record) {
    const bytes = api.binary ? binaryRecord(record) : new TextEncoder().encode(JSON.stringify(record) + '\n');
    controller.enqueue(bytes.slice(0, 5));
    controller.enqueue(bytes.slice(5));
  }
  const fetch = async (path, opts) => {
    const op = path.split('/').pop();
    calls.push({op, ...JSON.parse(opts.body)});
    if ((op === 'stream' || op === 'watch') && !api[op]) {
      const body = new ReadableStream({start(c) { controller = c; }});
      opts.signal.addEventListener('abort', () => controller.close());
      push({...api.frame, seq:0});
      const headers = new Headers({'Content-Type':api.binary ? 'application/octet-stream' : 'application/x-ndjson'});
      return {ok:true, body, headers};
    }
    const data = await (api[op] || {ok: true});
    return {ok: !data.error, json: () => data};
  };
  runInNewContext(source, {
    window: {addEventListener, PublicKeyCredential: publicKey, RTCPeerConnection:rtc?.Connection,
      visualViewport:replies.viewport, requestAnimationFrame:fn => fn()}, navigator, PublicKeyCredential: publicKey,
    document, fetch, history: {replaceState() {}}, location: {hash, host: 'phone.invalid'},
    VideoDecoder:replies.decoder, EncodedVideoChunk:replies.decoder && class { constructor(init) { Object.assign(this, init); } },
    Blob, ArrayBuffer, URL: {
      createObjectURL(blob) { return 'blob:' + blobs.push(blob); },
      revokeObjectURL(url) { revoked.push(url); },
    },
    Image: class { naturalWidth = 900; naturalHeight = 1800;
      async decode() {
        if (this.src.startsWith('blob:')) {
          if (api.decodeError) throw new Error('bad_jpeg');
          if (api.decodeSize) [this.naturalWidth, this.naturalHeight] = api.decodeSize;
          if (api.decoding) await api.decoding;
        }
        if (this.src.endsWith('strip')) this.naturalHeight = 64;
        if (this.src.endsWith('slow')) await rtc.decoding;
      } },
    performance:rtc || performance, atob, btoa, AbortController, TextDecoder,
    setTimeout(fn, delay) { if (delay < 10000) timers.set(fn, delay); else patience.push(delay); return fn; },
    clearTimeout(fn) { timers.delete(fn); },
  });
  await flush();
  const tick = async (ms = Infinity) => {
    for (const [fn, delay] of [...timers]) {
      if (delay <= ms) { timers.delete(fn); fn(); }
    }
    await flush();
  };
  const claim = async () => { await el.claim.onclick(); await flush(); };
  const tap = () => { el.stage.onpointerdown(event(100, 300)); el.stage.onpointerup(event(100, 300)); };
  return {events, el, calls, api, tick, claim, tap, document, navigator, push, close: () => controller.close(),
    blobs, revoked, draws, patience, bytes: chunk => controller.enqueue(chunk)};
}

test('only status before explicit owner claim, no automatic claim on reconnect', async () => {
  const {events, el, calls, api, claim, document} = await viewer();
  assert.deepEqual(calls, [{op: 'status', request: 'invitation'}]);
  await claim();
  assert.equal(el.releaseLabel.textContent, 'Return');
  assert.equal(el.release['aria-label'], 'Return control to Pickle');
  assert.equal(el.return.textContent, 'Return control to Pickle');
  assert.equal(el.screen.hidden, false);
  el.draft.value = 'sensitive';
  document.hidden = true;
  events.visibilitychange();
  document.hidden = false;
  events.visibilitychange();
  assert.equal(el.screen.src, undefined);
  assert.equal(el.draft.value, '');
  api.status = {state: 'disconnected'};
  await el.retry.onclick();
  assert.equal(el.claim.textContent, 'Reconnect');
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim', 'stream', 'disconnect', 'status']);
});

test('registration works with older binary WebAuthn methods and never claims a screen', async () => {
  const {el, calls, api, navigator} = await viewer('#setup');
  assert.equal(el.setup.open, true);
  assert.equal(el.start.hidden, true);
  assert.equal(calls[0].request, '');
  api['register-begin'] = {flow: 'f', publicKey: {user: {id: 'AQ'}, challenge: '-_8'}};
  navigator.credentials.create = async ({publicKey}) => {
    assert.deepEqual([...publicKey.challenge], [251, 255]);
    assert.deepEqual([...publicKey.user.id], [1]);
    return {id: 'AQ', type: 'public-key', rawId: publicKey.user.id, response: {attestationObject: publicKey.challenge}, getClientExtensionResults: () => ({})};
  };
  await el.register.onclick();
  assert.deepEqual(calls.map(c => c.op), ['status', 'register-begin', 'register-finish']);
  assert.equal(calls.at(-1).credential.response.attestationObject, '-_8');
});

test('a tap goes out while frames are streaming, stale pixels never replace the result', async () => {
  const {api, calls, claim, tap, push, el} = await viewer();
  await claim();
  let complete;
  api.input = new Promise(r => { complete = r; });
  tap();
  assert.deepEqual(calls.at(-1), {
    op: 'input', session: 'first', seq: 1, screenshot_id: 'seen', action: 'tap', x: 150, y: 900,
  });
  push({...frame, seq:0, base64:'before'});
  await flush();
  assert.ok(!el.screen.src.endsWith('before'));
  push({...frame, seq:1, base64:'after'});
  await flush();
  assert.ok(el.screen.src.endsWith('after'));
  complete({ok:true});
  await flush();
  assert.ok(el.screen.src.endsWith('after'));
});

test('burst taps keep their geometry and use distinct sequence numbers before new pixels', async () => {
  const {calls, claim, tap} = await viewer();
  await claim();
  tap(); tap(); tap();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.after), [undefined,1,2]);
  await flush();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => [c.seq,c.screenshot_id]),
    [[1,'seen'],[2,'seen'],[3,'seen']]);
});

for (const cause of ['offline', 'device_locked', 'unknown']) {
  test('never retry in-flight commands after ' + cause, async () => {
    const {events, el, api, calls, push, claim, tap} = await viewer();
    await claim();
    let complete;
    api.input = new Promise(r => { complete = r; });
    tap(); tap();
    if (cause === 'offline') events.offline();
    if (cause === 'device_locked') push({error:cause});
    await flush();
    complete(cause === 'unknown' ? {error:cause} : {ok:true});
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(calls.filter(c => c.op === 'input').length, 2);
    if (cause === 'device_locked') assert.equal(el.release.disabled, false);
  });
}

test('direct release never waits for the next frame and ignores late pixels', async () => {
  const {el, api, calls, push, claim} = await viewer('', {claim: {session: 'direct'}});
  await claim();
  assert.equal(el.releaseLabel.textContent, 'End');
  assert.equal(el.release['aria-label'], 'End control');
  assert.equal(el.return.textContent, 'End control');
  let complete;
  api.release = new Promise(r => { complete = r; });
  el.release.onclick();
  const returned = el.return.onclick();
  assert.deepEqual(calls.at(-1), {op: 'release', session: 'direct'});
  push({...frame,seq:0});
  await flush();
  complete({ok:true});
  await returned;
  assert.equal(el.screen.src, undefined);
});

test('the editor follows keyboard resize and pan, then returns to normal viewport sizing', async () => {
  const events = {};
  const viewport = {height:775, offsetTop:0, scale:1.003, addEventListener(k, fn) { events[k] = fn; }};
  const {el, claim, calls} = await viewer('', {viewport});
  await claim();
  el.editor.hidden = true;
  el.keyboard.onclick();
  viewport.height = 492;
  events.resize();
  viewport.offsetTop = 283;
  events.scroll();
  assert.equal(el.viewer.style.height, '492px');
  assert.equal(el.viewer.style.top, '283px');
  viewport.scale = 1.5;
  events.resize();
  assert.equal(el.viewer.style.height, '');
  viewport.scale = 1;
  events.resize();
  el.keyboard.onclick();
  events.scroll();
  assert.equal(el.viewer.style.height, '');
  assert.equal(el.viewer.style.top, '');
  assert.equal(calls.some(c => c.op === 'input'), false);
});

test('Korean IME sends only on explicit commit, unknown outcome never retries', async () => {
  const {el, api, calls, tick, claim} = await viewer();
  await claim();
  api.input = {error: 'unknown'};
  el.draft.oncompositionstart();
  el.draft.value = '한ㄱ';
  el.send.onclick();
  el.draft.oncompositionend();
  el.draft.value = '한글';
  el.send.onclick();
  await flush();
  await tick();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.text), ['한글']);
  assert.equal(calls.at(-1).op, 'disconnect');
  assert.equal(el.draft.value, '');
});

test('pinch zoom is local, long press and swipe reach the phone', async () => {
  const {el, calls, push, claim} = await viewer();
  await claim();
  const stage = el.stage;
  stage.onpointerdown(event(100, 100));
  stage.onpointerdown(event(160, 100, 0, 2));
  stage.onpointermove(event(220, 100, 0, 2));
  stage.onpointerup(event(220, 100, 0, 2));
  stage.onpointerup(event(100, 100));
  assert.equal(el.zoom.textContent, '2×');
  stage.onpointerdown(event(150, 400));
  stage.onpointerup(event(150, 400, 650));
  await flush();
  push({...frame,seq:1});
  await flush();
  stage.onpointerdown(event(150, 400));
  stage.onpointerup(event(140, 200, 300));
  await flush();
  assert.deepEqual(calls.filter(c => c.op === 'input').map(c => c.action), ['long_press', 'swipe']);
});

test('an interrupted claim cannot show a frame after the tab becomes visible again', async () => {
  const {api, el, calls, document, events} = await viewer();
  let complete;
  api.claim = new Promise(r => { complete = r; });
  const pending = el.claim.onclick();
  document.hidden = true;
  events.visibilitychange();
  document.hidden = false;
  events.visibilitychange();
  complete({session: 'interrupted'});
  await pending;
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim', 'disconnect']);
});

test('passkey sign-in requires an explicit action and then a separate confirmation', async () => {
  const {el, calls, api, navigator} = await viewer('#id', {status: {error: 'unauthorized'}});
  assert.equal(el.login.hidden, false);
  assert.deepEqual(calls.map(c => c.op), ['status']);
  api['login-begin'] = {flow: 'f', publicKey: {challenge: 'AQ'}};
  navigator.credentials.get = async () => ({toJSON: () => ({type: 'public-key', id: 'mock'})});
  api.status = {state: 'pending', client: 'Pickle'};
  await el.signin.onclick();
  assert.equal(el.ready.hidden, false);
  assert.equal(el.client.textContent, 'Pickle');
  assert.deepEqual(calls.map(c => c.op), ['status', 'login-begin', 'login-finish', 'status']);
  assert.deepEqual(calls[2].credential, {type: 'public-key', id: 'mock'});
});

test('unchanged pixels refresh the reference without replacing the visible image', async () => {
  const {el, push, calls, claim, tap} = await viewer();
  await claim();
  const before = el.screen.src;
  push({...frame, seq:0, screenshot_id:'fresh', unchanged:true, base64:undefined});
  await flush();
  assert.equal(el.screen.src, before);
  tap();
  await flush();
  assert.equal(calls.at(-1).screenshot_id, 'fresh');
});

test('apply split JPEG patches offscreen until the latest input sequence is visible', async () => {
  const {claim, el, tap, push} = await viewer();
  await claim();
  tap();
  push({...frame, seq:0, patch_y:64, patch_height:64, base64:'strip'});
  await flush();
  assert.ok(el.screen.src.endsWith('mock'));
  push({...frame, seq:1, unchanged:true, base64:undefined});
  await flush();
  assert.ok(el.screen.src.endsWith('strip'));
  push({error:'protected_ui'});
  await flush();
  assert.equal(el.screen.width, 0);
  push({...frame, seq:1, patch_y:64, patch_height:64, base64:'strip'});
  await flush();
  assert.equal(el.screen.hidden, true);
  assert.equal(el.retry.hidden, false);
});


async function peerViewer(replies = {}, candidates = []) {
  const sent = [];
  const channel = {
    send(text) { sent.push(JSON.parse(text)); },
    close() { this.closed = true; this.onclose?.(); },
  };
  const rtc = {
    time:0, now() { return this.time; },
    Connection:class {
      constructor(config) { rtc.config = config; }
      createDataChannel(label, opts) { rtc.label = label; rtc.opts = opts; return channel; }
      async createOffer() { return {type:'offer', sdp:'original'}; }
      async setLocalDescription() {
        this.localDescription = {sdp:'gathered'};
        for (const candidate of [...candidates, null]) this.onicecandidate({candidate});
      }
      async setRemoteDescription(answer) { rtc.answer = answer; }
      close() { rtc.closed = true; }
    },
  };
  const ctx = await viewer('', {claim:{session:'first', stun:'stun:test.invalid'}, rtc:{sdp:'answer'}, ...replies}, rtc);
  await ctx.claim();
  const send = (...records) => {
    if (replies.binary) {
      const data = Uint8Array.from(Buffer.concat(records.map(record => binaryRecord(record))));
      channel.onmessage({data:data.slice(0, 7).buffer});
      channel.onmessage({data:data.slice(7).buffer});
      return;
    }
    const data = records.map(record => JSON.stringify(record) + '\n').join('');
    channel.onmessage({data:data.slice(0, 7)});
    channel.onmessage({data:data.slice(7)});
  };
  const full = {...frame, seq:0, path:1, screenshot_id:'peer-frame', base64:'direct'};
  const open = async () => {
    channel.onopen();
    send(full);
    await flush();
  };
  return {...ctx, rtc, sent, channel, full, send, open};
}

test('switch input only after a direct frame, acknowledge bursts and keep HTTP heartbeat', async () => {
  const {rtc, channel, calls, tap, el, sent, full, send, push} = await peerViewer();
  assert.equal(rtc.config.iceServers[0].urls, 'stun:test.invalid');
  assert.equal(rtc.label, 'take');
  assert.equal(rtc.opts.ordered, true);
  assert.deepEqual(calls.at(-1), {op:'rtc', session:'first', sdp:'original'});
  assert.equal(rtc.answer.type, 'answer');
  assert.equal(rtc.answer.sdp, 'answer');
  channel.onopen();
  tap();
  assert.equal(calls.at(-1).op, 'input');
  await flush();
  rtc.time = 4000;
  send({...full, seq:1});
  await flush();
  assert.equal(el.peer.hidden, false);
  assert.ok(el.screen.src.endsWith('direct'));
  assert.deepEqual(calls.at(-1), {op:'heartbeat', session:'first'});
  tap(); tap();
  assert.deepEqual(sent, [
    {seq:2, screenshot_id:'peer-frame', action:'tap', x:150, y:900},
    {seq:3, after:2, screenshot_id:'peer-frame', action:'tap', x:150, y:900},
  ]);
  assert.equal(el.release.disabled, true);
  send({ack:2}, {...full, seq:3, base64:'applied'}, {ack:3});
  push({...frame, seq:3, base64:'late'});
  await flush();
  assert.equal(el.release.disabled, false);
  assert.ok(el.screen.src.endsWith('applied'));
  await el.return.onclick();
  assert.equal(rtc.closed, true);
  assert.equal(channel.closed, true);
  assert.equal(calls.at(-1).op, 'release');
});

test('guard errors reset pending JPEG decodes immediately and block new input', async () => {
  const {open, rtc, el, full, send, tap, sent, push} = await peerViewer();
  await open();
  let finish;
  rtc.decoding = new Promise(resolve => { finish = resolve; });
  send({...full, base64:'slow'}, {...full, base64:'strip', patch_height:64});
  await flush();
  send({path:1, error:'protected_ui'});
  assert.equal(el.screen.hidden, true);
  finish();
  push({...frame, seq:0});
  await flush();
  tap();
  assert.equal(sent.length, 0);
  assert.equal(el.screen.src, undefined);
  send(full);
  await flush();
  assert.ok(el.screen.src.endsWith('direct'));
});

test('stall falls back without replaying an acknowledged tap or accepting stale paths', async () => {
  const {tick, open, el, tap, send, calls, push, full, sent} = await peerViewer();
  await open();
  tap();
  send({ack:1});
  await flush();
  await tick();
  assert.deepEqual(calls.at(-1), {op:'relay', session:'first'});
  assert.equal(el.peer.hidden, true);
  push({...frame, path:2, seq:1, base64:'fallback'});
  push({...frame, seq:1, base64:'late-http'});
  send({...full, seq:1, base64:'late-direct'});
  await flush();
  assert.ok(el.screen.src.endsWith('fallback'));
  tap();
  assert.equal(sent.length, 1);
  assert.equal(calls.at(-1).op, 'input');
  assert.equal(calls.at(-1).seq, 2);
});

for (const reason of ['close', 'stall', 'error', 'relay']) {
  test('never replay an unconfirmed direct input on ' + reason, async () => {
    const {tick, open, el, tap, send, calls, push, channel, sent} = await peerViewer();
    await open();
    tap();
    if (reason === 'close') channel.close();
    if (reason === 'stall') await tick();
    if (reason === 'error') send({ack:1, error:'unknown'});
    if (reason === 'relay') push({...frame, path:2, seq:1});
    await flush();
    assert.equal(el.screen.hidden, true);
    assert.equal(el.peer.hidden, true);
    assert.equal(sent.length, 1);
    assert.equal(calls.at(-1).op, 'disconnect');
    assert.equal(calls.filter(c => c.op === 'input' || c.op === 'relay').length, 0);
  });
}

test('unavailable direct transport leaves HTTP frames and input usable', async () => {
  const {rtc, push, el, tap, calls} = await peerViewer({rtc:{error:'unavailable'}});
  assert.equal(rtc.closed, true);
  push({...frame, seq:0, base64:'http'});
  await flush();
  assert.ok(el.screen.src.endsWith('http'));
  tap();
  assert.equal(calls.at(-1).op, 'input');
  assert.equal(calls.filter(c => c.op === 'rtc').length, 1);
});

test('a delayed HTTP decode cannot replace the new direct canvas or its patch base', async () => {
  const {rtc, push, open, send, full, el} = await peerViewer();
  let finish;
  rtc.decoding = new Promise(resolve => { finish = resolve; });
  push({...frame, seq:0, base64:'slow'});
  await flush();
  await open();
  assert.ok(el.screen.src.endsWith('direct'));
  finish();
  await flush();
  send({...full, unchanged:true, base64:undefined});
  await flush();
  assert.ok(el.screen.src.endsWith('direct'));
});

test('a late answer cannot activate a viewer after Safari has gone into the background', async () => {
  let answer;
  const rtc = new Promise(resolve => { answer = resolve; });
  const {events, document, el, rtc:peer, channel, calls} = await peerViewer({rtc});
  document.hidden = true;
  events.visibilitychange();
  answer({sdp:'late'});
  await flush();
  assert.equal(peer.closed, true);
  assert.equal(channel.closed, true);
  assert.equal(peer.answer, undefined);
  assert.equal(el.screen.hidden, true);
  assert.equal(calls.at(-1).op, 'disconnect');
});


test('only a public IPv4 UDP mapping accompanies the original offer', async () => {
  const {calls} = await peerViewer({}, [
    {type:'host', protocol:'udp', address:'192.168.0.5', port:5000},
    {type:'srflx', protocol:'tcp', address:'203.0.113.1', port:5001},
    {type:'srflx', protocol:'udp', address:'2001:db8::1', port:5002},
    {type:'srflx', protocol:'udp', address:'203.0.113.1', port:5003},
    {type:'srflx', protocol:'udp', address:'203.0.113.2', port:5004},
  ]);
  assert.deepEqual(calls.at(-1), {op:'rtc', session:'first', sdp:'original', endpoint:'203.0.113.1:5003'});
});

test('tailnet only keeps all traffic on the existing HTTPS connection', async () => {
  const {calls, rtc, tap} = await peerViewer({claim:{session:'first', stun:''}});
  assert.equal(rtc.config, undefined);
  tap();
  assert.deepEqual(calls.map(c => c.op), ['status', 'claim', 'stream', 'input']);
});

test('a window switch pauses gestures until a fresh frame without a security alert', async () => {
  const {claim, calls, tick, tap, push, el} = await viewer();
  await claim();
  push({error:'screenshot_failed', switching:true});
  await flush();
  assert.equal(el.status.textContent, JSON.parse(strings).take_switching);
  assert.equal(el.warning.hidden, true);
  assert.ok(el.screen.src.endsWith('mock'));
  tap();
  assert.equal(calls.filter(c => c.op === 'input').length, 0);
  push({...frame, seq:0, base64:'new-app', screenshot_id:'new-id'});
  await flush();
  await tick();
  assert.ok(el.screen.src.endsWith('new-app'));
  tap();
  assert.equal(calls.at(-1).screenshot_id, 'new-id');
});

test('transition timeout clears only old pixels, even during a slow replacement decode', async () => {
  const {open, rtc, send, el, tick, full} = await peerViewer();
  await open();
  let finish;
  rtc.decoding = new Promise(resolve => { finish = resolve; });
  send({path:1, error:'stale_screenshot'}, {...full, base64:'slow'});
  await flush();
  await tick(500);
  assert.equal(el.screen.src, undefined);
  finish();
  await flush();
  assert.ok(el.screen.src.endsWith('slow'));
});

test('real guards immediately hide a transitioning screen and explain the reason', async () => {
  const {claim, push, el, tap, calls} = await viewer();
  await claim();
  for (const [error, label] of Object.entries({
    blocked_app:'take_guarded', blocked_notification:'take_notification',
    protected_ui:'take_capture_consent', screenshot_consent:'take_capture_consent', device_locked:'take_locked',
    screen_off:'take_screen_off', accessibility_disabled:'take_accessibility',
    screenshot_failed:'take_unavailable',
  })) {
    push({error:'stale_screenshot'});
    push({error});
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(el.warning.textContent, JSON.parse(strings)[label]);
    tap();
    push({...frame, seq:0});
    await flush();
    assert.equal(el.warning.hidden, true);
  }
  assert.equal(calls.filter(c => c.op === 'input').length, 0);
});


test('a pending keyguard check hides pixels immediately and never replays input', async () => {
  const {open, send, el, tap, sent, full} = await peerViewer();
  await open();
  const checking = {path:1, error:'screenshot_failed', checking_lock:true};
  send(checking);
  assert.equal(el.screen.src, undefined);
  assert.equal(el.warning.hidden, true);
  tap();
  assert.equal(sent.length, 0);
  send(full);
  await flush();
  assert.equal(el.screen.hidden, false);
  assert.equal(el.warning.hidden, true);
  send(checking, {path:1, error:'device_locked'});
  assert.equal(el.screen.src, undefined);
  assert.equal(el.warning.textContent, JSON.parse(strings).take_locked);
  tap();
  assert.equal(sent.length, 0);
});


test('a tap on the disabled navigation row cannot send a second command', async () => {
  const {claim, calls, el} = await viewer();
  await claim();
  let prevented = 0;
  const event = {touches:[{}], preventDefault() { prevented++; }};
  el.nav.ontouchstart({...event, target:el.keyboard});
  assert.equal(prevented, 0);
  el.nav.ontouchstart({...event, target:el.nav});
  el.nav.ondblclick(event);
  assert.equal(prevented, 2);
  assert.equal(calls.filter(c => c.op === 'input').length, 0);
});

test('binary HTTPS reassembles arbitrary chunks and decodes only changed rectangles', async () => {
  const {claim, calls, bytes, api, el, draws, blobs, revoked, tap} = await viewer('', {binary:true});
  await claim();
  assert.deepEqual(calls.at(-1), {op:'stream', session:'first', binary:true});
  assert.equal(el.screen.src, 'blob:1');
  assert.deepEqual(revoked, ['blob:1']);
  const jpeg = Buffer.from([255,216,0,10,255,217]);
  api.decodeSize = [128, 64];
  const patch = binaryRecord({...frame, seq:0, patch_x:32, patch_y:128, patch_width:128, patch_height:64}, jpeg);
  for (const byte of patch) bytes(Uint8Array.of(byte));
  await flush();
  assert.deepEqual(draws.at(-2), [32,128]);
  assert.equal(el.screen.src, 'blob:2');
  assert.equal(blobs[1].type, 'image/jpeg');
  assert.deepEqual(Buffer.from(await blobs[1].arrayBuffer()), jpeg);
  bytes(Buffer.concat([
    binaryRecord({...frame, seq:0, patch_width:128, patch_height:64}, jpeg),
    binaryRecord({...frame, base64:undefined, seq:0, screenshot_id:'최신', unchanged:true}),
  ]));
  await flush();
  assert.deepEqual(draws.at(-2), [0,0]);
  assert.equal(el.screen.src, 'blob:3');
  assert.deepEqual(revoked, ['blob:1', 'blob:2', 'blob:3']);
  tap();
  assert.equal(calls.at(-1).screenshot_id, '최신');
});

test('binary RTC accepts split acknowledgements, hides obsolete pixels and resumes binary HTTPS', async () => {
  const {channel, open, send, tap, sent, full, api, el, push, calls, revoked} = await peerViewer({binary:true});
  assert.equal(channel.binaryType, 'arraybuffer');
  await open();
  assert.equal(el.peer.hidden, false);
  tap();
  send({ack:1}, {...full, seq:1});
  await flush();
  assert.equal(sent.length, 1);
  assert.equal(el.release.disabled, false);
  let finish;
  api.decoding = new Promise(resolve => { finish = resolve; });
  send({...full, seq:1});
  await flush();
  send({path:1, error:'device_locked'});
  assert.equal(el.screen.src, undefined);
  assert.deepEqual(revoked, ['blob:1', 'blob:2', 'blob:3', 'blob:4']);
  finish();
  await flush();
  assert.equal(el.screen.src, undefined);
  channel.close();
  assert.equal(calls.at(-1).op, 'relay');
  push({...frame, path:2, seq:1});
  await flush();
  assert.equal(el.screen.src, 'blob:5');
  assert.deepEqual(revoked, ['blob:1', 'blob:2', 'blob:3', 'blob:4', 'blob:5']);
  tap();
  assert.equal(calls.at(-1).op, 'input');
  assert.equal(calls.at(-1).seq, 2);
});

test('malformed binary RTC during a tap freezes control without replay', async () => {
  const {channel, open, tap, calls, sent, el} = await peerViewer({binary:true});
  await open();
  tap();
  channel.onmessage({data:'{"ack":1}\n'});
  await flush();
  assert.equal(sent.length, 1);
  assert.equal(el.screen.src, undefined);
  assert.equal(calls.at(-1).op, 'disconnect');
  assert.ok(!calls.some(c => c.op === 'input' || c.op === 'relay'));
});

test('invalid binary framing clears the viewer before allocating or decoding more images', async () => {
  for (const bad of [
    Buffer.alloc(8),
    Buffer.from([0,0,64,1,0,0,0,0]),
    Buffer.from([0,0,0,2,0,64,0,1]),
    binaryRecord({...frame, seq:0}, Buffer.alloc(0)),
    binaryRecord({...frame, seq:0, unchanged:true}),
    binaryRecord({error:'device_locked'}, Buffer.of(1)),
  ]) {
    const {claim, bytes, calls, el, blobs} = await viewer('', {binary:true});
    await claim();
    bytes(bad);
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(calls.at(-1).op, 'disconnect');
    assert.equal(blobs.length, 1);
  }
});

test('reject out-of-bounds rectangles and revoke blob URLs on size or decode failure', async () => {
  for (const patch of [
    {patch_x:-1}, {patch_x:800}, {patch_y:1750}, {patch_width:0},
    {patch_height:0}, {patch_x:1.5}, {patch_width:100}, {decodeError:true},
  ]) {
    const {claim, push, api, el, calls, blobs, revoked} = await viewer('', {binary:true});
    await claim();
    api.decodeSize = [128,64];
    api.decodeError = patch.decodeError;
    push({...frame, seq:0, patch_width:128, patch_height:64, ...patch});
    await flush();
    assert.equal(el.screen.src, undefined);
    assert.equal(calls.at(-1).op, 'disconnect');
    assert.equal(blobs.length, revoked.length);
  }
});

test('time the latest input to its matching frame, ignoring old frames and clearing on lock', async () => {
  const {rtc, el, tap, push} = await peerViewer({claim:{session:'first', stun:''}});
  push({...frame, route:'relay', seq:0});
  await flush();
  assert.equal(el.peer.textContent, 'TS Relay');
  assert.equal(el.latency.hidden, true);
  rtc.time = 100;
  tap();
  rtc.time = 200;
  tap();
  rtc.time = 250;
  push({...frame, route:'relay', seq:1});
  await flush();
  assert.equal(el.latency.hidden, true);
  rtc.time = 480;
  push({...frame, route:'relay', seq:2});
  await flush();
  assert.equal(el.latency.textContent, '280 ms');
  assert.equal(el.latency.hidden, false);
  push({...frame, route:'direct', seq:2});
  await flush();
  assert.equal(el.peer.textContent, 'TS Direct');
  assert.equal(el.latency.hidden, true);
  push({error:'device_locked'});
  await flush();
  assert.equal(el.peer.hidden, true);
});

test('fit the phone to the available height and switch to a strip for a wide image', async () => {
  const {el, claim, push, api} = await viewer('', {binary:true});
  el.area.clientWidth = 430;
  el.area.clientHeight = 775;
  await claim();
  api.decodeSize = [540, 1200];
  push({...frame, seq:0, image_width:540, image_height:1200});
  await flush();
  assert.equal(el.workspace['data-layout'], 'side');
  assert.equal(el.screen.style.width, 'min(100%, 45cqh)');
  api.decodeSize = [1200, 540];
  push({...frame, seq:0, image_width:1200, image_height:540});
  await flush();
  assert.equal(el.workspace['data-layout'], 'bottom');
  assert.equal(el.screen.width, 1200);
  assert.equal(el.screen.height, 540);
});

test('canceling the compact return button keeps the session and screen', async () => {
  const {el, claim, calls} = await viewer();
  await claim();
  el.release.onclick();
  assert.equal(el.confirm.open, true);
  assert.equal(el.return.textContent, 'Return control to Pickle');
  el.cancel.onclick();
  assert.equal(el.confirm.open, false);
  assert.equal(el.screen.hidden, false);
  assert.equal(calls.some(c => c.op === 'release'), false);
});

test('an input the phone refused leaves the owner in control, an unknown one does not', async () => {
  const {el, api, push, claim, calls, tap} = await viewer();
  await claim();
  let seq = 0;
  for (const error of ['stale_screenshot', 'out_of_bounds', 'gesture_rejected', 'obscured', 'global_action_failed',
    'ime_text_unavailable', 'ime_text_incomplete', 'ime_password', 'ime_changed', 'replace_unsupported', 'append_unsupported']) {
    api.input = {error};
    tap();
    await flush();
    assert.ok(!calls.some(c => c.op === 'disconnect'), error);
    assert.equal(el.warning.textContent, JSON.parse(strings).take_input_failed, error);
    push({...frame, seq:++seq, screenshot_id:'after-' + error});
    await flush();
    assert.equal(el.warning.hidden, true);
  }
  api.input = {error:'unknown'};
  tap();
  assert.equal(calls.at(-1).screenshot_id, 'after-append_unsupported');
  await flush();
  assert.ok(calls.some(c => c.op === 'disconnect'));
});

for (const binary of [false,true]) {
  test('late text refusal preserves the new frame and patch base, binary=' + binary, async () => {
    const {el, api, push, claim, calls, tap} = await viewer('', {binary});
    await claim();
    let finish;
    api.input = new Promise(resolve => { finish = resolve; });
    el.draft.value = 'edit';
    el.send.onclick();
    await flush();
    push({...frame, seq:1, screenshot_id:'updated'});
    await flush();
    finish({error:'no_focused_field'});
    await flush();
    push({...frame, seq:1, screenshot_id:'current', base64:undefined, unchanged:true});
    await flush();
    assert.equal(el.screen.hidden, false);
    assert.ok(!calls.some(c => c.op === 'disconnect'));
    api.input = {ok:true};
    tap();
    assert.equal(calls.at(-1).screenshot_id, 'current');
  });
}

test('code and passkey sign-in need no remember choice', async () => {
  const {el, calls, api, navigator} = await viewer('', {status:{error:'unauthorized'}});
  assert.equal(el.remember, undefined);
  el.code.value = '123 456';
  el.pair.onsubmit({preventDefault() {}});
  await flush();
  assert.deepEqual(calls.find(c => c.op === 'pair'), {op:'pair', pairing_code:'123456'});
  api['login-begin'] = {flow:'f', publicKey:{challenge:'AQ'}};
  navigator.credentials.get = async () => ({toJSON: () => ({id:'mock'})});
  await el.signin.onclick();
  assert.deepEqual(calls.find(c => c.op === 'login-finish'), {
    op:'login-finish', flow:'f', credential:{id:'mock'},
  });
});

// A decoder that shows each picture at once, or when a test says so.
function decoder() {
  const log = {configs: [], chunks: [], images: [], closed: 0, hold: false, behind: 0};
  log.show = () => {
    const {timestamp} = log.chunks.at(-1 - log.behind) || {};
    if (!timestamp) return;
    log.images.push(timestamp);
    log.output({timestamp, src: 'picture ' + timestamp, close() { log.freed = (log.freed || 0) + 1; }});
  };
  log.Decoder = class {
    constructor({output, error}) { log.output = output; log.error = error; }
    configure(config) { log.configs.push(config); log.configure?.(); }
    decode(chunk) { log.chunks.push(chunk); if (!log.hold) log.show(); }
    close() { log.closed++; }
  };
  return log;
}
const start = [0, 0, 0, 1];
const sps = [0x67, 0x42, 0xc0, 0x1f, 9], pps = [0x68, 0xce, 6];
const keyUnit = [...start, ...sps, ...start, ...pps, 0, ...start, 0x65, 1, 2, 3];
const deltaUnit = [...start, 0x41, 7, 8];
function videoRecord(units, extra = {}) {
  return binaryRecord({image_width: 900, image_height: 1800, screenshot_id: 'v1', seq: 0, video_cursor: 1,
    units: units.map(u => u.length), ...extra}, Buffer.from(units.flat()));
}
async function videoViewer(replies = {}) {
  const log = decoder();
  const v = await viewer(undefined, {binary: true, decoder: log.Decoder, ...replies});
  await v.claim();
  return {...v, log};
}

test('video is only offered by a browser that can decode it', async () => {
  const {calls} = await videoViewer();
  assert.equal(calls.find(c => c.op === 'stream').video, true);
  const old = await viewer(undefined, {binary: true});
  await old.claim();
  assert.equal('video' in old.calls.find(c => c.op === 'stream'), false);
});

test('video reaches the decoder in the MP4 form with its parameter sets in the configuration', async () => {
  const {bytes, log, el, tap, calls} = await videoViewer();
  bytes(videoRecord([keyUnit, deltaUnit], {key: true}));
  await flush();
  assert.equal(log.configs.length, 1);
  assert.equal(log.configs[0].codec, 'avc1.42c01f');
  assert.deepEqual([...log.configs[0].description], [1, 0x42, 0xc0, 0x1f, 255, 225, 0, 5, ...sps, 1, 0, 3, ...pps]);
  assert.deepEqual(log.chunks.map(c => c.type), ['key', 'delta']);
  assert.deepEqual([...log.chunks[0].data], [0, 0, 0, 4, 0x65, 1, 2, 3]);
  assert.deepEqual([...log.chunks[1].data], [0, 0, 0, 3, 0x41, 7, 8]);
  // Only the newest picture is drawn, and every one of them is freed.
  assert.equal(el.screen.src, 'picture 2');
  assert.equal(log.freed, 2);
  tap();
  assert.equal(calls.at(-1).screenshot_id, 'v1');
});

test('pictures from before a tap are decoded but not presented as its result', async () => {
  const {bytes, log, el, tap} = await videoViewer();
  bytes(videoRecord([keyUnit], {key: true}));
  await flush();
  tap();
  await flush();
  bytes(videoRecord([deltaUnit], {seq: 0, video_cursor: 2}));
  await flush();
  assert.equal(log.chunks.length, 2);
  assert.equal(el.screen.src, 'picture 1');
  bytes(videoRecord([], {seq: 1, unchanged: true, units: undefined, screenshot_id: 'v2', video_cursor: 2}));
  await flush();
  assert.equal(el.screen.src, 'picture 2');
});

test('a decoder that holds one picture back does not hold up the ones after it', async () => {
  const {bytes, log, el, tick} = await videoViewer();
  log.hold = true;
  bytes(videoRecord([keyUnit], {key: true}));
  await flush();
  await tick(500);
  for (let i = 2; i < 6; i++) {
    bytes(videoRecord([deltaUnit], {video_cursor: i}));
    await flush();
    log.show();
  }
  bytes(videoRecord([deltaUnit], {video_cursor: 6}));
  await flush();
  assert.equal(log.chunks.length, 6);
  assert.equal(el.screen.src, 'picture 5');
  assert.equal(el.viewer.hidden, false);
});

for (const [name, fail] of [
  ['a decoding error', log => log.error(new Error('broken'))],
  ['a picture without its base', (log, bytes) => { log.output = null; bytes(videoRecord([deltaUnit])); }],
]) {
  test(name + ' continues with JPEGs in the same session', async () => {
    const {bytes, log, el, calls, push} = await videoViewer();
    if (!log.output || name === 'a decoding error') {
      bytes(videoRecord([keyUnit], {key: true}));
      await flush();
    }
    fail(log, bytes);
    await flush();
    assert.equal(calls.filter(c => c.op === 'still').length, 1);
    assert.equal(el.screen.hidden, true);
    // Records already on their way build on the lost video.
    bytes(videoRecord([deltaUnit]));
    bytes(videoRecord([], {unchanged: true, units: undefined}));
    await flush();
    assert.equal(el.viewer.hidden, false);
    assert.equal(el.screen.hidden, true);
    push({...frame, seq: 0, screenshot_id: 'jpeg'});
    await flush();
    assert.equal(el.screen.hidden, false);
    assert.equal(calls.some(c => c.op === 'disconnect'), false);
  });
}

test('losing the screen closes the decoder', async () => {
  const {bytes, log, push} = await videoViewer();
  bytes(videoRecord([keyUnit], {key: true}));
  await flush();
  push({error: 'device_locked'});
  await flush();
  assert.equal(log.closed, 1);
});

async function watcher(replies = {}) {
  const log = decoder();
  const v = await viewer(replies.hash || '', {binary: true, decoder: log.Decoder, status: {state: 'idle', video: true}, frame: {error: 'screenshot_failed'}, ...replies});
  const watch = async () => { v.el.watch.onclick(); await flush(); };
  return {...v, log, watch};
}

test('the page opens the screen first when it can, and control as before when it cannot', async () => {
  const offers = async replies => {
    const {el, calls} = await watcher(replies);
    return [!el.watch.hidden, !el.claim.hidden, calls[0].video];
  };
  assert.deepEqual(await offers(), [true, false, true]);
  // The owner may open an agent's invitation only to look.
  assert.deepEqual(await offers({status: {state: 'pending', client: 'Pickle', video: true}}), [true, false, true]);
  assert.deepEqual(await offers({status: {state: 'idle', video: false}}), [false, true, true]);
  assert.deepEqual(await offers({status: {state: 'disconnected', video: true}}), [false, true, true]);
  assert.deepEqual(await offers({status: {state: 'idle'}, decoder: undefined}), [false, true, undefined]);
});

test('watching shows the phone but sends nothing to it', async () => {
  const {bytes, el, tap, calls, tick, watch} = await watcher();
  await watch();
  bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
  assert.equal(el.status.textContent, 'Watching');
  assert.equal(el.release['aria-label'], 'Stop watching');
  assert.ok(el.nav.classes.has('watching'));
  tap();
  el.draft.value = 'text';
  el.send.onclick();
  await tick(2000);
  assert.deepEqual(calls.map(c => c.op), ['status', 'watch']);
  el.release.onclick();
  await flush();
  assert.equal(el.confirm.open, undefined);
  assert.equal(el.viewer.hidden, true);
  assert.equal(el.watch.hidden, false);
  assert.deepEqual(calls.map(c => c.op), ['status', 'watch', 'status']);
});

test('taking over from watching asks the phone like any other claim', async () => {
  const {bytes, el, calls, watch} = await watcher({claim: {session: 'mine'}});
  await watch();
  bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
  await flush();
  await el.takeOver.onclick();
  await flush();
  assert.deepEqual(calls.map(c => c.op), ['status', 'watch', 'claim', 'stream']);
  assert.equal(calls.at(-1).session, 'mine');
  assert.equal(el.nav.classes.has('watching'), false);
  assert.equal(el.viewer.hidden, false);
});

test('returning control goes back to watching on the same page', async () => {
  // Also after a lost connection, when the page opened on Reconnect.
  for (const state of ['idle', 'disconnected']) {
    const {bytes, el, calls, watch, claim} = await watcher({claim: {session: 'mine'}, status: {state, video: true}});
    if (state === 'idle') { await watch(); await el.takeOver.onclick(); }
    else await claim();
    await flush();
    calls.length = 0;
    el.release.onclick();
    assert.equal(el.confirm.open, true);
    await el.return.onclick();
    await flush();
    assert.deepEqual(calls.map(c => c.op), ['release', 'watch']);
    assert.equal(el.viewer.hidden, false);
    assert.equal(el.gate.hidden, true);
    assert.ok(el.nav.classes.has('watching'));
    bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
    await flush();
    assert.equal(el.status.textContent, 'Watching');
    assert.equal(el.takeOver.disabled, false);
    assert.equal(el.release.disabled, false);
  }
});

test('the phone can be taken again on the page that returned it', async () => {
  // The server refuses an invitation that was used: TestTakeInvitationAndControl.
  const {el, calls, api, watch, claim} = await watcher({claim: {session: 'mine'}, hash: '#invitation'});
  const requests = op => calls.filter(c => c.op === op).map(c => c.request);
  await watch();
  await claim();
  await el.return.onclick();
  await flush();
  assert.equal(calls.at(-1).op, 'watch');
  await el.takeOver.onclick();
  await flush();
  assert.deepEqual(requests('claim'), ['invitation', '']);
  assert.equal(el.viewer.hidden, false);
  // Stop watching asks for the state again, which an old invitation would fail too.
  await el.return.onclick();
  api.status = {state: 'idle', video: true};
  await el.release.onclick();
  await flush();
  assert.deepEqual(requests('status'), ['invitation', '']);
  assert.equal(el.ready.hidden, false);
});

test('a return that failed keeps the invitation, which is the way back into that turn', async () => {
  const {el, api, calls, claim} = await viewer('#invitation', {release: {error: 'release_failed'}});
  await claim();
  await el.return.onclick();
  await el.retry.onclick();
  await claim();
  delete api.release;
  await el.return.onclick();
  await claim();
  assert.deepEqual(calls.filter(c => c.op === 'claim').map(c => c.request), ['invitation', 'invitation', '']);
});

test('a page that was hidden while the phone was returned does not ask with the old invitation', async () => {
  const {el, events, document, api, calls, claim} = await viewer();
  await claim();
  let complete;
  api.release = new Promise(r => { complete = r; });
  const returned = el.return.onclick();
  document.hidden = true;
  events.visibilitychange();
  complete({ok: true});
  await returned;
  document.hidden = false;
  await el.retry.onclick();
  assert.equal(calls.at(-1).op, 'status');
  assert.equal(calls.at(-1).request, '');
});

test('signing out is offered to a signed-in browser only', async () => {
  const offered = async (status, hash) => !(await viewer(hash, {status})).el.signout.hidden;
  assert.equal(await offered({state: 'idle'}, ''), true);
  assert.equal(await offered({state: 'idle'}, '#setup'), true);
  assert.equal(await offered({state: 'active'}, ''), true); // Another window has control.
  assert.equal(await offered({state: 'idle', paused: true}, ''), true);
  assert.equal(await offered({error: 'request_expired'}), true);
  assert.equal(await offered({error: 'unauthorized'}, ''), false);
  assert.equal(await offered({error: 'forbidden'}, ''), false);
  let complete;
  assert.equal(await offered(new Promise(r => { complete = r; }), ''), false);
  complete({state: 'idle'});
});

test('signing out says so only when the server confirmed it', async () => {
  const labels = JSON.parse(strings);
  for (const [answer, panel, text] of [
    [{ok: true, held: false}, 'login', labels.take_signed_out],
    [{ok: true, held: true}, 'login', labels.take_signed_out_held],
    [{error: 'unauthorized'}, 'login', ''],
    [{error: 'save_failed'}, 'retry', labels.take_signout_failed],
    [{then: (_, reject) => reject(new TypeError('offline'))}, 'retry', labels.take_signout_failed],
  ]) {
    const {el, calls, api} = await viewer('', {signout: answer});
    await el.signout.onclick();
    assert.equal(calls.at(-1).op, 'signout');
    assert.equal(el[panel].hidden, false);
    assert.equal(el.notice.textContent, text);
    assert.equal(el.signout.hidden, panel === 'login');
    if (panel === 'login') continue;
    // The server may have done it all the same. Asking again tells.
    api.status = {error: 'unauthorized'};
    await el.retry.onclick();
    assert.equal(el.login.hidden, false);
  }
});

test('a failed return never claims to be watching', async () => {
  const {el, calls, watch} = await watcher({claim: {session: 'mine'}, release: {error: 'unknown'}});
  await watch();
  await el.takeOver.onclick();
  await flush();
  el.release.onclick();
  await el.return.onclick();
  await flush();
  assert.equal(el.viewer.hidden, true);
  assert.equal(calls.filter(c => c.op === 'watch').length, 1);
});

for (const [error, message] of [
  ['owner_control', /Someone took control/], ['server_paused', /paused/i], ['busy', /Another viewer/],
]) {
  test('watching ends on ' + error + ', before or after it started', async () => {
    const running = await watcher();
    await running.watch();
    running.push({error});
    await flush();
    const refused = await watcher({watch: {error}});
    await refused.watch();
    for (const {el, calls} of [running, refused]) {
      assert.equal(el.viewer.hidden, true);
      assert.match(el.notice.textContent, message);
      assert.deepEqual(calls.map(c => c.op), ['status', 'watch']);
    }
  });
}

test('watching says what the phone needs and goes on by itself', async () => {
  const {bytes, push, el, watch} = await watcher();
  await watch();
  push({error: 'screenshot_consent'});
  await flush();
  assert.match(el.warning.textContent, /Smooth video/);
  assert.equal(el.viewer.hidden, false);
  bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
  await flush();
  assert.equal(el.warning.hidden, true);
  assert.equal(el.screen.hidden, false);
});

test('a browser that fails to decode the video leads straight to control with pictures', async () => {
  for (const fail of [
    log => { log.configure = () => { throw new Error('NotSupportedError'); }; }, // Refused at once.
    log => { log.configure = () => log.error(new Error('NotSupportedError')); }, // The way Chrome says it.
    null, // It breaks later.
  ]) {
    const {bytes, log, el, calls, push, tap, watch, claim} = await watcher({claim: {session: 'mine'}});
    fail?.(log);
    await watch();
    bytes(videoRecord([keyUnit], {key: true, screenshot_id: 'watch'}));
    await flush();
    if (!fail) { log.error(new Error('broken')); await flush(); }
    assert.match(el.notice.textContent, /can’t play/);
    assert.equal(el.viewer.hidden, true);
    assert.equal(el.ready.hidden, false);
    assert.equal(el.claim.hidden, false);
    assert.equal(el.watch.hidden, true);
    await claim();
    assert.deepEqual(calls.map(c => c.op), ['status', 'watch', 'status', 'claim', 'stream']);
    assert.ok(calls.slice(2).every(c => !('video' in c)));
    push({...frame, seq: 0, screenshot_id: 'jpeg'});
    await flush();
    tap();
    assert.equal(calls.at(-1).screenshot_id, 'jpeg');
    // Nothing is left to go back to after returning control.
    await flush();
    el.release.onclick();
    await el.return.onclick();
    await flush();
    assert.equal(el.viewer.hidden, true);
    assert.equal(calls.filter(c => c.op === 'watch').length, 1);
  }
});

// Give every record its own number, as the phone does after a change.
const numbered = (id, units, extra) => videoRecord(units, {screenshot_id: 'v' + id, video_cursor: id, ...extra});
// No picture yet, so that the first one comes from the video.
const dark = {frame: {error: 'screenshot_failed'}};
const sent = calls => calls.filter(c => c.op === 'input').map(c => c.screenshot_id);

for (const behind of [0, 1, 2]) {
  test('a tap names the picture on the screen with a decoder ' + behind + ' behind', async () => {
    const {bytes, log, el, tap, calls, tick} = await videoViewer(dark);
    log.behind = behind;
    for (let i = 1; i <= 6; i++) {
      bytes(numbered(i, [i === 1 ? keyUnit : deltaUnit], i === 1 && {key: true}));
      await flush();
      await tick(500);
      if (i > behind) assert.equal(el.screen.src, 'picture ' + (i - behind));
      else assert.notEqual(el.screen.hidden, false);
    }
    tap();
    await flush();
    assert.deepEqual(sent(calls), ['v' + (6 - behind)]);
  });
}

test('nothing can be sent before the first picture is drawn', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer(dark);
  log.hold = true;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(1, [], {unchanged: true, units: undefined}));
  await flush();
  tap();
  await flush();
  assert.deepEqual(sent(calls), []);
  assert.equal(el.viewer.hidden, false);
  assert.equal(calls.some(c => c.op === 'disconnect'), false);
  // It comes out late, and the next record finds it.
  log.show();
  bytes(numbered(1, [], {unchanged: true, units: undefined}));
  await flush();
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1']);
});

test('a number for a picture that is still in the decoder is not used', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit]));
  await flush();
  // A fresh number for picture 2, while the screen still shows picture 1.
  bytes(numbered(9, [], {unchanged: true, units: undefined}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1']);
});

test('a record of several pictures only counts once its last one is drawn', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit, deltaUnit]));
  await flush();
  assert.equal(el.screen.src, 'picture 2');
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1']);
});

test('repeats free a still screen from a decoder that is behind', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit]));
  await flush();
  // The new picture and one repeat of it, then only repeats.
  bytes(numbered(3, [deltaUnit, deltaUnit], {repeats: 1}));
  await flush();
  assert.equal(el.screen.src, 'picture 3');
  bytes(numbered(4, [deltaUnit], {repeats: 1}));
  await flush();
  bytes(numbered(5, [], {unchanged: true, units: undefined}));
  await flush();
  assert.equal(el.screen.src, 'picture 4');
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v5']);
});

test('a picture keeps its own size and result while the next ones are decoded', async () => {
  const {bytes, log, el, tap, calls, tick} = await videoViewer();
  log.behind = 1;
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  await tick(500);
  bytes(numbered(2, [deltaUnit]));
  await flush();
  tap();
  await flush();
  // The first record with the result is not on the screen yet.
  bytes(numbered(3, [deltaUnit], {seq: 1}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
  bytes(numbered(4, [deltaUnit], {seq: 1, image_width: 1800, image_height: 900}));
  await flush();
  assert.equal(el.screen.src, 'picture 3');
  assert.equal(el.screen.width, 900);
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['v1', 'v3']);
});

test('a decoder that stops without an error gives way to pictures', async () => {
  const {bytes, log, el, calls, tick, push} = await videoViewer();
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  log.hold = true;
  for (let i = 2; i <= 62 && !calls.some(c => c.op === 'still'); i++) {
    bytes(numbered(i, [deltaUnit]));
    await flush();
    await tick(500);
  }
  assert.equal(calls.filter(c => c.op === 'still').length, 1);
  push({...frame, seq: 0, screenshot_id: 'jpeg'});
  await flush();
  assert.equal(el.screen.hidden, false);
});

test('the phone can go on with pictures by itself', async () => {
  const {bytes, log, el, calls, push, tap} = await videoViewer();
  bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  push({...frame, seq: 0, screenshot_id: 'jpeg'});
  await flush();
  assert.equal(log.closed, 1);
  tap();
  await flush();
  assert.deepEqual(sent(calls), ['jpeg']);
  bytes(numbered(1, [keyUnit], {key: true, seq: 1}));
  await flush();
  assert.equal(el.screen.src, 'picture 1');
});

test('checking the connection again shows no error of its own', async () => {
  const {el, api} = await watcher({status: {error: 'busy'}});
  assert.equal(el.retry.hidden, false);
  api.status = {state: 'idle', video: true};
  await el.retry.onclick({type: 'click'});
  assert.equal(el.watch.hidden, false);
  assert.equal(el.notice.textContent, '');
});

test('End still ends control where there is no screen to go back to', async () => {
  for (const [video, label] of [[false, 'End'], [true, 'Return']]) {
    const {el, claim} = await watcher({claim: {session: 'mine'}, status: {state: 'disconnected', video}});
    await claim();
    assert.equal(el.releaseLabel.textContent, label);
  }
});

// The phone starts another encoder when it is folded, turned or opened.
test('folding the phone changes the size of the picture and what a tap means', async () => {
  const {bytes, log, el, tap, calls} = await videoViewer(dark);
  bytes(numbered(1, [keyUnit], {key: true, image_width: 720, image_height: 1767}));
  await flush();
  const cover = [el.screen.width, el.screen.height];
  bytes(numbered(1, [keyUnit], {key: true, image_width: 1080, image_height: 1257, screenshot_id: 'inner'}));
  await flush();
  assert.deepEqual([cover, [el.screen.width, el.screen.height]], [[720, 1767], [1080, 1257]]);
  assert.equal(log.configs.length, 2);
  assert.equal(log.closed, 1);
  tap();
  await flush();
  const {screenshot_id, x, y} = calls.at(-1);
  assert.deepEqual([screenshot_id, x, y], ['inner', 180, 628]);
});

test('the black screen ends the video, pictures follow in control and nothing while watching', async () => {
  const control = await videoViewer(dark);
  control.bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  control.push({...frame, seq: 0, screenshot_id: 'behind'});
  await flush();
  assert.equal(control.log.closed, 1);
  assert.equal(control.el.status.textContent, 'You’re in control');
  const watching = await watcher();
  await watching.watch();
  watching.bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  watching.push({error: 'black_screen'});
  await flush();
  assert.equal(watching.el.screen.hidden, true);
  assert.match(watching.el.warning.textContent, /Black screen/);
  watching.bytes(numbered(1, [keyUnit], {key: true}));
  await flush();
  assert.equal(watching.el.screen.hidden, false);
  assert.equal(watching.el.warning.hidden, true);
  assert.deepEqual(watching.calls.map(c => c.op), ['status', 'watch']);
});

// What the phone says while it is dark or locked. Only there can a wake help.
const asleep = (error = 'screen_off', pin = false) => ({error, credential_required: pin});

test('a phone that went dark is woken only by its button, and only where no PIN is due', async () => {
  const {claim, push, el, calls, tick} = await viewer();
  await claim();
  const say = async record => { push(record); await flush(); return [!el.wake.hidden, el.warning.textContent]; };
  assert.equal(el.wake.hidden, true);
  assert.deepEqual(await say(asleep()), [true, JSON.parse(strings).take_dark]);
  assert.deepEqual(await say(asleep('device_locked')), [true, JSON.parse(strings).take_lock_screen]);
  assert.deepEqual(await say(asleep('screen_off', true)), [false, JSON.parse(strings).take_locked]);
  assert.deepEqual(await say(asleep('device_locked', true)), [false, JSON.parse(strings).take_locked]);
  // An answer that does not say whether a PIN is due gives no button.
  await say(asleep());
  assert.deepEqual(await say({error: 'screen_off'}), [false, JSON.parse(strings).take_screen_off]);
  await say(asleep());
  assert.equal((await say({error: 'protected_ui'}))[0], false);
  await say(asleep());
  assert.deepEqual(await say({...frame, seq: 0}), [false, '']);
  await tick(2000);
  assert.ok(!calls.some(c => c.op === 'wake'));
});

test('the button wakes the phone once, and Return waits for it', async () => {
  let answer;
  const {claim, push, el, calls, tap, patience} = await viewer('#invitation', {wake: new Promise(done => { answer = done; })});
  await claim();
  push(asleep());
  await flush();
  el.wake.onclick();
  el.wake.onclick();
  await flush();
  assert.equal(el.wake.disabled, true);
  assert.equal(el.status.textContent, JSON.parse(strings).take_waking);
  assert.equal(el.release.disabled, true);
  await el.return.onclick();
  // The stream looked just before the phone was on.
  push(asleep());
  await flush();
  assert.equal(el.warning.hidden, true);
  // Somebody at the phone was faster. The server takes no input until the wake is over.
  push({...frame, seq: 0});
  await flush();
  tap();
  assert.ok(!calls.some(c => c.op === 'input'));
  // No record of the stream may cut the phone's time short.
  assert.equal(patience.at(-1), 15000);
  answer({ok: true});
  await flush();
  assert.equal(patience.at(-1), 10000);
  assert.equal(el.release.disabled, false);
  push({...frame, seq: 0});
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.ok(el.screen.src);
  const wakes = calls.filter(c => c.op === 'wake');
  assert.deepEqual(wakes, [{op: 'wake', session: 'first'}]);
  assert.ok(!calls.some(c => c.op === 'release'));
});

test('a wake that did not help says why', async () => {
  const {claim, push, el, api} = await viewer();
  const press = async answer => {
    push(asleep());
    await flush();
    api.wake = answer;
    el.wake.onclick();
    await flush();
  };
  await claim();
  await press({error: 'wake_failed'});
  push(asleep());
  await flush();
  assert.equal(el.warning.textContent, JSON.parse(strings).take_wake_failed);
  assert.equal(el.wake.hidden, false); // somebody may have turned it on and off since
  // Once it has worked, the next time is a new one.
  push({...frame, seq: 0});
  await flush();
  push(asleep());
  await flush();
  assert.equal(el.warning.textContent, JSON.parse(strings).take_dark);
  // A PIN came due meanwhile: nothing from here can enter it.
  await press(asleep('device_locked', true));
  assert.equal(el.warning.textContent, JSON.parse(strings).take_locked);
  assert.equal(el.wake.hidden, true);
  await press({error: 'busy'});
  assert.equal(el.warning.textContent, JSON.parse(strings).take_unavailable);
  assert.equal(el.wake.hidden, false);
  await press({error: 'disconnected'});
  assert.equal(el.viewer.hidden, true);
  assert.equal(el.wake.hidden, true);
});

test('a page that only watches cannot wake the phone', async () => {
  const {push, el, calls, watch} = await watcher({claim: {session: 'mine'}});
  await watch();
  for (const code of ['screen_off', 'device_locked']) {
    push(asleep(code));
    await flush();
    assert.equal(el.wake.hidden, true);
  }
  assert.equal(el.warning.textContent, JSON.parse(strings).take_locked);
  await el.wake.onclick();
  assert.ok(!calls.some(c => c.op === 'wake'));
});

test('a direct connection is not given up while the phone wakes', async () => {
  let answer;
  const {open, send, el, calls, tick, full} = await peerViewer({wake: new Promise(done => { answer = done; })});
  await open();
  send({path: 1, ...asleep()});
  await flush();
  el.wake.onclick();
  await flush();
  await tick(2200);
  assert.ok(!calls.some(c => c.op === 'relay'));
  answer({ok: true});
  await flush();
  send({...full, screenshot_id: 'awake'});
  await flush();
  assert.equal(el.wake.hidden, true);
  assert.ok(el.screen.src);
  // From here on the usual patience counts again.
  await tick(2200);
  assert.ok(calls.some(c => c.op === 'relay'));
});
