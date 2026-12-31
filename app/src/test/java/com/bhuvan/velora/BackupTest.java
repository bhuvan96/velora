package com.bhuvan.velora;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BackupTest {
    @Test
    public void allowsOnlyKnownPreferenceFiles() {
        assertTrue(Backup.isAllowedPrefFile("home"));
        assertTrue(Backup.isAllowedPrefFile("football"));
        assertFalse(Backup.isAllowedPrefFile("adb_meta"));
        assertFalse(Backup.isAllowedPrefFile("../../../etc/passwd"));
        assertFalse(Backup.isAllowedPrefFile(""));
        assertFalse(Backup.isAllowedPrefFile(null));
    }

    @Test
    public void allowsOnlyKnownPreferenceTypes() {
        for (String t : new String[]{"b", "i", "l", "f", "s", "ss"}) {
            assertTrue("Expected allowed type: " + t, Backup.isValidPrefType(t));
        }
        assertFalse(Backup.isValidPrefType("d"));
        assertFalse(Backup.isValidPrefType("obj"));
        assertFalse(Backup.isValidPrefType(""));
        assertFalse(Backup.isValidPrefType(null));
    }
}
