// SPDX-License-Identifier: Apache-2.0
package ks.eufydoorbell;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a stray exception on a plugin thread from ending the Kiosk Satellite process: an uncaught exception on any
 * thread kills the whole app, so every thread this plugin starts runs through {@link #wrap}.
 */
public final class Safe {
    private Safe() {}

    /** The task, with every Throwable (an OutOfMemoryError too) caught at the top so it cannot reach the thread's end. */
    public static Runnable wrap(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable ignored) {
                // Nothing may escape a plugin thread: the host process would die with it.
            }
        };
    }

    /** A daemon thread whose task cannot throw out of it. */
    public static Thread thread(Runnable task, String name) {
        Thread thread = new Thread(wrap(task), name);
        thread.setDaemon(true);
        return thread;
    }

    /** Schedules the task, or returns null when the executor was shut down meanwhile (the plugin is stopping). */
    public static ScheduledFuture<?> schedule(ScheduledExecutorService executor, Runnable task, long delay, TimeUnit unit) {
        try {
            return executor.schedule(wrap(task), delay, unit);
        } catch (RejectedExecutionException stopping) {
            return null;
        }
    }
}
