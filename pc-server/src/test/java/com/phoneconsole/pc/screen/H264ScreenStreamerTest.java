package com.phoneconsole.pc.screen;

import com.phoneconsole.pc.config.AppConfig;
import org.java_websocket.WebSocket;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H264ScreenStreamerTest {

    @Test
    void annexBParserSplitsAccessUnitsAcrossAudBoundariesAndDetectsKeyframeHeaders() {
        List<H264ScreenStreamer.AccessUnit> units = new ArrayList<>();
        H264ScreenStreamer.AnnexBParser parser = new H264ScreenStreamer.AnnexBParser(units::add);

        // AU1: AUD(9) + SPS(7) + PPS(8) + IDR(5)
        byte[] au1 = new byte[]{
                0x00, 0x00, 0x00, 0x01, 0x09, (byte) 0xF0,
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
                0x00, 0x00, 0x00, 0x01, 0x68, (byte) 0xCE, 0x3C, (byte) 0x80,
                0x00, 0x00, 0x01, 0x65, (byte) 0x88, (byte) 0x84
        };
        // AU2: AUD(9) + non-IDR(1)
        byte[] au2 = new byte[]{
                0x00, 0x00, 0x00, 0x01, 0x09, (byte) 0xF0,
                0x00, 0x00, 0x01, 0x41, (byte) 0x9A, 0x22
        };
        // AU3 start (flushes AU2)
        byte[] au3Start = new byte[]{
                0x00, 0x00, 0x00, 0x01, 0x09, (byte) 0xF0
        };

        // 逐字节喂入验证跨块边界拼接
        for (byte b : au1) {
            parser.feed(new byte[]{b}, 0, 1);
        }
        assertEquals(0, units.size(), "下一个 AUD 到来前不应提前提交当前 AU");

        parser.feed(au2, 0, au2.length);
        assertEquals(1, units.size());
        assertTrue(units.get(0).keyframe());
        assertTrue(units.get(0).hasSps());
        assertTrue(units.get(0).hasPps());
        assertEquals(au1.length, units.get(0).data().length);

        parser.feed(au3Start, 0, au3Start.length);
        assertEquals(2, units.size());
        assertFalse(units.get(1).keyframe());
        assertFalse(units.get(1).hasSps());
        assertEquals(au2.length, units.get(1).data().length);
    }

    @Test
    void outputSizeUsesDesktopUnionWhenFallbackCaptureModeActive() {
        ScreenTargets targets = new ScreenTargets(List.of(
                new ScreenTargets.Target(0, "主屏", new Rectangle(0, 0, 1920, 1080), new Rectangle(0, 0, 1920, 1080), true),
                new ScreenTargets.Target(1, "副屏", new Rectangle(1920, 0, 1920, 1080), new Rectangle(1920, 0, 1920, 1080), false)
        ));
        AppConfig.Screen cfg = new AppConfig.Screen();
        cfg.maxWidth = 1280;
        cfg.maxHeight = 720;

        H264ScreenStreamer streamer = new H264ScreenStreamer(() -> cfg, () -> 0, targets, 30);

        int[] singleMonitor = streamer.outputSize(0, 0);
        assertEquals(1280, singleMonitor[0]);
        assertEquals(720, singleMonitor[1]);

        int[] fallbackDesktop = streamer.outputSize(0, 1);
        assertEquals(1280, fallbackDesktop[0]);
        assertEquals(360, fallbackDesktop[1], "降级采集整块桌面(3840x1080)后输出尺寸应按双屏比例缩放");
    }

    @Test
    void subscribeFailsCleanlyWhenFfmpegExecutableBlankOrNullArgs() {
        AppConfig.Screen cfg = new AppConfig.Screen();
        cfg.ffmpegExecutable = "   ";
        H264ScreenStreamer streamer = new H264ScreenStreamer(() -> cfg, () -> -1, new ScreenTargets(List.of()), 30);
        H264ScreenStreamer.Sink sink = new H264ScreenStreamer.Sink() {
            @Override
            public boolean onAccessUnit(byte[] data, boolean keyframe) {
                return false;
            }

            @Override
            public void onStats(H264ScreenStreamer.Stats stats) {
            }

            @Override
            public void onClosed(String reason) {
            }
        };
        assertFalse(streamer.subscribe(null, sink));
        WebSocket dummyConn = (WebSocket) Proxy.newProxyInstance(
                H264ScreenStreamerTest.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "dummyConn";
                    default -> null;
                });
        assertFalse(streamer.subscribe(dummyConn, sink));
        assertEquals(0, streamer.subscriberCount());
    }
}
