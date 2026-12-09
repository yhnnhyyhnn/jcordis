package io.jcordis.core.fiber;

import static org.assertj.core.api.Assertions.assertThat;

import io.jcordis.core.context.Context;
import io.jcordis.core.util.Disposable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

        CompletableFuture<Disposable> registration = CompletableFuture.supplyAsync(() ->
                ctx.effect(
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

        registration.join();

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
        Fiber fiber = ctx.plugin((c, config) ->
                invocations.incrementAndGet() == 1 ? null : restartGate);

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

        Fiber fiber = ctx.plugin((c, config) ->
                invocations.incrementAndGet() == 1 ? firstGeneration : secondGeneration);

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
