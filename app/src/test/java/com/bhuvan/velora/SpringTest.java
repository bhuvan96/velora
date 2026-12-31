package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SpringTest {
    @Test
    public void convergesToTarget() {
        Spring s = new Spring(0.25f, 1.0f, 0f);
        s.target = 100f;
        boolean moving = true;
        for (int i = 0; i < 120 && moving; i++) {
            moving = s.step(1f / 60f);
        }
        assertFalse("Spring should settle within 2 seconds", moving);
        assertTrue(s.settled());
        assertEquals(100f, s.value, 0.01f);
        assertEquals(0f, s.velocity, 0.01f);
    }

    @Test
    public void snapSetsImmediately() {
        Spring s = new Spring(0.25f, 0.9f, 0f);
        s.target = 50f;
        s.step(1f / 60f);
        s.snap(42f);
        assertEquals(42f, s.value, 0.0001f);
        assertEquals(42f, s.target, 0.0001f);
        assertEquals(0f, s.velocity, 0.0001f);
        assertTrue(s.settled());
    }

    @Test
    public void midFlightTargetChangePreservesMomentum() {
        Spring s = new Spring(0.30f, 1.0f, 0f);
        s.target = 100f;
        for (int i = 0; i < 5; i++) s.step(1f / 60f);
        float velBefore = s.velocity;
        assertTrue(velBefore > 10f);
        s.target = 200f;
        assertEquals(velBefore, s.velocity, 0.0001f);
    }
}
