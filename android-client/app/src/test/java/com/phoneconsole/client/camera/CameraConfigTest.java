package com.phoneconsole.client.camera;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

public class CameraConfigTest {

    @Test
    public void normalizeRotation_handlesNegativesAndWrapAround() {
        assertEquals(0, CameraConfig.normalizeRotation(0));
        assertEquals(90, CameraConfig.normalizeRotation(90));
        assertEquals(270, CameraConfig.normalizeRotation(-90));
        assertEquals(90, CameraConfig.normalizeRotation(450));
        assertEquals(180, CameraConfig.normalizeRotation(200));
    }

    @Test
    public void facingAndCopy_preserveValues() {
        CameraConfig cfg = new CameraConfig();
        assertTrue(cfg.isFrontFacing());

        cfg.facing = "BACK";
        assertFalse(cfg.isFrontFacing());

        cfg.width = 1920;
        cfg.height = 1080;
        cfg.fps = 60;
        cfg.streaming = true;
        cfg.mirrorHorizontal = true;
        cfg.error = "none";

        CameraConfig copy = cfg.copy();
        assertNotSame(cfg, copy);
        assertEquals(1920, copy.width);
        assertEquals(1080, copy.height);
        assertEquals(60, copy.fps);
        assertTrue(copy.streaming);
        assertTrue(copy.mirrorHorizontal);
        assertEquals("BACK", copy.facing);
        assertEquals("none", copy.error);
    }
}
