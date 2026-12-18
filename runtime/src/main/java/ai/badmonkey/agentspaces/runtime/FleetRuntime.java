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

import ai.badmonkey.agentspaces.agent.AgentBinder;
import ai.badmonkey.agentspaces.agent.AgentIdentityFactory;
import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.api.spi.Embedder;
import ai.badmonkey.agentspaces.api.spi.SchemaRegistry;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.spring.AgentSpacesAutoConfiguration;
import ai.badmonkey.agentspaces.spring.AgentSpacesProperties;
import ai.badmonkey.agentspaces.spring.Authorizers;
import ai.badmonkey.agentspaces.peering.bootstrap.BootstrapChainFactory;
import ai.badmonkey.agentspaces.api.spi.BeaconLocator;
import ai.badmonkey.agentspaces.bootstrap.chain.BootstrapTree;
import ai.badmonkey.agentspaces.bootstrap.chain.ChainComposer;
import ai.badmonkey.agentspaces.bootstrap.DnsResolver;
import ai.badmonkey.agentspaces.bootstrap.JndiDnsResolver;
import ai.badmonkey.agentspaces.spring.Pdts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;

/**
 * A peer in plain Java from the same {@code agentspaces.*} configuration the
 * Spring Boot starter and the Micronaut library read. Every piece is built
 * by the starter's own build methods on {@link AgentSpacesAutoConfiguration},
 * which carry no Spring type in their signatures and run with no Spring on
 * the classpath (the Spring annotations on that class are unresolvable here,
 * and the JVM ignores them), so the transport, TLS, profile, group, space,
 * key-ring, and capability wiring stays in one place for every host. The
 * runtime then does what the starter's lifecycle does: ticks the node,
 * starts each {@link FleetParticipant}, and refreshes cards, participants,
 * and the OIDC token on the card cadence; {@link #close()} stops it all in
 * reverse.
 *
 * <pre>{@code
 * FleetRuntime runtime = FleetRuntime.builder(PropertiesLoader.yaml(Path.of("agentspaces.yaml")))
 *         .participant(modelServer)
 *         .start();
 * FleetContext fleet = runtime.context("research-fleet");
 * runtime.bind(new Summarizer());
 * }</pre>
 */
