package me.hyunseob.droidpod;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Phone side of the owner handoff, reachable only through the sealed local link.
 * The block survives a restart. The permission to view or drive the screen never does.
 */
final class TakeControl {
    /** What only the owner's viewer asks for, through tsfunnel. */
    static final Set<String> ACTIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "take_begin", "take_frame", "take_watch", "take_input", "take_wake", "take_end", "take_idle_end")));
    private static final String BLOCKED = "take_blocked";
    private static final String PRIVATE_SINCE = "take_private_since";
    /** When a return by itself ended that time. It counts once tsfunnel has confirmed the return. */
    private static final String PRIVATE_UNTIL = "take_private_until";
    private static final String PRIVATE_INTERVALS = "take_private_intervals";
    private static final int INTERVAL_LIMIT = 32;
    private static final ReentrantReadWriteLock gate = new ReentrantReadWriteLock(true);
    private static final AtomicLong interruption = new AtomicLong();
    // Only the writer touches the viewer and its geometry. Never store pixels.
    private static String viewer = "";
    private static long generation;
    private static long lastSequence;
    /** The place of the last change of hands among all that tsfunnel asked for. */
    private static long lastOrder;
    // A status request started before a handoff cannot close its private interval.
    private static volatile Object handoff = new Object();
    private static final int TAP_FRAME_MS = 1200;
    /** What is left of a return's time for the change of hands itself. */
    private static final int TRANSITION_MS = 200;
    /** What a lock screen can take to open: LockScreen.dismiss (2.6 s), a swipe that Android never confirms (4.3 s) and the wait after it. */
    private static final long OPEN_LOCK_MS = 8000;
    /** How long an input of the owner, or the wake, keeps the display on. */
    private static final long HOLD_MS = 15_000;
    // The viewer sends the number of the picture it shows. A new number for each
    // of 30 pictures a second would push the one it still shows out of the list.
    private static final int VIDEO_FRAME_MS = 400;
    // Written and read under the gate.
    private static long inputAt;
    // The app and window that video requests found last, and since when.
    private static Screenshot.ScreenContext screen;
    private static long screenAt;
    private static final ArrayDeque<Frame> frames = new ArrayDeque<>();

    private static final class Frame {
        final WeakReference<PhoneAccessibilityService> service;
        final Screenshot shot;
        final long layout;
        final long at = SystemClock.elapsedRealtime();
        /** False while the viewer's picture may still show the app or window before this one. */
        final boolean shown;
        boolean tapOnly;
        byte[][] hashes;

        boolean canPatch(Frame previous, String base) {
            if (previous == null || previous.service.get() != service.get()) return false;
            Screenshot old = previous.shot;
            return old.id.equals(base) && shot.windowId >= 0 && shot.fgPkg != null && shot.sameGeometry(old);
        }

        Frame(PhoneAccessibilityService service, Screenshot shot) {
            this(service, shot, service.ownerLayout(), true);
        }

        Frame(PhoneAccessibilityService service, Screenshot shot, long layout, boolean shown) {
            this.service = new WeakReference<>(service);
            this.shot = shot;
            this.layout = layout;
            this.shown = shown;
        }

        /** Whether this number still describes what a newer video picture shows. */
        boolean covers(PhoneAccessibilityService ax, Screenshot now, long layout, boolean shown) {
            return !tapOnly && this.layout == layout && this.shown == shown && service.get() == ax
                    && SystemClock.elapsedRealtime() - at < VIDEO_FRAME_MS && shot.sameGeometry(now);
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    static boolean blocked(Context ctx) {
        return prefs(ctx).getBoolean(BLOCKED, false);
    }

    static Object pendingNotificationReturn(Context ctx) {
        Object ticket = handoff;
        return !blocked(ctx) && prefs(ctx).contains(PRIVATE_SINCE) ? ticket : null;
    }

    // The sealed control status must confirm Go committed the return. A lost
    // event or a process restart is recovered by the next successful sync.
    // Agents may go on meanwhile, only a handoff may not: as a writer this
    // had them told that the owner has control, also while it waited for one.
    static void confirmNotificationReturn(Context ctx, Object ticket) {
        if (ticket == null) return;
        gate.readLock().lock();
        try {
            if (ticket != pendingNotificationReturn(ctx)) return;
            SharedPreferences sp = prefs(ctx);
            SharedPreferences.Editor edit = sp.edit();
            recordInterval(sp, edit);
            edit.commit();
        } catch (JSONException ignored) {
            // Keep withholding notifications if the private intervals are unreadable.
        } finally {
            gate.readLock().unlock();
        }
    }

    // A listener can reconnect after the handoff and replay active notifications.
    // Remember bounded time ranges, never their senders, keys or contents. Existing
    // conversations posted outside a handoff stay readable and replyable.
    static boolean hideNotification(Context ctx, StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null) return hideNotification(ctx, sbn.getPostTime());
        // An app may post it again after the return, which gives it a new post time but not a new message.
        // The newest message can be the owner's answer, while Android still shows the one before it.
        return hideNotification(ctx, sbn.getPostTime(), n.when, NotificationBridgeService.lastMessageTime(n.extras),
                NotificationBridgeService.incomingTime(n.extras));
    }

    /** @param saidAt when what it says is from, as far as the app tells */
    static boolean hideNotification(Context ctx, long postedAt, long... saidAt) {
        SharedPreferences sp = prefs(ctx);
        return sp.getBoolean(BLOCKED, false) || sp.contains(PRIVATE_SINCE) || inPrivateInterval(sp, postedAt, saidAt);
    }

    /** Whether the owner had the phone when this was copied. Android notes that time with every clip. */
    static boolean hideClip(Context ctx, long copiedAt) {
        SharedPreferences sp = prefs(ctx);
        return copiedAt >= sp.getLong(PRIVATE_SINCE, Long.MAX_VALUE) || inPrivateInterval(sp, copiedAt);
    }

    private static boolean inPrivateInterval(SharedPreferences sp, long postedAt, long... saidAt) {
        String saved = sp.getString(PRIVATE_INTERVALS, "");
        if (saved.isEmpty()) return false;
        try {
            JSONArray times = new JSONArray(saved);
            for (int i = 0; i < times.length(); i += 2) {
                long from = times.getLong(i), to = times.getLong(i + 1);
                if (postedAt < from) continue; // up before the handoff, whatever time it names
                if (postedAt <= to) return true;
                for (long at : saidAt) {
                    if (at >= from && at <= to) return true;
                }
            }
            return false;
        } catch (JSONException e) {
            return true;
        }
    }

    private static void recordInterval(SharedPreferences sp, SharedPreferences.Editor edit) throws JSONException {
        JSONArray times = new JSONArray(sp.getString(PRIVATE_INTERVALS, "[]"));
        // Merge the two oldest ranges when full, so old private messages stay private.
        if (times.length() >= 2 * INTERVAL_LIMIT) {
            times.remove(1);
            times.remove(1);
        }
        long start = sp.getLong(PRIVATE_SINCE, 0);
        // The confirmation can come much later than the return. What was copied in between is not the owner's.
        long end = sp.getLong(PRIVATE_UNTIL, System.currentTimeMillis());
        times.put(Math.min(start, end)).put(Math.max(start, end));
        edit.remove(PRIVATE_SINCE).remove(PRIVATE_UNTIL).putString(PRIVATE_INTERVALS, times.toString());
    }

    // Only the thread holding the authenticated viewer's exclusive operation
    // may use owner capture/input. Neither a request flag nor BLOCKED alone
    // grants this permission. Recheck after waits and before publishing pixels.
    static void requireViewer(PhoneAccessibilityService ax) throws BridgeException {
        requireTurn(ax);
        ax.guardInput(false);
        requireNoConsent();
    }

    /** The same while the display is off or a lock screen is up, which only the wake may pass. */
    static void requireTurn(PhoneAccessibilityService ax) throws BridgeException {
        if (!gate.isWriteLockedByCurrentThread() || viewer.isEmpty() || !blocked(ax)
                || ax != PhoneAccessibilityService.instance) throw denied();
        check(ax, generation);
    }

    private static void requireNoConsent() throws BridgeException {
        if (LegacyScreenCapture.consentPending()) {
            throw BridgeException.guarded("protected_ui", "Screen capture consent is pending.");
        }
    }

    static void freeze() {
        interruption.incrementAndGet();
        OwnerVideo.stop();
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax != null && blocked(ax)) {
            ax.clearOwnerUpdate();
            ax.screenHold.cancel();
        }
    }

    /** Whether this thread runs a request of the owner's viewer. No agent's call ever holds the writer. */
    static boolean isViewerThread() {
        return gate.isWriteLockedByCurrentThread();
    }

    /** Whether a handoff waits for the calls of agents that still run. Nothing else ever queues for the gate meanwhile. */
    static boolean ownerWaits() {
        return gate.hasQueuedThreads();
    }

    static boolean enterAgent(Context ctx) {
        try {
            if (!gate.readLock().tryLock(0, TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!blocked(ctx)) return true;
        exitAgent();
        return false;
    }

    static void exitAgent() {
        gate.readLock().unlock();
    }

    private static BridgeException denied() {
        return BridgeException.guarded("owner_control", "This viewer has no control.");
    }

    private static BridgeException busy() {
        return BridgeException.notSent("busy", "Another operation is running on the phone.");
    }

    private static void check(Context ctx, long start) throws BridgeException {
        if (Prefs.isPaused(ctx)) throw BridgeException.guarded("paused", "DroidPod is paused.");
        if (start != interruption.get()) throw denied();
    }

    // No journal, activity log, overlay, attached error tree or exception message
    // from a private input may make its way into later agent calls or logs.
    static JSONObject dispatch(Context ctx, String action, JSONObject p, long deadline) {
        boolean input = "take_input".equals(action);
        boolean begin = "take_begin".equals(action);
        boolean idleEnd = "take_idle_end".equals(action);
        boolean end = "take_end".equals(action);
        long start = interruption.get();
        long turn = OwnerVideo.turn();
        try {
            if (!p.optString(RpcDispatcher.PARAM_CALLER_ID, "").isEmpty()) throw denied();
            if ("take_watch".equals(action)) {
                // Lets the owner's page offer the screen first, without starting the video.
                if (p.optBoolean("probe")) return new JSONObject().put("ok", OwnerVideo.available());
                return watch(ctx, p.optLong("after", 0), start, turn);
            }
            String session = p.optString("session", "");
            if (!end && session.isEmpty()) throw denied();
            // Only transitions wait for outstanding calls. Never queue an input.
            long wait = begin || end || idleEnd ? Math.max(0, deadline - SystemClock.uptimeMillis() - 100) : 0;
            if (!gate.writeLock().tryLock(wait, TimeUnit.MILLISECONDS)) throw busy();
            try {
                // tsfunnel drops a claim that took too long or whose page was closed, and undoes it on another connection.
                // The thread of the first can come here last: it would keep the agents out, and one that returns the phone
                // would take it from an owner who has it again.
                long order = p.optLong("order", 0);
                if (order > 0) {
                    if (order <= lastOrder) throw denied();
                    lastOrder = order;
                }
                if (end) {
                    if (!session.isEmpty() && blocked(ctx) && !session.equals(viewer)) throw denied();
                    return transition(ctx, "", start, false);
                }
                check(ctx, start);
                if (SystemClock.uptimeMillis() >= deadline) throw busy();
                if (begin) return begin(ctx, session, start, deadline, p.optBoolean("keep_dark"));
                // The owner's return came and its answer got lost, so tsfunnel still keeps the agents out.
                if (idleEnd && !blocked(ctx)) return new JSONObject().put("ok", true);
                if (!blocked(ctx) || !viewer.equals(session) || generation != start) throw denied();
                PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
                if (ax == null) {
                    throw BridgeException.guarded("accessibility_disabled", "Accessibility is disabled.");
                }
                if (idleEnd) {
                    if (!RpcDispatcher.beginOwnerInput()) throw busy();
                    try {
                        return returnFromHome(ax, start, deadline, p.optLong("valid_until_ms", 0));
                    } finally {
                        RpcDispatcher.endOwnerInput();
                    }
                }
                if ("take_wake".equals(action)) {
                    // It needs no picture: that there is none is what it is for.
                    if (!RpcDispatcher.beginOwnerInput()) throw busy();
                    try {
                        ax.clearOwnerUpdate();
                        frames.clear();
                        screen = null;
                        wakeForOwner(ax, start, deadline);
                        return new JSONObject().put("ok", true);
                    } finally {
                        RpcDispatcher.endOwnerInput();
                    }
                }
                long seq = input ? p.optLong("seq", 0) : 0;
                if (input && p.has("seq")) {
                    if (seq <= lastSequence) throw BridgeException.notSent("stale_input", "Already consumed.");
                    lastSequence = seq;
                }
                if (input) ax.clearOwnerUpdate();
                // A black screen covers the display, so only pictures of the windows can show what is behind it.
                boolean video = "take_frame".equals(action) && Boolean.TRUE.equals(p.opt("video"))
                        && OwnerVideo.available() && !ax.showsBlackScreen();
                if (!video && "take_frame".equals(action) && p.has("base_id") && ax.ownerCaptureDelay() == 0) {
                    ax.awaitOwnerUpdate(deadline);
                    // Recheck all permissions and the display after any wait.
                    check(ctx, start);
                    if (ax != PhoneAccessibilityService.instance) throw denied();
                    if (SystemClock.uptimeMillis() >= deadline) throw busy();
                }
                requireViewer(ax);
                // The owner must be able to leave an app that hangs, and to see that it does.
                ax.hurry();
                if (video) return videoFrame(ax, p.optLong("video_after", 0), start, turn);
                if ("take_frame".equals(action)) {
                    long delay = ax.ownerCaptureDelay();
                    if (delay > 0) {
                        // Leave the phone free to accept input while Go waits.
                        return new JSONObject().put("ok", true).put("retry_ms", delay);
                    }
                    Screenshot.ScreenContext screen = ax.ownerContext();
                    int width = screen.width > screen.height ? 864 : 540;
                    Screenshot shot = Screenshot.create(screen, new JSONObject().put("max_width", width), null);
                    Frame frame = new Frame(ax, shot);
                    Frame previous = frames.peekLast();
                    OwnerFrameEncoder stream = null;
                    if (p.has("base_id") && !LegacyScreenCapture.isLegacy()) {
                        stream = new OwnerFrameEncoder(frame.canPatch(previous, p.optString("base_id"))
                                ? previous.hashes : null, Boolean.TRUE.equals(p.opt("crop")));
                    }
                    JSONObject out = ax.captureOwnerFrame(shot, stream);
                    check(ctx, start);
                    if (ax != PhoneAccessibilityService.instance) throw denied();
                    if (out.has("retry_ms")) return out;
                    if (previous != null) previous.hashes = null;
                    if (stream != null) frame.hashes = stream.hashes;
                    if (frames.size() >= 12) frames.removeFirst();
                    frames.addLast(frame);
                    return out;
                }
                if (!input) throw denied();
                if (!RpcDispatcher.beginOwnerInput()) throw busy();
                try {
                    Frame selected = null;
                    for (Frame f : frames) {
                        if (f.shot.id.equals(p.optString("screenshot_id", ""))) selected = f;
                    }
                    // Only a new, sequenced short tap may use a pre-tap frame.
                    // Scrolling, navigation, typing and uncertain results all
                    // require a new observation. Never roll geometry backwards.
                    boolean tap = seq > 0 && "tap".equals(p.optString("action"));
                    if (selected == null || selected.service.get() != ax || !selected.shown
                            || (selected.tapOnly && !tap)
                            || SystemClock.elapsedRealtime() - selected.at > (selected.tapOnly ? TAP_FRAME_MS : 5000)) {
                        throw BridgeException.notSent("stale_screenshot", "A fresh frame is required.");
                    }
                    Screenshot.ScreenContext current = ax.ownerContext();
                    selected.shot.checkContext(current);
                    if (selected.tapOnly && (current.windowId < 0 || current.windowId != selected.shot.windowId
                            || current.fgPkg == null || !current.fgPkg.equals(selected.shot.fgPkg))) {
                        throw BridgeException.notSent("stale_screenshot", "The window cannot be verified.");
                    }
                    if (tap) {
                        while (frames.getFirst() != selected) frames.removeFirst();
                        for (Frame frame : frames) frame.tapOnly = true;
                    } else {
                        frames.clear();
                    }
                    if ("text".equals(p.optString("action"))) Ask.takeTime(); // the field has to answer
                    long ticket = ax.screenHold.generation();
                    check(ctx, start);
                    PhoneAccessibilityService.OwnerUpdate update = tap && !LegacyScreenCapture.isLegacy()
                            ? ax.watchOwnerTap(selected.shot.windowId) : null;
                    try {
                        send(ax, selected, p, deadline);
                    } finally {
                        inputAt = SystemClock.uptimeMillis();
                    }
                    if (update != null) update.until = SystemClock.uptimeMillis() + 40;
                    // A frame never keeps the device awake. An input may
                    // itself have paused or revoked access, or locked the phone.
                    try {
                        ax.screenHold.ownerSent(ticket, HOLD_MS);
                    } catch (BridgeException | RuntimeException ignored) {
                        // The input was sent even if the next screen is unavailable.
                        ax.clearOwnerUpdate();
                        frames.clear();
                        ax.screenHold.cancel();
                    }
                    return new JSONObject().put("outcome", BridgeException.SENT);
                } finally {
                    RpcDispatcher.endOwnerInput();
                }
            } catch (Exception | Ask.AppSlow e) {
                // A transient lock screen or an uncertain input must
                // invalidate even geometry that would otherwise match again.
                PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
                if (ax != null) ax.clearOwnerUpdate();
                frames.clear();
                throw e;
            } finally {
                gate.writeLock().unlock();
            }
        } catch (BridgeException e) {
            BridgeException out = BridgeException.UNKNOWN.equals(e.outcome)
                    ? BridgeException.unknown(e.code, "Check the latest frame before continuing.")
                    : BridgeException.guarded(e.code, "The phone refused the request.");
            // The viewer offers to wake the phone only where that can help.
            if ("screen_off".equals(e.code) || "device_locked".equals(e.code)) {
                out.put("credential_required", LockScreen.needsCredential(ctx));
            }
            return out.toJson(input);
        } catch (Exception | Ask.AppSlow e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return (input ? BridgeException.unknown("internal_error", "Input outcome unknown.")
                    : BridgeException.failed("internal_error", "Owner request failed.")).toJson(input);
        }
    }

    // Same rules as a JPEG: the number that the viewer returns with an input
    // stands for the display, window and layout that its picture shows.
    private static JSONObject videoFrame(PhoneAccessibilityService ax, long after, long start, long turn)
            throws Exception {
        long layout = ax.ownerLayout();
        long layoutAt = ax.ownerLayoutAt();
        Screenshot.ScreenContext current = ax.ownerContext();
        if (screen == null || !screen.same(current)) {
            // The event that announces another app can come later than this.
            screen = current;
            screenAt = SystemClock.uptimeMillis();
        }
        Screenshot shot = videoShot(current);
        long change = Math.max(Math.max(layoutAt, screenAt), inputAt);
        OwnerVideo.Batch batch = OwnerVideo.poll(ax, shot, after, turn, change);
        check(ax, start);
        requireViewer(ax);
        // One that came meanwhile is all that the video shows. The next request gets a picture from behind it.
        if (batch == null || ax.showsBlackScreen()) return new JSONObject().put("ok", true).put("retry_ms", 30);
        // Time alone proves nothing: only a picture drawn after a change shows it.
        boolean shown = batch.pictureAt >= screenAt;
        // No screen has layout -1, so an input that names such a picture is refused as stale.
        if (!shown || batch.pictureAt < layoutAt) layout = -1;
        // The same holds for an input: the viewer sends nothing but taps until it has its result, and an app can show
        // another page without an event. On a still screen the display is made to draw once more (see poll).
        boolean showsInput = batch.pictureAt >= inputAt;
        Frame frame = frames.peekLast();
        if (frame == null || !frame.covers(ax, shot, layout, shown)) {
            frame = new Frame(ax, shot, layout, shown);
            if (frames.size() >= 12) frames.removeFirst();
            frames.addLast(frame);
        }
        JSONObject out = videoRecord(frame.shot.id, shot, batch);
        return showsInput ? out : out.put("before_input", true);
    }

    /**
     * The phone's screen for its owner while agents keep the phone. It takes no
     * lock, asks no app and changes nothing, so it can neither delay an agent nor
     * stop one, and its pictures have no number that an input could name. It ends
     * as soon as anyone takes control: the viewer in control may be another browser.
     */
    private static JSONObject watch(Context ctx, long after, long start, long turn) throws Exception {
        PhoneAccessibilityService ax = checkWatch(ctx, start);
        Screenshot shot = videoShot(ax.displayContext());
        OwnerVideo.Batch batch = OwnerVideo.poll(ax, shot, after, turn, ax.ownerLayoutAt());
        checkWatch(ctx, start);
        // The phone can change hands and come back while this request is running.
        if (turn != OwnerVideo.turn()) throw denied();
        if (batch == null) return new JSONObject().put("ok", true).put("retry_ms", 30);
        return videoRecord("watch", shot, batch);
    }

    private static PhoneAccessibilityService checkWatch(Context ctx, long start) throws BridgeException {
        check(ctx, start);
        if (blocked(ctx)) throw denied();
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null) throw BridgeException.guarded("accessibility_disabled", "Accessibility is disabled.");
        ax.guardInput(false);
        if (LegacyScreenCapture.consentPending()) {
            throw BridgeException.guarded("protected_ui", "Screen capture consent is pending.");
        }
        // Pictures instead would use up the few screenshots that Android allows the agent.
        if (!OwnerVideo.available()) throw BridgeException.guarded("screenshot_consent", "Smooth video is off.");
        if (ax.showsBlackScreen()) throw BridgeException.guarded("black_screen", "A black screen covers the phone.");
        return ax;
    }

    private static Screenshot videoShot(Screenshot.ScreenContext screen) throws Exception {
        boolean wide = screen.width > screen.height || FoldDisplay.isInner(screen.width, screen.height);
        return Screenshot.create(screen, new JSONObject().put("max_width", wide ? 1080 : 720), null);
    }

    private static JSONObject videoRecord(String id, Screenshot shot, OwnerVideo.Batch batch) throws Exception {
        JSONObject out = new JSONObject().put("screenshot_id", id)
                .put("image_width", shot.width).put("image_height", shot.height)
                .put("video_cursor", batch.cursor);
        if (batch.units.isEmpty()) return out.put("unchanged", true);
        JSONArray sizes = new JSONArray();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        // How many pictures at the end only repeat the one before them, for a
        // browser that shows its pictures with a delay.
        int repeats = 0;
        for (VideoQueue.Unit unit : batch.units) {
            sizes.put(unit.data.length);
            bytes.write(unit.data);
            repeats = unit.repeat ? repeats + 1 : 0;
        }
        if (repeats > 0) out.put("repeats", repeats);
        return out.put("units", sizes).put("key", batch.units.get(0).key)
                .put("base64", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
    }

    // The timer may outlive the browser. Never unlock the device or grant
    // access on the strength of a successful Home key dispatch alone.
    private static JSONObject returnFromHome(PhoneAccessibilityService ax, long start, long deadline, long validUntil)
            throws Exception {
        String home = GuardAppList.homePackage(ax);
        if (home == null || "android".equals(home)) throw denied();
        // A suspended phone may deliver the timer late. Never wake it for an old request.
        if (System.currentTimeMillis() >= validUntil || SystemClock.uptimeMillis() >= deadline) throw denied();
        if (!ax.isScreenOn()) {
            if (ax.isLocked() || LockScreen.needsCredential(ax)) throw LockScreen.refusal(ax);
            if (ax != PhoneAccessibilityService.instance || LegacyScreenCapture.consentPending()) throw denied();
            check(ax, start);
            PhoneAccessibilityService.wakeScreen(ax);
        }
        checkIdleViewer(ax, deadline, validUntil);
        ax.ownerGlobal(AccessibilityService.GLOBAL_ACTION_HOME);

        // Send Home once. Let the previous window or a transient banner disappear.
        long end = Math.min(deadline, SystemClock.uptimeMillis() + 10_000);
        // Nobody waits for this return, so a look that began by then has the time tsfunnel gives: a launcher that is slow
        // with each answer needs that to show all it has, and a look that ends before proves nothing.
        long limit = deadline - TRANSITION_MS;
        BridgeException refused = null;
        long remaining;
        while ((remaining = end - SystemClock.uptimeMillis()) > 0) {
            SystemClock.sleep(Math.min(250, remaining));
            checkIdleViewer(ax, limit, validUntil);
            long layout = ax.ownerLayout();
            try {
                if (!ax.onlyHomeVisible(home, limit)) continue;
                ax.guardScreen(true);
                ax.guardPixels(limit);
                // What a slow look saw first is seconds old by now: the launcher can show the recent apps in the same window.
                if (!ax.onlyHomeVisible(home, limit) || layout != ax.ownerLayout()) continue;
            } catch (Ask.AppSlow e) {
                // A launcher that hangs for a moment. That look proved nothing, and the next one asks everything again.
                Ask.goOn();
                continue;
            } catch (BridgeException e) {
                // What is in the way can pass by itself, as a toast of a protected app does. The next look asks everything
                // again, and what the owner has to do something about is asked for before it (checkIdleViewer).
                refused = e;
                continue;
            }
            checkIdleViewer(ax, limit, validUntil);
            return transition(ax, "", start, true);
        }
        throw refused != null ? refused : denied();
    }

    private static void checkIdleViewer(PhoneAccessibilityService ax, long deadline, long validUntil)
            throws BridgeException {
        requireViewer(ax);
        if (LockScreen.needsCredential(ax)) throw LockScreen.refusal(ax);
        if (SystemClock.uptimeMillis() >= deadline || System.currentTimeMillis() >= validUntil) throw denied();
    }

    private static JSONObject transition(Context ctx, String session, long start, boolean idle) throws Exception {
        boolean active = !session.isEmpty();
        viewer = "";
        lastSequence = 0;
        frames.clear();
        screen = null;
        // Before agents get the phone back, but after they and a watching
        // browser are kept out of it. A request in between must start nothing.
        if (!active) OwnerVideo.stop();
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax != null) {
            // A handoff ends the agent indicator, never the owner's black screen.
            ax.hideIndicator();
            ax.screenHold.cancel();
            ax.invalidateScreenReferences();
        }
        FileTransferStore.shared().clear();
        SharedPreferences sp = prefs(ctx);
        SharedPreferences.Editor edit = sp.edit().putBoolean(BLOCKED, active);
        if (active && !sp.contains(PRIVATE_SINCE)) edit.putLong(PRIVATE_SINCE, System.currentTimeMillis());
        if (active) edit.remove(PRIVATE_UNTIL); // one that was not confirmed goes on
        else if (idle) edit.putLong(PRIVATE_UNTIL, System.currentTimeMillis());
        else if (sp.contains(PRIVATE_SINCE)) recordInterval(sp, edit);
        boolean saved = edit.commit();
        if (active) OwnerVideo.stop();
        handoff = new Object();
        if (!saved) throw BridgeException.failed("storage_error", "Could not save handoff.");
        if (active) {
            // An update restarts DroidPod, which would take the phone out of the owner's hands.
            Updater.cancelAgentUpdate(null);
            check(ctx, start);
            generation = start;
            viewer = session;
        }
        return new JSONObject().put("ok", true);
    }

    /**
     * Hands the phone to the viewer and has it show something. The handoff stands whatever becomes of that: the first
     * frame reports what is in the way, and the viewer can try again.
     *
     * @param keepDark nobody looks: tsfunnel only undoes a claim that failed
     */
    private static JSONObject begin(Context ctx, String session, long start, long deadline, boolean keepDark) throws Exception {
        JSONObject out = transition(ctx, session, start, false);
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (keepDark || ax == null || ax.isScreenOn() && !ax.isLocked() || LockScreen.needsCredential(ctx)) return out;
        if (!RpcDispatcher.beginOwnerInput()) return out; // never wait for an update here
        try {
            wakeForOwner(ax, start, deadline);
        } catch (BridgeException | RuntimeException | Ask.AppSlow refused) {
            // See above.
        } finally {
            RpcDispatcher.endOwnerInput();
        }
        return out;
    }

    /**
     * Turns the display on and has Android put away a lock screen that asks for nothing. Where only the owner can open the
     * phone it does neither. Called with the gate and the owner's input held, so no agent and no other input runs meanwhile.
     */
    private static void wakeForOwner(PhoneAccessibilityService ax, long start, long deadline) throws BridgeException {
        InputPauseGuard request = InputPauseGuard.request(ax);
        BooleanSupplier off = () -> request.stale(ax) || start != interruption.get() || ax != PhoneAccessibilityService.instance;
        requireWakeable(ax, off);
        if (!PhoneAccessibilityService.wakeScreen(ax)) {
            throw BridgeException.notSent("wake_failed", "The screen stayed off: this device does not let a background service wake it.");
        }
        // Each step takes its time. The owner can have paused meanwhile, and the lock screen can want a PIN by now.
        requireWakeable(ax, off);
        long ticket = ax.screenHold.generation();
        if (ax.isLocked()) {
            if (deadline - SystemClock.uptimeMillis() < OPEN_LOCK_MS) throw LockScreen.refusal(ax);
            boolean open = ax.ownerOpenLockScreen(off);
            requireWakeable(ax, off);
            if (!open) throw LockScreen.refusal(ax);
        }
        ax.screenHold.ownerSent(ticket, HOLD_MS);
    }

    private static void requireWakeable(PhoneAccessibilityService ax, BooleanSupplier off) throws BridgeException {
        requireTurn(ax);
        if (off.getAsBoolean()) throw BridgeException.guarded("paused", "DroidPod was paused on the phone.");
        requireNoConsent();
        if (LockScreen.needsCredential(ax)) throw LockScreen.refusal(ax);
    }

    private static int coordinate(JSONObject p, String key) throws BridgeException {
        Integer n = PhoneAccessibilityService.strictInt(p, key, true);
        if (n == null) throw BridgeException.notSent("invalid_args", "Missing coordinate.");
        return n;
    }

    private static void send(PhoneAccessibilityService ax, Frame frame, JSONObject p, long deadline)
            throws Exception {
        Screenshot shot = frame.shot;
        String action = p.optString("action", "");
        switch (action) {
            case "tap":
            case "long_press": {
                int[] pt = shot.map(coordinate(p, "x"), coordinate(p, "y"));
                ax.ownerPress(pt[0], pt[1], frame.layout, "long_press".equals(action));
                return;
            }
            case "swipe": {
                int[] from = shot.map(coordinate(p, "x"), coordinate(p, "y"));
                int[] to = shot.map(coordinate(p, "x2"), coordinate(p, "y2"));
                ax.ownerSwipe(from[0], from[1], to[0], to[1], frame.layout, p.optInt("duration_ms", 300));
                return;
            }
            case "text":
                if (!(p.opt("text") instanceof String) || p.getString("text").length() > 4096) break;
                ax.ownerText(p.getString("text"), frame.layout, deadline);
                return;
            case "home":
                ax.ownerGlobal(AccessibilityService.GLOBAL_ACTION_HOME);
                return;
            case "back":
                ax.ownerBack(frame.layout);
                return;
            case "recents":
                ax.ownerGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS);
                return;
        }
        throw BridgeException.notSent("invalid_args", "Unsupported input.");
    }

    private TakeControl() { }
}
