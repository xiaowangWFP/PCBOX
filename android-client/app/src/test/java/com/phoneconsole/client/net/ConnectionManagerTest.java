package com.phoneconsole.client.net;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.phoneconsole.client.model.ButtonStateMessage;
import com.phoneconsole.client.model.LayoutMessage;
import com.phoneconsole.client.model.ScreenDevicesMessage;
import com.phoneconsole.client.model.ScreenStateMessage;
import com.phoneconsole.client.model.SessionMessage;
import com.phoneconsole.client.model.TelemetryMessage;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ConnectionManagerTest {

    @Test
    public void parseEndpoint_handlesSchemesEmbeddedPortsIpv6AndPaths() {
        ConnectionManager.EndpointParts bare = ConnectionManager.parseEndpoint("192.168.1.10", "", 8500);
        assertNotNull(bare);
        assertEquals("ws", bare.scheme);
        assertEquals("192.168.1.10", bare.host);
        assertEquals(8500, bare.port);
        assertEquals("ws://192.168.1.10:8500", bare.toWsUrl());

        ConnectionManager.EndpointParts embeddedWins = ConnectionManager.parseEndpoint(
                "wss://10.0.0.5:9001/ws?token=abc", "8500", 8500);
        assertNotNull(embeddedWins);
        assertEquals("wss", embeddedWins.scheme);
        assertEquals("10.0.0.5", embeddedWins.host);
        assertEquals(9001, embeddedWins.port);
        assertEquals("wss://10.0.0.5:9001", embeddedWins.toWsUrl());

        ConnectionManager.EndpointParts ipv6 = ConnectionManager.parseEndpoint("[::1]:8600", "", 8500);
        assertNotNull(ipv6);
        assertEquals("[::1]", ipv6.host);
        assertEquals(8600, ipv6.port);

        ConnectionManager.EndpointParts ipv6DefaultPort = ConnectionManager.parseEndpoint("[::1]", "8501", 8500);
        assertNotNull(ipv6DefaultPort);
        assertEquals("[::1]", ipv6DefaultPort.host);
        assertEquals(8501, ipv6DefaultPort.port);
    }

    @Test
    public void parseEndpoint_rejectsInvalidInputs() {
        assertNull(ConnectionManager.parseEndpoint(null, "8500", 8500));
        assertNull(ConnectionManager.parseEndpoint("   ", "8500", 8500));
        assertNull(ConnectionManager.parseEndpoint("http://192.168.1.10:8500", null, 8500));
        assertNull(ConnectionManager.parseEndpoint("192.168.1.10:0", null, 8500));
        assertNull(ConnectionManager.parseEndpoint("192.168.1.10:65536", null, 8500));
        assertNull(ConnectionManager.parseEndpoint("192.168.1.10", "abc", 8500));
        assertNull(ConnectionManager.parseEndpoint("192.168.1.10 bad", "8500", 8500));
        assertNull(ConnectionManager.parseEndpoint("::1", "8500", 8500));
    }

    @Test
    public void modeOf_distinguishesAdbAndWifi() {
        assertEquals("ADB", ConnectionManager.modeOf("ws://127.0.0.1:8500"));
        assertEquals("ADB", ConnectionManager.modeOf("ws://localhost:8500"));
        assertEquals("ADB", ConnectionManager.modeOf("ws://[::1]:8500"));
        assertEquals("Wi-Fi", ConnectionManager.modeOf("ws://192.168.1.10:8500"));
        assertEquals("Wi-Fi", ConnectionManager.modeOf(null));
    }

    @Test
    public void buildCandidateUrls_prioritizesLoopbackAndDeduplicates() {
        List<String> both = ConnectionManager.buildCandidateUrls(" ws://192.168.1.10:8500 ", 8500);
        assertEquals(2, both.size());
        assertEquals("ws://127.0.0.1:8500", both.get(0));
        assertEquals("ws://192.168.1.10:8500", both.get(1));

        List<String> deduped = ConnectionManager.buildCandidateUrls("ws://127.0.0.1:8500", 8500);
        assertEquals(1, deduped.size());
        assertEquals("ws://127.0.0.1:8500", deduped.get(0));

        List<String> onlyLoopback = ConnectionManager.buildCandidateUrls("   ", 8500);
        assertEquals(1, onlyLoopback.size());
    }

    @Test
    public void dispatchTextMessage_parsesTelemetryUnlockResultAndSurvivesMalformedJson() {
        Gson gson = new Gson();
        ConnectionManager.DispatchTarget immediate = Runnable::run;
        AtomicReference<TelemetryMessage> gotTelemetry = new AtomicReference<>();
        AtomicReference<ConnectionManager.UsbUnlockResult> gotResult = new AtomicReference<>();
        AtomicReference<String> gotStats = new AtomicReference<>();

        ConnectionManager.Listener listener = new ConnectionManager.Listener() {
            @Override
            public void onLayout(LayoutMessage layout) {}

            @Override
            public void onTelemetry(TelemetryMessage telemetry) {
                gotTelemetry.set(telemetry);
            }

            @Override
            public void onButtonState(ButtonStateMessage state) {}

            @Override
            public void onConnectionChanged(boolean connected, String mode, String endpoint) {}

            @Override
            public void onSession(SessionMessage session) {}

            @Override
            public void onScreenState(ScreenStateMessage state) {}

            @Override
            public void onScreenStats(double actualFps, int kbps, int width, int height, int fps) {
                gotStats.set(width + "x" + height + "@" + fps + ":" + kbps);
            }

            @Override
            public void onScreenDevices(ScreenDevicesMessage devices) {}

            @Override
            public void onScreenFrame(byte[] data) {}

            @Override
            public void onCameraControl(JsonObject command) {}

            @Override
            public void onUsbUnlockState(ConnectionManager.UsbUnlockState state) {}

            @Override
            public void onUsbUnlockResult(ConnectionManager.UsbUnlockResult result) {
                gotResult.set(result);
            }
        };

        ConnectionManager.dispatchTextMessage(
                "{\"type\":\"telemetry\",\"cpu\":42.5,\"fps\":119.8,\"fpsSource\":\"foreground\"}",
                gson, immediate, listener);
        assertNotNull(gotTelemetry.get());
        assertEquals(42.5, gotTelemetry.get().cpu, 0.01);
        assertEquals("foreground", gotTelemetry.get().fpsSource);

        ConnectionManager.dispatchTextMessage(
                "{\"type\":\"usb_unlock_result\",\"action\":\"test\",\"ok\":false,\"message\":\"unlock failed\"}",
                gson, immediate, listener);
        assertNotNull(gotResult.get());
        assertEquals("test", gotResult.get().action);
        assertFalse(gotResult.get().ok);
        assertEquals("unlock failed", gotResult.get().message);

        // Non-primitive field should safely fall back instead of throwing
        ConnectionManager.dispatchTextMessage(
                "{\"type\":\"screen_stats\",\"actualFps\":30,\"kbps\":{\"bad\":1},\"width\":1280,\"height\":720,\"fps\":30}",
                gson, immediate, listener);
        assertEquals("1280x720@30:0", gotStats.get());

        // Malformed / non-object JSON must not throw
        ConnectionManager.dispatchTextMessage("not-json", gson, immediate, listener);
        ConnectionManager.dispatchTextMessage("[1,2,3]", gson, immediate, listener);
        assertTrue(true);
    }
}
