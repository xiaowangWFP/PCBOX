package com.phoneconsole.pc.camera;

import com.google.gson.JsonObject;
import com.phoneconsole.pc.config.AppConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CameraBridgeServiceTest {

    @Test
    void cameraStateMachineHandlesCommandsClampingAndDisconnect() {
        AppConfig cfg = new AppConfig();
        List<JsonObject> controls = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> statuses = new CopyOnWriteArrayList<>();

        CameraBridgeService bridge = new CameraBridgeService(() -> cfg, new CameraBridgeService.Sink() {
            @Override
            public void sendControlToPhones(JsonObject payload) {
                controls.add(payload);
            }

            @Override
            public void broadcastCameraStatus(Map<String, Object> status) {
                statuses.add(status);
            }
        }, true);

        try {
            bridge.onPhoneConnected(true, "127.0.0.1");
            assertEquals(Boolean.TRUE, bridge.statusMap().get("phoneConnected"));
            assertFalse(controls.isEmpty());
            assertEquals("sync", controls.get(controls.size() - 1).get("action").getAsString());

            // start / switch / rotate / mirror / flash
            bridge.handleWebCommand("start", new JsonObject());
            assertEquals(Boolean.TRUE, bridge.statusMap().get("manualActive"));
            assertEquals(Boolean.TRUE, bridge.statusMap().get("desiredActive"));

            bridge.handleWebCommand("switch_camera", new JsonObject());
            assertEquals("back", bridge.statusMap().get("facing"));

            JsonObject rot = new JsonObject();
            rot.addProperty("delta", 90);
            bridge.handleWebCommand("rotate", rot);
            assertEquals(90, bridge.statusMap().get("rotation"));

            bridge.handleWebCommand("mirror_h", new JsonObject());
            bridge.handleWebCommand("mirror_v", new JsonObject());
            bridge.handleWebCommand("flash", new JsonObject());
            assertEquals(Boolean.TRUE, bridge.statusMap().get("mirrorHorizontal"));
            assertEquals(Boolean.TRUE, bridge.statusMap().get("mirrorVertical"));
            assertEquals(Boolean.TRUE, bridge.statusMap().get("flash"));

            // configure 分辨率与帧率必须限幅防溢出
            JsonObject huge = new JsonObject();
            huge.addProperty("width", 99999);
            huge.addProperty("height", 99999);
            huge.addProperty("fps", 999);
            bridge.handleWebCommand("configure", huge);
            assertEquals(3840, cfg.camera.width);
            assertEquals(2160, cfg.camera.height);
            assertEquals(60, cfg.camera.fps);

            // stop 进入抑制态
            bridge.handleWebCommand("stop", new JsonObject());
            assertEquals(Boolean.FALSE, bridge.statusMap().get("manualActive"));
            assertEquals(Boolean.TRUE, bridge.statusMap().get("suppressed"));
            assertEquals("stop", controls.get(controls.size() - 1).get("action").getAsString());

            // 手机断线清理推流与状态
            bridge.onPhoneCameraState(true, true, true, 8554, 1280, 720, "front", 0, false, false, false, "");
            assertEquals(Boolean.TRUE, bridge.statusMap().get("phoneStreaming"));
            bridge.onPhoneDisconnected(false);
            assertEquals(Boolean.FALSE, bridge.statusMap().get("phoneConnected"));
            assertEquals(Boolean.FALSE, bridge.statusMap().get("phoneStreaming"));
            assertTrue(statuses.size() >= 3);
        } finally {
            bridge.shutdown();
        }
    }
}
