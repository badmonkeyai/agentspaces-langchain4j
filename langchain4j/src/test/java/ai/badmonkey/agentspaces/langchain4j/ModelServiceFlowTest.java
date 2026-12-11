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

import ai.badmonkey.agentspaces.langchain4j.model.FleetChatModel;
import ai.badmonkey.agentspaces.langchain4j.model.FleetStreamingChatModel;
import ai.badmonkey.agentspaces.langchain4j.model.ModelCatalog;
import ai.badmonkey.agentspaces.langchain4j.model.ModelServer;
import ai.badmonkey.agentspaces.langchain4j.support.Fleets;
import ai.badmonkey.agentspaces.langchain4j.support.ScriptedChatModel;
import ai.badmonkey.agentspaces.langchain4j.support.ScriptedStreamingChatModel;
import ai.badmonkey.agentspaces.langchain4j.support.Scripts;
import ai.badmonkey.agentspaces.runtime.FleetRuntime;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelServiceFlowTest {

    @Test
    @Timeout(180)
    void aKeylessPeerCallsAndStreamsThroughAServerPeer() throws Exception {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, "model-requests");
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, "model-requests")) {
            ScriptedChatModel scripted = Scripts.server();
            LangChain4jFleet serving = LangChain4jFleet.builder(server)
                    .modelServer(LangChain4jSettings.ModelServer.on()).build();
            ModelServer modelServer = serving.modelServer(
                    ModelCatalog.of("scripted", scripted, new ScriptedStreamingChatModel(scripted)));
            assertThat(modelServer.isRunning()).isTrue();

            LangChain4jFleet calling = LangChain4jFleet.builder(client)
                    .modelClient(LangChain4jSettings.ModelClient.of("scripted")).build();
            FleetChatModel model = calling.chatModel();
            FleetStreamingChatModel streaming = calling.streamingChatModel();

            ChatResponse response = model.chat(ChatRequest.builder().messages(UserMessage.from("hello")).build());
            assertThat(response.aiMessage().text()).isEqualTo("served by the fleet");
            assertThat(response.tokenUsage().totalTokenCount()).isEqualTo(15);
            assertThat(response.modelName()).isEqualTo("scripted");
            assertThat(modelServer.served()).isEqualTo(1);

            List<String> partials = new CopyOnWriteArrayList<>();
            CompletableFuture<ChatResponse> complete = new CompletableFuture<>();
            streaming.chat(ChatRequest.builder().messages(UserMessage.from("stream it")).build(),
                    new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialResponse(String partialResponse) {
                            partials.add(partialResponse);
                        }

                        @Override
                        public void onCompleteResponse(ChatResponse completeResponse) {
                            complete.complete(completeResponse);
                        }

                        @Override
                        public void onError(Throwable error) {
                            complete.completeExceptionally(error);
                        }
                    });
            ChatResponse streamed = complete.get(60, TimeUnit.SECONDS);
            assertThat(String.join("", partials)).isEqualTo("served by the fleet");
            assertThat(partials.size()).isGreaterThan(1);
            assertThat(streamed.aiMessage().text()).isEqualTo("served by the fleet");
            assertThat(streamed.tokenUsage().totalTokenCount()).isEqualTo(15);
        }
    }

    /** A model that thinks: a whole message with thinking and a signature. */
    /**
     * srad/springai-callback-updates.md SCU-C-02 for LangChain4j: the server publishes model cards a caller finds by
     * task; a leave withdraws them and stops taking; a rejoin brings both back. A LangChain4j server published no card
     * before this.
     */
    @Test
    @Timeout(180)
    void aLangChain4jServerPublishesCardsLeavesAndRejoins() throws Exception {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, "model-requests");
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, "model-requests")) {
            ScriptedChatModel scripted = Scripts.server();
            LangChain4jFleet serving = LangChain4jFleet.builder(server).modelServer(LangChain4jSettings.ModelServer.on()).build();
            ModelServer modelServer = serving.modelServer(ModelCatalog.of("scripted", scripted, new ScriptedStreamingChatModel(scripted)));
            try (ai.badmonkey.agentspaces.discovery.ModelCardPublisher cards = serving.modelCards(modelServer,
                    ai.badmonkey.agentspaces.discovery.ModelCardPublisher.Details.of("chat"))) {
                assertThat(cards.cards()).singleElement().satisfies(c -> assertThat(c.name()).isEqualTo("scripted"));
                String group = client.spaces().groupNames().iterator().next();
                ai.badmonkey.agentspaces.discovery.DiscoveryService seen = client.spaces().group(group).discovery();
                java.util.function.BooleanSupplier found = () -> !seen.find(ai.badmonkey.agentspaces.api.ad.ModelCard.class,
                        c -> c.serves("chat") && !c.servers().isEmpty()).isEmpty();
                awaitTrue(found, "the card reaches the caller");

                long started = System.nanoTime();
                assertThat(modelServer.leave(java.time.Duration.ofSeconds(5))).isTrue();
                awaitTrue(() -> !found.getAsBoolean(), "the withdrawal reaches the caller");
                System.out.println("SCU-C-02 LangChain4j leave reached the caller in " + (System.nanoTime() - started) / 1_000_000 + " ms");
                assertThat(modelServer.isAccepting()).isFalse();
                assertThat(cards.active()).isFalse();

                modelServer.rejoin();
                awaitTrue(found, "the rejoin reaches the caller");
                FleetChatModel model = LangChain4jFleet.builder(client).modelClient(LangChain4jSettings.ModelClient.of("scripted"))
                        .build().chatModel();
                assertThat(model.chat(ChatRequest.builder().messages(UserMessage.from("hello")).build()).aiMessage().text())
                        .isEqualTo("served by the fleet");
                assertThat(modelServer.leaves()).isEqualTo(1);
                assertThat(modelServer.rejoins()).isEqualTo(1);
                // review finding 13: a stop is a leave, so the cards go too
                modelServer.stop();
                awaitTrue(() -> !found.getAsBoolean(), "a stopped server's card is withdrawn");
            }
        }
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as(what).isTrue();
    }

    static final class Thinker implements dev.langchain4j.model.chat.ChatModel {
        static final String SIGNATURE_KEY =
                ai.badmonkey.agentspaces.langchain4j.model.WireMapping.PAYLOAD_PREFIX + "anthropic.signature";

        static dev.langchain4j.data.message.AiMessage answer() {
            return dev.langchain4j.data.message.AiMessage.builder().text("Take the ICE 578").thinking("weighing rail")
                    .attributes(java.util.Map.of(SIGNATURE_KEY, "sig-1")).build();
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            return ChatResponse.builder().aiMessage(answer()).build();
        }
    }

    /** The same model streaming: thinking deltas, then the text, then the whole message. */
    static final class StreamingThinker implements dev.langchain4j.model.chat.StreamingChatModel {
        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            handler.onPartialThinking(new dev.langchain4j.model.chat.response.PartialThinking("weighing "));
            handler.onPartialThinking(new dev.langchain4j.model.chat.response.PartialThinking("rail"));
            handler.onPartialResponse("Take the ");
            handler.onPartialResponse("ICE 578");
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(Thinker.answer()).build());
        }
    }

    /**
     * Thinking crosses the model service (spring-ai-2.md §10.3): a called model's thinking and its signature come back
     * whole, and a stream hands its thinking deltas to {@code onPartialThinking}.
     */
    @Test
    @Timeout(180)
    void thinkingAndItsSignatureCrossTheModelService() throws Exception {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, "model-requests");
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, "model-requests")) {
            LangChain4jFleet.builder(server).modelServer(LangChain4jSettings.ModelServer.on()).build()
                    .modelServer(ModelCatalog.of("thinker", new Thinker(), new StreamingThinker()));
            LangChain4jFleet calling = LangChain4jFleet.builder(client)
                    .modelClient(LangChain4jSettings.ModelClient.of("thinker")).build();

            ChatResponse response = calling.chatModel().chat(ChatRequest.builder()
                    .messages(UserMessage.from("which way?")).build());
            assertThat(response.aiMessage().text()).isEqualTo("Take the ICE 578");
            assertThat(response.aiMessage().thinking()).isEqualTo("weighing rail");
            assertThat(response.aiMessage().attributes()).containsEntry(Thinker.SIGNATURE_KEY, "sig-1");

            List<String> thinking = new CopyOnWriteArrayList<>();
            CompletableFuture<ChatResponse> complete = new CompletableFuture<>();
            calling.streamingChatModel().chat(ChatRequest.builder().messages(UserMessage.from("stream it")).build(),
                    new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialResponse(String partialResponse) {
                        }

                        @Override
                        public void onPartialThinking(dev.langchain4j.model.chat.response.PartialThinking partial) {
                            thinking.add(partial.text());
                        }

                        @Override
                        public void onCompleteResponse(ChatResponse completeResponse) {
                            complete.complete(completeResponse);
                        }

                        @Override
                        public void onError(Throwable error) {
                            complete.completeExceptionally(error);
                        }
                    });
            ChatResponse streamed = complete.get(60, TimeUnit.SECONDS);
            assertThat(String.join("", thinking)).isEqualTo("weighing rail");
            assertThat(streamed.aiMessage().text()).isEqualTo("Take the ICE 578");
            assertThat(streamed.aiMessage().thinking()).isEqualTo("weighing rail");
        }
    }

    @Test
    void theModelServiceIsOffByDefault() {
        try (FleetRuntime runtime = Fleets.start(Fleets.freePort(), 0)) {
            LangChain4jFleet fleet = LangChain4jFleet.builder(runtime).build();
            assertThatThrownBy(fleet::chatModel).hasMessageContaining("model client");
            assertThat(fleet.participants()).isEmpty();
        }
    }
}
