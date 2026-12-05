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

import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.api.space.ConflictStrategyType;
import ai.badmonkey.agentspaces.bootstrap.BeaconDocument;
import ai.badmonkey.agentspaces.bootstrap.InMemoryDnsResolver;
import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.bootstrap.BootstrapChainFactory;
import ai.badmonkey.agentspaces.peering.bootstrap.SeedsLocator;
import ai.badmonkey.agentspaces.peering.node.GroupFounding;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.StringReader;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class BootstrapParityTest {
    @Test
    void inputFormsKeepFleetAndGroupSettingsAndRejectTypos() {
        var yaml = PropertiesLoader.map(PropertiesLoader.agentspacesSubtree(PropertiesLoader.tree(new StringReader("""
                agentspaces:
                  bootstrap:
                    timeout: 2s
                    url: https://fleet.example/beacon
                  groups:
                    - name: fleet
                      bootstrap:
                        url: https://group.example/beacon
                        refresh-min: 4s
                """))));
        var flat = PropertiesLoader.flat(Map.of(
                "bootstrap.timeout", "2s", "bootstrap.url", "https://fleet.example/beacon",
                "groups[0].name", "fleet", "groups[0].bootstrap.url", "https://group.example/beacon",
                "groups[0].bootstrap.refresh-min", "4s"));
        for (var properties : List.of(yaml, flat)) {
            var settings = RuntimeProperties.bootstrapTree(properties).settingsFor("fleet");
            assertThat(settings.getUrl()).isEqualTo("https://group.example/beacon");
            assertThat(settings.getTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(settings.getRefreshMin()).isEqualTo(Duration.ofSeconds(4));
        }
        assertThatThrownBy(() -> PropertiesLoader.map(Map.of("groups", List.of(Map.of(
                "name", "fleet", "bootstrap", Map.of("url-allow-prvate", true))))))
                .hasMessageContaining("url-allow-prvate").hasMessageContaining("bootstrap");
        assertThatThrownBy(() -> PropertiesLoader.map(Map.of("bootstrap", Map.of("timeot", "2s"))))
                .hasMessageContaining("timeot");
    }

    @Test
    void urlOnlyJoinVerifiesTheDocumentAndUsesTheSharedChain() throws Exception {
        var founder = PeerIdentity.generate();
        var founding = GroupFounding.found(founder, "fleet", GroupAdvertisement.MembershipPolicy.OPEN,
                ConflictStrategyType.LEASE_RACE, GroupAdvertisement.GossipParameters.defaults(),
                Instant.now(), Duration.ofDays(1));
        String encoded = Base64.getEncoder().encodeToString(CborCodec.defaultCodec().toBytes(founding));
        String id = founding.advertisement().group().value();
        int seedPort = Fleets.freePort();
        var seedProperties = PropertiesLoader.flat(Map.of(
                "security.profile", "dev-local", "transport.tls.enabled", "false",
                "bind", "127.0.0.1:" + seedPort,
                "groups[0].name", "fleet", "groups[0].founding-document", encoded));
        var document = BeaconDocument.signed(founder, Instant.now(), Duration.ofSeconds(30), List.of(
                new BeaconDocument.Group("fleet", "aspace://" + id, encoded,
                        List.of(new BeaconDocument.Seed("tcp", "127.0.0.1:" + seedPort, 0)),
                        null, null, null, null)));
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/beacon", exchange -> {
            requests.incrementAndGet();
            byte[] body = document.toBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try (var seed = FleetRuntime.start(seedProperties)) {
            var values = new java.util.HashMap<String, Object>();
            values.put("security.profile", "dev-local");
            values.put("transport.tls.enabled", "false");
            values.put("bind", "127.0.0.1:" + Fleets.freePort());
            values.put("groups[0].name", "fleet");
            values.put("groups[0].join", "aspace://" + id);
            values.put("groups[0].bootstrap.url", "http://127.0.0.1:" + server.getAddress().getPort() + "/beacon");
            values.put("groups[0].bootstrap.url-allow-plain", "true");
            values.put("groups[0].bootstrap.url-allow-private", "true");
            values.put("groups[0].bootstrap.beacon-peer", founder.peerId().value());
            values.put("bootstrap.order", "url");
            try (var joiner = FleetRuntime.builder(PropertiesLoader.flat(values))
                    .dnsResolver(new InMemoryDnsResolver()).start()) {
                assertThat(requests.get()).isGreaterThan(0);
                assertThat(joiner.node().lastBeaconHint(founding.advertisement().group()))
                        .hasValueSatisfying(hint -> assertThat(hint.evidence()).contains("GET"));
                assertThat(Fleets.await(Duration.ofSeconds(5), () -> seed.context("fleet").group().runtime()
                        .membership().member(joiner.node().peerId()).isPresent())).isTrue();
            }
            values.put("bind", "127.0.0.1:" + Fleets.freePort());
            values.put("groups[0].bootstrap.beacon-peer", PeerIdentity.generate().peerId().value());
            values.put("groups[0].bootstrap.require", "true");
            assertThatThrownBy(() -> FleetRuntime.start(PropertiesLoader.flat(values)))
                    .hasStackTraceContaining("pinned beacon");
        } finally { server.stop(0); }
    }

    @Test
    void recoveryRefetchesTheBeaconAndAdoptsAMovedEndpointWithoutRestart() throws Exception {
        int seedPort = Fleets.freePort();
        var seedValues = new java.util.HashMap<>(Fleets.fleet(seedPort, 0));
        seedValues.put("security.profile", "dev-local");
        seedValues.put("transport.tls.enabled", "false");
        var publisher = PeerIdentity.generate();
        var body = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/beacon", exchange -> {
            requests.incrementAndGet();
            byte[] bytes = body.get();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try (var seed = FleetRuntime.start(PropertiesLoader.flat(seedValues))) {
            String groupId = seed.context("it-fleet").group().runtime().id().value();
            java.util.function.IntFunction<byte[]> document = port -> BeaconDocument.signed(publisher,
                    Instant.now(), Duration.ofSeconds(1), List.of(new BeaconDocument.Group("it-fleet", groupId,
                            null, List.of(new BeaconDocument.Seed("tcp", "127.0.0.1:" + port, 0)),
                            null, null, null, null))).toBytes();
            body.set(document.apply(Fleets.freePort())); // the old listener is no longer reachable
            var values = new java.util.HashMap<>(seedValues);
            values.put("agentspaces.bind", "127.0.0.1:" + Fleets.freePort());
            values.put("bootstrap.order", "url");
            values.put("bootstrap.url", "http://127.0.0.1:" + server.getAddress().getPort() + "/beacon");
            values.put("bootstrap.url-allow-plain", "true");
            values.put("bootstrap.url-allow-private", "true");
            values.put("bootstrap.refresh-min", "50ms");
            values.put("bootstrap.refresh-max", "50ms");
            try (var joiner = FleetRuntime.start(PropertiesLoader.flat(values))) {
                int before = requests.get();
                body.set(document.apply(seedPort));
                assertThat(Fleets.await(Duration.ofSeconds(15), () -> seed.context("it-fleet").group().runtime()
                        .membership().member(joiner.node().peerId()).isPresent()))
                        .as("core recovery re-resolves the retained URL locator").isTrue();
                assertThat(requests.get()).isGreaterThan(before);
            }
        } finally { server.stop(0); }
    }

    @Test
    void customFactoryReceivesLocatorsAndOverridesPropertyComposition() {
        var values = new java.util.HashMap<>(Fleets.fleet(Fleets.freePort(), 0));
        values.put("bootstrap.order", "invalid-but-overridden");
        var calls = new AtomicInteger();
        var custom = SeedsLocator.of(List.of());
        BootstrapChainFactory factory = (group, locators) -> {
            calls.incrementAndGet();
            assertThat(locators).contains(custom);
            return BootstrapChainFactory.defaults().chainFor(group, locators);
        };
        try (var runtime = FleetRuntime.builder(PropertiesLoader.flat(values))
                .locator(custom).bootstrapChainFactory(factory).start()) {
            assertThat(calls.get()).isEqualTo(1);
        }
    }

    @Test
    void invalidCompositionFailsBeforeStartingThePeer() {
        var props = PropertiesLoader.flat(Map.of("bootstrap.order", "misspelled"));
        assertThatThrownBy(() -> FleetRuntime.start(props)).hasMessageContaining("order");
    }
}
