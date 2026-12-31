package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class SelfUpdateTest {
    @Test public void compareOrdersSemverAndMultiDigitSegments() {
        assertEquals(0, SelfUpdate.compare("1.2.6", "1.2.6"));
        assertTrue(SelfUpdate.compare("1.2.7", "1.2.6") > 0);
        assertTrue(SelfUpdate.compare("1.2.6", "1.2.7") < 0);
        assertTrue(SelfUpdate.compare("0.10.0", "0.9.1") > 0);
        assertTrue(SelfUpdate.compare("0.9.1", "0.10.0") < 0);
    }

    @Test public void compareHandlesMissingSegmentsAndSuffixes() {
        assertEquals(0, SelfUpdate.compare("1.2", "1.2.0"));
        assertEquals(0, SelfUpdate.compare("1.2.0", "1.2"));
        assertTrue(SelfUpdate.compare("1.2.7-beta", "1.2.6") > 0);
        assertTrue(SelfUpdate.compare("1.2.6-rc1", "1.2.7") < 0);
    }

    @Test public void releaseCertIsValidSha256AndNotUpstream() {
        assertEquals(64, SelfUpdate.RELEASE_CERT.length());
        assertTrue(SelfUpdate.RELEASE_CERT.matches("[0-9a-f]{64}"));
        assertNotEquals("8de7e80b42b39ac43893b7ab34294312136632f07dbf7a633ed1f67df57c4943", SelfUpdate.RELEASE_CERT);
    }
}
