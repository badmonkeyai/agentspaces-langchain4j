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

import ai.badmonkey.agentspaces.agent.AgentSpaces;
import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.peering.node.SignedGroupAdvertisement;
import ai.badmonkey.agentspaces.api.space.ConflictStrategyType;
import ai.badmonkey.agentspaces.api.warrants.Permission;
import ai.badmonkey.agentspaces.api.warrants.RoleBook;
import ai.badmonkey.agentspaces.api.warrants.WarrantRules;
import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.node.GroupFounding;
import ai.badmonkey.agentspaces.space.warrants.GroupWarrants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Warranted groups on the runtime the LangChain4j and plain Java hosts share (srad/warrants-parity.md): the runtime
 * builds its groups with the starter's own wiring, so a signed founding and {@code authz.mode: warrants} give the same
 * warrants as on Spring. The founder writes the first book; a member joins, reads it, and holds the custom role the
 * founder grants it.
 */
class FleetRuntimeWarrantsTest {

    private static String document(PeerIdentity founder) {
        SignedGroupAdvertisement founding = GroupFounding.found(founder, "it-fleet", GroupAdvertisement.MembershipPolicy.OPEN,
                ConflictStrategyType.LEASE_RACE, GroupAdvertisement.GossipParameters.defaults(), Instant.now(),
                Duration.ofDays(1));
        return Base64.getEncoder().encodeToString(CborCodec.defaultCodec().toBytes(founding));
    }

    private static Map<String, Object> warranted(int port, int seed, String document) {
        Map<String, Object> props = new java.util.HashMap<>(Fleets.fleet(port, seed));
        props.remove("agentspaces.groups[0].founding");
        props.put("agentspaces.groups[0].founding-document", document);
        props.put("agentspaces.groups[0].authz.mode", "warrants");
        return props;
    }

    private static boolean await(Duration within, BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                return false;
            }
            Thread.sleep(20);
        }
        return true;
    }

    @Test
    @Timeout(90)
    void aWarrantedGroupOnTheRuntimeGivesTheFoundersBookAndGrantsToItsMembers() throws Exception {
        PeerIdentity founder = PeerIdentity.generate();
        PeerIdentity member = PeerIdentity.generate();
        String document = document(founder);
        int founderPort = Fleets.freePort();
        try (FleetRuntime f = FleetRuntime.builder(PropertiesLoader.flat(warranted(founderPort, 0, document)))
                .identity(founder).start();
             FleetRuntime m = FleetRuntime.builder(PropertiesLoader.flat(warranted(Fleets.freePort(), founderPort, document)))
                     .identity(member).start()) {
            AgentSpaces.GroupContext group = f.spaces().group("it-fleet");
            GroupWarrants warrants = group.warrants().orElseThrow(() -> new AssertionError("the runtime made no warrants"));
            assertThat(group.space(WarrantRules.SPACE)).as("the warrants space").isNotNull();
            assertThat(warrants.book()).as("the founder wrote the first book").hasValueSatisfying(b -> assertThat(b.version())
                    .isEqualTo(1));
            assertThat(warrants.officers()).containsExactly(WarrantRules.peerSubject(founder.peerId()));

            // the founder names a custom role and grants it to the member's peer
            warrants.writeBook("guarded", List.of(), Map.of("refund-lead", new RoleBook.CustomRole("approves refunds",
                    List.of(Permission.parse("write tasks own")))), Map.of());
            warrants.grant(WarrantRules.peerSubject(member.peerId()), List.of("refund-lead"), Duration.ofDays(1));

            GroupWarrants mine = m.spaces().group("it-fleet").warrants().orElseThrow();
            assertThat(await(Duration.ofSeconds(30), () -> mine.roles(member.agent("app")).contains("refund-lead")))
                    .as("the member holds the role, as its own replica reads the warrants").isTrue();
            assertThat(await(Duration.ofSeconds(30), () -> warrants.roles(member.agent("app")).contains("refund-lead")))
                    .as("and the founder agrees").isTrue();
        }
    }

    private static ai.badmonkey.agentspaces.api.warrants.RoleGrant signed(PeerIdentity signer,
            ai.badmonkey.agentspaces.common.id.GroupId group, PeerIdentity to, List<String> roles) {
        Instant now = Instant.now();
        ai.badmonkey.agentspaces.api.warrants.RoleGrant unsigned = new ai.badmonkey.agentspaces.api.warrants.RoleGrant(1, group,
                WarrantRules.peerSubject(to.peerId()), roles, 1, 1,
                new ai.badmonkey.agentspaces.common.hlc.HlcTimestamp(now.toEpochMilli(), 0, signer.peerId().value()), now,
                now.plus(WarrantRules.DEFAULT_GRANT_LIFETIME), signer.peerId(), signer.rawPublicKey(), null);
        return unsigned.withSig(signer.sign(unsigned.signingBytes()));
    }

    /** srad/warrants-parity.md WP-G-02, WP-T-02: an application's grant source carries the peer's grants into the group. */
    @Test
    @Timeout(90)
    void anApplicationsGrantSourceCarriesThePeersGrantsIntoTheGroup() throws Exception {
        PeerIdentity founder = PeerIdentity.generate();
        PeerIdentity member = PeerIdentity.generate();
        String document = document(founder);
        int founderPort = Fleets.freePort();
        try (FleetRuntime f = FleetRuntime.builder(PropertiesLoader.flat(warranted(founderPort, 0, document)))
                .identity(founder).start()) {
            GroupWarrants warrants = f.spaces().group("it-fleet").warrants().orElseThrow();
            var grant = signed(founder, f.spaces().group("it-fleet").runtime().id(), member, List.of("observer"));
            try (FleetRuntime m = FleetRuntime.builder(PropertiesLoader.flat(warranted(Fleets.freePort(), founderPort, document)))
                    .identity(member).grantSource(group -> List.of(grant)).start()) {
                assertThat(await(Duration.ofSeconds(30), () -> warrants.roles(member.agent("app")).contains("observer")))
                        .as("the founder counts the grant the member's source carried in its hint").isTrue();
                assertThat(m.spaces().group("it-fleet").warrants().orElseThrow().publishedHint()).isNotNull();
            }
        }
    }
}
