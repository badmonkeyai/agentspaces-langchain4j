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
package ai.badmonkey.agentspaces.langchain4j.memory;

import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.langchain4j.model.WireMapping;
import ai.badmonkey.agentspaces.space.local.LocalSpace;
import ai.badmonkey.agentspaces.springai.model.wire.ConversationSnapshot;
import ai.badmonkey.agentspaces.springai.model.wire.SessionEventRecord;
import ai.badmonkey.agentspaces.springai.model.wire.SessionLock;
import ai.badmonkey.agentspaces.springai.model.wire.SessionRecord;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolResponse;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LangChain4j's chat memory over the fleet's session log (srad/agentspaces-springai-agent.md SAA-M-06, M-07): the
 * window LangChain4j keeps never shortens the log, a rewritten history is a boundary, a 0.7.0 snapshot is read once,
 * and a log Spring AI wrote reads back.
 */
class SpaceSessionStoreTest {

    private final LocalSpace space = LocalSpace.builder("conversations", PeerIdentity.generate().agent("host"))
            .build();
    private final SpaceSessionStore store = new SpaceSessionStore(space, Duration.ofHours(1), 0, "planner");

    @AfterEach
    void tearDown() {
        space.close();
    }

    private ChatMemory memory(String id, int max) {
        return MessageWindowChatMemory.builder().id(id).maxMessages(max).chatMemoryStore(store).build();
    }

    @Test
    void theWindowLangChain4jKeepsNeverShortensTheLog() {
        ChatMemory memory = memory("c1", 3);
        memory.add(SystemMessage.from("be brief"));
        for (int i = 0; i < 4; i++) {
            memory.add(UserMessage.from("q" + i));
            memory.add(AiMessage.from("a" + i));
        }

        assertThat(memory.messages()).hasSize(3);
        assertThat(store.events("c1")).extracting(SessionEventRecord::text)
                .containsExactly("be brief", "q0", "a0", "q1", "a1", "q2", "a2", "q3", "a3");
        assertThat(store.events("c1")).extracting(SessionEventRecord::type).containsOnly("MESSAGE");
        assertThat(space.readAll(Template.of(SessionRecord.class), 10)).singleElement()
                .satisfies(r -> assertThat(r.metadata()).containsEntry("agentName", "\"planner\""));
        assertThat(space.read(Template.of(SessionLock.class))).hasValueSatisfying(l -> {
            assertThat(l.seq()).isEqualTo(9);
            assertThat(l.version()).isEqualTo(9);
        });
    }

    @Test
    void aRewrittenHistoryAppendsABoundaryAndTheLogKeepsWhatWasSaid() {
        store.updateMessages("c2", List.of(UserMessage.from("plan"), AiMessage.from("draft")));
        store.updateMessages("c2", List.of(UserMessage.from("summary: plan drafted")));

        assertThat(store.getMessages("c2")).extracting(m -> WireMapping.toWire(m).text())
                .containsExactly("summary: plan drafted");
        assertThat(store.events("c2")).extracting(SessionEventRecord::type)
                .containsExactly("MESSAGE", "MESSAGE", "COMPACTION", "MESSAGE");
    }

    @Test
    void theStoreWindowWidensToTheStartOfTheTurn() {
        SpaceSessionStore windowed = new SpaceSessionStore(space, Duration.ofHours(1), 2, null);
        windowed.updateMessages("c3", List.of(UserMessage.from("price it"),
                AiMessage.from(dev.langchain4j.agent.tool.ToolExecutionRequest.builder().id("t1").name("pricer")
                        .arguments("{}").build()),
                ToolExecutionResultMessage.from("t1", "pricer", "28.5"), AiMessage.from("28.50")));

        assertThat(windowed.getMessages("c3")).hasSize(4).first().isInstanceOf(UserMessage.class);
    }

    @Test
    @SuppressWarnings("deprecation")
    void aConversationFromA070SnapshotIsReadOnceAndWrittenAsEvents() {
        space.write(new ConversationSnapshot("c4", 2, WireMapping.toWire(List.of(UserMessage.from("old question"),
                AiMessage.from("old answer")))), Lease.of(Duration.ofHours(1)));

        ChatMemory memory = memory("c4", 10);
        assertThat(memory.messages()).hasSize(2);
        memory.add(UserMessage.from("new question"));

        assertThat(store.events("c4")).extracting(SessionEventRecord::text)
                .containsExactly("old question", "old answer", "new question");
        assertThat(space.readAll(Template.of(ConversationSnapshot.class), 10)).as("snapshot retired").isEmpty();
    }

    @Test
    void aLogSpringWroteReadsBackWithOneMessagePerToolResult() {
        Instant now = Instant.now();
        Lease lease = Lease.of(Duration.ofHours(1));
        space.write(new SessionRecord("c5", now, now.plusSeconds(3600), Map.of()), lease);
        space.write(new SessionLock("c5", 2, 2), lease);
        space.write(new SessionEventRecord("e1", "c5", 1, 1, now, "MESSAGE", "USER", "two lookups",
                new WireMessage("user", "two lookups", List.of(), List.of(), List.of(), Map.of()), Map.of(), Map.of(),
                false), lease);
        space.write(new SessionEventRecord("e2", "c5", 2, 2, now, "MESSAGE", "TOOL", "",
                new WireMessage("tool", null, List.of(), List.of(new WireToolResponse("a", "x", "1"),
                        new WireToolResponse("b", "y", "2")), List.of(), Map.of()), Map.of(), Map.of(), false), lease);

        List<ChatMessage> messages = store.getMessages("c5");
        assertThat(messages).hasSize(3);
        assertThat(messages.subList(1, 3)).extracting(m -> ((ToolExecutionResultMessage) m).id())
                .containsExactly("a", "b");

        // LangChain4j hands the same three back with one more: only the new one is appended
        store.updateMessages("c5", List.of(messages.get(0), messages.get(1), messages.get(2), AiMessage.from("done")));
        assertThat(store.events("c5")).extracting(SessionEventRecord::eventId).hasSize(3).startsWith("e1", "e2");
    }
}
