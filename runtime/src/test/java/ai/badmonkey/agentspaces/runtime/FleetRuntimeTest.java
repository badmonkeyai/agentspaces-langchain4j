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

import ai.badmonkey.agentspaces.agent.TakeContext;
import ai.badmonkey.agentspaces.agent.annotation.AgentSpec;
import ai.badmonkey.agentspaces.agent.annotation.SpaceTake;
import ai.badmonkey.agentspaces.agent.remote.RemoteActions;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.id.AgentId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FleetRuntimeTest {

    public record Brief(String topic, int sentences) {
    }

    public record Summary(String topic, String text) {
    }

    @AgentSpec(name = "summarizer", description = "Summarizes a topic into a short briefing", goals = {"summarize"})
    public static class Summarizer {
        @SpaceTake(space = "tasks", pollTimeout = "PT0.2S")
        public Summary summarize(Brief brief) {
            return new Summary(brief.topic(), "summary of " + brief.topic() + " in " + brief.sentences() + " sentences");
        }
    }

    /**
     * srad/agentspaces-event-loop.md EL-C-06, EL-T-12, EL-T-13: a time source given to the builder is the node's too
     * (the Groovy Fleet DSL's {@code clock} reaches the node through this), and the card refresh is a one-shot on it,
     * re-armed after each run, so virtual time drives it with no real wait.
     */
    @Test
    @Timeout(60)
    void aVirtualClockIsTheNodesAndDrivesTheCardRefresh() {
        ai.badmonkey.agentspaces.test.VirtualTime virtual = ai.badmonkey.agentspaces.test.VirtualTime.create();
        java.util.concurrent.atomic.AtomicInteger refreshes = new java.util.concurrent.atomic.AtomicInteger();
        java.util.Map<String, Object> props = new java.util.HashMap<>(Fleets.fleet(Fleets.freePort(), 0));
        props.put("agentspaces.card-refresh-millis", "60000");
        try (FleetRuntime runtime = FleetRuntime.builder(PropertiesLoader.flat(props)).clock(virtual)
                .participant(new FleetParticipant() {
                    @Override
                    public void start() {
                    }

                    @Override
                    public void refresh() {
                        refreshes.incrementAndGet();
                    }

                    @Override
                    public void stop() {
                    }
                }).start()) {
            assertThat(runtime.node().time()).isSameAs(virtual);
            assertThat(runtime.loopHealth().state()).isNotEqualTo(ai.badmonkey.agentspaces.peering.node.NodeLoop.HealthState.DOWN);
            virtual.advance(Duration.ofSeconds(59));
            assertThat(refreshes.get()).isZero();
            virtual.advance(Duration.ofSeconds(1));
            assertThat(refreshes.get()).isEqualTo(1);
            virtual.advance(Duration.ofMinutes(2));
            assertThat(refreshes.get()).isEqualTo(3);
        }
        int afterClose = refreshes.get();
        virtual.advance(Duration.ofMinutes(5));
        assertThat(refreshes.get()).isEqualTo(afterClose); // the one-shot was cancelled, not left to run
    }

    @Test
    @Timeout(120)
    void twoRuntimesJoinOneGroupAndABoundWorkerServesTheOther() {
        int seedPort = Fleets.freePort();
        FleetRuntime worker = Fleets.start(seedPort, 0);
        FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort);
        try {
            assertThat(worker.isRunning()).isTrue();
            assertThat(worker.identity().peerId()).isNotEqualTo(client.identity().peerId());
            worker.bind(new Summarizer());

            FleetContext fleet = client.context();
            assertThat(fleet.groupName()).isEqualTo("it-fleet");
            assertThat(fleet.group().spaceNames()).contains("tasks", "findings", "data");
            assertThat(Fleets.await(Duration.ofSeconds(30), () -> !RemoteActions.over(fleet.group(), fleet.peerId())
                    .available().isEmpty())).as("the worker's card reaches the client").isTrue();

            Space tasks = fleet.group().space("tasks");
            tasks.write(new Brief("offsite", 2), Lease.of(Duration.ofMinutes(5)));
            assertThat(Fleets.await(Duration.ofSeconds(30), () ->
                    !tasks.readAll(Template.of(Summary.class), 10).isEmpty())).isTrue();
            assertThat(tasks.readAll(Template.of(Summary.class), 10)).singleElement()
                    .satisfies(s -> assertThat(s.text()).isEqualTo("summary of offsite in 2 sentences"));

            assertThatThrownBy(() -> client.context("other")).hasMessageContaining("other");
            assertThatThrownBy(() -> fleet.requiredSpace("missing", "x.space")).hasMessageContaining("name: missing");
        } finally {
            client.close();
            worker.close();
        }
        assertThat(worker.isRunning()).isFalse();
        assertThat(worker.scheduler().executor().isShutdown()).isTrue();
    }

    /**
     * srad/replication-by-entry.md appendix D (RE-L-04): the starter's agentspaces.gossip.* and
     * agentspaces.space.* reach the node through the shared wiring, and a misspelt key refuses at start.
     */
    @Test
    @Timeout(60)
    void rulesGateTrueRunsTheConstraintGateWithoutSpringAndItsAbsenceRunsNone() {
        // the Groovy fleet DSL accepted rules { gate } while only the starter built the gate, so a Groovy peer ran
        // without it and said nothing (a side finding of the PDT second-swap ticket, 2026-11-17)
        java.util.Map<String, Object> on = new java.util.LinkedHashMap<>(Fleets.fleet(Fleets.freePort(), 0));
        on.put("agentspaces.rules.gate", "true");
        // srad/springai-callback-updates.md SCU-R-01: a required book reaches the gate in the flat form an environment gives
        on.put("agentspaces.rules.require.refunds", "ai.example.Refund,Payout");
        try (FleetRuntime runtime = FleetRuntime.start(PropertiesLoader.flat(on))) {
            assertThat(runtime.gates()).isNotNull();
            assertThat(runtime.gates().isRunning()).isTrue();
            for (String group : runtime.spaces().groupNames()) {
                assertThat(runtime.gates().gate(group)).as("the gate of group %s", group).isNotNull();
                assertThat(runtime.gates().gate(group).required().get("refunds")).containsExactlyInAnyOrder("Refund", "Payout");
                assertThat(runtime.gates().gate(group).approvalVerifier()).isInstanceOfSatisfying(
                        ai.badmonkey.agentspaces.constraints.ApprovalVerifier.ByApprover.class, v -> {
                            assertThat(v.desks()).isInstanceOf(ai.badmonkey.agentspaces.connect.hitl.HitlApprovalVerifier.class);
                            assertThat(v.roles()).isInstanceOf(ai.badmonkey.agentspaces.connect.hitl.RoleApprovalVerifier.class);
                        });
            }
        }
        try (FleetRuntime runtime = FleetRuntime.start(PropertiesLoader.flat(Fleets.fleet(Fleets.freePort(), 0)))) {
            assertThat(runtime.gates()).isNull();
        }
    }

    @Test
    @Timeout(60)
    void theReplicationKeysReachTheNodeAndAMisspeltOneRefuses() {
        try (FleetRuntime runtime = FleetRuntime.start(PropertiesLoader.flat(Fleets.fleet(Fleets.freePort(), 0)))) {
            assertThat(runtime.node().wireHints())
                    .containsEntry(ai.badmonkey.agentspaces.peering.node.PeerNode.AE_HINT, "2")
                    .containsEntry(ai.badmonkey.agentspaces.peering.node.PeerNode.HORIZON_HINT, "1");
        }
        java.util.Map<String, Object> off = new java.util.LinkedHashMap<>(Fleets.fleet(Fleets.freePort(), 0));
        off.put("agentspaces.gossip.audit", "false");
        off.put("agentspaces.space.horizon", "legacy");
        try (FleetRuntime runtime = FleetRuntime.start(PropertiesLoader.flat(off))) {
            assertThat(runtime.node().wireHints()).doesNotContainKeys(
                    ai.badmonkey.agentspaces.peering.node.PeerNode.AE_HINT,
                    ai.badmonkey.agentspaces.peering.node.PeerNode.HORIZON_HINT);
        }
        java.util.Map<String, Object> misspelt = new java.util.LinkedHashMap<>(Fleets.fleet(Fleets.freePort(), 0));
        misspelt.put("agentspaces.space.horizn", "legacy");
        assertThatThrownBy(() -> FleetRuntime.start(PropertiesLoader.flat(misspelt)))
                .hasMessageContaining("agentspaces.space.horizn").hasMessageContaining("horizon");
    }

    @Test
    @Timeout(60)
    void participantsStartAfterTheNodeAndStopInReverse() {
        List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
        FleetParticipant first = participant("first", log);
        FleetParticipant second = participant("second", log);
        try (FleetRuntime runtime = FleetRuntime.builder(PropertiesLoader.flat(Fleets.fleet(Fleets.freePort(), 0)))
                .participant(first).start()) {
            runtime.participant(second);
            assertThat(log).containsExactly("first start", "second start");
            runtime.refresh();
            assertThat(log).containsExactly("first start", "second start", "first refresh", "second refresh");
        }
        assertThat(log).endsWith("second stop", "first stop");
    }

    @Test
    @Timeout(60)
    void thePropagatedTakeIsVisibleAndRenewableOnAnotherThread() throws Exception {
        try (FleetRuntime runtime = Fleets.start(Fleets.freePort(), 0)) {
            Space tasks = runtime.context().group().space("tasks");
            tasks.write(new Brief("lease", 1), Lease.of(Duration.ofMinutes(5)));
            Duration lease = Duration.ofSeconds(1);
            TakenEntry<Brief> taken = tasks.take(Template.of(Brief.class), Lease.of(lease), Duration.ofSeconds(5)).orElseThrow();
            TakeContext take = new TakeContext(taken, lease, new AgentId(runtime.identity().peerId(), "w"), "tasks");
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                TakeContext.bind(take);
                AtomicBoolean seenUnwrapped = new AtomicBoolean(true);
                pool.submit(() -> seenUnwrapped.set(TakeContext.current().isPresent())).get();
                assertThat(seenUnwrapped).isFalse();

                Optional<TakeContext> seen = pool.submit(TakePropagation.wrap(TakeContext::current)).get();
                assertThat(seen).isPresent();

                ExecutorService propagating = TakePropagation.executor(pool);
                propagating.submit(() -> {
                    // Renew from the other thread for longer than the lease.
                    for (int i = 0; i < 5; i++) {
                        TakeContext.current().orElseThrow().renew();
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }).get();
                assertThat(TakeContext.current()).as("the submitting thread keeps its own binding").isPresent();

                // Run inline (a caller-runs executor): the thread's own take is back afterwards.
                TakePropagation.wrap((Runnable) () -> assertThat(TakeContext.current()).isPresent()).run();
                assertThat(TakeContext.current()).as("the inline run restored the binding").contains(take);
                TakeContext.unbind();
                TakePropagation.wrap((Runnable) () -> { }).run();
                assertThat(TakeContext.current()).as("nothing was bound, nothing is bound").isEmpty();
                TakeContext.bind(take);
                assertThat(tasks.take(Template.of(Brief.class), Lease.of(lease), Duration.ofMillis(300)))
                        .as("still held after 2.5s on a 1s lease").isEmpty();
                tasks.complete(taken);
            } finally {
                TakeContext.unbind();
                pool.shutdownNow();
            }
        }
    }

    private static FleetParticipant participant(String name, List<String> log) {
        return new FleetParticipant() {
            @Override
            public void start() {
                log.add(name + " start");
            }

            @Override
            public void refresh() {
                log.add(name + " refresh");
            }

            @Override
            public void stop() {
                log.add(name + " stop");
            }
        };
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void theSwarmIsReachableFromTheContextAndAHostBackendJoinsItsStore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        java.util.Map<String, Object> props = Fleets.fleet(Fleets.freePort(), 0);
        props.put("agentspaces.capabilities.enabled", "true");
        props.put("agentspaces.content.enabled", "true");
        props.put("agentspaces.content.store.backends[0]", "memory");
        props.put("agentspaces.content.download-bytes-per-day", "1048576");
        ai.badmonkey.agentspaces.content.InPlaceStore host = new ai.badmonkey.agentspaces.content.InPlaceStore();
        try (FleetRuntime runtime = FleetRuntime.builder(PropertiesLoader.flat(props))
                .pieceStores("it-fleet", java.util.List.of(host)).start()) {
            FleetContext fleet = runtime.context("it-fleet");
            ai.badmonkey.agentspaces.content.Content content = fleet.content().orElseThrow();
            assertThat(content.store()).isInstanceOf(ai.badmonkey.agentspaces.content.CompositeStore.class);
            assertThat(((ai.badmonkey.agentspaces.content.CompositeStore) content.store()).backends())
                    .as("the listed backend first, the host's after it").hasSize(2).last().isSameAs(host);
            java.nio.file.Path file = dir.resolve("model.bin");
            byte[] bytes = new byte[300_000];
            new java.util.Random(7).nextBytes(bytes);
            java.nio.file.Files.write(file, bytes);
            ai.badmonkey.agentspaces.agent.content.Manifest manifest = content.publish(file,
                    content.publishOptions().withInPlace(true));
            assertThat(host.roots()).containsExactly(manifest.root());
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(60)
    void withoutTheSwarmTheContextHasNoContent() {
        try (FleetRuntime runtime = Fleets.start(Fleets.freePort(), 0)) {
            assertThat(runtime.context("it-fleet").content()).isEmpty();
        }
    }
}
