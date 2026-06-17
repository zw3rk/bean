---
type: ADR
title: "ADR-0007 — Node-to-client (N2C): be the node `cardano-cli` talks to"
---

# ADR-0007 — Node-to-client (N2C): be the node `cardano-cli` talks to

- **Status:** Accepted (implemented) — M4 complete; the M4.5 gate passed 2026-06-09 (a
  stock cardano-cli registered the BEAN pool through bean's socket). Built staged:
  LocalTxSubmission first, then LocalStateQuery / LocalChainSync / LocalTxMonitor.
- **Date:** 2026-06-08
- **Related:** `lode/research/ouroboros-network/node-to-client.md` (the N2C digest);
  CLAUDE.md §Milestones (M4); the consumer this unblocks —
  `lode/runbooks/preview-spo-production.md`; the N2N digests
  [mini-protocols.md](../research/ouroboros-network/mini-protocols.md),
  [handshake.md](../research/ouroboros-network/handshake.md),
  [mux-wire-format.md](../research/ouroboros-network/mux-wire-format.md).

## Context

We have a complete **node-to-node (N2N)** stack (M1–M3.5): mux, handshake, chain-sync,
block-fetch, keep-alive, TxSubmission2, a validating mempool, and forging that a stock
cardano-node adopts byte-for-byte. What we do **not** have is the *client-facing* side.

Local clients — `cardano-cli`, `cardano-db-sync`, wallets — talk to a node over its
local **Unix-domain socket** (`CARDANO_NODE_SOCKET_PATH`) using **node-to-client (N2C)**:
a separate protocol suite from N2N with a different transport (AF_UNIX, not TCP), a
different handshake version table, and different mini-protocol ids. None of it exists in
cardano-bean (verified: no `LocalTxSubmission`/`LocalStateQuery`; the mux bearer is
TCP-only).

The immediate driver: the Preview SPO-registration runbook depends on a **stock
cardano-node** synced to Preview purely to *query and submit* (its §0/Path A). If
cardano-bean spoke N2C, `cardano-cli … --socket-path <bean.sock>` could drive **our**
node — letting cardano-bean **self-register its own pool**, removing the stock-node
dependency and dogfooding the whole stack end-to-end.

Rules in play: **rule 3** (mirror the reference wire semantics exactly — N2C is byte-exact
or `cardano-cli` rejects it); **rule 5** (talk to real software — here the real
`cardano-cli`); **rules 4/8** (±tests — here golden vectors captured from a live
`node.socket`, not hand-rolled).

## Decision

We will implement N2C as **milestone M4** — "be the node `cardano-cli` talks to" — built
on the existing mux + CBOR + mempool, **staged smallest-useful-first**:

1. **M4.1 transport + handshake.** A Unix-domain-socket listener
   (`ServerSocketChannel.open(StandardProtocolFamily.UNIX)` bound to a
   `UnixDomainSocketAddress`, JDK ≥16) whose channel streams feed the existing `Mux`
   (SDU framing is identical to N2N); the **N2C handshake** (mini-protocol 0 — same
   propose/accept/refuse shape as N2N, but the NodeToClient version table and
   `networkMagic`-only versionData).
2. **M4.2 LocalTxSubmission** (mux id 6) — the direct path to the goal:
   `cardano-cli transaction submit` → phase-1 validate → admit to the mempool → diffuse
   over the existing TxSubmission2. Pairs with the runbook's `build-raw`/Blockfrost
   *build* path, so submit works before any query plumbing exists.
3. **M4.3 LocalStateQuery** (mux id 7) — incrementally, **by query type**:
   current-era, system-start, protocol-parameters, UTxO-by-address, chain tip — enough
   for `cardano-cli transaction build` and the `query` commands the runbook uses. The
   long pole: each query is its own CBOR encoding and `build` fires a version-sensitive
   sequence; capture from a live socket.
4. **M4.4 (optional)** LocalChainSync (id 5) + LocalTxMonitor (id 9) — db-sync-style
   clients and mempool inspection. Not needed for SPO registration.
5. **M4.5 gate** — register the Preview pool **entirely through cardano-bean's socket**.
   The inverse of the M3.5 gate (there, a stock node adopted *our* blocks; here, a stock
   `cardano-cli` drives *our* node).

Acceptance per sub-milestone is **golden vectors captured from a live `cardano-node`
socket** (rules 3/4/8), the way the N2N handshake/chain-sync vectors were captured.

## Consequences

- **Unblocks self-hosting:** the SPO runbook gains a "Path C — via cardano-bean" once
  M4.2 lands (submit), and is fully self-hosted once M4.3 covers build + query; the stock
  node becomes optional rather than required.
- **New native surface, contained:** Unix sockets via NIO — read/write still flows
  through the mux, so `--enable-native-access` confinement (ADR-0008) is unchanged.
- **LocalStateQuery is a deliberately partial surface:** we implement only the queries
  our clients actually issue and grow the set on demand, not the whole HardFork query
  GADT. Documented as partial so we don't mistake it for complete.
- **Independent of off-heap (ADR-0006):** M4 and the storage off-heap work proceed in
  parallel; neither blocks the other. M4 precedes M5 (Plutus phase-2) and M6
  (Preprod → Mainnet).
- **Risk:** N2C is byte-exact against `cardano-cli`'s expectations and version-sensitive;
  the LocalStateQuery query sequence for `transaction build` is the most likely place to
  get subtly wrong — hence capture-from-live vectors rather than spec-only implementation.

## Alternatives considered

- **Keep depending on a stock cardano-node for client ops.** Works today (the runbook's
  Path A), cheapest — but cardano-bean is then not self-sufficient: it can follow,
  validate, and forge, yet cannot be *driven* by standard tooling. Rejected as the end
  state; fine as the documented interim.
- **Lean on Blockfrost for query/submit (runbook Path B).** Already provided as the
  no-node path, but it is a third-party HTTP dependency, not the node's own interface, and
  doesn't make cardano-bean a node clients can talk to. Complementary, not a substitute.
- **Implement the full LocalStateQuery surface up front.** Correct but large and
  version-sensitive; it would block the useful `submit` path behind months of query
  plumbing. Rejected in favour of LocalTxSubmission-first staging.
