package me.hyunseob.droidpod;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * phone_black_screen: an agent covers the phone with the {@link BlackScreen}, or uncovers it. Only where the owner has allowed it
 * on the phone, and never what the owner has covered.
 */
final class AgentCurtain {
    private static final Set<String> KEYS = Collections.singleton("action");
    /** The main thread is asked for so long, and then for as long again when it has begun. */
    private static final long WAIT_MS = 3000;

    private AgentCurtain() {
    }

    static JSONObject call(PhoneAccessibilityService ax, JSONObject p) throws Exception {
        PhoneAccessibilityService.validateOptions(p, KEYS, true, "phone_black_screen", null);
        boolean on = "on".equals(p.opt("action"));
        if (!on && !"off".equals(p.opt("action"))) throw BridgeException.notSent("invalid_args", "action must be on or off.");
        if (Build.VERSION.SDK_INT < 33) throw BridgeException.notSent("unsupported", "The black screen requires Android 13+ (API 33).");
        if (!Prefs.agentBlackScreenEnabled(ax)) throw agentsOff();
        // As it was when the request came in: it can have waited since, and nobody would be left to uncover the phone again.
        int ends = InputPauseGuard.request(ax).curtainEnds;
        if (on && ax.blackScreen == null) {
            // Over a protected app or DroidPod's own screen the owner is at the phone. Uncovering is always possible.
            ax.guardInput(false);
            ax.guardScreen(true);
        }
        // Not beforeInput: nothing behind the black changes, so no other client has to look again.
        if (InputPauseGuard.blocked(ax)) throw BridgeException.guarded("paused", "DroidPod was paused on the phone.");
        boolean changed = onMain(() -> on ? ax.coverForAgent(ends) : ax.uncoverForAgent());
        BlackScreen now = ax.blackScreen;
        JSONObject out = new JSONObject().put("outcome", BridgeException.SENT).put("state", on ? "on" : "off").put("changed", changed);
        if (on && now != null) out.put("started_by", now.byAgent ? "agent" : "user");
        return out;
    }

    private static <T> T onMain(Callable<T> work) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) return work.call();
        AtomicBoolean taken = new AtomicBoolean();
        CountDownLatch done = new CountDownLatch(1);
        Object[] answer = new Object[1];
        Exception[] error = new Exception[1];
        new Handler(Looper.getMainLooper()).post(() -> {
            if (!taken.compareAndSet(false, true)) return; // the call has gone
            try {
                answer[0] = work.call();
            } catch (Exception e) {
                error[0] = e;
            }
            done.countDown();
        });
        if (!done.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
            if (taken.compareAndSet(false, true)) throw failed("DroidPod is too busy on the phone.");
            if (!done.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw BridgeException.unknown("black_screen_failed", "DroidPod did not finish in time.");
            }
        }
        if (error[0] != null) throw error[0];
        @SuppressWarnings("unchecked") T result = (T) answer[0];
        return result;
    }

    static BridgeException agentsOff() {
        return BridgeException.notSent("black_screen_agents_off", "The owner has not allowed agents to use the black screen.");
    }

    static BridgeException byUser() {
        return BridgeException.notSent("black_screen_by_user", "The user started this black screen, so only the user can end it.");
    }

    static BridgeException failed(String why) {
        return BridgeException.notSent("black_screen_failed", "The black screen did not start or end. " + why);
    }
}
