package com.phoneconsole.pc.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigStoreTest {

    @Test
    void loadOrCreateTemplateIncludesAutoUnlockWirelessDefaults(@TempDir Path tempDir) throws IOException {
        Path configPath = tempDir.resolve("config.json");
        AppConfig cfg = ConfigStore.loadOrCreate(configPath);
        assertNotNull(cfg.autoUnlock);
        assertFalse(cfg.autoUnlock.wirelessEnabled);
        assertEquals("", cfg.autoUnlock.wirelessEndpoint);
        assertTrue(cfg.autoUnlock.wirelessMdnsAutoDiscover);
    }

    @Test
    void parseValidatesAndNormalizesWirelessEndpoint() throws IOException {
        String json = """
                {
                  "network": { "wsPort": 8500, "httpPort": 8501, "reversePollMs": 3000, "adbExecutable": "adb" },
                  "autoUnlock": {
                    "enabled": true,
                    "wirelessEnabled": true,
                    "wirelessEndpoint": "  10.26.3.135:33007  ",
                    "wirelessMdnsAutoDiscover": true
                  },
                  "pages": [
                    {
                      "id": "default_page",
                      "title": "默认",
                      "grid": { "cols": 4 },
                      "buttons": []
                    }
                  ]
                }
                """;
        AppConfig parsed = ConfigStore.parse(json);
        assertTrue(parsed.autoUnlock.wirelessEnabled);
        assertEquals("10.26.3.135:33007", parsed.autoUnlock.wirelessEndpoint);
        assertTrue(parsed.autoUnlock.wirelessMdnsAutoDiscover);
        assertEquals(4, parsed.pages.get(0).grid.cols);
    }

    @Test
    void parseRejectsMalformedWirelessEndpoint() {
        String[] invalidEndpoints = {
                "10.26.3.135",
                "10.26.3.135:0",
                "10.26.3.135:70000",
                ":33007",
                "bad host:33007"
        };
        for (String endpoint : invalidEndpoints) {
            String json = """
                    {
                      "autoUnlock": {
                        "wirelessEnabled": true,
                        "wirelessEndpoint": "%s"
                      },
                      "pages": [
                        { "id": "default_page", "grid": { "cols": 4 }, "buttons": [] }
                      ]
                    }
                    """.formatted(endpoint);
            IOException ex = assertThrows(IOException.class, () -> ConfigStore.parse(json),
                    "应当拒绝非法无线地址: " + endpoint);
            assertTrue(ex.getMessage().contains("wirelessEndpoint"), ex.getMessage());
        }
    }

    @Test
    void parseRejectsDuplicatePortsNullEntriesUnsafePackageAndBadActions() {
        String samePort = """
                {
                  "network": { "wsPort": 8500, "httpPort": 8500 },
                  "pages": [{ "id": "p1", "buttons": [] }]
                }
                """;
        assertThrows(IOException.class, () -> ConfigStore.parse(samePort));

        String nullButton = """
                {
                  "pages": [{ "id": "p1", "buttons": [null] }]
                }
                """;
        assertThrows(IOException.class, () -> ConfigStore.parse(nullButton));

        String badPackage = """
                {
                  "autoUnlock": { "packageName": "com.foo;rm -rf /" },
                  "pages": [{ "id": "p1", "buttons": [] }]
                }
                """;
        assertThrows(IOException.class, () -> ConfigStore.parse(badPackage));

        String badUrl = """
                {
                  "pages": [{
                    "id": "p1",
                    "buttons": [{
                      "id": "b1",
                      "action": { "type": "url", "target": "file:///C:/Windows/win.ini" }
                    }]
                  }]
                }
                """;
        assertThrows(IOException.class, () -> ConfigStore.parse(badUrl));

        String badHotkey = """
                {
                  "pages": [{
                    "id": "p1",
                    "buttons": [{
                      "id": "b1",
                      "action": { "type": "hotkey", "keys": ["ctrl", "nonexistent_key"] }
                    }]
                  }]
                }
                """;
        assertThrows(IOException.class, () -> ConfigStore.parse(badHotkey));
    }

    @Test
    void redactedJsonMasksPasswordAndSaveIsAtomic(@TempDir Path tempDir) throws IOException {
        AppConfig cfg = ConfigStore.loadOrCreate(tempDir.resolve("nested/config.json"));
        cfg.autoUnlock.password = "200484";
        String redacted = ConfigStore.toRedactedJson(cfg);
        assertFalse(redacted.contains("200484"));
        assertTrue(redacted.contains(ConfigStore.PASSWORD_MASK));
        assertEquals("200484", cfg.autoUnlock.password);

        Path target = tempDir.resolve("nested/config.json");
        ConfigStore.save(target, cfg);
        assertTrue(Files.readString(target).contains("200484"));
    }

    @Test
    void isValidHostPortChecksEdgeCases() {
        assertTrue(ConfigStore.isValidHostPort("10.26.3.135:33007"));
        assertTrue(ConfigStore.isValidHostPort("127.0.0.1:5555"));
        assertTrue(ConfigStore.isValidHostPort("redmi-k50.local:37000"));

        assertFalse(ConfigStore.isValidHostPort(null));
        assertFalse(ConfigStore.isValidHostPort(""));
        assertFalse(ConfigStore.isValidHostPort("10.26.3.135"));
        assertFalse(ConfigStore.isValidHostPort("10.26.3.135:"));
        assertFalse(ConfigStore.isValidHostPort("10.26.3.135:-1"));
        assertFalse(ConfigStore.isValidHostPort("10.26.3.135:65536"));
        assertFalse(ConfigStore.isValidHostPort("10.26.3.135 33007:33007"));
    }
}

