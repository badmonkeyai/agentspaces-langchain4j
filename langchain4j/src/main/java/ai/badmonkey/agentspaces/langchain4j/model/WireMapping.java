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

import ai.badmonkey.agentspaces.springai.model.wire.WireGeneration;
import ai.badmonkey.agentspaces.springai.model.wire.WireMedia;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import ai.badmonkey.agentspaces.springai.model.wire.WireOptions;
import ai.badmonkey.agentspaces.springai.model.wire.WirePart;
import ai.badmonkey.agentspaces.springai.model.wire.WirePayload;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolCall;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolDefinition;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolResponse;
import ai.badmonkey.agentspaces.springai.model.wire.WireUsage;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import ai.badmonkey.agentspaces.langchain4j.tools.JsonSchemas;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * LangChain4j messages, parameters, tools, and responses to the wire records
 * and back, with the Spring AI module's conventions: roles {@code system},
 * {@code user}, {@code assistant}, {@code tool}; tool calls of type
 * {@code function}; finish reasons as Spring's strings ({@code STOP},
 * {@code TOOL_CALLS}, {@code LENGTH}, ...); media inline as bytes or by URL.
 */
public final class WireMapping {

    private static final ObjectMapper JSON = new ObjectMapper();

    private WireMapping() {
    }

    // ---------------------------------------------------------------- messages

    public static WireMessage toWire(ChatMessage message) {
        return switch (message) {
            case SystemMessage system -> new WireMessage("system", system.text(), List.of(), List.of(),
                    List.of(), Map.of());
            case UserMessage user -> user(user);
            case AiMessage ai -> assistant(ai);
            case ToolExecutionResultMessage tool -> new WireMessage("tool", null, List.of(),
                    List.of(toolResponse(tool)), List.of(), Map.of());
            default -> new WireMessage(message.type().name().toLowerCase(), String.valueOf(message),
                    List.of(), List.of(), List.of(), Map.of());
        };
    }

    public static ChatMessage fromWire(WireMessage message) {
        return switch (message.role()) {
            case "system" -> SystemMessage.from(text(message));
            case "assistant" -> {
                AiMessage.Builder builder = AiMessage.builder().text(message.text() == null ? "" : message.text());
                if (!message.toolCalls().isEmpty()) {
                    builder.toolExecutionRequests(message.toolCalls().stream().map(c -> ToolExecutionRequest.builder()
                            .id(c.id()).name(c.name()).arguments(c.arguments()).build()).toList());
                }
                reasoning(builder, message.parts());
                yield builder.build();
            }
            case "tool" -> {
                WireToolResponse response = message.toolResponses().isEmpty()
                        ? new WireToolResponse(null, "", text(message)) : message.toolResponses().get(0);
                yield toolResult(response);
            }
            default -> {
                List<Content> ordered = userContents(message.parts());
                if (!ordered.isEmpty()) {
                    // the contents in their own order (spring-ai-2.md §10.3)
                    yield UserMessage.from(ordered);
                }
                if (message.media().isEmpty()) {
                    yield UserMessage.from(text(message));
                }
                List<Content> contents = new ArrayList<>();
                if (!text(message).isEmpty()) {
                    contents.add(TextContent.from(text(message)));
                }
                contents.addAll(fromWireMedia(message.media()));
                yield UserMessage.from(contents);
            }
        };
    }

    // ---------------------------------------------------------------- message parts (spring-ai-2.md §10.3)

    /**
     * The attribute key prefix under which a LangChain4j message keeps a reasoning part's opaque provider payload it has
     * no field for, as {@code agentspaces.payload.<provider>.<kind>}: a LangChain4j peer that only stores and forwards
     * returns it intact to a Spring peer.
     */
    public static final String PAYLOAD_PREFIX = "agentspaces.payload.";

    /** The attribute key of a reasoning part's summary. */
    public static final String SUMMARY = "agentspaces.reasoning.summary";

