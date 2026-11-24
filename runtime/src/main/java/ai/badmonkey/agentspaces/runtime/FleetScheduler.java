/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.runtime;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The scheduler this project's periodic work runs on: the host's own
 * {@link ScheduledExecutorService} when it gives one, otherwise one over
 * virtual threads that the owner closes. The {@link Duration} methods are the
 * shape every participant uses, so a host adapts one type.
 *
 * <p>Repeating work re-arms from its completion, never at a fixed rate (srad/agentspaces-event-loop.md EL-T-13,
 * I-06, §10.35): a stall never runs missed rounds back to back. Given the node's time source
 * ({@link #withTime}), every task runs as a one-shot on it, so its cadence and the leases it renews are judged on
 * one clock and a virtual source moves it.
 */
public final class FleetScheduler implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(FleetScheduler.class.getName());

    private final ScheduledExecutorService executor;
    private final boolean owned;
    /** The node's time source, or null: tasks then run on the executor. */
    private final ai.badmonkey.agentspaces.common.time.TimeSource time;

    private FleetScheduler(ScheduledExecutorService executor, boolean owned,
                           ai.badmonkey.agentspaces.common.time.TimeSource time) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.owned = owned;
        this.time = time;
    }

    private FleetScheduler(ScheduledExecutorService executor, boolean owned) {
        this(executor, owned, null);
    }

    /**
     * This scheduler with its tasks on a time source: the node's (EL-T-12, EL-T-13). The executor stays, for
     * {@link #executor()} and for closing.
     *
     * @param time the source
     * @return the scheduler
     */
    public FleetScheduler withTime(ai.badmonkey.agentspaces.common.time.TimeSource time) {
        return new FleetScheduler(executor, owned, Objects.requireNonNull(time, "time"));
    }

    /**
     * The time source the tasks run on, or null when they run on the executor.
     *
     * @return the source
     */
    public ai.badmonkey.agentspaces.common.time.TimeSource time() {
        return time;
    }

    /** Over a scheduler the host owns and closes. */
    public static FleetScheduler over(ScheduledExecutorService executor) {
        return new FleetScheduler(executor, false);
    }

    /** A scheduler of this object's own, on virtual threads, closed with it. */
    public static FleetScheduler virtual(String threadNamePrefix) {
        ScheduledExecutorService executor = Executors.newScheduledThreadPool(8,
                Thread.ofVirtual().name(threadNamePrefix, 0).factory());
        return new FleetScheduler(executor, true);
    }

    public ScheduledExecutorService executor() {
        return executor;
    }

    public ScheduledFuture<?> schedule(Duration delay, Runnable task) {
        if (time == null) {
            return executor.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
        }
        Repeating once = new Repeating(task, null, "a one-shot");
        once.arm(delay);
        return once;
    }

    /**
     * Repeats a task every {@code period}, re-armed one period after each run ends (EL-T-13): the name is kept for its
     * callers, but no rate is fixed, so a stall never runs missed rounds back to back. A task that throws stops, as a
     * fixed-rate task did.
     *
     * @param initialDelay the first run's delay
     * @param period       the delay after each run
     * @param task         the task
     * @return the handle that cancels it
     */
    public ScheduledFuture<?> scheduleAtFixedRate(Duration initialDelay, Duration period, Runnable task) {
        return scheduleWithFixedDelay(initialDelay, period, task);
    }

    /**
     * Repeats a task, re-armed {@code delay} after each run ends, on the node's time source when given one, else on the
     * executor. A task that throws stops.
     *
     * @param initialDelay the first run's delay
     * @param delay        the delay after each run
     * @param task         the task
     * @return the handle that cancels it
     */
    public ScheduledFuture<?> scheduleWithFixedDelay(Duration initialDelay, Duration delay, Runnable task) {
        Objects.requireNonNull(delay, "delay");
        Repeating repeating = new Repeating(task, delay.isNegative() || delay.isZero() ? Duration.ofMillis(1) : delay,
                "a repeating task");
        repeating.arm(initialDelay);
        return repeating;
    }

    /** One-shots re-armed after each run, on the time source or the executor; cancelled at once. */
    private final class Repeating implements ScheduledFuture<Object> {
        private final Runnable task;
        private final Duration delay;
        private final String what;
        private volatile boolean cancelled;
        private volatile boolean done;
        /** Guarded by this. */
        private ai.badmonkey.agentspaces.common.time.TimeSource.Scheduled onTime;
        /** Guarded by this. */
        private ScheduledFuture<?> onExecutor;
        private volatile long dueNanos;

        Repeating(Runnable task, Duration delay, String what) {
            this.task = Objects.requireNonNull(task, "task");
            this.delay = delay;
            this.what = what;
        }

        synchronized void arm(Duration after) {
            if (cancelled) {
                return;
            }
            long nanos = Math.max(0, after.toNanos());
            dueNanos = System.nanoTime() + nanos;
            if (time != null) {
                onTime = time.schedule(Duration.ofNanos(nanos), this::fire);
            } else {
                onExecutor = executor.schedule(this::fire, nanos, TimeUnit.NANOSECONDS);
            }
        }

        private void fire() {
            if (cancelled) {
                return;
            }
            try {
                task.run();
            } catch (RuntimeException | Error e) {
                done = true;
                LOG.log(System.Logger.Level.WARNING, what + " on the fleet scheduler threw and stops", e);
                return;
            }
            if (delay == null) {
                done = true;
            } else {
                arm(delay);
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = true;
            done = true;
            synchronized (this) {
                if (onTime != null) {
                    onTime.cancel();
                }
                if (onExecutor != null) {
                    onExecutor.cancel(mayInterruptIfRunning);
                }
            }
            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return done;
        }

        @Override
        public Object get() {
            if (cancelled) {
                throw new java.util.concurrent.CancellationException();
            }
            throw new UnsupportedOperationException("a scheduled task's handle has no result");
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return get();
        }

        @Override
        public long getDelay(TimeUnit unit) {
            ai.badmonkey.agentspaces.common.time.TimeSource.Scheduled next;
            synchronized (this) {
                next = onTime;
            }
            long left = time != null && next != null ? next.dueNanos() - time.monoNanos() : dueNanos - System.nanoTime();
            return unit.convert(left, TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(java.util.concurrent.Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }
    }

    /** Whether this object owns, and will close, the executor. */
    public boolean owned() {
        return owned;
    }

    @Override
    public void close() {
        if (owned) {
            executor.shutdownNow();
        }
    }
}
