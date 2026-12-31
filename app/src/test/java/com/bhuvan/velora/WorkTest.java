package com.bhuvan.velora;

import org.junit.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;

public class WorkTest {
    @Test
    public void ioPoolUsesVeloraDaemonThreads() throws Exception {
        Future<String> name = Work.io().submit(() -> {
            Thread t = Thread.currentThread();
            return (t.isDaemon() ? "daemon:" : "user:") + t.getName();
        });
        String result = name.get(5, TimeUnit.SECONDS);
        assertTrue("Expected daemon thread: " + result, result.startsWith("daemon:Velora-IO-"));
    }

    @Test
    public void singlePoolUsesVeloraName() throws Exception {
        ExecutorService single = Work.single("UnitTest");
        try {
            String result = single.submit(() -> {
                Thread t = Thread.currentThread();
                return (t.isDaemon() ? "daemon:" : "user:") + t.getName();
            }).get(5, TimeUnit.SECONDS);
            assertTrue("Expected Velora-UnitTest daemon: " + result, "daemon:Velora-UnitTest".equals(result));
        } finally {
            single.shutdownNow();
        }
    }
}
