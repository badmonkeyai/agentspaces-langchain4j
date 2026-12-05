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
package ai.badmonkey.agentspaces.langchain4j;

import ai.badmonkey.agentspaces.api.space.Matchers;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.langchain4j.model.FleetModelException;
import ai.badmonkey.agentspaces.langchain4j.scoring.FleetScoringModel;
import ai.badmonkey.agentspaces.langchain4j.scoring.ScoringOffer;
import ai.badmonkey.agentspaces.langchain4j.scoring.ScoringServer;
import ai.badmonkey.agentspaces.langchain4j.support.Fleets;
import ai.badmonkey.agentspaces.runtime.FleetRuntime;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.scoring.ScoringModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fleet scoring over TCP: batches, order, metadata, usage, fallback by offer and by error, and a stopped server. */
class ScoringServiceFlowTest {

    private static final String SPACE = "model-requests";

    /** Scores by the share of query words a segment contains; remembers the documents it saw. */
    static final class OverlapScorer implements ScoringModel {
        final Set<String> seenDocs = ConcurrentHashMap.newKeySet();

        @Override
        public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
            List<String> words = List.of(query.toLowerCase(Locale.ROOT).split("\\W+"));
            List<Double> scores = new ArrayList<>();
            for (TextSegment segment : segments) {
                String doc = segment.metadata().getString("doc");
                if (doc != null) {
                    seenDocs.add(doc);
                }
                String text = segment.text().toLowerCase(Locale.ROOT);
                long hits = words.stream().filter(text::contains).count();
                scores.add((double) hits / words.size());
            }
            return Response.from(scores, new TokenUsage(10 * segments.size(), 0));
        }
    }

    /** Always fails, as a provider outage or a safety block would. */
    static final class FailingScorer implements ScoringModel {
        @Override
        public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
            throw new IllegalStateException("provider unavailable");
        }
    }

    private static List<TextSegment> segments(int count) {
        List<TextSegment> segments = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String text = i % 3 == 0 ? "reserve water tanks hold nine days" : "greenhouse lighting schedule " + i;
            segments.add(TextSegment.from(text, Metadata.from("doc", "doc-" + i)));
        }
        return segments;
    }

    @Test
    @Timeout(180)
    void aKeylessPeerScoresThroughAServerPeerInBatches() {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, SPACE);
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, SPACE)) {
            OverlapScorer scorer = new OverlapScorer();
            ScoringServer scoring = LangChain4jFleet.builder(server).build().scoringServer(SPACE, "overlap", scorer);
            assertThat(scoring.isRunning()).isTrue();

            FleetScoringModel model = LangChain4jFleet.builder(client).build().scoringModel(SPACE,
                    FleetScoringModel.Settings.of("overlap").withMaxSegmentsPerRequest(20));
            assertThat(Fleets.await(Duration.ofSeconds(30), () -> {
                try {
                    model.score("warmup", "water");
                    return true;
                } catch (FleetModelException e) {
                    return false; // the offer has not reached the client yet
                }
            })).isTrue();
            long before = scoring.served();

            Response<List<Double>> response = model.scoreAll(segments(45), "water tanks");

            assertThat(response.content()).hasSize(45);
            for (int i = 0; i < 45; i++) {
                assertThat(response.content().get(i)).as("score %d", i).isEqualTo(i % 3 == 0 ? 1.0 : 0.0);
            }
            assertThat(scoring.served() - before).isEqualTo(3); // 20 + 20 + 5
            assertThat(response.tokenUsage().inputTokenCount()).isEqualTo(450);
            assertThat(response.metadata()).containsEntry("models", List.of("overlap"))
                    .containsEntry("fallbacks", List.of());
            assertThat(scorer.seenDocs).contains("doc-0", "doc-44");
        }
    }

    @Test
    @Timeout(180)
    void aBatchFallsBackPastAnUnofferedModelAndAFailingOne() {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, SPACE);
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, SPACE)) {
            LangChain4jFleet serving = LangChain4jFleet.builder(server).build();
            serving.scoringServer(SPACE, "failing", new FailingScorer());
            ScoringServer backup = serving.scoringServer(SPACE, "overlap", new OverlapScorer());

            FleetScoringModel model = LangChain4jFleet.builder(client).build().scoringModel(SPACE,
                    new FleetScoringModel.Settings(List.of("nobody-serves-this", "failing", "overlap"),
                            Duration.ofSeconds(20), 20));
            assertThat(Fleets.await(Duration.ofSeconds(30), () -> {
                try {
                    return model.score("warmup", "water").content() != null;
                } catch (FleetModelException e) {
                    return false;
                }
            })).isTrue();

            Response<List<Double>> response = model.scoreAll(segments(6), "water tanks");

            assertThat(response.content()).containsExactly(1.0, 0.0, 0.0, 1.0, 0.0, 0.0);
            assertThat(response.metadata()).containsEntry("models", List.of("overlap"));
            @SuppressWarnings("unchecked")
            List<String> fallbacks = (List<String>) response.metadata().get("fallbacks");
            assertThat(fallbacks).hasSize(2);
            assertThat(fallbacks.get(0)).startsWith("nobody-serves-this: no peer offers it");
            assertThat(fallbacks.get(1)).startsWith("failing: ").contains("provider unavailable");
            assertThat(backup.served()).isPositive();
        }
    }

    @Test
    @Timeout(180)
    void aStoppedServerWithdrawsItsOfferAndCallersFallBackWithoutWaiting() {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, SPACE);
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, SPACE)) {
            LangChain4jFleet serving = LangChain4jFleet.builder(server).build();
            ScoringServer primary = serving.scoringServer(SPACE, "primary", new OverlapScorer());
            serving.scoringServer(SPACE, "backup", new OverlapScorer());
            Duration timeout = Duration.ofSeconds(60);
            LangChain4jFleet calling = LangChain4jFleet.builder(client).build();
            FleetScoringModel model = calling.scoringModel(SPACE,
                    new FleetScoringModel.Settings(List.of("primary", "backup"), timeout, 20));
            var clientSpace = calling.fleet().requiredSpace(SPACE, "test");
            var primaryOffers = Template.of(ScoringOffer.class).where("model", Matchers.eq("primary"));
            assertThat(Fleets.await(Duration.ofSeconds(30), () -> {
                try {
                    return model.score("warmup", "water").content() != null;
                } catch (FleetModelException e) {
                    return false;
                }
            })).isTrue();

            assertThat(clientSpace.readAll(primaryOffers, 4)).isNotEmpty();
            primary.stop();
            assertThat(Fleets.await(Duration.ofSeconds(30), () -> clientSpace.readAll(primaryOffers, 4).isEmpty()))
                    .as("the withdrawn offer reaches the client").isTrue();

            long start = System.nanoTime();
            Response<List<Double>> response = model.scoreAll(segments(3), "water tanks");
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            assertThat(response.metadata()).containsEntry("models", List.of("backup"));
            assertThat(took).isLessThan(timeout.dividedBy(4));
        }
    }

    @Test
    @Timeout(180)
    void withNoServerAtAllTheCallFailsNamingEveryModelTried() {
        try (FleetRuntime alone = Fleets.start(Fleets.freePort(), 0, SPACE)) {
            FleetScoringModel model = LangChain4jFleet.builder(alone).build().scoringModel(SPACE,
                    new FleetScoringModel.Settings(List.of("a", "b"), Duration.ofSeconds(2), 20));
            assertThatThrownBy(() -> model.scoreAll(segments(2), "water"))
                    .isInstanceOf(FleetModelException.class)
                    .hasMessageContaining("a: no peer offers it")
                    .hasMessageContaining("b: no peer offers it");
        }
    }
}
