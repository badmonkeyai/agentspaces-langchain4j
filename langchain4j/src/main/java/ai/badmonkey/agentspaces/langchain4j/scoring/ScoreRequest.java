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

import java.util.List;
import java.util.Map;

/**
 * One batch of segments to score against a query, written into the scoring
 * space by a {@link FleetScoringModel} and taken by the {@link ScoringServer}
 * that serves {@code model}. A batch is the unit of work and of fallback: a
 * long candidate list becomes several requests that several servers take at once.
 *
 * @param requestId one id per batch, the correlation key of its {@link ScoreResponse}
 * @param model     the scoring model's fleet name (for example {@code gemini-decision-1})
 * @param query     the text the segments are scored against
 * @param segments  the segments, in order; the response's scores follow the same order
 * @param requester the asking peer, for the record
 */
public record ScoreRequest(String requestId, String model, String query, List<Segment> segments, String requester) {

    /** One segment's text and its metadata, flattened to strings for the wire. */
    public record Segment(String text, Map<String, String> metadata) {
        public Segment {
            text = text == null ? "" : text;
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }
    }

    /** Normalizes absent values. */
    public ScoreRequest {
        model = model == null ? "" : model;
        query = query == null ? "" : query;
        segments = segments == null ? List.of() : List.copyOf(segments);
    }
}
