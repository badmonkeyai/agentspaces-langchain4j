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

import ai.badmonkey.agentspaces.test.VirtualTime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * srad/agentspaces-event-loop.md §10.35 (I-06, EL-T-12, EL-T-13): the fleet scheduler's repeating work runs as one-shots
 * on the node's time source, re-armed one period after each run ends, so a virtual source moves it, a slow run delays
 * the next instead of queueing missed ones, and a cancel stops it.
 */
class FleetSchedulerTimeTest {

    @Test
    void repeatingWorkRunsOnTheNodesTimeAndReArmsFromItsCompletion() {
        VirtualTime time = VirtualTime.create();
        try (FleetScheduler scheduler = FleetScheduler.virtual("t-").withTime(time)) {
            AtomicInteger runs = new AtomicInteger();
            ScheduledFuture<?> handle = scheduler.scheduleAtFixedRate(Duration.ofSeconds(1), Duration.ofSeconds(10),
                    runs::incrementAndGet);
            time.advance(Duration.ofSeconds(31));
            assertThat(runs.get()).as("at 1, 11, 21 and 31 s of the node's time").isEqualTo(4);

            // a run that takes 25 s of the node's time: the next comes 10 s after it ends, with no missed rounds queued
            AtomicInteger slow = new AtomicInteger();
            ScheduledFuture<?> slowHandle = scheduler.scheduleAtFixedRate(Duration.ZERO, Duration.ofSeconds(10), () -> {
                if (slow.incrementAndGet() == 1) {
                    try {
                        time.sleep(Duration.ofSeconds(25));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            time.advance(Duration.ofSeconds(34));
            assertThat(slow.get()).as("the first run ends at 25 s, the next at 35 s: one run so far").isEqualTo(1);
            time.advance(Duration.ofSeconds(1));
            assertThat(slow.get()).isEqualTo(2);
            handle.cancel(false);
            slowHandle.cancel(false);
            int before = runs.get();
            time.advance(Duration.ofMinutes(5));
            assertThat(runs.get()).as("cancelled: no more runs").isEqualTo(before);
            assertThat(handle.isCancelled()).isTrue();
        }
    }
}
