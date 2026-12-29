package me.hyunseob.droidpod;

import android.app.KeyguardManager;
import android.os.PowerManager;

/** A bounded display hold, independent of the optional visual control indicator. */
final class ControlScreenHold {
    private static final long MAX_MS = 30_000;
    private final PhoneAccessibilityService service;
    private PowerManager.WakeLock lock;
    private long generation;
    /** The last to renew it was the owner in Take Control, whom no protected app keeps out. */
    private boolean ownerHold;

    ControlScreenHold(PhoneAccessibilityService service) {
        this.service = service;
    }

    synchronized long generation() {
        return generation;
    }

    // Leave a previous successful input's timeout untouched until this input is sent.
    // True means this input alone started a provisional hold, to be dropped on failure.
    synchronized boolean begin(long ticket, long ttlMs) {
        return acquire(ticket, ttlMs, false);
    }

    synchronized void sent(long ticket, long ttlMs) {
        acquire(ticket, ttlMs, true);
    }

    synchronized void ownerSent(long ticket, long ttlMs) throws BridgeException {
        TakeControl.requireViewer(service);
        if (acquire(ticket, ttlMs, true)) ownerHold = true;
    }

    /** A protected app came up. */
    synchronized void endForAgent() {
        if (!ownerHold) cancel();
    }

    // A pause, revoke, screen-off or service stop invalidates an in-flight request even after resume.
    private boolean acquire(long ticket, long ttlMs, boolean renew) {
        if (ticket != generation) return false;
        try {
            if (ttlMs <= 0 || !allowed()) {
                cancel();
                return false;
            }
            if (!renew && lock != null && lock.isHeld()) return false;
            if (lock == null) {
                PowerManager power = service.getSystemService(PowerManager.class);
                // A service has no foreground Activity. No wake-up or on-after-release flags.
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock display = power.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "DroidPod:Control");
                display.setReferenceCounted(false);
                lock = display;
            }
            ownerHold = false;
            lock.acquire(Math.min(ttlMs, MAX_MS));
            return true;
        } catch (RuntimeException unavailable) {
            // A device that refuses screen locks must not change the outcome of an input.
            cancel();
            return false;
        }
    }

    private boolean allowed() {
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        return service == PhoneAccessibilityService.instance && BridgeState.get().serviceRunning
                && Prefs.keepScreenOn(service) && !Prefs.isPaused(service)
                && service.isScreenOn() && keyguard != null
                && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }

    /** @param clear the caller looks for protected apps itself, as whoever is on the main thread must (see {@link Glance}) */
    void checkWindow(String packageName, boolean clear) {
        try {
            synchronized (this) {
                if (lock == null) return;
                if (!lock.isHeld() || !allowed() || !ownerHold && (Prefs.sensitiveGuardEnabled(service) && Prefs.sensitiveApps(service).covers(packageName))) {
                    cancel();
                    return;
                }
                if (ownerHold) return;
            }
            // Not while holding the monitor: a window of DroidPod itself answers on the main thread, and that one
            // may be waiting here with an event. Each look then lasted until Android gave up, 5 seconds a window.
            if (!clear && service.sensitiveOnScreen() != null) endForAgent();
        } catch (RuntimeException | Ask.AppSlow unavailable) {
            cancel();
        }
    }

    synchronized boolean isHeld() {
        return lock != null && lock.isHeld();
    }

    synchronized void cancel() {
        generation++;
        ownerHold = false;
        if (lock == null) return;
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException unavailable) {
            // The acquisition also has a hard timeout.
        } finally {
            lock = null;
        }
    }
}
