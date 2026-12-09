package io.jcordis.core.reflect;

import io.jcordis.core.context.Context;
import io.jcordis.core.fiber.Fiber;
import io.jcordis.core.fiber.FiberState;
import io.jcordis.core.registry.PluginRuntime;
import io.jcordis.core.service.ServiceKey;
import io.jcordis.core.util.Disposable;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Service registry of a context tree, mirroring Cordis's {@code ReflectService}.
 *
 * <p>Provides the coeffect context: services are stored by isolation key and
 * {@link #getImpl(String, boolean, Context)} gates visibility on the providing
 * fiber's state (strict mode requires an {@code ACTIVE} fiber). Changes are
 * propagated through {@link #notify}, which re-checks dependencies of every
 * registered plugin fiber and refreshes them when an injection becomes
 * available or disappears.
 */
public final class ReflectService {

    private final Context ctx;
    private final Map<ServiceKey, Impl> store = new ConcurrentHashMap<>();
    private final Map<String, String> props = new ConcurrentHashMap<>();

    public ReflectService(Context ctx) {
        this.ctx = ctx;
    }

    public Object get(String name, Context source) {
        Impl impl = getImpl(name, false, source);
        return impl == null ? null : impl.value();
    }

    @SuppressWarnings("unchecked")
    public <T> T get(ServiceKey<T> key) {
        Impl impl = store.get(key);
        return impl == null ? null : (T) impl.value();
    }

    public <T> void set(ServiceKey<T> key, T value) {
        store.compute(key, (ignored, impl) -> {
            if (impl == null) {
                throw new IllegalStateException("cannot set property \"" + key.name() + "\" without provide");
            }
            return impl.withValue(value);
        });
        notify(List.of(key.name()), key);
    }

    public void set(String name, Object value, Context source) {
        ServiceKey<?> key = implKey(name, source);
        store.compute(key, (ignored, impl) -> {
            if (impl == null) {
                throw new IllegalStateException("cannot set property \"" + name + "\" without provide");
            }
            if (impl.fiber() != source.fiber()) {
                throw new IllegalStateException("cannot set property \"" + name + "\" in multiple fibers");
            }
            return impl.withValue(value);
        });
        // Re-publish the new Impl snapshot to injected consumers. The provider
        // identity is unchanged, so refresh() will update their local value
        // without unnecessarily unloading and re-running their plugin body.
        notify(List.of(name), source);
    }

    /**
     * Runs a short dependency-cache publication while the registry entry is
     * locked against concurrent replacement. The action must not call back
     * into this registry or execute user code.
     */
    public boolean publishIfCurrent(String name, Context source, Impl expected, Runnable publication) {
        ServiceKey<?> key = implKey(name, source);
        boolean[] matched = {false};
        store.compute(key, (ignored, current) -> {
            Impl visible = current;
            if (visible != null && visible.fiber().state() != FiberState.ACTIVE) {
                visible = null;
            }
            if (visible == expected) {
                publication.run();
                matched[0] = true;
            }
            return current;
        });
        return matched[0];
    }

    /** Returns the impl under {@code name}, or {@code null} when missing or inactive. */
    public Impl getImpl(String name, boolean strict, Context source) {
        ServiceKey<?> key = source.isolateKey(name);
        if (key == null) {
            key = ServiceKey.of(name);
        }
        Impl impl = store.get(key);
        if (impl == null) return null;
        if (strict && impl.fiber().state() != FiberState.ACTIVE) return null;
        return impl;
    }

    private ServiceKey<?> implKey(String name, Context source) {
        ServiceKey<?> key = source.isolateKey(name);
        return key != null ? key : ServiceKey.of(name);
    }

    /**
     * Atomically reserves a property name for either a service or an accessor.
     * ConcurrentHashMap.compute serializes declarations of the same name, so
     * provide() and mixin() cannot both pass a check-then-put race.
     */
    private void declareProperty(String name, String kind) {
        props.compute(name, (key, declared) -> {
            if (declared != null && !declared.equals(kind)) {
                throw new IllegalStateException("property \"" + name + "\" is already declared as " + declared);
            }
            return kind;
        });
    }

    /** Registers a service, returning a disposable that unregisters it. */
    public Disposable provide(String name, Object value, Context source) {
        return provide(name, value, source, null);
    }

    /**
     * Registers a service with an availability check, returning a disposable
     * that unregisters it. Mirrors Cordis's {@code provide(name, value, check)}:
     * dependency resolution ({@code FiberImpl.checkImpl}) consults the check and
     * treats a {@code false} result as "not available".
     */
    public Disposable provide(String name, Object value, Context source, Predicate<Object> check) {
        return source.fiber()
                .effect(
                        runner -> {
                            // A name declared as an accessor cannot double as
                            // a service. The per-key compute is atomic against
                            // concurrent mixin() declarations.
                            declareProperty(name, "service");
                            ServiceKey<?> key = implKey(name, source);
                            Impl impl = new Impl(name, value, source.fiber(), check);
                            // atomic compare-and-set: concurrent provides of the
                            // same name are serialized — exactly one wins
                            Impl existing = store.putIfAbsent(key, impl);
                            if (existing != null) {
                                throw new IllegalStateException("service \"" + name + "\" has been registered at <"
                                        + existing.fiber().name() + ">");
                            }
                            // the provider's own list spares every fiber-activation
                            // a scan of the global store (mirrors Cordis #277)
                            if (source.fiber() instanceof io.jcordis.core.fiber.FiberImpl owner) {
                                owner.addProvision(impl);
                            }
                            if (source.fiber().state() == FiberState.ACTIVE) {
                                notify(List.of(name), source);
                            }
                            return io.jcordis.core.fiber.EffectResult.of(() -> {
                                store.computeIfPresent(
                                        key,
                                        (ignored, current) ->
                                                current.registration() == impl.registration() ? null : current);
                                if (source.fiber() instanceof io.jcordis.core.fiber.FiberImpl owner) {
                                    owner.removeProvision(impl);
                                }
                                notify(List.of(name), source);
                            });
                        },
                        "ctx.provide(" + name + ")");
    }

    /** Re-checks every registered fiber that injects one of {@code names}. */
    public void notify(List<String> names, Context source) {
        for (PluginRuntime runtime : ctx.registry().values()) {
            for (Fiber fiber : runtime.fibers()) {
                boolean hasUpdate = false;
                for (String name : names) {
                    if (!fiber.inject().containsKey(name)) continue;
                    if (!Objects.equals(fiber.ctx().isolateKey(name), source.isolateKey(name))) continue;
                    hasUpdate = true;
                    fiber.checkImpl(name);
                }
                if (!hasUpdate) continue;
                fiber.refresh();
            }
        }
        for (String name : names) {
            Impl impl = getImpl(name, false, source);
            // only listeners in the same isolation realm see the event: emit
            // through a per-name filter thisArg instead of the bare context
            // (mirrors Cordis's `[symbols.filter]` wrapper — a plain context
            // bypasses thisArg filtering and leaks across realms)
            final String serviceName = name;
            io.jcordis.core.event.EventFilter filter = target ->
                    Objects.equals(((Context) target).isolateKey(serviceName), source.isolateKey(serviceName));
            source.events().emit(filter, "internal/service", serviceName, impl == null ? null : impl.value());
        }
    }

    /**
     * Re-checks consumers addressed by an explicit service key. This is
     * necessary for isolated contexts, whose service key cannot be recovered
     * from the root context used by the key-based setter.
     */
    private void notify(List<String> names, ServiceKey<?> key) {
        for (PluginRuntime runtime : ctx.registry().values()) {
            for (Fiber fiber : runtime.fibers()) {
                boolean hasUpdate = false;
                for (String name : names) {
                    if (!fiber.inject().containsKey(name)) continue;
                    if (!Objects.equals(effectiveKey(fiber.ctx(), name), key)) continue;
                    hasUpdate = true;
                    fiber.checkImpl(name);
                }
                if (hasUpdate) fiber.refresh();
            }
        }
        for (String name : names) {
            Impl impl = store.get(key);
            io.jcordis.core.event.EventFilter filter =
                    target -> Objects.equals(effectiveKey((Context) target, name), key);
            ctx.events().emit(filter, "internal/service", name, impl == null ? null : impl.value());
        }
    }

    private ServiceKey<?> effectiveKey(Context context, String name) {
        ServiceKey<?> key = context.isolateKey(name);
        return key != null ? key : ServiceKey.of(name);
    }

    /** Declares mixin accessor keys for a service. */
    public void mixin(String source, List<String> keys) {
        for (String key : keys) {
            // A name already declared as a service cannot double as an
            // accessor. This is atomic against concurrent provide() calls.
            declareProperty(key, "accessor");
        }
    }
}
