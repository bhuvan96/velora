package com.bhuvan.velora;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared auto-reaping daemon worker pools. Idle threads terminate after 25 seconds so backgrounded
 * or steady-state Home screens hold zero idle OS worker threads during 4K video playback.
 */
final class Work {
    private static final long IDLE_SECONDS = 25L;
    private static final AtomicInteger seq = new AtomicInteger(1);
    private static final ExecutorService IO = pool(4, "IO");

    private Work() { }

    static ExecutorService io() {
        return IO;
    }

    static ExecutorService single(String name) {
        return pool(1, name);
    }

    static ExecutorService pool(int n, String name) {
        ThreadPoolExecutor p = new ThreadPoolExecutor(
                n, n, IDLE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, n == 1 ? "Velora-" + name : "Velora-" + name + "-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
        p.allowCoreThreadTimeOut(true);
        return p;
    }
}
