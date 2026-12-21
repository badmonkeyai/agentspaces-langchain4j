# Warranted groups

Written for: LangChain4j developers who build with agentspaces-langchain4j.

A warranted group roots every right at its founder's key. The founder signs the group's founding. A signed role book
names the group's roles and what each may do, and signed grants give roles to peers. Both live in the reserved
`warrants` space, and every replica judges each write and take against them. A peer that does not speak warrants is
not admitted.

The protocol is the core's (srad/authorization.md). `FleetRuntime` builds the group with the Spring starter's own code,
so a warranted group works the same in plain Java, on Micronaut and on Spring.

## Join one

```yaml
agentspaces:
  groups:
    - name: refunds
      founding-document: ${REFUNDS_FOUNDING}   # base64 CBOR of the founder's signed founding
      authz:
        mode: warrants
        grant: env:REFUNDS_GRANT               # optional: this peer's own grants (or file:<path>)
        default-posture: open                  # read on the founder's peer only, for the first role book
      spaces:
        - name: desk
```

```java
FleetRuntime runtime = FleetRuntime.builder(PropertiesLoader.yaml(Path.of("agentspaces.yaml")))
        .identity(myKey)                                  // the founder's key, on the founder's peer
        .grantSource(group -> List.of(loadSignedGrant(group)))   // optional: grants the application holds
        .start();
```

- `founding-document` replaces `founding`. A group founded from a text cannot be warranted, and the runtime refuses
  it, because only a signed founding roots the rights.
- `default-posture` decides what an ordinary member may do in a space: `open` lets it take entries other peers wrote,
  `guarded` (the default) only its own, and `closed` nothing. Workers that take shared tasks need `open`.
- Grant sources are asked before the group is joined, after `authz.grant`, in the order they were added.

## Read and change the warrants

`runtime.spaces().group("refunds").warrants()` holds the group's warrants. It is empty in a group that is not warranted.

- `roles(agent)`: the roles an agent holds now.
- `book()`: the role book.
- On an officer's peer (the founder is the first):
  - `writeBook(...)` names custom roles and space postures.
  - `grant(subject, roles, lifetime)` gives roles to a peer.

## Approvals by role

With `agentspaces.rules.gate: true`, a rule that needs a person can name a role, `role:refund-lead`, instead of a desk.
A peer that holds the role writes the entry itself and needs no approval. Anyone else's entry needs a holder's signed
decision, bound to that entry and used once (srad/springai-callback-updates.md §10.16). Only the group's warrants prove
a role, so outside a warranted group such a rule refuses.

`FleetRuntimeWarrantsTest` shows a founder, a member holding a custom role, and a grant source's grant counted by the
founder. The model desk example (`agentspaces-example-apps/model-desk`, `./run-demo.sh --approve-by-role`) runs its
plain peers this way.
