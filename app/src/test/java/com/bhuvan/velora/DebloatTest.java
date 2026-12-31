package com.bhuvan.velora;

import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DebloatTest {
    @Test
    public void allowlistIncludesKnownTargetsAndRejectsSystemOrUnknown() {
        assertTrue(Debloat.isAllowedTarget("com.amazon.tahoe"));
        assertTrue(Debloat.isAllowedTarget("com.amazon.tv.launcher"));
        assertFalse(Debloat.isAllowedTarget(null));
        assertFalse(Debloat.isAllowedTarget(""));
        assertFalse(Debloat.isAllowedTarget("com.android.systemui"));
        assertFalse(Debloat.isAllowedTarget("com.example.attacker"));
    }

    @Test
    public void parsePackageLinesExtractsTrimmedPackages() {
        String out = "package:com.amazon.tahoe\n\n  package:com.foo.bar  \nnoise line\npackage:com.baz\r\n";
        Set<String> pkgs = Debloat.parsePackageLines(out);
        assertEquals(3, pkgs.size());
        assertTrue(pkgs.contains("com.amazon.tahoe"));
        assertTrue(pkgs.contains("com.foo.bar"));
        assertTrue(pkgs.contains("com.baz"));
        assertTrue(Debloat.parsePackageLines(null).isEmpty());
    }

    @Test
    public void formatActionSummaryCombinesCountsAndMetrics() {
        assertEquals("2 off · 3 slept · +120 MB RAM",
                Debloat.formatActionSummary(2, 3, 0, 120L * 1024 * 1024, "done"));
        assertEquals("0 done",
                Debloat.formatActionSummary(0, 0, 100, 100, "done"));
        assertEquals("1 off · +10 MB disk",
                Debloat.formatActionSummary(1, 0, 10L * 1024 * 1024, 0, "done"));
    }
}
