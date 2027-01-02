package me.hyunseob.droidpod;

import android.accessibilityservice.AccessibilityService;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityService;

/** Tells when the service drops Android's copies of the nodes. Only for tests that name it in {@code @Config}. */
@Implements(AccessibilityService.class)
public class CachingService extends ShadowAccessibilityService {
    static Runnable onClear = () -> { };

    @Implementation(minSdk = 33)
    protected boolean clearCache() {
        onClear.run();
        return true;
    }
}