    /**
     * An assistant message: as before when it has no thinking and no attributes; otherwise its reasoning, text and
     * tool calls also travel as parts, in that order, as the Spring module writes them.
     */
    private static WireMessage assistant(AiMessage ai) {
        String text = ai.text() == null ? "" : ai.text();
        List<WireToolCall> calls = ai.hasToolExecutionRequests() ? ai.toolExecutionRequests().stream()
                .map(r -> new WireToolCall(r.id(), "function", r.name(), r.arguments())).toList() : List.of();
        Map<String, Object> attributes = ai.attributes() == null ? Map.of() : ai.attributes();
        boolean thinking = ai.thinking() != null && !ai.thinking().isEmpty();
        if (!thinking && attributes.isEmpty()) {
            return new WireMessage("assistant", text, calls, List.of(), List.of(), Map.of());
        }
        WirePayload payload = null;
        String summary = null;
        Map<String, String> plain = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            String key = entry.getKey();
            String value = stringOf(entry.getValue());
            if (key.startsWith(PAYLOAD_PREFIX)) {
                String[] providerKind = key.substring(PAYLOAD_PREFIX.length()).split("\\.", 2);
                if (providerKind.length == 2 && payload == null) {
                    payload = new WirePayload(providerKind[0], providerKind[1], value);
                }
            } else if (key.equals(SUMMARY)) {
                summary = value;
            } else {
                plain.put(key, value);
            }
        }
        List<WirePart> parts = new ArrayList<>();
        parts.add(new WirePart(WirePart.REASONING, thinking ? ai.thinking() : null, summary, null, null, null, payload,
                plain, null, null));
        if (!text.isEmpty()) {
            parts.add(new WirePart(WirePart.TEXT, text, null, null, null, null, null, Map.of(), null, null));
        }
        for (WireToolCall call : calls) {
            parts.add(new WirePart(WirePart.TOOL_CALL, null, null, call, null, null, null, Map.of(), null, null));
        }
        return new WireMessage("assistant", text, calls, List.of(), List.of(), Map.of(), parts);
    }

    /** Reasoning parts as LangChain4j's thinking and attributes (a payload under {@link #PAYLOAD_PREFIX}). */
    private static void reasoning(AiMessage.Builder builder, List<WirePart> parts) {
        StringBuilder thinking = new StringBuilder();
        Map<String, Object> attributes = new java.util.LinkedHashMap<>();
        boolean any = false;
        for (WirePart part : parts) {
            if (!WirePart.REASONING.equals(part.kind())) {
                continue;
            }
            any = true;
            if (!part.text().isEmpty()) {
                thinking.append(thinking.isEmpty() ? "" : "\n").append(part.text());
            }
            attributes.putAll(part.attributes());
            if (!part.summary().isEmpty()) {
                attributes.put(SUMMARY, part.summary());
            }
            if (part.payload() != null) {
                attributes.put(PAYLOAD_PREFIX + part.payload().provider() + "." + part.payload().kind(),
                        part.payload().data());
            }
        }
        if (any) {
            builder.thinking(thinking.isEmpty() ? null : thinking.toString()).attributes(attributes);
        }
    }

    /** A tool result with its error flag, and its contents as parts when one text would lose something. */
    private static WireToolResponse toolResponse(ToolExecutionResultMessage tool) {
        List<Content> contents = tool.contents() == null ? List.of() : tool.contents();
        boolean error = Boolean.TRUE.equals(tool.isError());
        if (contents.isEmpty()) {
            return new WireToolResponse(tool.id(), tool.toolName(), tool.text(), error, List.of());
        }
        StringBuilder data = new StringBuilder();
        for (Content content : contents) {
            if (content instanceof TextContent textContent) {
                data.append(textContent.text());
            }
        }
        boolean plain = contents.size() == 1 && contents.get(0) instanceof TextContent;
        List<WirePart> parts = new ArrayList<>();
        if (!plain) {
            for (Content content : contents) {
                if (content instanceof TextContent textContent) {
                    parts.add(new WirePart(WirePart.TEXT, textContent.text(), null, null, null, null, null, Map.of(),
                            null, null));
                } else {
                    for (WireMedia item : media(List.of(content))) {
                        parts.add(new WirePart(WirePart.MEDIA, null, null, null, null, item, null, Map.of(), null,
                                null));
                    }
                }
            }
        }
        return new WireToolResponse(tool.id(), tool.toolName(), data.toString(), error, parts);
    }

    private static ToolExecutionResultMessage toolResult(WireToolResponse response) {
        ToolExecutionResultMessage.Builder builder = ToolExecutionResultMessage.builder().id(response.id())
                .toolName(response.name()).isError(response.isError() ? Boolean.TRUE : null);
        if (response.content().isEmpty()) {
            return builder.text(response.responseData()).build();
        }
        List<Content> contents = new ArrayList<>();
        for (WirePart part : response.content()) {
            if (WirePart.TEXT.equals(part.kind())) {
                contents.add(TextContent.from(part.text()));
            } else if (WirePart.MEDIA.equals(part.kind()) && part.media() != null) {
                contents.addAll(fromWireMedia(List.of(part.media())));
            }
        }
        return builder.contents(contents).build();
    }

    private static String stringOf(Object value) {
        if (value == null || value instanceof String) {
            return value == null ? "" : (String) value;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (JacksonException e) {
            return String.valueOf(value);
        }
    }

    public static List<WireMessage> toWire(List<ChatMessage> messages) {
        return messages.stream().map(WireMapping::toWire).toList();
    }

    public static List<ChatMessage> fromWire(List<WireMessage> messages) {
        return messages.stream().map(WireMapping::fromWire).toList();
    }

    // ---------------------------------------------------------------- parameters and tools

    public static WireOptions toWire(ChatRequestParameters parameters) {
        if (parameters == null) {
            return null;
        }
        return new WireOptions(parameters.modelName(), parameters.temperature(), parameters.maxOutputTokens(),
                parameters.topP(), parameters.topK(), parameters.frequencyPenalty(),
                parameters.presencePenalty(), parameters.stopSequences());
    }

    public static List<WireToolDefinition> toolDefinitions(ChatRequest request) {
        List<ToolSpecification> specs = request.toolSpecifications();
        if (specs == null || specs.isEmpty()) {
            return List.of();
        }
        List<WireToolDefinition> out = new ArrayList<>();
        for (ToolSpecification spec : specs) {
            out.add(new WireToolDefinition(spec.name(), spec.description() == null ? "" : spec.description(),
                    schemaJson(spec.parameters())));
        }
        return out;
    }

    public static ChatRequest fromWire(List<WireMessage> messages, WireOptions options, String model,
                                       List<WireToolDefinition> tools) {
        var builder = ChatRequestParameters.builder().modelName(model);
        if (options != null) {
            builder.temperature(options.temperature()).maxOutputTokens(options.maxTokens())
                    .topP(options.topP()).topK(options.topK())
                    .frequencyPenalty(options.frequencyPenalty()).presencePenalty(options.presencePenalty());
            if (options.stopSequences() != null) {
                builder.stopSequences(options.stopSequences());
            }
        }
        if (!tools.isEmpty()) {
            List<ToolSpecification> specs = new ArrayList<>();
            for (WireToolDefinition tool : tools) {
                specs.add(ToolSpecification.builder().name(tool.name()).description(tool.description())
                        .parameters(schemaFromJson(tool.inputSchema())).build());
            }
            builder.toolSpecifications(specs);
        }
        return ChatRequest.builder().messages(fromWire(messages)).parameters(builder.build()).build();
    }

    // ---------------------------------------------------------------- responses

    public static List<WireGeneration> generations(ChatResponse response) {
        AiMessage message = response.aiMessage();
        return List.of(new WireGeneration(message == null ? null : toWire(message), finishReason(response.finishReason())));
    }

    public static WireUsage usage(ChatResponse response) {
        TokenUsage usage = response.tokenUsage();
        if (usage == null) {
            return null;
        }
        return new WireUsage(usage.inputTokenCount(), usage.outputTokenCount(), usage.totalTokenCount());
    }

    public static ChatResponse toResponse(List<WireGeneration> generations, WireUsage usage, String model, String id) {
        AiMessage message = AiMessage.from("");
        FinishReason finish = null;
        StringBuilder text = new StringBuilder();
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (WireGeneration generation : generations) {
            if (generation.output() != null) {
                if (generation.output().text() != null) {
                    text.append(generation.output().text());
                }
                for (WireToolCall call : generation.output().toolCalls()) {
                    calls.add(ToolExecutionRequest.builder().id(call.id()).name(call.name())
                            .arguments(call.arguments()).build());
                }
            }
            if (generation.finishReason() != null) {
                finish = finishReason(generation.finishReason());
            }
        }
        if (!generations.isEmpty()) {
            AiMessage.Builder builder = AiMessage.builder().text(text.toString());
            if (!calls.isEmpty()) {
                builder.toolExecutionRequests(calls);
            }
            List<WirePart> parts = new ArrayList<>();
            for (WireGeneration generation : generations) {
                if (generation.output() != null) {
                    parts.addAll(generation.output().parts());
                }
            }
            reasoning(builder, parts);
            message = builder.build();
        }
        ChatResponse.Builder builder = ChatResponse.builder().aiMessage(message).id(id);
        if (model != null && !model.isBlank()) {
            builder.modelName(model);
        }
        if (usage != null) {
            builder.tokenUsage(new TokenUsage(usage.promptTokens(), usage.completionTokens(), usage.totalTokens()));
        }
        if (finish != null) {
            builder.finishReason(finish);
        }
        return builder.build();
    }

    /** LangChain4j's finish reason as the Spring AI module writes it. */
    public static String finishReason(FinishReason reason) {
        if (reason == null) {
            return null;
        }
        return switch (reason) {
            case STOP -> "STOP";
            case LENGTH -> "LENGTH";
            case TOOL_EXECUTION -> "TOOL_CALLS";
            case CONTENT_FILTER -> "CONTENT_FILTER";
            default -> reason.name();
        };
    }

    public static FinishReason finishReason(String reason) {
        if (reason == null) {
            return null;
        }
        return switch (reason.toUpperCase()) {
            case "STOP", "END_TURN" -> FinishReason.STOP;
            case "LENGTH", "MAX_TOKENS" -> FinishReason.LENGTH;
            case "TOOL_CALLS", "TOOL_EXECUTION", "TOOL_USE", "FUNCTION_CALL" -> FinishReason.TOOL_EXECUTION;
            case "CONTENT_FILTER" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.OTHER;
        };
    }

    // ---------------------------------------------------------------- a user message's content order

    /**
     * A user message: its text joined and its media, the flat view every reader takes, and, when that view would lose
     * the contents' order (more than one text, or a text after a medium), the contents as ordered {@code text} and
     * {@code media} parts (spring-ai-2.md §10.3).
     */
    private static WireMessage user(UserMessage user) {
        Map<String, String> metadata = user.name() == null ? Map.of() : Map.of("name", user.name());
        List<WireMedia> media = media(user.contents());
        return new WireMessage("user", textOf(user), List.of(), List.of(), media, metadata,
                orderLost(user.contents()) ? userParts(user.contents()) : List.of());
    }

    /** Whether "the text, then the media" misstates the contents: a second text, or a text after a medium. */
    private static boolean orderLost(List<Content> contents) {
        int texts = 0;
        boolean mediaSeen = false;
        for (Content content : contents) {
            if (content instanceof TextContent) {
                texts++;
                if (mediaSeen || texts > 1) {
                    return true;
                }
            } else if (!media(List.of(content)).isEmpty()) {
                mediaSeen = true;
            }
        }
        return false;
    }

    private static List<WirePart> userParts(List<Content> contents) {
        List<WirePart> parts = new ArrayList<>();
        for (Content content : contents) {
            if (content instanceof TextContent text) {
                parts.add(new WirePart(WirePart.TEXT, text.text(), null, null, null, null, null, Map.of(), null, null));
            } else {
                for (WireMedia item : media(List.of(content))) {
                    parts.add(new WirePart(WirePart.MEDIA, null, null, null, null, item, null, Map.of(), null, null));
                }
            }
        }
        return parts;
    }

    /** A user message's contents from its ordered text and media parts; empty when it carries none. */
    private static List<Content> userContents(List<WirePart> parts) {
        List<Content> contents = new ArrayList<>();
        for (WirePart part : parts) {
            if (WirePart.TEXT.equals(part.kind())) {
                contents.add(TextContent.from(part.text()));
            } else if (WirePart.MEDIA.equals(part.kind()) && part.media() != null) {
                contents.addAll(fromWireMedia(List.of(part.media())));
            }
        }
        return contents;
    }

    // ---------------------------------------------------------------- internals

    /** The text parts of a user message joined; a text-only message is its single text. */
    public static String textOf(UserMessage user) {
        if (user.hasSingleText()) {
            return user.singleText();
        }
        StringBuilder text = new StringBuilder();
        for (Content content : user.contents()) {
            if (content instanceof TextContent part) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(part.text());
            }
        }
        return text.toString();
    }

    private static String text(WireMessage message) {
        return message.text() == null ? "" : message.text();
    }

    private static List<WireMedia> media(List<Content> contents) {
        List<WireMedia> out = new ArrayList<>();
        for (Content content : contents) {
            switch (content) {
                case ImageContent image -> out.add(media(image.image().mimeType(), image.image().base64Data(),
                        image.image().url()));
                case AudioContent audio -> out.add(media(audio.audio().mimeType(), audio.audio().base64Data(),
                        audio.audio().url()));
                case PdfFileContent pdf -> out.add(media(pdf.pdfFile().mimeType() == null ? "application/pdf"
                        : pdf.pdfFile().mimeType(), pdf.pdfFile().base64Data(), pdf.pdfFile().url()));
                default -> {
                    // text is carried by the message itself
                }
            }
        }
        return out;
    }

    private static WireMedia media(String mimeType, String base64, URI url) {
        if (base64 != null) {
            return new WireMedia(mimeType, null, Base64.getDecoder().decode(base64), null);
        }
        return new WireMedia(mimeType, null, null, url == null ? null : url.toString());
    }

    private static List<Content> fromWireMedia(List<WireMedia> media) {
        List<Content> out = new ArrayList<>();
        for (WireMedia item : media) {
            String mime = item.mimeType() == null ? "" : item.mimeType();
            String base64 = item.data() == null ? null : Base64.getEncoder().encodeToString(item.data());
            if (mime.startsWith("audio/")) {
                Audio.Builder audio = Audio.builder().mimeType(mime);
                out.add(AudioContent.from(base64 != null ? audio.base64Data(base64).build()
                        : audio.url(URI.create(item.url())).build()));
            } else if (mime.equals("application/pdf")) {
                PdfFile.Builder pdf = PdfFile.builder().mimeType(mime);
                out.add(PdfFileContent.from(base64 != null ? pdf.base64Data(base64).build()
                        : pdf.url(URI.create(item.url())).build()));
            } else {
                Image.Builder image = Image.builder().mimeType(mime);
                out.add(ImageContent.from(base64 != null ? image.base64Data(base64).build()
                        : image.url(URI.create(item.url())).build()));
            }
        }
        return out;
    }

    private static String schemaJson(JsonObjectSchema schema) {
        if (schema == null) {
            return "{\"type\":\"object\",\"properties\":{}}";
        }
        try {
            return JSON.writeValueAsString(JsonSchemas.toMap(schema));
        } catch (JacksonException e) {
            return "{\"type\":\"object\"}";
        }
    }

    private static JsonObjectSchema schemaFromJson(String json) {
        if (json == null || json.isBlank()) {
            return JsonObjectSchema.builder().build();
        }
        try {
            Map<String, Object> map = JSON.readValue(json, new TypeReference<Map<String, Object>>() { });
            return JsonSchemas.objectSchema(map);
        } catch (JacksonException e) {
            return JsonObjectSchema.builder().build();
        }
    }
}
