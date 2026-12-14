package com.dubbo.cast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/** 后台任务入口：统一 daemon 线程，避免每次状态变化都手工 new Thread。 */
final class Background {

    private static final ExecutorService IO =
            pool("cast-io", 4, 32);

    private Background() {
    }

    static ExecutorService io() {
        return IO;
    }

    static ExecutorService single(String name) {
        // 播放器事件是状态刷新，积压时保留最新状态，不在 UI 线程执行。
        ThreadPoolExecutor events = pool(name, 1, 32);
        events.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardOldestPolicy());
        return events;
    }

    static ThreadPoolExecutor pool(String name, int threads, int capacity) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(capacity), new NamedFactory(name),
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final class NamedFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger seq = new AtomicInteger();

        NamedFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    }
}
