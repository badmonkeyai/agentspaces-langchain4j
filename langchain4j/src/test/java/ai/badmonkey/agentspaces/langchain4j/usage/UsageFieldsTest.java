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
package ai.badmonkey.agentspaces.langchain4j.usage;

import ai.badmonkey.agentspaces.springai.model.wire.ModelUsage;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The 0.8.0 usage fields from LangChain4j (srad/agentspaces-springai-agent.md §10.5). */
class UsageFieldsTest {

    /** Shaped as LangChain4j's Anthropic usage: cache counts on the usage itself. */
    public static final class AnthropicLike extends TokenUsage {
        public AnthropicLike() {
            super(100, 20, 120);
        }

        public Integer cacheReadInputTokens() {
            return 64;
        }

        public Integer cacheCreationInputTokens() {
            return 16;
        }
    }

    /** Shaped as LangChain4j's OpenAI usage: cache counts in the input details. */
    public static final class OpenAiLike extends TokenUsage {
        public OpenAiLike() {
            super(100, 20, 120);
        }

        public Details inputTokensDetails() {
            return new Details();
        }

        public static final class Details {
            public Integer cachedTokens() {
                return 48;
            }

            public Integer cacheWriteTokens() {
                return 8;
            }
        }
    }

    @Test
    void theListenerRecordsTheRequestedModelTheResponseIdTheDurationAndTheRequester() {
        List<ModelUsage> recorded = new ArrayList<>();
        FleetUsageListener listener = new FleetUsageListener(recorded::add, "peer-1");
        ChatRequest request = ChatRequest.builder().messages(UserMessage.from("x")).modelName("qwen3.8-27b").build();
        Map<Object, Object> attributes = new HashMap<>();
        listener.onRequest(new ChatModelRequestContext(request, ModelProvider.OPEN_AI, attributes));
        UsageAttribution.forRequester("peer-c/desk", () -> {
            listener.onResponse(new ChatModelResponseContext(ChatResponse.builder().aiMessage(AiMessage.from("y"))
                    .id("resp_9").modelName("gemma4-26b").tokenUsage(new TokenUsage(3, 4, 7)).build(), request,
                    ModelProvider.OPEN_AI, attributes));
            return null;
        });
        assertThat(recorded).singleElement().satisfies(u -> {
            assertThat(u.model()).isEqualTo("gemma4-26b");
            assertThat(u.requestedModel()).isEqualTo("qwen3.8-27b");
            assertThat(u.responseId()).isEqualTo("resp_9");
            assertThat(u.requester()).isEqualTo("peer-c/desk");
            assertThat(u.durationMillis()).isNotNegative();
            assertThat(u.run()).isEmpty(); // no take in flight
            assertThat(u.cacheReadTokens()).isZero(); // the core usage carries no cache counts
        });
    }

    @Test
    void aServedFleetCallCountsUnderTheCallersRun() {
        // srad/springai-callback-updates.md D11: the run a ModelRequest names, bound by the model server
        List<ModelUsage> recorded = new ArrayList<>();
        FleetUsageListener listener = new FleetUsageListener(recorded::add, "peer-1");
        ChatRequest request = ChatRequest.builder().messages(UserMessage.from("x")).modelName("m").build();
        Map<Object, Object> attributes = new HashMap<>();
        listener.onRequest(new ChatModelRequestContext(request, ModelProvider.OPEN_AI, attributes));
        UsageAttribution.forRequest("peer-c/desk", "model-desk:e-1", () -> {
            listener.onResponse(new ChatModelResponseContext(ChatResponse.builder().aiMessage(AiMessage.from("y"))
                    .modelName("m").tokenUsage(new TokenUsage(3, 4, 7)).build(), request, ModelProvider.OPEN_AI,
                    attributes));
            return null;
        });
        assertThat(recorded).singleElement().satisfies(u -> {
            assertThat(u.run()).isEqualTo("model-desk:e-1");
            assertThat(u.requester()).isEqualTo("peer-c/desk");
        });
        assertThat(UsageAttribution.run()).isEmpty();
    }

    @Test
    void cacheCountsAreReadFromTheProvidersUsage() {
        assertThat(CacheTokens.read(new AnthropicLike())).isEqualTo(64);
        assertThat(CacheTokens.written(new AnthropicLike())).isEqualTo(16);
        assertThat(CacheTokens.read(new OpenAiLike())).isEqualTo(48);
        assertThat(CacheTokens.written(new OpenAiLike())).isEqualTo(8);
        assertThat(CacheTokens.read(new TokenUsage(1, 1, 2))).isZero();
    }
}
