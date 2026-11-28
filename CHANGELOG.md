# agentspaces-langchain4j changelog

What changed in the plain-Java runtime and the LangChain4j integration, newest first. The Java core's history is in `docs/dvit/CHANGELOG.md` of the AgentSpaces workspace.

## 0.7.0 (released 2026-11-28)

Released to Maven Central on 2026-11-28. Work since the 0.6.0 release; the build reads 0.7.0.

- **Loop health.** `FleetRuntime.loopHealth()` and `onLoopHealth(Consumer)`. A host with no health probe can set `agentspaces.watchdog.escalation: exit`.
- **One time source.** `FleetScheduler.withTime(TimeSource)` runs every task as a one-shot on the node's time source; `scheduleAtFixedRate` keeps its name and re-arms after each run. `FleetContext.time()` is new, and a `TimeSource` passed to `FleetRuntime.builder().clock(..)` becomes the node's clock. Expert-override keys bind in bracket, environment or dotted form. `docs/what-each-feature-gives-you.md`, "Time, refresh and loop health (0.7.0)", has the detail.
- **The rules gate outside Spring.** With `agentspaces.rules.gate: true`, `FleetRuntime.Gates` attaches one `ConstraintGate` per group over the rules space, installs it in the binder, and sets the `rules.gate` group hint.
- **The replication keys.** `agentspaces.gossip.*` and `agentspaces.space.*` reach the node, and a misspelt one refuses start (`docs/a-peer-in-plain-java.md`).
