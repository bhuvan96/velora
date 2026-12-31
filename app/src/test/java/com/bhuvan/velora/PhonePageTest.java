package com.bhuvan.velora;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PhonePageTest {
    @Test
    public void acceptSequenceRejectsStaleAndDuplicateValues() {
        AtomicLong last = new AtomicLong(-1);
        assertTrue(PhonePage.acceptSequence(last, 0));   // legacy client without seq
        assertTrue(PhonePage.acceptSequence(last, -5));  // non-positive bypasses guard
        assertTrue(PhonePage.acceptSequence(last, 1));
        assertFalse(PhonePage.acceptSequence(last, 1));  // duplicate
        assertTrue(PhonePage.acceptSequence(last, 5));   // jump forward
        assertFalse(PhonePage.acceptSequence(last, 3));  // out-of-order stale packet
        assertTrue(PhonePage.acceptSequence(last, 6));
    }
}
