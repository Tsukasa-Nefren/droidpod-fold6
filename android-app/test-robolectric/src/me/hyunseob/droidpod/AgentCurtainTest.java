package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.media.AudioManager;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** phone_black_screen: what an agent may do with the black screen, and what stays with the owner. */
@RunWith(RobolectricTestRunner.class)
public class AgentCurtainTest {
    private BlackScreenTest.Service service;
    private A11y windows;

    @Before public void connect() {
        TestApp.reset();
        A11y.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.private.app")
                .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        BridgeState.update(e -> e.serviceRunning = true);
        windows = new A11y();
        service = Robolectric.buildService(BlackScreenTest.Service.class).create().get();
        front("com.example.app");
        service.onServiceConnected();
    }

    @After public void disconnect() {
        service.onDestroy();
        idle();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void front(String pkg) {
        windows.clear().app("Front", Node.of(pkg, "View", 0, 0, 320, 470));
        shadowOf(service).setWindows(windows.service.getWindows());
        shadowOf(service).setRootInActiveWindow(windows.service.getRootInActiveWindow());
    }

    private JSONObject call(JSONObject params) throws Exception {
        JSONObject reply = new RpcDispatcher(service).dispatch("black_screen", params, SystemClock.uptimeMillis() + 5000, "Agent", 0);
        idle();
        return reply;
    }

    private JSONObject turn(String action) throws Exception {
        return call(new JSONObject().put("action", action));
    }

    private void refused(String code, JSONObject reply) {
        assertEquals(reply.toString(), code, reply.optString("error_code"));
        assertEquals(reply.toString(), "not_sent", reply.optString("outcome"));
    }

    private void answered(JSONObject reply, String state, boolean changed, String by) throws Exception {
        assertEquals(reply.toString(), "sent", reply.optString("outcome"));
        assertEquals(reply.toString(), state, reply.getString("state"));
        assertEquals(reply.toString(), changed, reply.getBoolean("changed"));
        assertEquals(reply.toString(), by, reply.optString("started_by", null));
        assertEquals("on".equals(state), service.blackScreen != null);
    }

    private JSONObject status() throws Exception {
        return new RpcDispatcher(service).dispatch("status", new JSONObject(), SystemClock.uptimeMillis() + 5000, "Agent", 0);
    }

    private void display(boolean on) {
        shadowOf(service.getSystemService(PowerManager.class)).setIsInteractive(on);
        if (on) PhoneAccessibilityService.displayCameOn();
        else PhoneAccessibilityService.displayWentOffNow();
        idle();
    }

    @Test public void nothingWorksUntilTheOwnerAllowsItInTheApp() throws Exception {
        assertFalse(Prefs.agentBlackScreenEnabled(service));
        assertFalse(status().getBoolean("agent_black_screen"));
        refused("black_screen_agents_off", turn("on"));
        assertNull(service.blackScreen);
        refused("black_screen_agents_off", turn("off"));

        Screen settings = Screen.launch(new Transcript());
        settings.tap("Settings").tap("Let agents use the black screen");
        assertTrue(Prefs.agentBlackScreenEnabled(service));
        assertTrue(status().getBoolean("agent_black_screen"));
        answered(turn("on"), "on", true, "agent");
        assertEquals("agent", status().getString("black_screen_by"));

        settings.tap("Let agents use the black screen");
        idle();
        assertFalse(Prefs.agentBlackScreenEnabled(service));
        assertNull("what agents did with it goes as well", service.blackScreen);
        refused("black_screen_agents_off", turn("on"));
    }

    /** No action of the bridge, and no option of this one, reaches the setting. */
    @Test public void noAgentCanAllowItself() throws Exception {
        for (String key : new String[] {"allow", "enabled", Prefs.KEY_AGENT_BLACK_SCREEN, "by", "started_by"}) {
            refused("invalid_args", call(new JSONObject().put("action", "on").put(key, true)));
        }
        for (Object action : new Object[] {JSONObject.NULL, "", "ON", "toggle", true, 1}) {
            refused("invalid_args", call(new JSONObject().put("action", action)));
        }
        refused("invalid_args", call(new JSONObject()));
        assertFalse(Prefs.agentBlackScreenEnabled(service));
        assertNull(service.blackScreen);
    }

    @Test public void agentsTurnItOnAndOffAgain() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        answered(turn("off"), "off", false, null);
        answered(turn("on"), "on", true, "agent");
        BlackScreen screen = service.blackScreen;
        answered(turn("on"), "on", false, "agent");
        assertSame("one that is there stays", screen, service.blackScreen);
        answered(turn("off"), "off", true, null);
        answered(turn("off"), "off", false, null);
    }

