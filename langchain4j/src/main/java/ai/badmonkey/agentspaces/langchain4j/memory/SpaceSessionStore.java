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
import ai.badmonkey.agentspaces.api.space.Space;
import ai.badmonkey.agentspaces.api.space.TakenEntry;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.langchain4j.model.WireMapping;
import ai.badmonkey.agentspaces.springai.model.wire.ConversationSnapshot;
import ai.badmonkey.agentspaces.springai.model.wire.SessionEventRecord;
import ai.badmonkey.agentspaces.springai.model.wire.SessionLock;
import ai.badmonkey.agentspaces.springai.model.wire.SessionRecord;
import ai.badmonkey.agentspaces.springai.model.wire.WireMessage;
import ai.badmonkey.agentspaces.springai.model.wire.WireToolResponse;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static ai.badmonkey.agentspaces.api.space.Matchers.eq;

/**
 * LangChain4j's {@link ChatMemoryStore} over the fleet's session log (srad/agentspaces-springai-agent.md SAA-M-06,
 * after spring-ai-2.md §11.4): the same {@link SessionRecord}, {@link SessionEventRecord} and {@link SessionLock}
 * records Spring AI's {@code SpaceSessionRepository} keeps, under the same lock protocol, so a Spring worker and a
 * LangChain4j worker can carry one conversation between them.
 *
 * <ul>
 *   <li>{@link #getMessages} answers the session's active view (the messages after the newest compaction boundary,
 *       with the ones it keeps), windowed to the newest {@code window} messages and widened to the start of their turn,
 *       so a tool request is never read without its results.</li>
 *   <li>{@link #updateMessages} appends what is new. LangChain4j hands back its whole window each time, older messages
 *       evicted; the store finds where the list overlaps the stored view and appends only what follows. A list that
 *       does not continue the stored view (a rewritten history) appends a compaction boundary and then the list, so
 *       the log never loses what was said.</li>
 *   <li>{@link #deleteMessages} removes the session and its log.</li>
 * </ul>
 *
 * <p>Until 0.9.0, a conversation with no session reads from F3's newest {@code ConversationSnapshot}, and its first
 * update writes those messages as the session's first events.
 */
public class SpaceSessionStore implements ChatMemoryStore {

    /** The strategy a boundary this store writes names. */
    public static final String REWRITE_STRATEGY = "langchain4j-rewrite";

    private static final int READ_LIMIT = 100_000;
    private static final Duration GRACE = Duration.ofMinutes(1);
    private static final Lease LOCK_LEASE = Lease.of(Duration.ofSeconds(30));
    private static final Lease RETIRE_LEASE = Lease.of(Duration.ofSeconds(30));
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Space space;
    private final Duration ttl;
    private final int window;
    private final String agentName;
    private final Duration lockWait;
    private final ReentrantLock[] stripes = new ReentrantLock[64];

