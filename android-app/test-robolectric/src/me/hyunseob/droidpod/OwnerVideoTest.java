package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.SurfaceTexture;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/** When the encoder runs, and for which display: with Android's encoder and mirror replaced, since a JVM has neither. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = {OwnerVideoTest.Encoder.class, OwnerVideoTest.Info.class, OwnerVideoTest.Capabilities.class,
        OwnerVideoTest.Sizes.class, OwnerVideoTest.Projection.class, OwnerVideoTest.Mirror.class})
public class OwnerVideoTest {
    private static final List<Encoder> encoders = new ArrayList<>();
    private static final List<Mirror> mirrors = new ArrayList<>();

    @Implements(MediaCodec.class)
    public static class Encoder {
        MediaCodec codec;
        MediaCodec.Callback callback;
        Handler handler;
        int width, height;
        boolean started, released;
        Surface surface;
        byte[] data;
        boolean broken;

        @Implementation protected static MediaCodec createEncoderByType(String type) {
            MediaCodec codec = Shadow.newInstanceOf(MediaCodec.class);
            Encoder e = Shadow.extract(codec);
            e.codec = codec;
            encoders.add(e);
            return codec;
        }

        @Implementation protected MediaCodecInfo getCodecInfo() {
            return Shadow.newInstanceOf(MediaCodecInfo.class);
        }

        @Implementation protected void setCallback(MediaCodec.Callback c, Handler h) {
            callback = c;
            handler = h;
        }

        @Implementation protected void configure(MediaFormat format, Surface s, MediaCrypto crypto, int flags) {
            width = format.getInteger(MediaFormat.KEY_WIDTH);
            height = format.getInteger(MediaFormat.KEY_HEIGHT);
        }

        @Implementation protected Surface createInputSurface() {
            return surface = new Surface(new SurfaceTexture(0));
        }

        @Implementation protected void start() {
            started = true;
        }

        @Implementation protected void stop() {
            started = false;
        }

        @Implementation protected void release() {
            released = true;
        }

        @Implementation protected void setParameters(Bundle b) { }

        @Implementation protected ByteBuffer getOutputBuffer(int index) {
            if (broken) throw new IllegalStateException();
            return ByteBuffer.wrap(data);
        }

        @Implementation protected void releaseOutputBuffer(int index, boolean render) { }

        /** What the display draws comes out encoded. */
        void picture(boolean key) {
            data = new byte[] {7};
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            info.set(0, 1, SystemClock.uptimeMillis() * 1000, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            handler.post(() -> callback.onOutputBufferAvailable(codec, 0, info));
            settle(this);
        }
    }

    @Implements(MediaCodecInfo.class)
    public static class Info {
        @Implementation protected MediaCodecInfo.CodecCapabilities getCapabilitiesForType(String type) {
            return Shadow.newInstanceOf(MediaCodecInfo.CodecCapabilities.class);
        }
    }

    @Implements(MediaCodecInfo.CodecCapabilities.class)
    public static class Capabilities {
        @Implementation protected MediaCodecInfo.VideoCapabilities getVideoCapabilities() {
            return Shadow.newInstanceOf(MediaCodecInfo.VideoCapabilities.class);
        }
    }

    @Implements(MediaCodecInfo.VideoCapabilities.class)
    public static class Sizes {
        @Implementation protected int getWidthAlignment() {
            return 2;
        }

        @Implementation protected int getHeightAlignment() {
            return 2;
        }
    }

    @Implements(MediaProjection.class)
    public static class Projection {
        @Implementation protected VirtualDisplay createVirtualDisplay(String name, int width, int height, int dpi, int flags,
                Surface surface, VirtualDisplay.Callback callback, Handler handler) {
            VirtualDisplay display = Shadow.newInstanceOf(VirtualDisplay.class);
            Mirror m = Shadow.extract(display);
            m.width = width;
            m.height = height;
            m.surface = surface;
            mirrors.add(m);
            return display;
        }
    }

    @Implements(VirtualDisplay.class)
    public static class Mirror {
        int width, height, attached;
        Surface surface;
        boolean released;

        @Implementation protected void resize(int w, int h, int dpi) {
            width = w;
            height = h;
        }

        @Implementation protected void setSurface(Surface s) {
            if (s != null) attached++;
            surface = s;
        }

        @Implementation protected void release() {
            released = true;
        }
    }

    @Before public void consent() {
        TestApp.reset();
        encoders.clear();
        mirrors.clear();
        ReflectionHelpers.setStaticField(LegacyScreenCapture.class, "projection", Shadow.newInstanceOf(MediaProjection.class));
        BridgeState.update(bs -> bs.takeVideoAllowed = true);
    }

    @After public void withdraw() {
        OwnerVideo.release();
        ReflectionHelpers.setStaticField(LegacyScreenCapture.class, "projection", null);
    }

    private static void settle(Encoder e) {
        Looper encoding = e.handler.getLooper();
        try {
            shadowOf(encoding).idle();
        } catch (IllegalStateException quit) {
            assertFalse("only an encoder that was given back ends its thread", encoding.getThread().isAlive() && !e.released);
        }
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void later(Encoder e, long ms) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(ms));
        settle(e);
    }

    private static OwnerVideo.Batch poll(int width, int height, int max, long after) throws Exception {
        Screenshot shot = Screenshot.create(Screenshot.ScreenContext.sizeOnly(width, height), new JSONObject().put("max_width", max), null);
        return OwnerVideo.poll(TestApp.app(), shot, after, OwnerVideo.turn(), 0);
    }

    private static Encoder last() {
        return encoders.get(encoders.size() - 1);
    }

    /** Asks until there is a picture to start from. */
    private static OwnerVideo.Batch start(int width, int height, int max) throws Exception {
        assertNull("nothing is encoded yet", poll(width, height, max, 0));
        Encoder e = last();
        for (int i = 0; i < 5; i++) {
            later(e, 40);
            e.picture(i == 0);
            OwnerVideo.Batch b = poll(width, height, max, 0);
            if (b != null) return b;
        }
        throw new AssertionError("no picture");
    }

    @Test public void theEncoderRunsOnlyWhileABrowserAsks() throws Exception {
        assertTrue(OwnerVideo.available());
        assertTrue("the consent alone captures nothing", encoders.isEmpty() && mirrors.isEmpty());
        assertTrue(start(968, 2376, 720).units.get(0).key);
        Encoder e = last();
        assertTrue(e.started);
        assertNotNull(mirrors.get(0).surface);
        // A browser that signed out or was closed just stops asking.
        later(e, 3100);
        assertTrue("the encoder is given back", e.released);
        assertNull("the mirror draws nothing", mirrors.get(0).surface);
        assertFalse("and waits for the next viewer", mirrors.get(0).released);
    }

    @Test public void aHandoffEndsItAtOnceAndWhoeverAsksFromBeforeItStartsNothing() throws Exception {
        long before = OwnerVideo.turn();
        start(968, 2376, 720);
        Encoder e = last();
        OwnerVideo.stop();
        assertNull(mirrors.get(0).surface);
        settle(e);
        assertTrue(e.released);
        Screenshot shot = Screenshot.create(Screenshot.ScreenContext.sizeOnly(968, 2376), new JSONObject(), null);
        assertNull(OwnerVideo.poll(TestApp.app(), shot, 1, before, 0));
        assertEquals(1, encoders.size());
    }

    /** The two displays of the Fold swap behind the same id, and Android 14 allows one mirror for a consent. */
    @Test public void unfoldingStartsOverInTheNewSizeWithTheSameMirror() throws Exception {
        start(968, 2376, 720);
        Encoder cover = last();
        assertEquals(720, cover.width);
        assertEquals(1768, cover.height); // 1767, aligned
        assertEquals(1, mirrors.size());

        assertTrue(start(1856, 2160, 1080).units.get(0).key);
        Encoder inner = last();
        assertNotSame(cover, inner);
        settle(cover);
        assertTrue(cover.released);
        assertEquals(1080, inner.width);
        assertEquals(1258, inner.height);
        assertEquals("the consent is not asked for again", 1, mirrors.size());
        assertEquals(1080, mirrors.get(0).width);
        assertEquals(1258, mirrors.get(0).height);
        assertEquals(inner.surface, mirrors.get(0).surface);

        start(968, 2376, 720);
        assertEquals(720, mirrors.get(0).width);
        assertEquals(1, mirrors.size());
    }

    @Test public void anEncoderThatFailsGivesWayToPicturesUntilTheNextConsent() throws Exception {
        start(968, 2376, 720);
        Encoder e = last();
        e.broken = true;
        e.picture(false);
        assertFalse(OwnerVideo.available());
    }

    /** The owner turns video off while a request is on its way: it must not start the encoder again. */
    @Test public void aRequestThatComesAfterVideoWasTurnedOffStartsNothing() throws Exception {
        start(968, 2376, 720);
        Screenshot shot = Screenshot.create(Screenshot.ScreenContext.sizeOnly(968, 2376), new JSONObject(), null);
        long turn = OwnerVideo.turn();
        OwnerVideo.Batch[] got = new OwnerVideo.Batch[1];
        Thread late = new Thread(() -> got[0] = OwnerVideo.poll(TestApp.app(), shot, 1, turn, 0));
        synchronized (ReflectionHelpers.<Object>getStaticField(OwnerVideo.class, "LOCK")) {
            late.start();
            while (late.getState() != Thread.State.BLOCKED) Thread.sleep(1);
            LegacyScreenCapture.allowVideo(false);
        }
        late.join(5000);
        assertNull(got[0]);
        assertEquals("no other encoder", 1, encoders.size());
        assertEquals("no other mirror", 1, mirrors.size());
        assertTrue(mirrors.get(0).released);
    }

    /** Nothing on the screen moves after an input. The display is made to draw it once more, which proves that. */
    @Test public void aStillScreenIsDrawnAgainForAnInput() throws Exception {
        start(968, 2376, 720);
        Encoder e = last();
        later(e, 1000);
        Screenshot shot = Screenshot.create(Screenshot.ScreenContext.sizeOnly(968, 2376), new JSONObject().put("max_width", 720), null);
        long input = SystemClock.uptimeMillis();
        int attached = mirrors.get(0).attached;
        long cursor = 1;
        for (int i = 0; i < 30; i++) {
            later(e, 33);
            OwnerVideo.Batch b = OwnerVideo.poll(TestApp.app(), shot, cursor, OwnerVideo.turn(), input);
            if (b == null) throw new AssertionError("the viewer lost its place");
            cursor = b.cursor;
            if (b.pictureAt >= input) {
                assertTrue("after " + (SystemClock.uptimeMillis() - input) + " ms", SystemClock.uptimeMillis() - input < 500);
                return;
            }
            if (mirrors.get(0).attached > attached) {
                attached = Integer.MAX_VALUE;
                later(e, 16);
                e.picture(false);
                later(e, 20);
                e.picture(false);
            }
        }
        throw new AssertionError("no picture from after the input");
    }
}
