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
package ai.badmonkey.agentspaces.langchain4j.model;

import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.springai.model.wire.WireGeneration;
import ai.badmonkey.agentspaces.springai.model.wire.WireMedia;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import ai.badmonkey.agentspaces.springai.model.wire.WirePart;
import ai.badmonkey.agentspaces.springai.model.wire.WirePayload;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W2's message parts in LangChain4j (spring-ai-2.md §10.3; srad/agentspaces-springai-agent.md §10.14): thinking and
 * attributes as a reasoning part, a Spring reasoning part's opaque payload kept in attributes so a LangChain4j hop
 * returns it intact, and tool results with their error flag and media.
 */
class MessagePartsMappingTest {

    private static final CborCodec CODEC = CborCodec.defaultCodec();

    private static WireMessage overTheWire(WireMessage message) {
        return CODEC.fromBytes(CODEC.toBytes(message), WireMessage.class);
    }

    @Test
    void aPlainAssistantMessageCarriesNoParts() {
        WireMessage wire = WireMapping.toWire(AiMessage.from("hello"));
        assertThat(wire.parts()).isEmpty();
        assertThat(wire.text()).isEqualTo("hello");
    }

    @Test
    void thinkingAndAttributesTravelAsAReasoningPartAndComeBack() {
        AiMessage message = AiMessage.builder().text("the answer").thinking("think first")
                .attributes(Map.of("provider", "anthropic", "budget", 1024))
                .toolExecutionRequests(List.of(ToolExecutionRequest.builder().id("c1").name("lookup")
                        .arguments("{}").build()))
                .build();

        WireMessage wire = overTheWire(WireMapping.toWire(message));
        assertThat(wire.text()).as("flat view for readers without parts").isEqualTo("the answer");
        assertThat(wire.toolCalls()).hasSize(1);
        assertThat(wire.parts()).extracting(WirePart::kind)
                .containsExactly(WirePart.REASONING, WirePart.TEXT, WirePart.TOOL_CALL);
        assertThat(wire.parts().get(0).attributes()).containsEntry("provider", "anthropic")
                .containsEntry("budget", "1024");

        AiMessage back = (AiMessage) WireMapping.fromWire(wire);
        assertThat(back.thinking()).isEqualTo("think first");
        assertThat(back.text()).isEqualTo("the answer");
        assertThat(back.attributes()).containsEntry("provider", "anthropic");
        assertThat(back.toolExecutionRequests()).hasSize(1);
    }

    @Test
    void aSpringReasoningPartsSignatureSurvivesALangChain4jHop() {
        WirePayload signature = new WirePayload("anthropic", "signature", "sig-1");
        WireMessage spring = new WireMessage("assistant", "the answer", List.of(), List.of(), List.of(), Map.of(),
                List.of(new WirePart(WirePart.REASONING, "think first", "in short", null, null, null, signature,
                                Map.of("provider", "anthropic"), null, null),
                        new WirePart(WirePart.TEXT, "the answer", null, null, null, null, null, Map.of(), null,
                                null)));

        AiMessage hop = (AiMessage) WireMapping.fromWire(overTheWire(spring));
        assertThat(hop.thinking()).isEqualTo("think first");
        assertThat(hop.attributes()).containsEntry(WireMapping.PAYLOAD_PREFIX + "anthropic.signature", "sig-1");

        WireMessage onward = overTheWire(WireMapping.toWire(hop));
        WirePart reasoning = onward.parts().get(0);
        assertThat(reasoning.kind()).isEqualTo(WirePart.REASONING);
        assertThat(reasoning.text()).isEqualTo("think first");
        assertThat(reasoning.summary()).isEqualTo("in short");
        assertThat(reasoning.payload()).isEqualTo(signature);
        assertThat(reasoning.attributes()).isEqualTo(Map.of("provider", "anthropic"));
    }

    @Test
    void aResponseWithReasoningComesBackWhole() {
        WireMessage output = new WireMessage("assistant", "done", List.of(), List.of(), List.of(), Map.of(),
                List.of(new WirePart(WirePart.REASONING, null, null, null, null, null,
                                new WirePayload("openai", "encrypted_content", "blob"), Map.of(), null, null),
                        new WirePart(WirePart.TEXT, "done", null, null, null, null, null, Map.of(), null, null)));
        ChatResponse response = WireMapping.toResponse(List.of(new WireGeneration(output, "STOP")), null, "m", "r");
        assertThat(response.aiMessage().text()).isEqualTo("done");
        assertThat(response.aiMessage().attributes())
                .containsEntry(WireMapping.PAYLOAD_PREFIX + "openai.encrypted_content", "blob");
    }

