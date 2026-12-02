package com.phoneconsole.client.model;

import com.google.gson.Gson;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ProtocolModelTest {

    private final Gson gson = new Gson();

    @Test
    public void telemetryDefaultsAndDisplaysDeserialize() {
        TelemetryMessage defaults = gson.fromJson("{\"type\":\"telemetry\",\"cpu\":12.3}", TelemetryMessage.class);
        assertEquals(12.3, defaults.cpu, 0.001);
        assertEquals(-1.0, defaults.gpu, 0.001);
        assertEquals(-1.0, defaults.vram, 0.001);
        assertEquals(-1.0, defaults.displayHz, 0.001);
        assertEquals(-1.0, defaults.fps, 0.001);

        String fullJson = "{\"type\":\"telemetry\",\"fps\":144,\"fpsSource\":\"foreground\",\"displays\":[{\"id\":\"DISPLAY1\",\"name\":\"Main\",\"width\":2560,\"height\":1440,\"hz\":144,\"primary\":true}]}";
        TelemetryMessage full = gson.fromJson(fullJson, TelemetryMessage.class);
        assertEquals(144.0, full.fps, 0.001);
        assertEquals("foreground", full.fpsSource);
        assertNotNull(full.displays);
        assertEquals(1, full.displays.size());
        assertTrue(full.displays.get(0).primary);
        assertEquals(2560, full.displays.get(0).width);
    }

    @Test
    public void layoutSessionAndScreenModelsDeserialize() {
        String layoutJson = "{\"type\":\"layout_sync\",\"pageId\":\"default_page\",\"grid\":{\"rows\":2,\"cols\":3},\"buttons\":[{\"id\":\"b1\",\"label\":\"Shot\",\"bgColor\":\"#1E293B\"}],\"pages\":[{\"id\":\"default_page\",\"title\":\"Default\"}]}";
        LayoutMessage layout = gson.fromJson(layoutJson, LayoutMessage.class);
        assertEquals("default_page", layout.pageId);
        assertEquals(3, layout.grid.cols);
        assertEquals(1, layout.buttons.size());
        assertEquals("Shot", layout.buttons.get(0).label);
        assertEquals(1, layout.pages.size());

        SessionMessage session = gson.fromJson("{\"type\":\"session\",\"transport\":\"wireless_adb\",\"screenStream\":true,\"screenMaxFps\":60}", SessionMessage.class);
        assertEquals("wireless_adb", session.transport);
        assertTrue(session.screenStream);
        assertEquals(60, session.screenMaxFps);

        ScreenStateMessage screenState = gson.fromJson("{\"type\":\"screen_state\",\"streaming\":false,\"reason\":\"usb_required\"}", ScreenStateMessage.class);
        assertFalse(screenState.streaming);
        assertEquals("usb_required", screenState.reason);
    }
}
