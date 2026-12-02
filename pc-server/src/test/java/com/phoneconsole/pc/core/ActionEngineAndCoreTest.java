package com.phoneconsole.pc.core;

import com.phoneconsole.pc.config.AppConfig;
import com.phoneconsole.pc.protocol.ActionMessage;
import com.phoneconsole.pc.runtime.LogBuffer;
import org.junit.jupiter.api.Test;

import java.awt.event.KeyEvent;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActionEngineAndCoreTest {

    @Test
    void actionEngineRepeatableRulesAndToggleStateAndReloadReset() {
        AppConfig.ButtonConfig volUp = button("b_vol", "media", "volume_up", false, null);
        AppConfig.ButtonConfig muteToggle = button("b_mute", "media", "mute", true, null);
        muteToggle.action.activeState = "muted";
        AppConfig.ButtonConfig arrowUp = button("b_up", "hotkey", null, false, List.of("up"));
        AppConfig.ButtonConfig combo = button("b_combo", "hotkey", null, false, List.of("ctrl", "alt", "l"));

        assertTrue(ActionEngine.isRepeatable(volUp));
        assertTrue(ActionEngine.isRepeatable(arrowUp));
        assertFalse(ActionEngine.isRepeatable(muteToggle));
        assertFalse(ActionEngine.isRepeatable(combo));

        AppConfig cfg = new AppConfig();
        AppConfig.PageConfig page = new AppConfig.PageConfig();
        page.id = "p1";
        page.buttons.add(muteToggle);
        cfg.defaultPageId = "p1";
        cfg.pages.add(page);

        ActionEngine engine = new ActionEngine(cfg);
        List<String> sinkMessages = new CopyOnWriteArrayList<>();
        engine.setStateSink(sinkMessages::add);

        try {
            assertEquals("normal", engine.buttonState("p1", muteToggle));
            // 触发不存在按钮时安全忽略
            ActionMessage missing = new ActionMessage();
            missing.pageId = "p1";
            missing.buttonId = "missing";
            missing.event = "click";
            engine.handle("conn1", missing);
            assertTrue(sinkMessages.isEmpty());

            // 重载配置会重置运行时开关状态
            engine.setConfig(cfg);
            assertEquals("normal", engine.buttonState("p1", muteToggle));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void keySimulatorValidatesKeysSafely() {
        assertTrue(KeySimulator.isSupportedKey("ctrl"));
        assertTrue(KeySimulator.isSupportedKey("F12"));
        assertTrue(KeySimulator.isSupportedKey("prtsc"));
        assertEquals(KeyEvent.VK_F12, KeySimulator.vkOf("f12"));

        assertFalse(KeySimulator.isSupportedKey(""));
        assertFalse(KeySimulator.isSupportedKey("中"));
        assertFalse(KeySimulator.isSupportedKey("nonexistent"));
        assertThrows(IllegalArgumentException.class, () -> KeySimulator.vkOf("bad_key"));
    }

    @Test
    void processLauncherParsesArgsAndRestrictsUrlSchemes() {
        assertEquals(List.of("C:\\Program Files\\App\\app.exe", "--tray"),
                ProcessLauncher.parseLaunchCommand("\"C:\\Program Files\\App\\app.exe\" --tray"));
        assertEquals(List.of("notepad.exe", "foo.txt"),
                ProcessLauncher.parseLaunchCommand("notepad.exe foo.txt"));
        assertThrows(IllegalArgumentException.class, () -> ProcessLauncher.parseLaunchCommand("   "));

        assertEquals("https://example.com/a?x=1",
                ProcessLauncher.validateHttpUrl("  https://example.com/a?x=1 ").toString());
        assertThrows(IllegalArgumentException.class,
                () -> ProcessLauncher.validateHttpUrl("file:///C:/Windows/System32/calc.exe"));
        assertThrows(IllegalArgumentException.class,
                () -> ProcessLauncher.validateHttpUrl("ms-msdt:/id"));
    }

    @Test
    void logBufferMaintainsMonotonicSeqOnClearAndSinceLimit() {
        LogBuffer buf = LogBuffer.get();
        long startSeq = buf.lastSeq();
        buf.info("TEST", "m1");
        buf.warn("TEST", "m2");
        buf.error("TEST", "m3");

        List<LogBuffer.Entry> latestTwo = buf.since(startSeq, 2);
        assertEquals(2, latestTwo.size());
        assertEquals("m2", latestTwo.get(0).message);
        assertEquals("m3", latestTwo.get(1).message);

        long beforeClear = buf.lastSeq();
        buf.clear();
        assertEquals(beforeClear, buf.lastSeq());
        buf.info("TEST", "after-clear");
        assertTrue(buf.lastSeq() > beforeClear);
    }

    private static AppConfig.ButtonConfig button(String id, String type, String cmd, boolean toggle, List<String> keys) {
        AppConfig.ButtonConfig b = new AppConfig.ButtonConfig();
        b.id = id;
        b.label = id;
        b.action = new AppConfig.ActionConfig();
        b.action.type = type;
        b.action.command = cmd;
        b.action.toggle = toggle;
        b.action.keys = keys;
        return b;
    }
}
