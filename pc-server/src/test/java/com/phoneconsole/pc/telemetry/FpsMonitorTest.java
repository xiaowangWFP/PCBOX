package com.phoneconsole.pc.telemetry;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FpsMonitorTest {

    @Test
    void desktopFpsIsClampedToDisplayRefreshRate() {
        assertEquals(200.0, FpsMonitor.normalizeFps(216.0, "desktop", 200.0), 0.001);
        assertEquals(200.0, FpsMonitor.normalizeFps(351.4, "desktop", 200.0), 0.001);
        assertEquals(60.0, FpsMonitor.normalizeFps(62.8, "desktop", 60.0), 0.001);
    }

    @Test
    void desktopFpsBelowOrEqualRefreshRateIsPreserved() {
        assertEquals(0.0, FpsMonitor.normalizeFps(0.0, "desktop", 200.0), 0.001);
        assertEquals(59.9, FpsMonitor.normalizeFps(59.94, "desktop", 200.0), 0.001);
        assertEquals(200.0, FpsMonitor.normalizeFps(200.0, "desktop", 200.0), 0.001);
    }

    @Test
    void foregroundSnapsMinorVsyncJitterButPreservesUncappedHighFps() {
        assertEquals(200.0, FpsMonitor.normalizeFps(201.4, "foreground", 200.0), 0.001);
        assertEquals(200.0, FpsMonitor.normalizeFps(203.0, "foreground", 200.0), 0.001);
        assertEquals(60.0, FpsMonitor.normalizeFps(61.5, "foreground", 60.0), 0.001);
        assertEquals(60.0, FpsMonitor.normalizeFps(61.5, "app", 60.0), 0.001);
        assertEquals(320.5, FpsMonitor.normalizeFps(320.5, "foreground", 200.0), 0.001);
    }

    @Test
    void handlesUnknownDisplayHzAndInvalidValues() {
        assertEquals(240.0, FpsMonitor.normalizeFps(240.0, "desktop", -1.0), 0.001);
        assertEquals(240.0, FpsMonitor.normalizeFps(240.0, "desktop", 0.0), 0.001);
        assertEquals(-1.0, FpsMonitor.normalizeFps(-1.0, "desktop", 200.0), 0.001);
        assertEquals(-1.0, FpsMonitor.normalizeFps(Double.NaN, "desktop", 200.0), 0.001);
        assertEquals(-1.0, FpsMonitor.normalizeFps(Double.POSITIVE_INFINITY, "foreground", 200.0), 0.001);
    }
}
