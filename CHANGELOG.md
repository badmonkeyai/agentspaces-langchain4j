# agentspaces-langchain4j changelog

What changed in the plain-Java runtime and the LangChain4j integration, newest first. The Java core's history is in `docs/dvit/CHANGELOG.md` of the AgentSpaces workspace.

## Unreleased: 0.8.0

- **`fetch_fleet_data` checks typed results by default (srad/a2ui-remix.md §6.8, Phase C decision 2).** As in Spring AI: schema cards resolved through the group's discovery, `SchemaCards.check` applied, a result that fails refused (`untrusted-result`) and an item that fails left out. `DiscoveryTools.withCheckSchemas(false)` (key `discovery-tools.check-schemas`) opts out.
- **`fetch_fleet_data` reads typed items (SPEC §6.1a; srad/a2ui-remix.md §10.11).** As in Spring AI: a card that lists `items` in `results` is read typed from its issuer (`FleetDiscoveryTools.preferItems`), and the tool returns `schema` and `items`. `DiscoveryToolsTest` serves a declared `@AssetQuery(typed = true)` source across two fleet runtimes.
- `CrossJvmInteropTest` gains a reasoning case: a model in the worker JVM thinks and signs, and the signature crosses into the orchestrator JVM and back on the next turn.

- **A user message's content order crosses the wire** (spring-ai-2.md §10.3): contents the flat view would misorder (a second text, or a text after an image) also travel as ordered text and media parts, and come back in that order.

- **Message parts (W2, spring-ai-2.md §10.3).** `WireMapping` carries `AiMessage.thinking()` and `attributes()` as a reasoning part beside text and tool-call parts, and keeps a reasoning part's opaque provider payload in attributes (`agentspaces.payload.<provider>.<kind>`) and its summary (`agentspaces.reasoning.summary`), so a LangChain4j hop returns a Spring peer's signature intact. Tool results keep `isError` and their text and media contents. The model server streams `onPartialThinking` as partial reasoning parts and answers with the whole message's parts; the streaming client calls `onPartialThinking` and puts the reasoning on the completed response. `GroovyInteropTest` shows Groovy code on the fleet model and the session log through this library.
The build reads 0.8.0-SNAPSHOT.

- **Session memory.** `memory` keeps conversations in the fleet's session log, the one Spring AI peers keep (`SpaceSessionStore`, over `SessionRecord`, `SessionEventRecord` and `SessionLock` of `agentspaces-model-wire`), so a Spring worker and a LangChain4j worker can carry one conversation. LangChain4j's evicting window never shortens the log; a rewritten history appends a compaction boundary; a Spring tool message with several results reads as one message per result. A 0.7.0 conversation is read once from its snapshot and written as events. `LangChain4jFleet.sessionStore()` is new; `memoryStore()` (the snapshot store) is deprecated for removal in 0.9.0, and `FleetChatMemoryProvider` takes any `ChatMemoryStore`.
- **Provider extras** in a fleet model request (`WireOptions.extra`, 0.8.0) are not applied by this runtime's model server yet; it warns once per key.
- **Usage records say more.** `FleetUsageListener` fills the 0.8.0 `ModelUsage` fields: the requested model, the prompt-cache read and write tokens (read from LangChain4j's Anthropic and OpenAI usage types by accessor name, 0 for others), the requester a fleet model service call was for (the model server binds it, `UsageAttribution`), the take's run, the call's duration and the provider's response id. `FleetUsage` totals carry the cache counts (`srad/agentspaces-springai-agent.md` §10.5).

- LangChain4j 1.24.1 (decision models, `DecisionScoringModel`). The `langchain4j-1.20` profile verifies the 1.20 line the Micronaut 5.2 platform resolves; the old `langchain4j-1.22` profile is gone.
- Fleet scoring: `FleetScoringModel` is a LangChain4j `ScoringModel` whose scorer runs on another peer, for `ReRankingContentAggregator`. Batches of `maxSegmentsPerRequest` go out at once; each batch tries an ordered model list and falls back on an error, a timeout, or a model no peer offers. `ScoringServer` serves any `ScoringModel` under a fleet name with a renewed take lease and a standing `ScoringOffer`. `LangChain4jFleet.scoringModel(...)` and `scoringServer(...)`. Example: `agentspaces-example-apps/decision-rerank`.
- Bootstrap parity: global/per-group bootstrap configuration uses the shared framework-free chain, with custom locator/factory/DNS injection and core-managed recovery.

## 0.7.0 (released 2026-11-28)

Released to Maven Central on 2026-11-28. Work since the 0.6.0 release; the build reads 0.7.0.

- **Loop health.** `FleetRuntime.loopHealth()` and `onLoopHealth(Consumer)`. A host with no health probe can set `agentspaces.watchdog.escalation: exit`.
- **One time source.** `FleetScheduler.withTime(TimeSource)` runs every task as a one-shot on the node's time source; `scheduleAtFixedRate` keeps its name and re-arms after each run. `FleetContext.time()` is new, and a `TimeSource` passed to `FleetRuntime.builder().clock(..)` becomes the node's clock. Expert-override keys bind in bracket, environment or dotted form. `docs/what-each-feature-gives-you.md`, "Time, refresh and loop health (0.7.0)", has the detail.
- **The rules gate outside Spring.** With `agentspaces.rules.gate: true`, `FleetRuntime.Gates` attaches one `ConstraintGate` per group over the rules space, installs it in the binder, and sets the `rules.gate` group hint.
- **The replication keys.** `agentspaces.gossip.*` and `agentspaces.space.*` reach the node, and a misspelt one refuses start (`docs/a-peer-in-plain-java.md`).