    /** What an agent did is named in the list the owner sees and in the one the agent reads. */
    @Test public void bothListsOfWhatWasDoneNameIt() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        turn("on");
        JSONArray last = status().getJSONArray("last_actions");
        JSONObject one = last.getJSONObject(last.length() - 1);
        assertEquals("phone_black_screen on sent", one.getString("tool") + " " + one.getString("summary") + " " + one.getString("outcome"));
        JSONObject entry = new JSONObject().put("kind", "call").put("tool", "phone_black_screen").put("result", "sent");
        String title = ActivityLog.title(service, ActivityLog.parse(new JSONObject().put("entries", new JSONArray().put(entry))).get(0));
        assertTrue(title, title.contains(service.getString(R.string.activity_tool_black_screen)));
    }

    @Test public void theOwnersCannotBeEndedNorTakenOver() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        assertTrue(service.startBlackScreen());
        BlackScreen owners = service.blackScreen;
        assertEquals("user", status().getString("black_screen_by"));
        refused("black_screen_by_user", turn("off"));
        answered(turn("on"), "on", false, "user");
        refused("black_screen_by_user", turn("off"));
        assertSame(owners, service.blackScreen);

        // Nor by way of a sleep.
        display(false);
        refused("black_screen_by_user", turn("off"));
        refused("screen_off", turn("on"));
        display(true);
        assertNotNull(service.blackScreen);
        refused("black_screen_by_user", turn("off"));

        Prefs.setAgentBlackScreen(service, false);
        idle();
        assertNotNull("the setting is about agents alone", service.blackScreen);
    }

    @Test public void whatAnAgentStartedComesBackAsTheAgents() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        turn("on");
        display(false);
        assertNull(service.blackScreen);
        display(true);
        assertNotNull(service.blackScreen);
        answered(turn("off"), "off", true, null);

        turn("on");
        display(false);
        answered(turn("off"), "off", true, null);
        display(true);
        assertNull("ended while the phone slept", service.blackScreen);

        turn("on");
        display(false);
        Prefs.setAgentBlackScreen(service, false);
        idle();
        Prefs.setAgentBlackScreen(service, true);
        display(true);
        assertNull("taken away while the phone slept", service.blackScreen);
    }

    /** An owner who uncovers the phone takes over: the double tap, a call and the shortcut work as on the owner's own. */
    @Test public void theOwnerEndsAnAgentsLikeAnyOther() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        turn("on");
        service.dismissBlackScreen(service.blackScreen); // what its double tap calls
        display(false);
        display(true);
        assertNull(service.blackScreen);
        turn("on");
        service.getSystemService(AudioManager.class).setMode(AudioManager.MODE_RINGTONE);
        idle();
        assertNull(service.blackScreen);
    }

    @Test public void itIsRefusedWhereAnAgentMayNotWork() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        front("com.private.app");
        refused("blocked_app", turn("on"));
        front(BridgeService.PACKAGE);
        refused("protected_ui", turn("on"));
        front("com.example.app");
        shadowOf(service.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        refused("device_locked", turn("on"));
        shadowOf(service.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        display(false);
        refused("screen_off", turn("on"));
        display(true);
        InputPauseGuard.setPaused(service, true);
        for (String action : new String[] {"on", "off"}) refused("paused", turn(action));
        InputPauseGuard.setPaused(service, false);
        assertNull(service.blackScreen);

        // Over what came up later it stays, and it can be ended there.
        turn("on");
        front("com.private.app");
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        idle();
        assertNotNull(service.blackScreen);
        answered(turn("off"), "off", true, null);
    }

    /** The call waits for the main thread. The owner ends everything meanwhile, and the start comes too late. */
    @Test public void aStartFromBeforeThePauseCoversNothing() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        int before = service.curtainEnds();
        service.hideOverlay();
        try {
            service.coverForAgent(before);
            fail();
        } catch (BridgeException e) {
            assertEquals("black_screen_failed", e.code);
        }
        assertNull(service.blackScreen);
        assertTrue(service.coverForAgent(service.curtainEnds()));
    }

    @Test @Config(sdk = 32) public void olderPhonesSayThatTheyHaveNone() throws Exception {
        Prefs.setAgentBlackScreen(service, true);
        for (String action : new String[] {"on", "off"}) refused("unsupported", turn(action));
        assertFalse(status().has("agent_black_screen"));
    }
}
