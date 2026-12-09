package io.jcordis.core.timer;

import io.jcordis.core.context.Context;
import io.jcordis.core.fiber.EffectResult;
import io.jcordis.core.service.Service;
import io.jcordis.core.util.Disposable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Timer service, mirroring Cordis's {@code TimerService}.
 *
 * <p>Registers itself as the {@code timer} service on construction. Every
 * scheduled task is wrapped in {@code ctx.effect(...)}, so the fiber teardown
 * cancels pending timers automatically (temporal composability).
 */
public class TimerService extends Service {

    /**
     * Lazily created scheduler (proxy/lazy-init pattern): the daemon thread
     * pool only exists once a timer is actually scheduled.
     */
    private volatile ScheduledExecutorService scheduler;

    public TimerService(Context ctx) {
        super(ctx, "timer");
        // close the scheduler when the owning fiber is torn down (root teardown
        // in the common case; a plugin-scoped timer shuts down with its plugin)
        ctx.effect(runner -> io.jcordis.core.fiber.EffectResult.of(this::close), "ctx.timer.close()");
    }

    private ScheduledExecutorService scheduler() {
        ScheduledExecutorService existing = scheduler;
        if (existing != null && !existing.isShutdown()) {
            return existing;
        }
        synchronized (this) {
            if (scheduler == null || scheduler.isShutdown()) {
                scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "jcordis-timer");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return scheduler;
        }
    }

    /** A callable wrapper with an attached disposer (throttle/debounce result). */
    public static final class Timer implements Runnable {
        private final Runnable callback;
        private final Disposable dispose;

        Timer(Runnable callback, Disposable dispose) {
            this.callback = callback;
            this.dispose = dispose;
        }

        @Override
        public void run() {
            callback.run();
        }

        public void dispose() {
            dispose.dispose();
        }
    }

    /** Schedules a one-shot callback, returning a disposable that cancels it. */
    public Disposable timeout(Runnable callback, long delay) {
        return ctx.effect(
                runner -> {
                    ScheduledFuture<?>[] holder = new ScheduledFuture[1];
                    AtomicLong[] state = new AtomicLong[1];
                    state[0] = new AtomicLong();
                    holder[0] = scheduler()
                            .schedule(
                                    () -> {
                                        state[0].set(1);
                                        callback.run();
                                    },
                                    delay,
                                    TimeUnit.MILLISECONDS);
                    return EffectResult.of(() -> {
                        if (state[0].get() == 0) {
                            holder[0].cancel(true);
                        }
                    });
                },
                "ctx.timeout()");
    }

    /** Returns a future completing after the delay (cancelled on dispose). */
    public CompletableFuture<Void> timeout(long delay) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Disposable dispose = ctx.effect(
                runner -> {
                    ScheduledFuture<?> task =
                            scheduler().schedule(() -> future.complete(null), delay, TimeUnit.MILLISECONDS);
                    return EffectResult.of(() -> {
                        task.cancel(true);
                        future.completeExceptionally(new IllegalStateException("Context has been disposed"));
                    });
                },
                "ctx.timeout()");
        future.whenComplete((value, error) -> dispose.dispose());
        return future;
    }

    /** Schedules a repeating callback, returning a disposable that stops it. */
    public Disposable interval(Runnable callback, long delay) {
        return ctx.effect(
                runner -> {
                    ScheduledFuture<?> task =
                            scheduler().scheduleAtFixedRate(callback, delay, delay, TimeUnit.MILLISECONDS);
                    return EffectResult.of(() -> task.cancel(true));
                },
                "ctx.interval()");
    }

    /**
     * Shared throttle/debounce machinery: an effect-registered disposer plus a
     * wrapper that cancels the pending task before re-arming it. The actual
     * scheduling policy is injected per call site (template-method style,
     * mirrors Cordis's {@code TimerService._schedule}).
     */
    private Timer schedule(String label, Trigger trigger) {
        ScheduledFuture<?>[] pending = new ScheduledFuture[1];
        Object pendingLock = new Object();
        AtomicBoolean isDisposed = new AtomicBoolean(false);
        Disposable dispose = ctx.effect(
                runner -> EffectResult.of(() -> {
                    synchronized (pendingLock) {
                        isDisposed.set(true);
                        ScheduledFuture<?> task = pending[0];
                        pending[0] = null;
                        if (task != null) {
                            task.cancel(true);
                        }
                    }
                }),
                label);
        Runnable wrapper = () -> {
            // Scheduling and cancellation must be one atomic transition:
            // otherwise concurrent callers can both observe an empty slot,
            // arm independent tasks, or overwrite the only cancellable handle.
            Runnable immediate;
            synchronized (pendingLock) {
                // once disposed, the wrapper must never run its callback again —
                // not even the immediate branch of a throttle whose window has
                // elapsed (mirrors Cordis #161)
                if (isDisposed.get()) return;
                ScheduledFuture<?> task = pending[0];
                pending[0] = null;
                if (task != null) {
                    task.cancel(true);
                }
                ScheduleResult result = trigger.schedule();
                pending[0] = result.future();
                immediate = result.immediate();
            }
            // User callbacks must not execute while holding pendingLock:
            // they may block, re-enter, or dispose this timer from another thread.
            if (immediate != null) {
                immediate.run();
            }
        };
        return new Timer(wrapper, dispose);
    }

    private record ScheduleResult(ScheduledFuture<?> future, Runnable immediate) {}

    /** Scheduling policy of a {@link #schedule} wrapper. */
    @FunctionalInterface
    private interface Trigger {
        ScheduleResult schedule();
    }

    /** Returns a throttled wrapper: at most one call per {@code delay} window. */
    public Timer throttle(Runnable callback, long delay, boolean noTrailing) {
        AtomicLong lastCall = new AtomicLong(0);
        Runnable execute = () -> {
            lastCall.set(System.currentTimeMillis());
            callback.run();
        };
        return schedule("ctx.throttle()", () -> {
            long now = System.currentTimeMillis();
            long last = lastCall.get();
            long elapsed = last == 0 ? Long.MAX_VALUE : now - last;
            if (elapsed >= delay) {
                // Reserve the throttle window before releasing the scheduling
                // lock; invoke user code afterwards, outside that lock.
                lastCall.set(now);
                return new ScheduleResult(null, callback);
            }
            if (!noTrailing) {
                return new ScheduleResult(
                        scheduler().schedule(execute, delay - elapsed, TimeUnit.MILLISECONDS), null);
            }
            return new ScheduleResult(null, null);
        });
    }

    /** Returns a debounced wrapper: callbacks fire after {@code delay} of silence. */
    public Timer debounce(Runnable callback, long delay) {
        return schedule(
                "ctx.debounce()",
                () -> new ScheduleResult(scheduler().schedule(callback, delay, TimeUnit.MILLISECONDS), null));
    }

    /** Shuts down the scheduler (called on fiber teardown). Idempotent. */
    public void close() {
        ScheduledExecutorService existing = scheduler;
        if (existing != null) {
            existing.shutdownNow();
        }
    }
}
