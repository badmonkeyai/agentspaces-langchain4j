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

import ai.badmonkey.agentspaces.springai.model.wire.WireUsage;

import java.util.List;

/**
 * A {@link ScoringServer}'s answer to one {@link ScoreRequest}: one score per
 * segment in request order, or an error and no scores.
 *
 * @param requestId the request answered
 * @param model     the model that scored
 * @param scores    one score per segment, in request order (empty on error)
 * @param usage     the tokens the provider reported, when it reported any
 * @param error     why the batch was not scored, or {@code null}
 * @param servedBy  the serving peer
 */
public record ScoreResponse(String requestId, String model, List<Double> scores, WireUsage usage, String error,
                            String servedBy) {

    /** Normalizes an absent list. */
    public ScoreResponse {
        scores = scores == null ? List.of() : List.copyOf(scores);
    }
}
