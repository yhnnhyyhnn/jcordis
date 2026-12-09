package io.jcordis.core.reflect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jcordis.core.context.Context;
import io.jcordis.core.fiber.Fiber;
import io.jcordis.core.service.ServiceKey;
import io.jcordis.core.util.Disposable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/** Translates Cordis reflect.spec.ts: context identity, access checks, injection. */
class ReflectTest {

    @Test
    void contextIs() {
        Context root = Context.create();
        assertThat(Context.is(root)).isTrue();
        assertThat(Context.is("not a context")).isFalse();
    }

    @Test
    void accessCheck() {
        Context root = Context.create();

        root.plugin((ctx, config) -> {
                    assertThat(ctx.<Object>get("bar")).isNull();
                    assertThatThrownBy(() -> ctx.set("bar", 0))
                            .hasMessageContaining("cannot set property \"bar\" without provide");
                    return null;
                })
                .await()
                .join();

        root.plugin((ctx, config) -> {
                    assertThatThrownBy(() -> ctx.set("foo", 0))
                            .hasMessageContaining("cannot set property \"foo\" without provide");
                    ctx.provide("foo", null);
                    assertThatThrownBy(() -> ctx.provide("foo", null))
                            .hasMessageContaining("service \"foo\" has been registered");
                    ctx.set("foo", 0);
                    return null;
                })
                .await()
                .join();
    }

    @Test
    void serviceInjection() {
        Context root = Context.create();
        root.mixin("foo", List.of("bar"));
        root.provide("foo", null);
        root.set("foo", Map.of("bar", 1));

        assertThat(root.<Object>get("foo")).isNotNull();
        assertThat(root.<Object>get("bar")).isNull();
        assertThat(root.<Object>get("root")).isNull();

        root.inject(List.of("foo"), (ctx, config) -> {
                    ctx.extend(Map.of("baz", 2)).plugin((child, cfg) -> {
                        assertThat(child.<Object>get("baz")).isEqualTo(2);
                        return null;
                    });
                    return null;
                })
                .await()
                .join();
    }

    @Test
    void settingAProvidedServiceShouldUpdateInjectedSnapshotWithoutReloadingBody() {
        Context root = Context.create();
        root.provide("foo", "before");
        java.util.concurrent.atomic.AtomicInteger bodyRuns = new java.util.concurrent.atomic.AtomicInteger();
        Fiber consumer = root.inject(List.of("foo"), (ctx, config) -> {
            bodyRuns.incrementAndGet();
            return null;
        });
        consumer.await().join();

        assertThat(consumer.localValue("foo")).isEqualTo("before");
        assertThat(bodyRuns).hasValue(1);

        root.set("foo", "after");

        assertThat(consumer.localValue("foo"))
                .as("set must publish the replacement Impl into the consumer cache")
                .isEqualTo("after");
        assertThat(bodyRuns)
                .as("changing a service value must not restart consumers when the provider is unchanged")
                .hasValue(1);

        consumer.disposeAsync().join();
    }

    @Test
    void settingAProvidedServiceShouldNotPreventDisposal() {
        Context root = Context.create();
        Disposable registration = root.provide("foo", "before");

        root.set("foo", "after");
        registration.dispose();

        assertThat(root.<Object>get("foo")).isNull();
    }

    @Test
    void settingAServiceByKeyShouldPreserveItsRegistrationIdentity() {
        Context root = Context.create();
        Disposable registration = root.provide("foo", "before");

        root.reflect().set(ServiceKey.of("foo"), "after");
        registration.dispose();

        assertThat(root.<Object>get("foo")).isNull();
    }