public final class FleetRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(FleetRuntime.class);

    private final AgentSpacesProperties properties;
    private final InstantSource clock;
    private final PeerIdentity identity;
    private final PeerNode node;
    private final Authorizers authorizers;
    private final Embedder embedder;
    private final AgentIdentityFactory agentIdentities;
    private final Pdts pdts;
    private final AgentSpaces spaces;
    private final Gates gates;
    private final Authorizer authorizer;
    private final FleetScheduler scheduler;
    private final List<FleetParticipant> participants = new CopyOnWriteArrayList<>();
    private ai.badmonkey.agentspaces.common.time.TimeSource.Scheduled refresher;
    private volatile boolean running;
    private boolean closed;

    private FleetRuntime(Builder builder) {
        this.properties = builder.properties;
        // Validate composition before allocating a node or joining any group.
        BootstrapTree bootstrap = RuntimeProperties.bootstrapTree(properties);
        BootstrapChainFactory chains = builder.chains != null ? builder.chains
                : bootstrap.isEmpty() && builder.dnsResolver == null ? BootstrapChainFactory.defaults()
                : ChainComposer.factory(bootstrap.getBootstrap(), bootstrap.groupSettings(),
                        builder.dnsResolver != null ? builder.dnsResolver : new JndiDnsResolver());
        if (builder.chains != null && !bootstrap.isEmpty()) {
            LOG.info("Explicit bootstrapChainFactory overrides bootstrap property composition");
        }
        AgentSpacesAutoConfiguration wiring = new AgentSpacesAutoConfiguration();
        java.util.Map<String, List<ai.badmonkey.agentspaces.content.PieceStore>> stores = java.util.Map.copyOf(builder.pieceStores);
        wiring.pieceStores(group -> stores.getOrDefault(group, List.of()));
        wiring.grantSources(builder.grantSources); // WP-G-02: as the starter's GrantSource beans
        this.clock = builder.clock != null ? builder.clock : wiring.agentSpacesClock();
        this.identity = builder.identity != null ? builder.identity : wiring.agentSpacesIdentity(properties);
        // the one time source (srad/agentspaces-event-loop.md EL-C-06): a TimeSource given to the builder, such as
        // VirtualTime, is the node's too, as under Spring and Micronaut; a plain InstantSource stays the facade's only
        this.node = wiring.buildNode(properties, identity, List.of(), List.of(), List.of(), null, clock);
        this.authorizers = wiring.agentSpacesAuthorizers(properties, identity, clock);
        this.embedder = builder.embedder != null ? builder.embedder : wiring.agentSpacesEmbedder();
        this.agentIdentities = wiring.agentSpacesAgentIdentities(properties, identity, clock);
        // srad/agentspaces-pdt.md PD-C-07, PD-C-09: the holder the wiring registers each group's
        // Pdt facade with when agentspaces.pdt.enabled is true, so a group context can hand it out.
        this.pdts = new Pdts();
        try {
            this.spaces = wiring.agentSpacesWithRegistry(properties, node, identity, authorizers, embedder, clock,
                    agentIdentities, builder.schemaRegistry, List.copyOf(builder.locators),
                    ai.badmonkey.agentspaces.spring.BootstrapChainFactory.of(chains), pdts);
        } catch (RuntimeException | Error failure) {
            node.close();
            throw failure;
        }
        this.authorizer = wiring.agentSpacesAuthorizer(authorizers, spaces);
        // agentspaces.rules.gate: the starter builds the constraint gate as a bean; without Spring the runtime builds it
        // here, so a peer that sets the key runs the gate rather than silently going without it (a side finding of the
        // PDT second-swap ticket, 2026-11-17)
        this.gates = properties.getRules().isGate() ? new Gates() : null;
        if (gates == null && !properties.getRules().getRequire().isEmpty()) {
            // SCU-R-01, review finding 12: required books need a gate to require them
            System.getLogger(FleetRuntime.class.getName()).log(System.Logger.Level.WARNING,
                    "agentspaces.rules.require names " + properties.getRules().getRequire().keySet()
                            + " but agentspaces.rules.gate is not true: no gate runs, so nothing is required;"
                            + " set agentspaces.rules.gate=true");
        }
        // §10.35, I-06: the participants' periodic work runs as one-shots on the node's time source
        this.scheduler = (builder.scheduler != null ? FleetScheduler.over(builder.scheduler)
                : FleetScheduler.virtual("agentspaces-runtime-")).withTime(node.time());
        this.participants.addAll(builder.participants);
    }

    /** A runtime from the bound properties; {@link Builder#start()} builds and starts it. */
    public static Builder builder(AgentSpacesProperties properties) {
        return new Builder(properties);
    }

    /** Builds and starts a runtime with no options, for the simplest case. */
    public static FleetRuntime start(AgentSpacesProperties properties) {
        return builder(properties).start();
    }

    private synchronized void start() {
        if (running) {
            return;
        }
        List<FleetParticipant> started = new ArrayList<>();
        try {
            node.startTicking(Duration.ofMillis(properties.getTickMillis()));
            if (gates != null) {
                gates.start(); // after the node and the spaces, before the bound agents take, as the starter's phase
            }
            for (FleetParticipant participant : participants) {
                participant.start();
                started.add(participant);
            }
            running = true;
            armRefresh();
        } catch (RuntimeException e) {
            // Nothing holds a reference to a runtime that failed to start: release it all here.
            Collections.reverse(started);
            for (FleetParticipant participant : started) {
                try {
                    participant.stop();
                } catch (RuntimeException stop) {
                    LOG.warn("stop of {} failed", participant, stop);
                }
            }
            release();
            throw e;
        }
        LOG.info("AgentSpaces peer {} running; groups {}", identity.peerId(), spaces.groupNames());
    }

    private void release() {
        if (gates != null) {
            gates.close();
        }
        try {
            spaces.close();
        } finally {
            try {
                node.close();
            } finally {
                scheduler.close();
            }
        }
    }

    /**
     * Arms one card refresh as a one-shot on the node's time source, re-armed after each run, as the starter's
     * lifecycle does (srad/agentspaces-event-loop.md EL-T-12, EL-T-13): no fixed-rate timer, a slow refresh never
     * stacks, and {@code VirtualTime} drives it.
     */
    private synchronized void armRefresh() {
        if (!running) {
            return;
        }
        refresher = node.time().schedule(Duration.ofMillis(properties.getCardRefreshMillis()), () -> {
            try {
                refresh();
            } finally {
                armRefresh();
            }
        });
    }

    /** One refresh: cards, participants, then the token hook; none may kill the schedule. */
    void refresh() {
        try {
            spaces.refreshCards();
        } catch (RuntimeException e) {
            LOG.warn("card refresh failed", e);
        }
        for (FleetParticipant participant : participants) {
            try {
                participant.refresh();
            } catch (RuntimeException e) {
                LOG.warn("refresh of {} failed", participant, e);
            }
        }
        try {
            authorizers.refreshToken();
        } catch (RuntimeException e) {
            LOG.warn("token refresh failed", e);
        }
    }

    /** The context of one joined group, the way this project's features work in it. */
    public FleetContext context(String groupName) {
        return new FleetContext(spaces, groupName, identity, authorizers.forGroup(groupName), pdts);
    }

    /**
     * The persistent-tree facades by group (srad/agentspaces-pdt.md PD-C-02): one per group when
     * {@code agentspaces.pdt.enabled} is true, else empty.
     */
    public Pdts pdts() {
        return pdts;
    }

    /**
     * The persistent-tree facade of a group.
     *
     * @throws IllegalStateException when the group has none ({@code agentspaces.pdt.enabled=false})
     */
    public ai.badmonkey.agentspaces.pdt.Pdt pdt(String groupName) {
        return pdts.forGroup(groupName);
    }

    /** The context of the first configured group. */
    public FleetContext context() {
        if (properties.getGroups().isEmpty()) {
            throw new IllegalStateException("agentspaces.groups is empty: configure at least one group"
                    + " (name, founding or join, spaces)");
        }
        return context(properties.getGroups().get(0).getName());
    }

    /**
     * Binds an annotated object ({@code @AgentSpec}, {@code @SpaceTake}, and
     * the rest) into every group its spaces satisfy, through the facade.
     */
    public List<AgentBinder.Bound> bind(Object agent) {
        return spaces.bind(agent);
    }

    /**
     * Adds a participant; started now when the runtime runs, otherwise with
     * it. Participants stop in reverse order on close.
     */
    public synchronized FleetRuntime participant(FleetParticipant participant) {
        participants.add(Objects.requireNonNull(participant, "participant"));
        if (running) {
            participant.start();
        }
        return this;
    }

    /** The constraint gates when {@code agentspaces.rules.gate} is true, else null; for the tests of this package. */
    Gates gates() {
        return gates;
    }

    /**
     * The starter's ConstraintGates without Spring's lifecycle: one gate per group over the rules space, watching the
     * group's other spaces, installed in the group's binder, with the rules.gate hint set (ISSUE-Constraints FR-10).
     */
    final class Gates {
        private final java.util.Map<String, ai.badmonkey.agentspaces.constraints.ConstraintGate> byGroup = new java.util.LinkedHashMap<>();
        private final List<ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace> opened = new ArrayList<>();
        private boolean running;

        synchronized void start() {
            if (running) {
                return;
            }
            String spaceName = properties.getRules().getSpace();
            for (String groupName : spaces.groupNames()) {
                AgentSpaces.GroupContext group = spaces.group(groupName);
                ai.badmonkey.agentspaces.api.space.Space constraints;
                if (group.spaceNames().contains(spaceName)) {
                    constraints = group.space(spaceName);
                } else {
                    ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace space =
                            ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace.builder(group.runtime(), spaceName, identity, "rules")
                                    .settleWindow(Duration.ofMillis(150)).clock(clock).build();
                    opened.add(space);
                    constraints = space;
                }
                ai.badmonkey.agentspaces.constraints.ConstraintGate gate = ai.badmonkey.agentspaces.constraints.ConstraintGate.attach(
                        constraints, authorizers == null ? null : authorizers.forGroup(groupName), spaceName, clock,
                        identity.peerId().value(), properties.getRules().getCacheKeys());
                properties.getRules().getRequire().forEach(gate::require);
                // srad/springai-callback-updates.md SCU-R-04 and §10.16: a unit that names a desk is judged by that desk's
                // signed decisions, and a unit that names a role by a role holder's; the group's warrants prove roles
                ai.badmonkey.agentspaces.connect.hitl.RuleApprovers.install(gate,
                        () -> group.discovery().find(ai.badmonkey.agentspaces.api.ad.AssetCard.class, c -> true),
                        () -> group.runtime().advertisement().membershipPolicy(),
                        card -> {
                            String deskSpace = ai.badmonkey.agentspaces.connect.hitl.Hitl.spaceOf(card);
                            return group.spaceNames().contains(deskSpace) ? group.space(deskSpace) : null;
                        },
                        () -> group.warrants().map(ai.badmonkey.agentspaces.space.warrants.GroupWarrants::index),
                        identity.peerId(), clock);
                for (String other : group.spaceNames()) {
                    if (!other.equals(spaceName)) {
                        gate.watch(other, group.space(other));
                    }
                }
                group.binder().constraintGate(gate);
                byGroup.put(groupName, gate);
                node.groupHint(group.runtime().id(), "rules.gate", "true");
            }
            running = true;
        }

        synchronized boolean isRunning() {
            return running;
        }

        synchronized ai.badmonkey.agentspaces.constraints.ConstraintGate gate(String groupName) {
            return byGroup.get(groupName);
        }

        synchronized void close() {
            running = false;
            byGroup.values().forEach(ai.badmonkey.agentspaces.constraints.ConstraintGate::close);
            byGroup.clear();
            opened.forEach(ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace::close);
            opened.clear();
        }
    }

    public AgentSpaces spaces() {
        return spaces;
    }

    public PeerNode node() {
        return node;
    }

    /**
     * The node loop's health as its watchdog judges it (srad/agentspaces-event-loop.md EL-H-08): OK, DEGRADED, or DOWN
     * after the watchdog escalated. A host with a liveness probe reports DOWN as not live, as the starter's
     * {@code LoopLiveness} does; a host with none sets {@code agentspaces.watchdog.escalation: exit} so a broken loop
     * ends the process and its supervisor restarts it.
     *
     * @return the current health
     */
    public ai.badmonkey.agentspaces.peering.node.NodeLoop.Health loopHealth() {
        return node.loopHealth();
    }

    /**
     * Calls the listener on every change of the loop's health, for a host's own liveness surface.
     *
     * @param listener the listener; it runs on the watchdog's thread and must not block
     */
    public void onLoopHealth(java.util.function.Consumer<ai.badmonkey.agentspaces.peering.node.NodeLoop.Health> listener) {
        node.onLoopHealth(listener);
    }

    public PeerIdentity identity() {
        return identity;
    }

    public Authorizers authorizers() {
        return authorizers;
    }

    /** The primary authorizer the profile selected. */
    public Authorizer authorizer() {
        return authorizer;
    }

    public Embedder embedder() {
        return embedder;
    }

    public InstantSource clock() {
        return clock;
    }

    public AgentSpacesProperties properties() {
        return properties;
    }

    /** The scheduler the runtime's periodic work runs on; participants share it. */
    public FleetScheduler scheduler() {
        return scheduler;
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        boolean wasRunning = running;
        running = false;
        if (refresher != null) {
            refresher.cancel();
            refresher = null;
        }
        if (wasRunning) {
            List<FleetParticipant> reversed = new ArrayList<>(participants);
            Collections.reverse(reversed);
            for (FleetParticipant participant : reversed) {
                try {
                    participant.stop();
                } catch (RuntimeException e) {
                    LOG.warn("stop of {} failed", participant, e);
                }
            }
        }
        release();
    }

    /** The options a runtime starts with. */
    public static final class Builder {
        private final AgentSpacesProperties properties;
        private final List<FleetParticipant> participants = new ArrayList<>();
        private final List<BeaconLocator> locators = new ArrayList<>();
        private final List<ai.badmonkey.agentspaces.peering.warrants.GrantSource> grantSources = new ArrayList<>();
        private BootstrapChainFactory chains;
        private DnsResolver dnsResolver;
        private Embedder embedder;
        private SchemaRegistry schemaRegistry;
        private ScheduledExecutorService scheduler;
        private InstantSource clock;
        private PeerIdentity identity;
        private final java.util.Map<String, List<ai.badmonkey.agentspaces.content.PieceStore>> pieceStores =
                new java.util.HashMap<>();

        private Builder(AgentSpacesProperties properties) {
            this.properties = Objects.requireNonNull(properties, "properties");
        }

        /** Adds a locator, in registration order; the core filters it by group. */
        public Builder locator(BeaconLocator locator) {
            locators.add(Objects.requireNonNull(locator, "locator"));
            return this;
        }

        /**
         * Adds a source of this peer's own role grants for warranted groups, in registration order, after the configured
         * {@code authz.grant} (srad/authorization.md AZ-J-02; srad/warrants-parity.md WP-G-02, as Spring's
         * {@code GrantSource} beans). The source is asked before the group is joined, so the first write is judged with
         * the grants.
         */
        public Builder grantSource(ai.badmonkey.agentspaces.peering.warrants.GrantSource source) {
            grantSources.add(Objects.requireNonNull(source, "source"));
            return this;
        }

        /** Overrides property composition using the framework-neutral peering SPI. */
        public Builder bootstrapChainFactory(BootstrapChainFactory factory) {
            this.chains = Objects.requireNonNull(factory, "factory");
            return this;
        }

        /** Overrides DNS resolution for property-built locators and seed-name expansion. */
        public Builder dnsResolver(DnsResolver resolver) {
            this.dnsResolver = Objects.requireNonNull(resolver, "resolver");
            return this;
        }

        /** The embedder semantic discovery ranks with; the hashing default otherwise. */
        public Builder embedder(Embedder embedder) {
            this.embedder = embedder;
            return this;
        }

        /** A registry naming entry types by namespace (issue #16); the class-name default otherwise. */
        public Builder schemaRegistry(SchemaRegistry schemaRegistry) {
            this.schemaRegistry = schemaRegistry;
            return this;
        }

        /** The host's scheduler; the runtime makes and closes a virtual-thread one otherwise. */
        public Builder scheduler(ScheduledExecutorService scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        /** The clock the fabric runs on; the system clock otherwise. */
        public Builder clock(InstantSource clock) {
            this.clock = clock;
            return this;
        }

        /** A peer identity built elsewhere; the keystore the properties name otherwise. */
        public Builder identity(PeerIdentity identity) {
            this.identity = identity;
            return this;
        }

        /**
         * Adds content-store backends to a group's swarm (LB-T-07), such as a read-only store over a
         * remote service's objects. A backend whose {@code kind()} is listed in
         * {@code agentspaces.content.store.backends} takes that place in the read order; the others
         * follow the listed ones. Needs {@code agentspaces.content.enabled: true}.
         *
         * @param group  the group name
         * @param stores the backends
         * @return this builder
         */
        public Builder pieceStores(String group, List<? extends ai.badmonkey.agentspaces.content.PieceStore> stores) {
            Objects.requireNonNull(group, "group");
            pieceStores.computeIfAbsent(group, g -> new ArrayList<>()).addAll(stores);
            return this;
        }

        /** A participant to start after the node ticks, in the order added. */
        public Builder participant(FleetParticipant participant) {
            participants.add(Objects.requireNonNull(participant, "participant"));
            return this;
        }

        /** Builds the peer, joins its groups, and starts ticking. */
        public FleetRuntime start() {
            FleetRuntime runtime = new FleetRuntime(this);
            runtime.start();
            return runtime;
        }
    }
}
