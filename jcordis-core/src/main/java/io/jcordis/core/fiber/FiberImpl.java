package io.jcordis.core.fiber;

import io.jcordis.core.context.Context;
import io.jcordis.core.event.EventHandler;
import io.jcordis.core.reflect.Impl;
import io.jcordis.core.registry.PluginRuntime;
import io.jcordis.core.registry.RegistryService;
import io.jcordis.core.util.Disposable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Default {@link Fiber} implementation.
 *
 * <p>Two kinds exist:
 * <ul>
 *   <li>the <em>root fiber</em> (uid 0) owning the context tree's services and
 *       teardown chain;</li>
 *   <li><em>plugin fibers</em> created by {@code ctx.plugin()}, whose lifecycle
 *       is registered as an effect on the parent fiber — disposing the parent
 *       cascades to every child plugin in reverse order.</li>
 * </ul>
 *
 * <p>Effect semantics mirror Cordis: each {@link #effect} call runs its runner
 * immediately and collects the returned disposables; the returned wrapper is
 * idempotent; fiber teardown disposes all collected disposables in
 * <em>reverse</em> registration order. Plugin bodies only execute when every
 * injected service is available (their impl's fiber is {@code ACTIVE}), and
 * re-execute or unload when that dependency set changes.
 */
public final class FiberImpl implements Fiber {

    private static final String INACTIVE = "__INACTIVE__";

    private final FiberImpl parent;
    private final String name;
    private final List<Disposable> disposables = new ArrayList<>();
    private final List<EffectMeta> effectMetas = new ArrayList<>();
    private final AtomicBoolean disposed = new AtomicBoolean(false);
    private final Map<String, List<EventHandler>> hooks = new ConcurrentHashMap<>();
    /** Dependency declarations; replaced wholesale by {@link #replaceRuntime}. */
    private volatile Map<String, Object> inject = new HashMap<>();
    /**
     * Dependency resolution cache. Concurrent: providers may notify (and thus
     * re-check) consumers from arbitrary threads, so concurrent checkImpl()
     * writes and refresh() reads must be safe.
     */
    private final Map<String, Impl> store = new ConcurrentHashMap<>();
    /** Serializes provider lookup, availability checks, and cache publication. */
    private final Object dependencyMonitor = new Object();
    /** Services this fiber provides (registered/unregistered with the impl). */
    private final List<Impl> provisions = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The runtime this fiber executes; swapped in place by {@link #replaceRuntime}. */
    private volatile PluginRuntime runtime;

    /**
     * Monitor lock guarding the effect collections (concurrency pattern).
     *
     * <p>Async plugin bodies complete on arbitrary threads; every mutation of
     * {@link #disposables}/{@link #effectMetas} happens under this lock so the
     * loader thread and the completing thread cannot corrupt each other. User
     * callbacks are never invoked while holding it (see {@link #drainEffects}).
     */
    private final Object lifecycle = new Object();

    /**
     * Per-Fiber mailbox. Only its drainer executes body transitions; callers
     * may enqueue while a transition is running without overlapping unload
     * and reload sequences. The mailbox monitor is never held while plugin
     * code, events, or disposables are invoked.
     */
    private final Object transitionMonitor = new Object();

    private final ArrayDeque<TransitionTask> transitionQueue = new ArrayDeque<>();
    private boolean drainingTransitions;
    private Thread transitionDrainer;
    private boolean refreshQueued;

    private record TransitionTask(Runnable action, CompletableFuture<Void> completion) {}

    private volatile Context ctx;
    private volatile int uid;
    private volatile FiberState state;
    private volatile Object config;
    private volatile Object entry;
    private volatile String epoch;
    /**
     * Monotonic restart counter embedded in {@link #epoch}. A restart bumps it
     * instead of routing through {@code INACTIVE}, so a load superseded while
     * its (asynchronous) body is still running can be told apart from the
     * newer load and must not fail or activate it (mirrors Cordis #189).
     */
    private volatile int revision;

    private volatile CompletableFuture<Void> inertia;
    /** Body failure captured by {@link #reload}; cleared only by {@link #update}. */
    private volatile Throwable error;

    @Override
    public Object entry() {
        return entry;
    }

    @Override
    public void setEntry(Object entry) {
        this.entry = entry;
    }

    /** Creates the root fiber: uid 0, immediately active. */
    public static FiberImpl root(Context ctx) {
        return new FiberImpl(ctx, null, null, Map.of());
    }

    /** Creates a plugin fiber and registers its lifecycle on the parent fiber. */
    public FiberImpl(Context parent, Object config, Map<String, Object> inject, PluginRuntime runtime) {
        this.parent = (FiberImpl) parent.fiber();
        this.ctx = parent.child(this);
        // non-null inject configs become the fiber's intercept layer, so the
        // injected services' resolveConfig sees them (mirrors Cordis writing
        // them into the fiber context's intercept table)
        for (Map.Entry<String, Object> entry : inject.entrySet()) {
            if (entry.getValue() != null) {
                this.ctx = this.ctx.intercept(entry.getKey(), entry.getValue());
            }
        }
        this.name = null;
        this.runtime = runtime;
        this.config = config;
        this.inject.putAll(inject);
        this.uid = parent.registry().counter();
        this.state = FiberState.PENDING;
        this.epoch = INACTIVE;

        // resolve initial dependencies before the lifecycle effect runs
        for (String name : inject.keySet()) {
            checkImpl(name);
        }

        // register the plugin lifecycle as an effect on the parent fiber
        parent.fiber()
                .effect(
                        runner -> {
                            runtime.fibers().add(this);
                            refresh();
                            return EffectResult.of(() -> unload());
                        },
                        "ctx.plugin()");
    }

    private FiberImpl(Context ctx, String name, Object config, Map<String, Object> inject) {
        this.parent = null;
        this.ctx = ctx;
        this.name = name;
        this.runtime = null;
        this.config = config;
        this.inject.putAll(inject);
        this.uid = 0;
        this.state = FiberState.ACTIVE;
        this.epoch = "0";
    }

    @Override
    public int uid() {
        return uid;
    }

    @Override
    public String name() {
        FiberImpl fiber = this;
        while (fiber != null) {
            if (fiber.runtime != null && fiber.runtime.name() != null) {
                return fiber.runtime.name();
            }
            if (fiber.name != null) {
                return fiber.name;
            }
            fiber = fiber.parent;
        }
        return "root";
    }

    @Override
    public FiberState state() {
        return state;
    }

    @Override
    public Context ctx() {
        return ctx;
    }

    @Override
    public Object config() {
        return config;
    }

    @Override
    public PluginRuntime runtime() {
        return runtime;
    }

    @Override
    public Fiber parent() {
        return parent;
    }

    @Override
    public Object localValue(String name) {
        Impl impl = store.get(name);
        return impl != null ? impl.value() : null;
    }

    @Override
    public Map<String, Object> inject() {
        return inject;
    }

    public void updateConfig(Object config) {
        this.config = config;
    }

    @Override
    public Map<String, List<EventHandler>> hooks() {
        return hooks;
    }

    @Override
    public void rebindContext(Context ctx) {
        this.ctx = ctx.child(this);
    }

    /** Registers a service provided by this fiber (called by ReflectService.provide). */
    public void addProvision(Impl impl) {
        provisions.add(impl);
    }

    /** Unregisters a provision (called when the provide is disposed). */
    public void removeProvision(Impl impl) {
        provisions.remove(impl);
    }

    /**
     * Swaps the executed plugin in place, keeping the fiber (and its position
     * in the context tree) alive: the runtime membership moves to {@code
     * runtime}, the inject declarations are replaced wholesale, the fiber
     * context is rebuilt (the new inject may carry configs as intercepts,
     * exactly like construction) and the dependency epoch is bumped so the
     * new body loads on the next refresh (mirrors Cordis's {@code _replace}).
     */
    public void replaceRuntime(PluginRuntime runtime, Map<String, Object> inject) {
        enqueueTransition(() -> {
            if (disposed.get()) return;
            if (runtime != this.runtime) {
                this.runtime.fibers().remove(this);
                runtime.fibers().add(this);
                this.runtime = runtime;
            }
            this.inject = new HashMap<>(inject);
            // rebuild the fiber context from the definition parent, applying
            // the new inject configs as intercepts
            Context rebuilt = parent.ctx().child(this);
            for (Map.Entry<String, Object> entry : inject.entrySet()) {
                if (entry.getValue() != null) {
                    rebuilt = rebuilt.intercept(entry.getKey(), entry.getValue());
                }
            }
            this.ctx = rebuilt;
            ctx.events().emit((Object) null, "internal/replace", this);
            store.clear();
            for (String name : inject.keySet()) {
                checkImpl(name);
            }
            error = null;
            revision++;
            refreshInternal();
        });
    }

    @Override
    public CompletableFuture<Void> inertia() {
        return inertia;
    }

    @Override
    public void update(Object config, boolean noSave) {
        assertActive();
        enqueueTransition(() -> {
            assertActive();
            // the update hooks assume a loaded body, so an unloaded fiber
            // skips the chain and restarts directly.
            boolean loaded = !INACTIVE.equals(epoch);
            Object resolved = loaded ? resolveConfig(config) : null;
            if (!noSave) {
                ctx.events().emit(this, "internal/commit", config);
            }
            updateConfig(config);
            error = null;
            if (loaded) {
                ctx.events().waterfall(this, "internal/update", new Object[] {resolved}, args -> restart());
            } else {
                restart();
            }
        });
    }

    /**
     * Resolves a config through the {@code internal/config} waterfall. Runs on
     * every reload and on every update, so listeners see what the plugin would
     * see while the fiber keeps the source config (mirrors Cordis #134).
     */
    private Object resolveConfig(Object config) {
        return ctx.events().waterfall(this, "internal/config", new Object[0], args -> config);
    }

    @Override
    public CompletableFuture<Fiber> restart() {
        assertActive();
        if (runtime == null) {
            return CompletableFuture.completedFuture(this);
        }
        CompletableFuture<Void> transition = enqueueTransition(() -> {
            assertActive();
            // Revision changes are serialized with dependency refreshes.
            revision++;
            refreshInternal();
        });
        return transition.thenCompose(ignored -> await());
    }

    /**
     * Per-thread stack of in-flight effect registration collectors. Nested
     * effects registered by a throwing runner are tracked by object (not by
     * list index), so concurrent effect() calls from other threads can never
     * be mis-disposed by a failed runner's rollback.
     */
    private static final ThreadLocal<List<Disposable>> IN_FLIGHT = new ThreadLocal<>();

    /**
     * Snapshots the registered effects under the lock, then disposes them in
     * reverse order <em>outside</em> the lock — user callbacks are never
     * invoked while the monitor is held. One throwing dispose must not abort
     * the rest: every failure is logged and the chain continues, so no fiber
     * is left half-disposed with live hooks (mirrors Cordis's per-item catch
     * in {@code _unload}).
     */
    private void drainEffects() {
        List<Disposable> snapshot;
        synchronized (lifecycle) {
            snapshot = new ArrayList<>(disposables);
            disposables.clear();
            effectMetas.clear();
        }
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            try {
                snapshot.get(i).dispose();
            } catch (RuntimeException e) {
                ctx.logger().error(e);
            }
        }
    }

    @Override
    public Disposable effect(EffectRunner runner, String label) {
        assertActive();
        List<Disposable> collected = new ArrayList<>();
        // nested effects registered by this runner are tracked by object (see
        // IN_FLIGHT); a throwing runner disposes exactly those, never the
        // effects another thread registered concurrently (dispose.spec
        // 'yield with error')
        boolean topLevel = IN_FLIGHT.get() == null;
        List<Disposable> inFlight = null;
        if (topLevel) {
            inFlight = new ArrayList<>();
            IN_FLIGHT.set(inFlight);
        }
        EffectResult result;
        try {
            result = runner.run(ctx);
        } catch (Throwable error) {
            disposeInFlight(inFlight);
            throw error;
        } finally {
            if (topLevel) {
                IN_FLIGHT.remove();
            }
        }
        EffectMeta meta = new EffectMeta(label, new ArrayList<>());
        if (result instanceof EffectResult.Noop) {
            // no disposables
        } else if (result instanceof EffectResult.Single single) {
            collectEffect(collected, meta, single.disposable());
        } else if (result instanceof EffectResult.Multiple multiple) {
            for (Disposable disposable : multiple.disposables()) {
                collectEffect(collected, meta, disposable);
            }
        }
        AtomicBoolean once = new AtomicBoolean(false);
        EffectDisposable wrapper = new EffectDisposable(meta, () -> {
            if (!once.compareAndSet(false, true)) return;
            for (int i = collected.size() - 1; i >= 0; i--) {
                collected.get(i).dispose();
            }
        });
        boolean registered;
        synchronized (lifecycle) {
            registered = !disposed.get();
            if (registered) {
                disposables.add(wrapper);
                effectMetas.add(meta);
                // nested effects register under the enclosing runner's collector
                List<Disposable> owner = IN_FLIGHT.get();
                if (owner != null) {
                    owner.add(wrapper);
                }
            }
        }
        if (!registered) {
            try {
                wrapper.dispose();
            } catch (RuntimeException error) {
                ctx.logger().error(error);
            }
            throw new CordisError(CordisError.Code.INACTIVE_EFFECT);
        }
        return wrapper;
    }

    /**
     * Disposes (reverse order) the nested effects a failed runner registered.
     * Each tracked disposable is removed from the fiber's lists first, so
     * concurrent registrations from other threads stay untouched.
     */
    private void disposeInFlight(List<Disposable> inFlight) {
        if (inFlight == null || inFlight.isEmpty()) return;
        for (int i = inFlight.size() - 1; i >= 0; i--) {
            Disposable disposable = inFlight.get(i);
            synchronized (lifecycle) {
                disposables.remove(disposable);
                if (disposable instanceof EffectDisposable child) {
                    effectMetas.remove(child.meta());
                }
            }
            disposable.dispose();
        }
    }

    private void collectEffect(List<Disposable> collected, EffectMeta meta, Disposable disposable) {
        collected.add(disposable);
        if (disposable instanceof EffectDisposable child) {
            meta.children().add(child.meta());
            // the nested effect is now owned by the outer disposer: remove it
            // from the fiber's own list so teardown does not double-manage it
            // (mirrors Cordis's `_disposables.delete(dispose)` in collect)
            synchronized (lifecycle) {
                disposables.remove(child);
                effectMetas.remove(child.meta());
            }
        }
    }

    /** A disposable carrying its effect metadata (so nested effects become children). */
    private static final class EffectDisposable implements Disposable {
        private final EffectMeta meta;
        private final Disposable delegate;

        EffectDisposable(EffectMeta meta, Disposable delegate) {
            this.meta = meta;
            this.delegate = delegate;
        }

        EffectMeta meta() {
            return meta;
        }

        @Override
        public void dispose() {
            delegate.dispose();
        }
    }

    @Override
    public List<EffectMeta> getEffects() {
        synchronized (lifecycle) {
            return List.copyOf(effectMetas);
        }
    }

    @Override
    public void assertActive() {
        if (disposed.get()) {
            throw new CordisError(CordisError.Code.INACTIVE_EFFECT);
        }
    }

    @Override
    public void checkImpl(String name) {
        while (true) {
            Impl impl = ctx.reflect().getImpl(name, true, ctx);
            boolean available = impl != null;
            if (available && impl.check() != null) {
                try {
                    available = impl.check().test(impl.value());
                } catch (Throwable error) {
                    impl.fiber().ctx().logger().error(error);
                    available = false;
                }
            }

            boolean dependencyAvailable = available;
            synchronized (dependencyMonitor) {
                // The registry entry must stay stable through cache publication.
                // A separate get-then-put check still has a TOCTOU window because
                // ReflectService updates its ConcurrentHashMap independently.
                boolean published = ctx.reflect().publishIfCurrent(name, ctx, impl, () -> {
                    if (dependencyAvailable) {
                        store.put(name, impl);
                    } else {
                        store.remove(name);
                    }
                });
                if (published) {
                    return;
                }
            }
        }
    }

    @Override
    public void refresh() {
        if (runtime == null) return;
        enqueueRefresh();
    }

    /** Coalesces refresh requests that have not started draining yet. */
    private CompletableFuture<Void> enqueueRefresh() {
        synchronized (transitionMonitor) {
            if (refreshQueued) {
                return CompletableFuture.completedFuture(null);
            }
            refreshQueued = true;
        }
        return enqueueTransition(() -> {
            synchronized (transitionMonitor) {
                refreshQueued = false;
            }
            refreshInternal();
        });
    }

    /** Runs only on this Fiber's transition drainer. */
    private void refreshInternal() {
        if (disposed.get() || runtime == null) return;
        setEpoch(resolveEpoch());
    }

    /** Computes the desired epoch from the latest dependency snapshot. */
    private String resolveEpoch() {
        StringBuilder targetEpoch = new StringBuilder().append(revision);
        for (String name : inject.keySet()) {
            Impl impl = store.get(name);
            if (impl == null) {
                return INACTIVE;
            }
            targetEpoch.append(':').append(impl.fiber().uid());
        }
        return targetEpoch.toString();
    }

    private CompletableFuture<Void> enqueueTransition(Runnable action) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        boolean drain;
        boolean reentrant;
        synchronized (transitionMonitor) {
            reentrant = drainingTransitions && transitionDrainer == Thread.currentThread();
            if (!reentrant) {
                transitionQueue.addLast(new TransitionTask(action, completion));
                drain = !drainingTransitions;
                if (drain) {
                    drainingTransitions = true;
                    transitionDrainer = Thread.currentThread();
                }
            } else {
                drain = false;
            }
        }
        if (reentrant) {
            // A callback running on the drainer may synchronously call
            // restart()/refresh() and wait for its future. Execute that
            // nested command inline; queuing it behind the current callback
            // would make join() self-deadlock the only drainer thread.
            try {
                action.run();
                completion.complete(null);
            } catch (Throwable failure) {
                completion.completeExceptionally(failure);
            }
        } else if (drain) {
            drainTransitions();
        }
        return completion;
    }

    private void drainTransitions() {
        while (true) {
            TransitionTask task;
            synchronized (transitionMonitor) {
                task = transitionQueue.pollFirst();
                if (task == null) {
                    drainingTransitions = false;
                    transitionDrainer = null;
                    return;
                }
            }
            try {
                task.action().run();
                task.completion().complete(null);
            } catch (Throwable failure) {
                task.completion().completeExceptionally(failure);
            }
        }
    }

    private void setEpoch(String newEpoch) {
        // a failed fiber only recovers through update(), which clears the error
        if (error != null) return;
        if (Objects.equals(newEpoch, epoch)) return;
        String oldEpoch = epoch;
        epoch = newEpoch;
        transition(oldEpoch, newEpoch);
    }

    /**
     * State transition on dependency-epoch change (state pattern): moving
     * INACTIVE → ready reloads the plugin body; ready → INACTIVE unloads it;
     * ready → ready (a restart bumped the revision, or an injected service was
     * replaced with a new fiber uid) tears the old body down before re-running
     * it — mirroring Cordis, where any epoch change disposes and re-executes.
     */
    private void transition(String oldEpoch, String newEpoch) {
        boolean wasInactive = oldEpoch.equals(INACTIVE);
        boolean isInactive = newEpoch.equals(INACTIVE);
        if (isInactive) {
            if (!wasInactive) {
                unloadBody();
            }
        } else if (wasInactive) {
            reload();
        } else {
            unloadBody();
            if (disposed.get()) return;

            // Dependency checks can be updated by ReflectService while this
            // transition is unloading the previous body. Reconcile against
            // that latest snapshot before starting a replacement body; never
            // execute a body for an epoch that has already become obsolete.
            String latestEpoch = resolveEpoch();
            if (!Objects.equals(epoch, latestEpoch)) {
                setEpoch(latestEpoch);
            } else {
                reload();
            }
        }
    }

    /**
     * Sets the lifecycle state, emitting {@code internal/status} with the old
     * value (mirrors Cordis's {@code _updateState}). Constructor-time and
     * root-fiber assignments set the field directly.
     */
    private record StateChange(FiberState oldState, FiberState newState) {}

    /** Must be called while holding {@link #lifecycle}. */
    private StateChange transitionStateLocked(FiberState next) {
        // Once disposal has started, no body transition may publish a live
        // state again. UNLOADING and DISPOSED are the only allowed successors.
        if (disposed.get() && next != FiberState.UNLOADING && next != FiberState.DISPOSED) {
            return null;
        }
        FiberState old = state;
        if (old == next) return null;
        state = next;
        return new StateChange(old, next);
    }

    private void publishStateChange(StateChange change) {
        if (change != null) {
            ctx.events().emit((Object) null, "internal/status", this, change.oldState());
        }
    }

    private void transitionState(FiberState next) {
        StateChange change;
        synchronized (lifecycle) {
            change = transitionStateLocked(next);
        }
        publishStateChange(change);
    }

    private void reload() {
        if (disposed.get()) return;
        String loadEpoch = epoch;
        transitionState(FiberState.LOADING);
        try {
            if (disposed.get()) return;
            Object result = runtime.callback().apply(ctx, resolveConfig(config));
            if (result instanceof CompletableFuture<?> pending) {
                @SuppressWarnings("unchecked")
                CompletableFuture<Object> future = (CompletableFuture<Object>) pending;
                CompletableFuture<Void> completion = new CompletableFuture<>();
                inertia = completion;
                future.whenComplete((value, failure) -> {
                    CompletableFuture<Void> commit =
                            enqueueTransition(() -> completeAsyncLoad(loadEpoch, value, failure));
                    commit.whenComplete((ignored, commitFailure) -> {
                        if (commitFailure == null) {
                            completion.complete(null);
                        } else {
                            completion.completeExceptionally(commitFailure);
                        }
                        synchronized (lifecycle) {
                            if (inertia == completion) {
                                inertia = null;
                            }
                        }
                    });
                });
            } else {
                completeSyncLoad(loadEpoch, result);
            }
        } catch (Throwable failure) {
            handleBodyFailure(failure, loadEpoch);
        }
    }

    /** Commits an asynchronous body result on the Fiber transition drainer. */
    private void completeAsyncLoad(String loadEpoch, Object value, Throwable failure) {
        if (failure != null) {
            Throwable cause = unwrapCause(failure);
            if (!disposed.get() && Objects.equals(epoch, loadEpoch)) {
                handleBodyFailure(cause, loadEpoch);
            } else if (!Objects.equals(epoch, loadEpoch)) {
                ctx.logger().error(cause);
            }
            return;
        }
        completeSyncLoad(loadEpoch, value);
    }

    /** Commits a body result; a successful commit transfers disposal ownership. */
    private void completeSyncLoad(String loadEpoch, Object result) {
        boolean committed;
        StateChange change;
        synchronized (lifecycle) {
            committed = !disposed.get() && Objects.equals(epoch, loadEpoch);
            if (committed && result instanceof Disposable disposable) {
                disposables.add(disposable);
            }
            change = committed ? transitionStateLocked(FiberState.ACTIVE) : null;
        }
        publishStateChange(change);
        if (committed) {
            if (!disposed.get()) {
                notifyServices();
            }
        } else if (result instanceof Disposable disposable) {
            disposable.dispose();
        }
    }

    /**
     * Records a plugin body failure: logs it, reverts the dependency epoch to
     * inactive (so no further transitions occur) and unloads the partial body.
     * Mirrors Cordis's {@code _reload} catch path.
     */
    private void handleBodyFailure(Throwable failure, String expectedEpoch) {
        synchronized (lifecycle) {
            if (disposed.get() || !Objects.equals(epoch, expectedEpoch)) {
                return;
            }
            error = failure;
            epoch = INACTIVE;
        }
        ctx.logger().error(failure);
        unloadBody();
        transitionState(FiberState.FAILED);
    }

    private static Throwable unwrapCause(Throwable failure) {
        return failure instanceof java.util.concurrent.CompletionException e && e.getCause() != null
                ? e.getCause()
                : failure;
    }

    private void unloadBody() {
        drainEffects();
        // the dependency cache (`store`) is deliberately NOT cleared: it is the
        // resolution snapshot used by refresh() — a restart must be able to
        // re-resolve dependencies that are still available (mirrors Cordis
        // keeping `_store` across `_unload`). checkImpl() on notify updates it.
        transitionState(FiberState.PENDING);
    }

    private void notifyServices() {
        // the fiber's own provision list, not a scan of the global store:
        // fibers go ACTIVE often, the store can be large (mirrors Cordis #277)
        for (Impl impl : provisions) {
            ctx.reflect().notify(List.of(impl.name()), ctx);
        }
    }

    private void unload() {
        synchronized (lifecycle) {
            if (!disposed.compareAndSet(false, true)) return;
            uid = -1;
        }
        ctx.events().emit((Object) null, "internal/plugin", this);
        RegistryService registry = ctx.registry();
        if (runtime != null && registry.has(runtime.callback())) {
            runtime.fibers().remove(this);
            if (runtime.fibers().isEmpty()) {
                registry.delete(runtime.callback());
            }
        }
        drainEffects();
        store.clear();
        transitionState(FiberState.DISPOSED);
    }

    @Override
    public CompletableFuture<Fiber> await() {
        Throwable failure = error;
        if (failure != null) {
            return CompletableFuture.failedFuture(failure);
        }
        CompletableFuture<Void> task = inertia;
        if (task == null) {
            return CompletableFuture.completedFuture(this);
        }
        return task.thenApply(ignored -> this);
    }

    @Override
    public int effectCount() {
        synchronized (lifecycle) {
            return disposables.size();
        }
    }

    /** Clears all registered effects (used after framework setup). */
    public void clearEffects() {
        synchronized (lifecycle) {
            disposables.clear();
            effectMetas.clear();
        }
    }

    @Override
    public CompletableFuture<Void> disposeAsync() {
        // disposal runs synchronously on the calling thread (mirrors Cordis):
        // routing it through ForkJoinPool.commonPool made nested deletes block
        // on pool workers that may all be busy, deadlocking cascaded teardown
        if (runtime == null) {
            RuntimeException failure = null;
            StateChange unloadingChange;
            List<Disposable> snapshot = List.of();
            boolean shouldDispose;
            synchronized (lifecycle) {
                shouldDispose = disposed.compareAndSet(false, true);
                if (shouldDispose) {
                    unloadingChange = transitionStateLocked(FiberState.UNLOADING);
                    snapshot = new ArrayList<>(disposables);
                    disposables.clear();
                    effectMetas.clear();
                } else {
                    unloadingChange = null;
                }
            }
            if (!shouldDispose) {
                return CompletableFuture.completedFuture(null);
            }
            publishStateChange(unloadingChange);
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                try {
                    snapshot.get(i).dispose();
                } catch (RuntimeException e) {
                    if (failure == null) failure = e;
                }
            }
            transitionState(FiberState.DISPOSED);
            return failure != null ? CompletableFuture.failedFuture(failure) : CompletableFuture.completedFuture(null);
        }
        // the plugin lifecycle was registered as an effect on the parent
        // fiber; dispose it by running the collected disposables
        unload();
        return CompletableFuture.completedFuture(null);
    }
}