    @Test
    void settingAServiceByIsolatedKeyShouldUpdateInjectedSnapshotWithoutReloadingBody() {
        Context root = Context.create();
        ServiceKey<String> key = ServiceKey.unique("foo");
        Context isolated = root.isolate("foo", key);
        isolated.provide("foo", "before");

        java.util.concurrent.atomic.AtomicInteger bodyRuns = new java.util.concurrent.atomic.AtomicInteger();
        Fiber consumer = isolated.inject(List.of("foo"), (ctx, config) -> {
            bodyRuns.incrementAndGet();
            return null;
        });
        consumer.await().join();

        assertThat(consumer.localValue("foo")).isEqualTo("before");
        assertThat(bodyRuns).hasValue(1);

        root.set(key, "after");

        assertThat(consumer.localValue("foo"))
                .as("key-based set must publish the replacement Impl into isolated consumers")
                .isEqualTo("after");
        assertThat(bodyRuns)
                .as("changing a service value must not restart consumers when the provider is unchanged")
                .hasValue(1);

        consumer.disposeAsync().join();
    }

    @Test
    void settingAServiceByIsolatedKeyShouldNotRefreshOrNotifyAnotherRealm() {
        Context root = Context.create();
        ServiceKey<String> keyA = ServiceKey.unique("foo");
        ServiceKey<String> keyB = ServiceKey.unique("foo");
        Context realmA = root.isolate("foo", keyA);
        Context realmB = root.isolate("foo", keyB);
        realmA.provide("foo", "a-before");
        realmB.provide("foo", "b-before");

        java.util.concurrent.atomic.AtomicInteger runsA = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger runsB = new java.util.concurrent.atomic.AtomicInteger();
        Fiber consumerA = realmA.inject(List.of("foo"), (ctx, config) -> {
            runsA.incrementAndGet();
            return null;
        });
        Fiber consumerB = realmB.inject(List.of("foo"), (ctx, config) -> {
            runsB.incrementAndGet();
            return null;
        });
        consumerA.await().join();
        consumerB.await().join();

        java.util.concurrent.atomic.AtomicInteger eventsA = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger eventsB = new java.util.concurrent.atomic.AtomicInteger();
        realmA.on("internal/service", (thisArg, args) -> {
            eventsA.incrementAndGet();
            return null;
        });
        realmB.on("internal/service", (thisArg, args) -> {
            eventsB.incrementAndGet();
            return null;
        });

        root.set(keyA, "a-after");

        assertThat(consumerA.localValue("foo")).isEqualTo("a-after");
        assertThat(consumerB.localValue("foo")).isEqualTo("b-before");
        assertThat(runsA).hasValue(1);
        assertThat(runsB).hasValue(1);
        assertThat(eventsA).hasValue(1);
        assertThat(eventsB).hasValue(0);

        consumerA.disposeAsync().join();
        consumerB.disposeAsync().join();
    }

    @Test
    void concurrentSetAndDisposeShouldNotResurrectAService() {
        for (int attempt = 0; attempt < 32; attempt++) {
            Context root = Context.create();
            Disposable registration = root.provide("foo", "before");
            CountDownLatch start = new CountDownLatch(1);

            CompletableFuture<Void> set = CompletableFuture.runAsync(() -> {
                await(start);
                try {
                    root.set("foo", "after");
                } catch (IllegalStateException ignored) {
                    // Disposal won the race; setting a missing service is invalid.
                }
            });
            CompletableFuture<Void> dispose = CompletableFuture.runAsync(() -> {
                await(start);
                registration.dispose();
            });

            start.countDown();
            CompletableFuture.allOf(set, dispose).join();
            assertThat(root.<Object>get("foo")).isNull();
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
    void serviceInjectLeak() {
        Context root = Context.create();
        root.provide("foo", Map.of("bar", 1));
        Fiber fiber = root.inject(List.of("foo"), (ctx, config) -> null);
        fiber.await().join();

        assertThat(fiber.ctx().<Object>get("foo")).isNotNull();
        fiber.disposeAsync().join();
        assertThatThrownBy(() -> fiber.ctx().get("foo"))
                .hasMessageContaining("cannot get required service \"foo\" in inactive context");
    }
}
