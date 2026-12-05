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

import ai.badmonkey.agentspaces.langchain4j.model.ModelCatalog;
import ai.badmonkey.agentspaces.langchain4j.model.WireMapping;
import ai.badmonkey.agentspaces.langchain4j.support.Fleets;
import ai.badmonkey.agentspaces.runtime.FleetRuntime;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import groovy.lang.Binding;
import groovy.lang.GroovyShell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Message parts from Groovy (srad/agentspaces-springai-agent.md §10.14): Groovy code, as a Groovy application writes
 * it, calls the fleet model and keeps a conversation in the shared session log through this library, and a model's
 * reasoning and its provider signature arrive intact on both paths. {@code agentspaces-groovy} keeps LangChain4j off
 * its own classpaths (its GR-B-03), so this interop is tested here.
 */
class GroovyInteropTest {

    static final String SIGNATURE = WireMapping.PAYLOAD_PREFIX + "anthropic.signature";

    /** A model that thinks. */
    static final class Thinker implements ChatModel {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            return ChatResponse.builder().aiMessage(AiMessage.builder().text("Take the ICE 578")
                    .thinking("weighing rail").attributes(Map.of(SIGNATURE, "sig-1")).build()).build();
        }
    }

    /** The Groovy side: what a Groovy script on a client peer writes. */
    private static final String SCRIPT = """
            import ai.badmonkey.agentspaces.langchain4j.LangChain4jFleet
            import ai.badmonkey.agentspaces.langchain4j.LangChain4jSettings
            import ai.badmonkey.agentspaces.langchain4j.memory.SpaceSessionStore
            import dev.langchain4j.data.message.UserMessage
            import dev.langchain4j.model.chat.request.ChatRequest
            import java.time.Duration

            def fleet = LangChain4jFleet.builder(client).modelClient(LangChain4jSettings.ModelClient.of('thinker')).build()
            def answer = fleet.chatModel().chat(ChatRequest.builder().messages(UserMessage.from('which way?')).build())

            def store = new SpaceSessionStore(client.context().group().space('conversations'), Duration.ofHours(1), 0,
                    'groovy')
            store.updateMessages('trip-G1', [UserMessage.from('which way?'), answer.aiMessage()])
            [thinking: answer.aiMessage().thinking(), signature: answer.aiMessage().attributes()[signatureKey]]
            """;

    @Test
    @Timeout(120)
    @SuppressWarnings("unchecked")
    void groovyCodeGetsReasoningAndItsSignatureFromTheFleetModelAndTheSessionLog() throws Exception {
        int seedPort = Fleets.freePort();
        try (FleetRuntime server = Fleets.start(seedPort, 0, "model-requests", "conversations");
             FleetRuntime client = Fleets.start(Fleets.freePort(), seedPort, "model-requests", "conversations")) {
            LangChain4jFleet.builder(server).modelServer(LangChain4jSettings.ModelServer.on()).build()
                    .modelServer(ModelCatalog.of("thinker", new Thinker()));

            Binding binding = new Binding();
            binding.setVariable("client", client);
            binding.setVariable("signatureKey", SIGNATURE);
            Map<String, Object> seen = (Map<String, Object>) new GroovyShell(getClass().getClassLoader(), binding)
                    .evaluate(SCRIPT);
            assertThat(seen).containsEntry("thinking", "weighing rail").containsEntry("signature", "sig-1");

            // The conversation the script kept, parts and all, read back on the other peer.
            var reader = new ai.badmonkey.agentspaces.langchain4j.memory.SpaceSessionStore(
                    server.context().group().space("conversations"), java.time.Duration.ofHours(1), 0, "reader");
            assertThat(Fleets.await(java.time.Duration.ofSeconds(30),
                    () -> reader.getMessages("trip-G1").size() == 2)).isTrue();
            AiMessage stored = (AiMessage) reader.getMessages("trip-G1").get(1);
            assertThat(stored.thinking()).isEqualTo("weighing rail");
            assertThat(stored.attributes()).containsEntry(SIGNATURE, "sig-1");
        }
    }
}