    @Test
    void aToolResultKeepsItsErrorFlagAndMedia() {
        String png = Base64.getEncoder().encodeToString(new byte[] {7, 3, 1});
        ToolExecutionResultMessage tool = ToolExecutionResultMessage.builder().id("c1").toolName("fares")
                .contents(List.of(TextContent.from("the fare service timed out"),
                        ImageContent.from(Image.builder().mimeType("image/png").base64Data(png).build())))
                .isError(true).build();

        WireMessage wire = overTheWire(WireMapping.toWire(tool));
        assertThat(wire.toolResponses().get(0).isError()).isTrue();
        assertThat(wire.toolResponses().get(0).responseData()).isEqualTo("the fare service timed out");
        assertThat(wire.toolResponses().get(0).content()).extracting(WirePart::kind)
                .containsExactly(WirePart.TEXT, WirePart.MEDIA);
        WireMedia chart = wire.toolResponses().get(0).content().get(1).media();
        assertThat(chart.data()).containsExactly(7, 3, 1);

        ToolExecutionResultMessage back = (ToolExecutionResultMessage) WireMapping.fromWire(wire);
        assertThat(back.isError()).isTrue();
        assertThat(back.contents()).hasSize(2);
        assertThat(((ImageContent) back.contents().get(1)).image().base64Data()).isEqualTo(png);

        WireMessage plain = WireMapping.toWire(ToolExecutionResultMessage.from("c2", "fares", "{\"fare\":88}"));
        assertThat(plain.toolResponses().get(0).content()).isEmpty();
        assertThat(plain.toolResponses().get(0).isError()).isFalse();
    }

    // ---------------------------------------------------------------- a user message's content order (§10.3)

    private static ImageContent png(String b64) {
        return ImageContent.from(Image.builder().base64Data(b64).mimeType("image/png").build());
    }

    @Test
    void aUserMessagesInterleavedContentsKeepTheirOrderAcrossTheWire() {
        String first = Base64.getEncoder().encodeToString(new byte[]{1, 2, 3});
        String second = Base64.getEncoder().encodeToString(new byte[]{4, 5, 6});
        dev.langchain4j.data.message.UserMessage asked = dev.langchain4j.data.message.UserMessage.from(List.of(
                png(first), TextContent.from("the platform before"), png(second), TextContent.from("and after")));

        WireMessage wire = WireMapping.toWire(asked);
        // The flat view a reader without parts takes is unchanged: the texts joined, then the media.
        assertThat(wire.text()).isEqualTo("the platform before\nand after");
        assertThat(wire.media()).hasSize(2);
        // The order rides in parts.
        assertThat(wire.parts()).extracting(WirePart::kind)
                .containsExactly(WirePart.MEDIA, WirePart.TEXT, WirePart.MEDIA, WirePart.TEXT);

        // Through the canonical bytes and back, the contents come back in their order.
        CborCodec codec = CborCodec.defaultCodec();
        WireMessage decoded = codec.fromBytes(codec.toBytes(wire), WireMessage.class);
        dev.langchain4j.data.message.UserMessage back =
                (dev.langchain4j.data.message.UserMessage) WireMapping.fromWire(decoded);
        assertThat(back.contents()).hasSize(4);
        assertThat(((ImageContent) back.contents().get(0)).image().base64Data()).isEqualTo(first);
        assertThat(((TextContent) back.contents().get(1)).text()).isEqualTo("the platform before");
        assertThat(((ImageContent) back.contents().get(2)).image().base64Data()).isEqualTo(second);
        assertThat(((TextContent) back.contents().get(3)).text()).isEqualTo("and after");
    }

    @Test
    void aUserMessageWhoseOrderTheFlatViewKeepsCarriesNoParts() {
        String image = Base64.getEncoder().encodeToString(new byte[]{7});
        assertThat(WireMapping.toWire(dev.langchain4j.data.message.UserMessage.from("just text")).parts()).isEmpty();
        WireMessage textThenImage = WireMapping.toWire(dev.langchain4j.data.message.UserMessage.from(List.of(
                TextContent.from("look"), png(image))));
        assertThat(textThenImage.parts()).as("text then media is what the flat view says").isEmpty();
        dev.langchain4j.data.message.UserMessage back =
                (dev.langchain4j.data.message.UserMessage) WireMapping.fromWire(textThenImage);
        assertThat(back.contents()).hasSize(2).first().isInstanceOf(TextContent.class);
    }
}
