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
package ai.badmonkey.agentspaces.langchain4j.scoring;

import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.SpaceEvent;
import ai.badmonkey.agentspaces.api.space.Subscription;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.api.spi.Authorizer;
import ai.badmonkey.agentspaces.common.id.AgentId;
import ai.badmonkey.agentspaces.langchain4j.model.FleetModelException;
import ai.badmonkey.agentspaces.springai.model.wire.WireUsage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.scoring.ScoringModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static ai.badmonkey.agentspaces.api.space.Matchers.eq;

/**
 * Scoring as a fleet service: a LangChain4j {@link ScoringModel} whose scorer
 * runs on another peer. Drop it into a {@code ReRankingContentAggregator} and
 * the reranking step of a RAG pipeline moves to whichever peer holds the
 * reranker and its credentials.
 *
 * <p>The candidates are split into batches of {@code maxSegmentsPerRequest};
 * every batch is a {@link ScoreRequest} written at once, so several
 * {@link ScoringServer}s serving the same model score a long list in parallel.
 * Each batch tries the configured models in order: a model no peer offers is
 * skipped, and an error or a timeout moves the batch to the next model. A
 * batch's answer counts only from a peer the authorizer permits
 * {@code MODEL_SERVE} for that model.
 *
 * <p>The response's metadata names the models that scored ({@code models}),
 * the serving peers ({@code servedBy}), and every fallback taken
 * ({@code fallbacks}), so a caller can see which reranker ranked what.
 */
public class FleetScoringModel implements ScoringModel {

    private static final Logger LOG = LoggerFactory.getLogger(FleetScoringModel.class);
    private static final Duration POLL = Duration.ofMillis(200);

    /**
     * What the client asks for.
     *
     * @param models                the scoring models to try, in order; the first is preferred
     * @param timeout               how long one batch waits for one model before falling back
     * @param maxSegmentsPerRequest the batch size
     */
    public record Settings(List<String> models, Duration timeout, int maxSegmentsPerRequest) {
        public Settings {
            models = List.copyOf(Objects.requireNonNull(models, "models"));
            if (models.isEmpty()) {
                throw new IllegalArgumentException("name at least one scoring model");
            }
            Objects.requireNonNull(timeout, "timeout");
            if (maxSegmentsPerRequest < 1) {
                throw new IllegalArgumentException("maxSegmentsPerRequest must be positive");
            }
        }

        /** The models in order, a 30-second timeout, batches of 20. */
        public static Settings of(String... models) {
            return new Settings(List.of(models), Duration.ofSeconds(30), 20);
        }

        public Settings withTimeout(Duration timeout) {
            return new Settings(models, timeout, maxSegmentsPerRequest);
        }

        public Settings withMaxSegmentsPerRequest(int max) {
            return new Settings(models, timeout, max);
        }
    }

    /** One batch's outcome: its scores, who scored them, and the fallbacks it took on the way. */
    private record BatchResult(List<Double> scores, String model, String servedBy, WireUsage usage,
                               List<String> fallbacks) {
    }

    private final Space space;
    private final Authorizer authorizer;
    private final String requester;
    private final Settings settings;
    private final ExecutorService batches = Executors.newVirtualThreadPerTaskExecutor();

