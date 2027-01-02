package me.hyunseob.droidpod;

import android.os.SystemClock;
import java.time.Duration;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/**
 * The service does not wait, the clock goes on by as much instead. It stands still while the service works, so a call takes the same time
 * on any computer. For a test class with {@code @Config(shadows = WaitsAtOnce.class, instrumentedPackages = WaitsAtOnce.SERVICE)}.
 */
@Implements(PhoneAccessibilityService.class)
public class WaitsAtOnce extends CachingService {
    static final String SERVICE = "me.hyunseob.droidpod.PhoneAccessibilityService";
    private static final int STEP_MS = 10;
    /** What the phone does while the service waits; runs after each step of the clock. */
    static Runnable onTick;
    private static Runnable later;
    private static long laterAt;
    @RealObject private PhoneAccessibilityService service;

    @Implementation
    protected static void sleep(long ms) {
        for (long left = ms; left > 0; left -= STEP_MS) step(left);
    }

    /** An event ends this wait. */
    @Implementation
    protected void awaitUi(long ms) {
        long before = lastEvent();
        for (long left = ms; left > 0 && lastEvent() == before; left -= STEP_MS) step(left);
    }

    /** Events end this wait early, but not before soonest. */
    @Implementation
    protected boolean awaitLook(long seen, long soonest, long due) {
        for (long left; uiEvents() == seen && (left = due - SystemClock.uptimeMillis()) > 0; ) step(left);
        if (uiEvents() == seen) return false;
        sleep(Math.min(soonest, due) - SystemClock.uptimeMillis());
        return soonest < due;
    }

    private long uiEvents() {
        return ReflectionHelpers.getField(service, "uiEvents");
    }

    /** Runs once, when the service has waited for so long from now on. Null takes it back. */
    static void after(long ms, Runnable what) {
        laterAt = SystemClock.uptimeMillis() + ms;
        later = what;
    }

    private long lastEvent() {
        return ReflectionHelpers.getField(service, "lastUiEventAt");
    }

    private static void step(long left) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(Math.min(left, STEP_MS)));
        Runnable now = later;
        if (now != null && SystemClock.uptimeMillis() >= laterAt) {
            later = null;
            now.run();
        }
        if (onTick != null) onTick.run();
    }
}
