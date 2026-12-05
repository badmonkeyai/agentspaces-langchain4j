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

/**
 * A running {@link ScoringServer}'s standing offer to score with {@code model}.
 * The server renews it every few seconds and withdraws it when it stops, so a
 * crashed server's offer lapses with its lease. A {@link FleetScoringModel}
 * skips a model nobody offers and goes straight to its next fallback, instead
 * of waiting out the timeout.
 *
 * @param model    the scoring model's fleet name
 * @param servedBy the serving peer
 */
public record ScoringOffer(String model, String servedBy) {
}
