package io.jcordis.core.reflect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jcordis.core.context.Context;
import io.jcordis.core.service.ServiceKey;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/**
 * Regressions for the property-model alignment with Cordis: a name declared as
 * an accessor cannot double as a service and vice versa (the props guard), and
 * canonical service keys are value-comparable without a global instance cache.
 */
class PropsGuardTest {

    @Test
    void provideAfterAccessorDeclarationShouldThrow() {
        Context root = Context.create();
        root.reflect().mixin("svc", java.util.List.of("foo"));

        assertThatThrownBy(() -> root.provide("foo", new Object()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already declared as accessor");
    }

    @Test
    void mixinOverAProvidedServiceShouldThrow() {
        Context root = Context.create();
        root.provide("foo", new Object());

        assertThatThrownBy(() -> root.reflect().mixin("svc", java.util.List.of("foo")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already declared as service");
    }

    @Test
    void sameKindRedeclarationShouldBeIdempotent() {
        Context root = Context.create();
        root.reflect().mixin("svc", java.util.List.of("foo", "bar"));
        assertThatCode(() -> root.reflect().mixin("svc", java.util.List.of("foo")))
                .doesNotThrowAnyException();
    }

    @Test
    void concurrentProvideAndMixinShouldNotDeclareTheSameName() throws Exception {
        for (int attempt = 0; attempt < 32; attempt++) {
            Context root = Context.create();
            CountDownLatch start = new CountDownLatch(1);

            CompletableFuture<Boolean> provide = CompletableFuture.supplyAsync(() -> {
                await(start);
                try {
                    root.provide("shared", new Object());
                    return true;
                } catch (IllegalStateException exception) {
                    return false;
                }
            });
            CompletableFuture<Boolean> mixin = CompletableFuture.supplyAsync(() -> {
                await(start);
                try {
                    root.mixin("svc", java.util.List.of("shared"));
                    return true;
                } catch (IllegalStateException exception) {
                    return false;
                }
            });

            start.countDown();
            assertThat(provide.join()).isNotEqualTo(mixin.join());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to start race", exception);
        }
    }

    @Test
    void concurrentServiceAndAccessorDeclarationsShouldHaveOneWinner() {
        Context root = Context.create();
        CyclicBarrier start = new CyclicBarrier(2);

        CompletableFuture<Boolean> service = CompletableFuture.supplyAsync(() -> {
            await(start);
            try {
                root.reflect().provide("contended", new Object(), root);
                return true;
            } catch (IllegalStateException expected) {
                return false;
            }
        });
        CompletableFuture<Boolean> accessor = CompletableFuture.supplyAsync(() -> {
            await(start);
            try {
                root.reflect().mixin("svc", java.util.List.of("contended"));
                return true;
            } catch (IllegalStateException expected) {
                return false;
            }
        });

        assertThat(CompletableFuture.allOf(service, accessor).thenApply(ignored ->
                service.join() ^ accessor.join()).join())
                .as("exactly one declaration kind must win the atomic reservation")
                .isTrue();
        root.fiber().disposeAsync().join();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new AssertionError("declaration race did not synchronize", error);
        }
    }

    @Test
    void canonicalKeysShouldBeValueComparableWithoutACache() {
        ServiceKey<Object> first = ServiceKey.of("timer");
        ServiceKey<Object> second = ServiceKey.of("timer");
        ServiceKey<Object> unique = ServiceKey.unique("timer");
        ServiceKey<Object> uniqueAgain = ServiceKey.unique("timer");

        assertThat(first).isEqualTo(second);
        assertThat(first).isNotSameAs(second);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
        assertThat(unique).isNotEqualTo(uniqueAgain);
        assertThat(unique).isNotEqualTo(first);
        assertThat(ServiceKey.of("other")).isNotEqualTo(first);
    }
}