    public FleetScoringModel(Space space, Authorizer authorizer, String requester, Settings settings) {
        this.space = Objects.requireNonNull(space, "space");
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
        this.requester = Objects.requireNonNull(requester, "requester");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    public Settings settings() {
        return settings;
    }

    @Override
    public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
        Objects.requireNonNull(segments, "segments");
        if (segments.isEmpty()) {
            return Response.from(List.of());
        }
        List<List<TextSegment>> parts = new ArrayList<>();
        for (int i = 0; i < segments.size(); i += settings.maxSegmentsPerRequest()) {
            parts.add(segments.subList(i, Math.min(segments.size(), i + settings.maxSegmentsPerRequest())));
        }
        List<CompletableFuture<BatchResult>> futures = parts.stream()
                .map(part -> CompletableFuture.supplyAsync(() -> scoreBatch(part, query), batches))
                .toList();
        List<Double> scores = new ArrayList<>(segments.size());
        Set<String> models = new LinkedHashSet<>();
        Set<String> servedBy = new LinkedHashSet<>();
        List<String> fallbacks = new ArrayList<>();
        int input = 0;
        int output = 0;
        boolean anyUsage = false;
        for (CompletableFuture<BatchResult> future : futures) {
            BatchResult result;
            try {
                result = future.join();
            } catch (CompletionException e) {
                futures.forEach(f -> f.cancel(true));
                throw e.getCause() instanceof RuntimeException runtime ? runtime : e;
            }
            scores.addAll(result.scores());
            models.add(result.model());
            servedBy.add(result.servedBy());
            fallbacks.addAll(result.fallbacks());
            if (result.usage() != null) {
                anyUsage = true;
                input += result.usage().promptTokens() == null ? 0 : result.usage().promptTokens();
                output += result.usage().completionTokens() == null ? 0 : result.usage().completionTokens();
            }
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("models", List.copyOf(models));
        metadata.put("servedBy", List.copyOf(servedBy));
        metadata.put("fallbacks", List.copyOf(fallbacks));
        return Response.from(scores, anyUsage ? new TokenUsage(input, output) : null, null, metadata);
    }

    // ---------------------------------------------------------------- one batch, model by model

    private BatchResult scoreBatch(List<TextSegment> batch, String query) {
        List<ScoreRequest.Segment> wire = batch.stream()
                .map(segment -> new ScoreRequest.Segment(segment.text(), flatten(segment.metadata().toMap())))
                .toList();
        List<String> fallbacks = new ArrayList<>();
        for (String model : settings.models()) {
            if (!offered(model)) {
                fallbacks.add(model + ": no peer offers it");
                continue;
            }
            try {
                ScoreResponse response = ask(model, query, wire);
                return new BatchResult(response.scores(), response.model(), response.servedBy(), response.usage(),
                        List.copyOf(fallbacks));
            } catch (FleetModelException e) {
                LOG.info("scoring model '{}' did not score a batch of {}: {}", model, wire.size(), e.getMessage());
                fallbacks.add(model + ": " + e.getMessage());
            }
        }
        throw new FleetModelException("no scoring model scored a batch of " + wire.size() + " (tried "
                + String.join("; ", fallbacks) + ")");
    }

    /** True when a peer trusted to serve the model has a live {@link ScoringOffer} for it. */
    private boolean offered(String model) {
        return space.readAllIssued(Template.of(ScoringOffer.class).where("model", eq(model)), 16).stream()
                .anyMatch(offer -> trusted(offer.issuer(), model));
    }

    private ScoreResponse ask(String model, String query, List<ScoreRequest.Segment> segments) {
        ScoreRequest request = new ScoreRequest(UUID.randomUUID().toString(), model, query, segments, requester);
        Template<ScoreResponse> responses = Template.of(ScoreResponse.class)
                .where("requestId", eq(request.requestId()));
        CompletableFuture<ScoreResponse> answer = new CompletableFuture<>();
        try (Subscription subscription = space.notify(responses, (SpaceEvent<ScoreResponse> event) -> {
            if (event.kind() == SpaceEvent.Kind.WRITTEN && trusted(event.issuer(), model)) {
                answer.complete(event.entry());
            }
        }, Lease.of(settings.timeout().plusMinutes(1)))) {
            space.write(request, Lease.of(settings.timeout().plusSeconds(30)));
            Optional<ScoreResponse> response = await(answer, responses, model, Instant.now().plus(settings.timeout()));
            if (response.isEmpty()) {
                withdraw(request.requestId());
                throw new FleetModelException("no answer within " + settings.timeout());
            }
            retire(responses);
            ScoreResponse scored = response.get();
            if (scored.error() != null) {
                throw new FleetModelException(scored.servedBy() + " failed: " + scored.error());
            }
            if (scored.scores().size() != segments.size()) {
                throw new FleetModelException(scored.servedBy() + " returned " + scored.scores().size()
                        + " scores for " + segments.size() + " segments");
            }
            return scored;
        }
    }

    private Optional<ScoreResponse> await(CompletableFuture<ScoreResponse> answer, Template<ScoreResponse> template,
                                          String model, Instant deadline) {
        while (Instant.now().isBefore(deadline)) {
            try {
                return Optional.of(answer.get(POLL.toMillis(), TimeUnit.MILLISECONDS));
            } catch (TimeoutException e) {
                for (var issued : space.readAllIssued(template, 4)) {
                    if (trusted(issued.issuer(), model)) {
                        return Optional.of(issued.entry());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new FleetModelException("interrupted waiting for a scoring server");
            } catch (ExecutionException e) {
                throw new FleetModelException("scoring request failed: " + e.getCause());
            }
        }
        return Optional.empty();
    }

    private boolean trusted(AgentId issuer, String model) {
        return issuer != null && authorizer.permits(issuer, Authorizer.Operation.MODEL_SERVE, model);
    }

    /** Takes back an unanswered request, so a server that comes back late does not score it for nobody. */
    private void withdraw(String requestId) {
        try {
            space.take(Template.of(ScoreRequest.class).where("requestId", eq(requestId)),
                    Lease.of(Duration.ofSeconds(30)), Duration.ZERO).ifPresent(space::complete);
        } catch (RuntimeException e) {
            // Best effort: the request's own lease collects it otherwise.
        }
    }

    private void retire(Template<ScoreResponse> template) {
        try {
            Optional<? extends TakenEntry<ScoreResponse>> taken =
                    space.take(template, Lease.of(Duration.ofSeconds(30)), Duration.ZERO);
            taken.ifPresent(space::complete);
        } catch (RuntimeException e) {
            // Best effort: the response's own lease collects it otherwise.
        }
    }

    private static Map<String, String> flatten(Map<String, Object> metadata) {
        Map<String, String> flat = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (key != null && value != null) {
                flat.put(key, String.valueOf(value));
            }
        });
        return flat;
    }
}
