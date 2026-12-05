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

import ai.badmonkey.agentspaces.api.space.EntryHandle;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.runtime.FleetParticipant;
import ai.badmonkey.agentspaces.runtime.FleetScheduler;
import ai.badmonkey.agentspaces.springai.model.wire.WireUsage;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.scoring.ScoringModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;

import static ai.badmonkey.agentspaces.api.space.Matchers.in;

/**
 * Serves fleet scoring with this peer's LangChain4j {@link ScoringModel}s:
 * Gemini's {@code DecisionScoringModel}, a cross-encoder, Cohere, or anything
 * else that scores. It keeps a {@link ScoringOffer} alive for each model, takes
 * {@link ScoreRequest}s for them under a lease it renews while the model runs,
 * and completes each take with a {@link ScoreResponse}. A server that dies
 * mid-batch lets its take lapse, and another server of the same model takes
 * the batch.
 */
public class ScoringServer implements FleetParticipant {

    private static final Logger LOG = LoggerFactory.getLogger(ScoringServer.class);

    /**
     * The durations and limits a server works with.
     *
     * @param lease         the take lease, renewed while the model runs
     * @param responseLease how long a response stays in the space
     * @param offerLease    the {@link ScoringOffer} lease, renewed at a third of it
     * @param concurrency   how many batches this server scores at once
     */
    public record Settings(Duration lease, Duration responseLease, Duration offerLease, int concurrency) {
        public Settings {
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(responseLease, "responseLease");
            Objects.requireNonNull(offerLease, "offerLease");
            if (concurrency < 1) {
                throw new IllegalArgumentException("concurrency must be positive");
            }
        }

        /** A 30-second take lease, 2-minute responses, a 6-second offer, four batches at once. */
        public static Settings defaults() {
            return new Settings(Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofSeconds(6), 4);
        }
    }

    private final Space space;
    private final Map<String, ScoringModel> models;
    private final FleetScheduler scheduler;
    private final String servedBy;
    private final Settings settings;
    private final List<Thread> workers = new CopyOnWriteArrayList<>();
    private final List<EntryHandle> offers = new CopyOnWriteArrayList<>();
    private final AtomicLong served = new AtomicLong();
    private volatile ScheduledFuture<?> offerRenewer;
    private volatile boolean running;

    public ScoringServer(Space space, Map<String, ScoringModel> models, FleetScheduler scheduler, String servedBy,
                         Settings settings) {
        this.space = Objects.requireNonNull(space, "space");
        this.models = Map.copyOf(new LinkedHashMap<>(Objects.requireNonNull(models, "models")));
        if (this.models.isEmpty()) {
            throw new IllegalArgumentException("serve at least one scoring model");
        }
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.servedBy = Objects.requireNonNull(servedBy, "servedBy");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** How many batches this server has answered, errors included. */
    public long served() {
        return served.get();
    }

    public List<String> models() {
        return List.copyOf(models.keySet());
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        for (String model : models.keySet()) {
            offers.add(space.write(new ScoringOffer(model, servedBy), Lease.of(settings.offerLease())));
        }
        Duration every = settings.offerLease().dividedBy(3);
        offerRenewer = scheduler.scheduleAtFixedRate(every, every, () -> {
            for (EntryHandle offer : offers) {
                try {
                    offer.renew(settings.offerLease());
                } catch (RuntimeException e) {
                    LOG.debug("scoring-server: offer renewal failed", e);
                }
            }
        });
        Template<ScoreRequest> template = Template.of(ScoreRequest.class)
                .where("model", in(models.keySet().toArray()));
        for (int i = 0; i < settings.concurrency(); i++) {
            workers.add(Thread.ofVirtual().name("scoring-server-" + i).start(() -> loop(template)));
        }
        LOG.info("scoring server {} serving {}", servedBy, models.keySet());
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        ScheduledFuture<?> renewer = offerRenewer;
        if (renewer != null) {
            renewer.cancel(false);
        }
        for (EntryHandle offer : offers) {
            try {
                offer.cancel();
            } catch (RuntimeException e) {
                LOG.debug("scoring-server: offer withdrawal failed", e);
            }
        }
        offers.clear();
        workers.forEach(Thread::interrupt);
        workers.clear();
    }

    private void loop(Template<ScoreRequest> template) {
        while (running) {
            Optional<TakenEntry<ScoreRequest>> taken;
            try {
                taken = space.take(template, Lease.of(settings.lease()), Duration.ofSeconds(1));
            } catch (RuntimeException e) {
                if (!running) {
                    return;
                }
                LOG.warn("scoring-server: take failed", e);
                continue;
            }
            taken.ifPresent(this::serve);
        }
    }

    private void serve(TakenEntry<ScoreRequest> taken) {
        ScoreRequest request = taken.entry();
        Duration renewEvery = settings.lease().dividedBy(3);
        ScheduledFuture<?> renewer = scheduler.scheduleAtFixedRate(renewEvery, renewEvery, () -> {
            try {
                taken.renew(settings.lease());
            } catch (RuntimeException e) {
                LOG.debug("scoring-server: renewal failed", e);
            }
        });
        try {
            ScoringModel model = models.get(request.model());
            if (model == null) {
                answer(taken, failure(request, "model '" + request.model() + "' is not served by " + servedBy));
                return;
            }
            List<TextSegment> segments = new ArrayList<>(request.segments().size());
            for (ScoreRequest.Segment segment : request.segments()) {
                segments.add(TextSegment.from(segment.text(), Metadata.from(segment.metadata())));
            }
            Response<List<Double>> response = model.scoreAll(segments, request.query());
            answer(taken, new ScoreResponse(request.requestId(), request.model(), response.content(),
                    usage(response.tokenUsage()), null, servedBy));
        } catch (RuntimeException e) {
            if (!running) {
                return; // shutting down: leave the take to lapse for another server
            }
            LOG.warn("scoring-server: request {} failed", request.requestId(), e);
            answer(taken, failure(request, e.toString()));
        } finally {
            renewer.cancel(false);
        }
    }

    private void answer(TakenEntry<ScoreRequest> taken, ScoreResponse response) {
        space.complete(taken, response, Lease.of(settings.responseLease()));
        served.incrementAndGet();
    }

    private ScoreResponse failure(ScoreRequest request, String error) {
        return new ScoreResponse(request.requestId(), request.model(), List.of(), null, error, servedBy);
    }

    private static WireUsage usage(TokenUsage usage) {
        return usage == null ? null
                : new WireUsage(usage.inputTokenCount(), usage.outputTokenCount(), usage.totalTokenCount());
    }
}
