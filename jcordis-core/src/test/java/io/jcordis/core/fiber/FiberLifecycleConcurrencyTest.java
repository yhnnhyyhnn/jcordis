package io.jcordis.core.fiber;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jcordis.core.context.Context;
import io.jcordis.core.reflect.Impl;
import io.jcordis.core.util.Disposable;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Deterministic regression tests for Fiber lifecycle races.
 *
 * <p>These tests deliberately control the interleaving with latches and
 * CompletableFuture gates. They complement stress tests: a race regression
 * should not depend on scheduler luck.
 */
class FiberLifecycleConcurrencyTest {

    private static final long TIMEOUT_SECONDS = 5;

    @Test
    void effectRunnerReturningAfterRootDispose_shouldDisposeItsResource() {
        Context ctx = Context.create();
        CountDownLatch runnerEntered = new CountDownLatch(1);
        CountDownLatch allowRunnerToReturn = new CountDownLatch(1);
        AtomicInteger disposeCalls = new AtomicInteger();

        CompletableFuture<Disposable> registration = CompletableFuture.supplyAsync(() -> ctx.effect(
                runner -> {
                    runnerEntered.countDown();
                    await(allowRunnerToReturn);
                    return EffectResult.of(disposeCalls::incrementAndGet);
                },
                "blocked-effect"));

        try {
            assertThat(await(runnerEntered)).as("effect runner entered").isTrue();

            // The root Fiber drains its effects while the new effect is still
            // executing user code and has not yet registered its wrapper.
            ctx.fiber().disposeAsync().join();
        } finally {
            allowRunnerToReturn.countDown();
        }

        assertThatThrownBy(registration::join).hasCauseInstanceOf(CordisError.class);

        assertThat(disposeCalls)
                .as("resource returned after Fiber teardown is disposed immediately")
                .hasValue(1);
        assertThat(ctx.fiber().effectCount()).as("no post-dispose registration").isZero();
    }

    @Test
    void asyncNonDisposableResultCompletingAfterDispose_shouldNotReactivateFiber() {
        Context ctx = Context.create();
        CompletableFuture<Object> gate = new CompletableFuture<>();
        Fiber fiber = ctx.plugin((c, config) -> gate);

        assertThat(fiber.state()).isEqualTo(FiberState.LOADING);

        fiber.disposeAsync().join();
        assertThat(fiber.state()).isEqualTo(FiberState.DISPOSED);

        // The non-Disposable completion branch must obey the same terminal
        // state guard as the Disposable branch.
        gate.complete("late-result");

        assertThat(fiber.state()).isEqualTo(FiberState.DISPOSED);
    }

    @Test
    void disposeDuringRestart_shouldWinOverLateRestartCompletion() {
        Context ctx = Context.create();
        AtomicInteger invocations = new AtomicInteger();
        CompletableFuture<Object> restartGate = new CompletableFuture<>();
        Fiber fiber = ctx.plugin((c, config) -> invocations.incrementAndGet() == 1 ? null : restartGate);

        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);

        CompletableFuture<Fiber> restart = fiber.restart();
        assertThat(invocations).hasValue(2);
        assertThat(fiber.state()).isEqualTo(FiberState.LOADING);

        fiber.disposeAsync().join();
        assertThat(fiber.state()).isEqualTo(FiberState.DISPOSED);

        restartGate.complete("late-restart-result");
        restart.join();