    /**
     * Creates the store.
     *
     * @param space     the space that holds the sessions
     * @param ttl       a new session's time to live
     * @param window    the newest messages {@link #getMessages} answers, widened to whole turns; 0 = all
     * @param agentName the agent a new session is labelled with ({@code agentName}) when no take is being worked, or
     *                  null
     */
    public SpaceSessionStore(Space space, Duration ttl, int window, String agentName) {
        this.space = Objects.requireNonNull(space, "space");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        if (window < 0) {
            throw new IllegalArgumentException("window must not be negative");
        }
        this.window = window;
        this.agentName = agentName;
        this.lockWait = Duration.ofSeconds(10);
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new ReentrantLock();
        }
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        String id = id(memoryId);
        List<SessionEventRecord> view = activeView(events(id));
        if (view.isEmpty() && record(id).isEmpty()) {
            return snapshot(id).map(s -> WireMapping.fromWire(s.messages())).orElse(List.of());
        }
        return messages(windowed(view));
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        String id = id(memoryId);
        local(id, () -> {
            boolean created = false;
            if (record(id).isEmpty()) {
                create(id);
                created = true;
            }
            TakenEntry<SessionLock> lock = takeLock(id);
            SessionLock head = lock.entry();
            try {
                head = append(id, head, messages);
            } finally {
                space.complete(lock, head, lease(record(id).orElse(null)));
            }
            if (created) {
                retire(Template.of(ConversationSnapshot.class).where("conversationId", eq(id)));
            }
            return null;
        });
    }

    @Override
    public void deleteMessages(Object memoryId) {
        String id = id(memoryId);
        local(id, () -> {
            if (record(id).isEmpty()) {
                retire(Template.of(ConversationSnapshot.class).where("conversationId", eq(id)));
                return null;
            }
            TakenEntry<SessionLock> lock = takeLock(id);
            retire(Template.of(SessionEventRecord.class).where("sessionId", eq(id)));
            retire(Template.of(SessionRecord.class).where("sessionId", eq(id)));
            space.complete(lock);
            return null;
        });
    }

    /** The session's events in log order. */
    public List<SessionEventRecord> events(String sessionId) {
        List<SessionEventRecord> events = new ArrayList<>(space.readAll(
                Template.of(SessionEventRecord.class).where("sessionId", eq(sessionId)), READ_LIMIT));
        events.sort(Comparator.comparingLong(SessionEventRecord::seq));
        return events;
    }

    // ---------------------------------------------------------------- the diff

    private SessionLock append(String id, SessionLock head, List<ChatMessage> messages) {
        List<String> stored = keys(messages(windowed(activeView(events(id)))));
        List<String> incoming = keys(messages);
        int from = overlap(stored, incoming);
        if (from < 0 && !stored.isEmpty() && !incoming.isEmpty() && incoming.get(0).startsWith("system|")
                && stored.get(0).equals(incoming.get(0))) {
            // LangChain4j keeps the system message first while it evicts the rest of the window
            int rest = overlap(stored.subList(1, stored.size()), incoming.subList(1, incoming.size()));
            from = rest < 0 ? -1 : rest + 1;
        }
        List<ChatMessage> fresh;
        long seq = head.seq();
        long version = head.version();
        Lease lease = lease(record(id).orElse(null));
        if (from >= 0) {
            fresh = messages.subList(from, messages.size());
        } else {
            // a rewritten history: a boundary that keeps nothing before it, then the whole list
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("pinnedEventIds", "[]");
            payload.put("summaryEventIds", "[]");
            payload.put("preservedEventIds", "[]");
            payload.put("coveredEventCount", String.valueOf(stored.size()));
            payload.put("tokensEstimatedSaved", "0");
            payload.put("strategy", json(REWRITE_STRATEGY));
            space.write(new SessionEventRecord(UUID.randomUUID().toString(), id, ++seq, version + 1, Instant.now(),
                    "COMPACTION", "", "", null, payload, Map.of(), false), lease);
            fresh = messages;
        }
        if (fresh.isEmpty() && from >= 0) {
            return head;
        }
        version++;
        for (ChatMessage message : fresh) {
            WireMessage wire = WireMapping.toWire(message);
            space.write(new SessionEventRecord(UUID.randomUUID().toString(), id, ++seq, version, Instant.now(),
                    "MESSAGE", messageType(wire.role()), wire.text(), wire, Map.of(), Map.of(), false), lease);
        }
        return new SessionLock(id, seq, version);
    }

    /**
     * Where {@code incoming} continues {@code stored}: the index in {@code incoming} after the longest prefix of it
     * that is a suffix of {@code stored} ({@code incoming.size()} when nothing is new); -1 when it does not continue a
     * non-empty stored view.
     */
    static int overlap(List<String> stored, List<String> incoming) {
        if (stored.isEmpty()) {
            return 0;
        }
        for (int k = 0; k < stored.size(); k++) {
            int length = stored.size() - k;
            if (length <= incoming.size() && stored.subList(k, stored.size()).equals(incoming.subList(0, length))) {
                return length;
            }
        }
        return -1;
    }

    /** A message as a comparable key: what the wire carries of it. */
    private static List<String> keys(List<ChatMessage> messages) {
        List<String> keys = new ArrayList<>();
        for (ChatMessage message : messages) {
            WireMessage wire = WireMapping.toWire(message);
            StringBuilder key = new StringBuilder(wire.role()).append('|').append(wire.text() == null ? "" : wire.text());
            wire.toolCalls().forEach(c -> key.append("|call:").append(c.id()).append(':').append(c.name())
                    .append(':').append(c.arguments()));
            wire.toolResponses().forEach(r -> key.append("|result:").append(r.id()).append(':').append(r.name())
                    .append(':').append(r.responseData()));
            wire.media().forEach(m -> key.append("|media:").append(m.mimeType()).append(':')
                    .append(m.url() != null ? m.url() : java.util.Arrays.hashCode(m.data())));
            keys.add(key.toString());
        }
        return keys;
    }

    // ---------------------------------------------------------------- the view

    /** The messages of the active view: after the newest boundary, with the events it keeps. */
    List<SessionEventRecord> activeView(List<SessionEventRecord> log) {
        int boundary = -1;
        for (int i = log.size() - 1; i >= 0; i--) {
            if ("COMPACTION".equals(log.get(i).type())) {
                boundary = i;
                break;
            }
        }
        List<SessionEventRecord> view = new ArrayList<>();
        if (boundary < 0) {
            view.addAll(log);
        } else {
            Map<String, SessionEventRecord> byId = new LinkedHashMap<>();
            log.forEach(e -> byId.putIfAbsent(e.eventId(), e));
            Set<String> placed = new HashSet<>();
            Map<String, String> payload = log.get(boundary).payload();
            for (String key : List.of("pinnedEventIds", "summaryEventIds", "preservedEventIds")) {
                for (String eventId : ids(payload.get(key))) {
                    SessionEventRecord event = byId.get(eventId);
                    if (event != null && placed.add(eventId)) {
                        view.add(event);
                    }
                }
            }
            for (int i = boundary + 1; i < log.size(); i++) {
                if (placed.add(log.get(i).eventId())) {
                    view.add(log.get(i));
                }
            }
        }
        return view.stream().filter(e -> "MESSAGE".equals(e.type()) && e.message() != null).toList();
    }

    /** The newest {@code window} events, widened back to the start of their turn. */
    private List<SessionEventRecord> windowed(List<SessionEventRecord> view) {
        if (window == 0 || view.size() <= window) {
            return view;
        }
        int from = view.size() - window;
        if (!"USER".equals(view.get(from).messageType())) {
            for (int i = from - 1; i >= 0; i--) {
                if ("USER".equals(view.get(i).messageType())) {
                    from = i;
                    break;
                }
            }
        }
        return view.subList(from, view.size());
    }

    /** Events as LangChain4j messages; a tool event with several results is one message per result. */
    private static List<ChatMessage> messages(List<SessionEventRecord> events) {
        List<ChatMessage> out = new ArrayList<>();
        for (SessionEventRecord event : events) {
            WireMessage message = event.message();
            if ("tool".equals(message.role()) && message.toolResponses().size() > 1) {
                for (WireToolResponse response : message.toolResponses()) {
                    out.add(WireMapping.fromWire(new WireMessage("tool", null, List.of(), List.of(response),
                            List.of(), message.metadata())));
                }
            } else {
                out.add(WireMapping.fromWire(message));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- internals

    private void create(String id) {
        Instant now = Instant.now();
        // labelled like Spring's sessions: the agent working the take, and the take (FleetSessionAdvisors)
        Map<String, String> metadata = new LinkedHashMap<>();
        Optional<ai.badmonkey.agentspaces.agent.TakeContext> take = ai.badmonkey.agentspaces.agent.TakeContext.current();
        String agent = take.map(t -> t.agent().encoded()).orElse(agentName);
        if (agent != null) {
            metadata.put("agentName", json(agent));
        }
        take.ifPresent(t -> metadata.put("agentspaces.take", json(t.entryId().value())));
        SessionRecord record = new SessionRecord(id, now, now.plus(ttl), metadata);
        Lease lease = lease(record);
        space.write(record, lease);
        space.write(new SessionLock(id, 0, 0), lease);
    }

    private Optional<SessionRecord> record(String id) {
        return space.readAll(Template.of(SessionRecord.class).where("sessionId", eq(id)), READ_LIMIT).stream()
                .min(Comparator.comparing(SessionRecord::createdAt));
    }

    @SuppressWarnings("deprecation")
    private Optional<ConversationSnapshot> snapshot(String id) {
        return space.readAll(Template.of(ConversationSnapshot.class).where("conversationId", eq(id)), READ_LIMIT)
                .stream().max(Comparator.comparingLong(ConversationSnapshot::version));
    }

    private TakenEntry<SessionLock> takeLock(String id) {
        return space.take(Template.of(SessionLock.class).where("sessionId", eq(id)), LOCK_LEASE, lockWait)
                .orElseThrow(() -> new IllegalStateException("session " + id
                        + " is busy: its lock was not free within " + lockWait));
    }

    private void retire(Template<?> template) {
        while (true) {
            Optional<? extends TakenEntry<?>> taken = space.take(template, RETIRE_LEASE, Duration.ZERO);
            if (taken.isEmpty()) {
                return;
            }
            space.complete(taken.get());
        }
    }

    private Lease lease(SessionRecord record) {
        if (record == null || record.expiresAt() == null) {
            return Lease.of(ttl);
        }
        Duration left = Duration.between(Instant.now(), record.expiresAt());
        return Lease.of((left.isNegative() ? Duration.ZERO : left).plus(GRACE));
    }

    private <R> R local(String id, Supplier<R> body) {
        ReentrantLock stripe = stripes[Math.floorMod(id.hashCode(), stripes.length)];
        stripe.lock();
        try {
            return body.get();
        } finally {
            stripe.unlock();
        }
    }

    private static String messageType(String role) {
        return switch (role) {
            case "assistant" -> "ASSISTANT";
            case "system" -> "SYSTEM";
            case "tool" -> "TOOL";
            default -> "USER";
        };
    }

    private static List<String> ids(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.of(JSON.readValue(json, String[].class));
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private static String json(String text) {
        try {
            return JSON.writeValueAsString(text);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String id(Object memoryId) {
        return String.valueOf(Objects.requireNonNull(memoryId, "memoryId"));
    }
}
