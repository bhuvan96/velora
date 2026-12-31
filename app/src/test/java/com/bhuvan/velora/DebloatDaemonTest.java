package com.bhuvan.velora;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class DebloatDaemonTest {
    @Test
    public void allowsReadAndMaintenanceCommands() {
        assertArrayEquals(new String[]{"pm", "list", "packages", "-e"},
                DebloatDaemon.parseAllowedCommand("pm list packages -e"));
        assertArrayEquals(new String[]{"pm", "list", "packages", "-d"},
                DebloatDaemon.parseAllowedCommand("pm list packages -d"));
        assertArrayEquals(new String[]{"dumpsys", "meminfo"},
                DebloatDaemon.parseAllowedCommand("dumpsys meminfo"));
        assertArrayEquals(new String[]{"pm", "trim-caches", "4G"},
                DebloatDaemon.parseAllowedCommand("pm trim-caches 4G"));
        assertArrayEquals(new String[]{"pm", "grant", "com.bhuvan.velora", "android.permission.READ_LOGS"},
                DebloatDaemon.parseAllowedCommand("pm grant com.bhuvan.velora android.permission.READ_LOGS"));
        assertArrayEquals(new String[]{"cmd", "package", "compile", "-m", "speed-profile", "com.bhuvan.velora"},
                DebloatDaemon.parseAllowedCommand("cmd package compile -m speed-profile com.bhuvan.velora"));
    }

    @Test
    public void allowsPackageOpsOnlyForAllowlistedTargets() {
        String safePkg = "com.amazon.tahoe";
        assertArrayEquals(new String[]{"pm", "disable-user", "--user", "0", safePkg},
                DebloatDaemon.parseAllowedCommand("pm disable-user --user 0 " + safePkg));
        assertArrayEquals(new String[]{"pm", "enable", safePkg},
                DebloatDaemon.parseAllowedCommand("pm enable " + safePkg));
        assertArrayEquals(new String[]{"am", "force-stop", safePkg},
                DebloatDaemon.parseAllowedCommand("am force-stop " + safePkg));
        assertArrayEquals(new String[]{"cmd", "appops", "set", safePkg, "RUN_IN_BACKGROUND", "ignore"},
                DebloatDaemon.parseAllowedCommand("cmd appops set " + safePkg + " RUN_IN_BACKGROUND ignore"));
        assertArrayEquals(new String[]{"cmd", "appops", "set", safePkg, "RUN_ANY_IN_BACKGROUND", "allow"},
                DebloatDaemon.parseAllowedCommand("cmd appops set " + safePkg + " RUN_ANY_IN_BACKGROUND allow"));
        assertArrayEquals(new String[]{"am", "set-standby-bucket", safePkg, "rare"},
                DebloatDaemon.parseAllowedCommand("am set-standby-bucket " + safePkg + " rare"));

        assertNull(DebloatDaemon.parseAllowedCommand("pm disable-user --user 0 com.example.evil"));
        assertNull(DebloatDaemon.parseAllowedCommand("pm enable android"));
        assertNull(DebloatDaemon.parseAllowedCommand("am force-stop com.android.systemui"));
        assertNull(DebloatDaemon.parseAllowedCommand("cmd appops set " + safePkg + " SYSTEM_ALERT_WINDOW allow"));
        assertNull(DebloatDaemon.parseAllowedCommand("am set-standby-bucket " + safePkg + " working_set"));
    }

    @Test
    public void rejectsShellMetacharactersAndArbitraryCommands() {
        assertNull(DebloatDaemon.parseAllowedCommand(""));
        assertNull(DebloatDaemon.parseAllowedCommand(null));
        assertNull(DebloatDaemon.parseAllowedCommand("dumpsys meminfo | head -n 5"));
        assertNull(DebloatDaemon.parseAllowedCommand("dumpsys meminfo && id"));
        assertNull(DebloatDaemon.parseAllowedCommand("dumpsys meminfo > /data/local/tmp/x"));
        assertNull(DebloatDaemon.parseAllowedCommand("pm list packages -e $(id)"));
        assertNull(DebloatDaemon.parseAllowedCommand("pm list packages -e `id`"));
        assertNull(DebloatDaemon.parseAllowedCommand("pm list packages -e\nid"));
        assertNull(DebloatDaemon.parseAllowedCommand("pm list packages"));
        assertNull(DebloatDaemon.parseAllowedCommand("pm grant com.bhuvan.velora android.permission.WRITE_SECURE_SETTINGS"));
        assertNull(DebloatDaemon.parseAllowedCommand("rm -rf /data/local/tmp"));
    }

    @Test
    public void parseBatchRejectsWholeBatchIfAnySegmentDisallowed() {
        List<String[]> ok = DebloatDaemon.parseBatch("pm list packages -e; dumpsys meminfo;");
        assertNotNull(ok);
        assertEquals(2, ok.size());
        assertNull(DebloatDaemon.parseBatch("pm list packages -e; id"));
        assertNull(DebloatDaemon.parseBatch("   ;  "));
    }
}