        assertThat(fiber.state()).isEqualTo(FiberState.DISPOSED);
    }

    @Test
    void staleAsyncGenerationCompletingAfterRestart_shouldNotOverrideCurrentGeneration() {
        Context ctx = Context.create();
        CompletableFuture<Object> firstGeneration = new CompletableFuture<>();
        CompletableFuture<Object> secondGeneration = new CompletableFuture<>();
        AtomicInteger invocations = new AtomicInteger();
        AtomicInteger staleResourceDisposals = new AtomicInteger();

        Fiber fiber =
                ctx.plugin((c, config) -> invocations.incrementAndGet() == 1 ? firstGeneration : secondGeneration);

        CompletableFuture<Fiber> restart = fiber.restart();
        assertThat(invocations).hasValue(2);

        secondGeneration.complete("current-generation");
        restart.join();
        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);

        firstGeneration.complete((Disposable) staleResourceDisposals::incrementAndGet);

        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);
        assertThat(staleResourceDisposals)
                .as("resource returned by superseded generation is released")
                .hasValue(1);
    }

    @Test
    void simultaneousDependencyNotifications_shouldActivateFiberOnce() {
        Context ctx = Context.create();
        AtomicInteger bodyRuns = new AtomicInteger();
        AtomicBoolean aReady = new AtomicBoolean(false);
        AtomicBoolean bReady = new AtomicBoolean(false);

        ctx.reflect().provide("svc-a", "a", ctx, ignored -> aReady.get());
        ctx.reflect().provide("svc-b", "b", ctx, ignored -> bReady.get());

        Fiber fiber = ctx.inject(List.of("svc-a", "svc-b"), (c, config) -> {
            bodyRuns.incrementAndGet();
            return null;
        });
        assertThat(fiber.state()).isEqualTo(FiberState.PENDING);

        aReady.set(true);
        bReady.set(true);
        CyclicBarrier start = new CyclicBarrier(2);
        CompletableFuture<Void> notifyA = CompletableFuture.runAsync(() -> {
            await(start, "first notification barrier");
            ctx.reflect().notify(java.util.List.of("svc-a"), ctx);
        });
        CompletableFuture<Void> notifyB = CompletableFuture.runAsync(() -> {
            await(start, "second notification barrier");
            ctx.reflect().notify(java.util.List.of("svc-b"), ctx);
        });

        CompletableFuture.allOf(notifyA, notifyB).join();
        fiber.await().join();

        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);
        assertThat(bodyRuns)
                .as("one dependency epoch must produce one body activation")
                .hasValue(1);
        fiber.disposeAsync().join();
    }

    @Test
    void concurrentDependencyChecks_shouldNotPublishAnOlderProviderAfterANewerOne() {
        Context ctx = Context.create();
        CountDownLatch staleCheckEntered = new CountDownLatch(1);
        CountDownLatch releaseStaleCheck = new CountDownLatch(1);
        AtomicBoolean blockNextCheck = new AtomicBoolean(false);

        ctx.reflect().provide("versioned", "old", ctx, ignored -> {
            if (blockNextCheck.compareAndSet(true, false)) {
                staleCheckEntered.countDown();
                await(releaseStaleCheck, "stale dependency check");
            }
            return true;
        });
        Fiber fiber = ctx.inject(List.of("versioned"), (c, config) -> null);
        assertThat(fiber.localValue("versioned")).isEqualTo("old");

        blockNextCheck.set(true);
        CompletableFuture<Void> staleCheck = CompletableFuture.runAsync(() -> fiber.checkImpl("versioned"));
        try {
            assertThat(await(staleCheckEntered)).isTrue();
            ctx.reflect().set("versioned", "new", ctx);
            CompletableFuture<Void> latestCheck = CompletableFuture.runAsync(() -> fiber.checkImpl("versioned"));
            releaseStaleCheck.countDown();
            CompletableFuture.allOf(staleCheck, latestCheck).join();

            assertThat(fiber.localValue("versioned"))
                    .as("a stale check must not overwrite the latest provider snapshot")
                    .isEqualTo("new");
        } finally {
            releaseStaleCheck.countDown();
            fiber.disposeAsync().join();
        }
    }

    @Test
    void dependencyCachePublication_shouldBeAtomicWithRegistryReplacement() {
        Context ctx = Context.create();
        ctx.provide("atomic", "old");
        Impl snapshot = ctx.reflect().getImpl("atomic", true, ctx);
        CountDownLatch publicationEntered = new CountDownLatch(1);
        CountDownLatch releasePublication = new CountDownLatch(1);
        CountDownLatch replacementStarted = new CountDownLatch(1);

        CompletableFuture<Boolean> publication =
                CompletableFuture.supplyAsync(() -> ctx.reflect().publishIfCurrent("atomic", ctx, snapshot, () -> {
                    publicationEntered.countDown();
                    await(releasePublication, "dependency cache publication");
                }));
        try {
            assertThat(await(publicationEntered)).isTrue();
            CompletableFuture<Void> replacement = CompletableFuture.runAsync(() -> {
                replacementStarted.countDown();
                ctx.reflect().set("atomic", "new", ctx);
            });
            assertThat(await(replacementStarted)).isTrue();
            assertThat(replacement.isDone())
                    .as("registry replacement must wait until cache publication leaves compute")
                    .isFalse();

            releasePublication.countDown();
            assertThat(publication.join()).isTrue();
            replacement.join();
            assertThat(ctx.reflect().get("atomic", ctx)).isEqualTo("new");
        } finally {
            releasePublication.countDown();
            ctx.fiber().disposeAsync().join();
        }
    }

    @Test
    void restartRacingWithDependencyInvalidation_shouldSettleToPending() {
        Context ctx = Context.create();
        AtomicBoolean ready = new AtomicBoolean(true);
        AtomicInteger bodyRuns = new AtomicInteger();

        ctx.reflect().provide("gated", "value", ctx, ignored -> ready.get());
        Fiber fiber = ctx.inject(java.util.List.of("gated"), (c, config) -> {
            bodyRuns.incrementAndGet();
            return null;
        });

        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);
        assertThat(bodyRuns).hasValue(1);

        ready.set(false);
        CyclicBarrier start = new CyclicBarrier(2);
        CompletableFuture<?> restart = CompletableFuture.runAsync(() -> {
            await(start, "restart barrier");
            fiber.restart().join();
        });
        CompletableFuture<?> invalidate = CompletableFuture.runAsync(() -> {
            await(start, "invalidation barrier");
            ctx.reflect().notify(java.util.List.of("gated"), ctx);
        });

        CompletableFuture.allOf(restart, invalidate).join();
        fiber.await().join();

        assertThat(fiber.state())
                .as("the final state must reflect the unavailable dependency")
                .isEqualTo(FiberState.PENDING);
        fiber.disposeAsync().join();
    }

    @Test
    void restartOverlappingDependencyInvalidation_shouldNotReloadUnavailableBody() {
        Context ctx = Context.create();
        AtomicBoolean ready = new AtomicBoolean(true);
        AtomicInteger bodyRuns = new AtomicInteger();
        CountDownLatch unloadEntered = new CountDownLatch(1);
        CountDownLatch allowUnloadToFinish = new CountDownLatch(1);

        ctx.reflect().provide("gated", "value", ctx, ignored -> ready.get());
        Fiber fiber = ctx.inject(List.of("gated"), (c, config) -> {
            if (bodyRuns.incrementAndGet() == 1) {
                return (Disposable) () -> {
                    unloadEntered.countDown();
                    await(allowUnloadToFinish);
                };
            }
            return null;
        });

        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);
        CompletableFuture<?> restart =
                CompletableFuture.runAsync(() -> fiber.restart().join());

        try {
            assertThat(await(unloadEntered))
                    .as("restart began unloading old body")
                    .isTrue();
            ready.set(false);
            ctx.reflect().notify(List.of("gated"), ctx);
        } finally {
            allowUnloadToFinish.countDown();
        }

        restart.join();
        fiber.await().join();

        assertThat(fiber.state())
                .as("a stale restart transition must not load after dependency invalidation")
                .isEqualTo(FiberState.PENDING);
        assertThat(bodyRuns)
                .as("unavailable dependency must not execute the body again")
                .hasValue(1);
        fiber.disposeAsync().join();
    }

    @Test
    void reentrantRestartFromBody_shouldNotDeadlockTransitionDrainer() throws Exception {
        Context ctx = Context.create();
        AtomicInteger bodyRuns = new AtomicInteger();
        AtomicBoolean nestedRestart = new AtomicBoolean(false);
        AtomicReference<Fiber> fiberRef = new AtomicReference<>();

        Fiber fiber = ctx.plugin((c, config) -> {
            int run = bodyRuns.incrementAndGet();
            if (run == 2 && nestedRestart.compareAndSet(false, true)) {
                fiberRef.get().restart().join();
            }
            return null;
        });
        fiberRef.set(fiber);

        CompletableFuture.runAsync(() -> fiber.restart().join()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(bodyRuns).hasValue(3);
        assertThat(fiber.state()).isEqualTo(FiberState.ACTIVE);
        fiber.disposeAsync().join();
    }

    private static void await(CyclicBarrier barrier, String description) {
        try {
            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("failed at " + description, e);
        }
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for test gate", e);
        }
    }

    private static void await(CountDownLatch latch, String description) {
        if (!await(latch)) {
            throw new AssertionError("timed out waiting for " + description);
        }
    }
}
