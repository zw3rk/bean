---
type: Research
title: "bean-index leios-index: two designs, reconciled into a learned design"
---

# bean-index leios-index: two designs, reconciled into a learned design

Two independent leios-index implementations exist: the **cardano-index team's** (on `master`)
and the **leios-m8 branch's** (deployed live on idx.kalxas.com). They were built in parallel
and — the key finding — **converged on nearly the same architecture**. This reconciles them
(rule 11) into a single "learned" design and settles the rebase blocker (which is canonical).

## Convergence (what both got right, independently)

- **Same data model:** EB (hash, slot, refCount, totalTxBytes, firstSeen), committee votes
  (voterId, sig), EB tx-refs (ordered hashes), per-EB decode-rate, on-chain RB cert footprints.
- **Same two-layer split:** off-chain EB/vote layer (retention-bounded, **not** k-rollback-coupled,
  opt-in `--leios`) + on-chain RB-cert layer (rollback-coupled, folds Dijkstra seg4/seg5).
- **Same wire seam:** a single `LeiosWireAdapter` is the only place `network-protocols` Leios
  types enter; storage records carry no wire type (clean re-pin at CDDL freeze).
- **Same query surface:** `queryLeios/{endorserBlocks,votes,voterParticipation,ebTxRefs,onchainCerts}`.
- **Same dedicated-connection follow rationale:** the relay withholds `LeiosNotify` on a
  chain-syncing link, so the EB follower must dial its own connection.
- **Same honesty disciplines:** certs stored opaque (raw bytes) until the cert CDDL freezes;
  decode-rate is a gated `decoded/total` tally that reports `0/N` on the synthetic prototype.

Two independent passes reaching the same shape is strong evidence the shape is right.

## Where they differ (and who wins each)

| Dimension | master (cardano-index) | leios-m8 | Learned pick |
|---|---|---|---|
| Storage abstraction | `LeiosIndex` **interface** (separate from `QueryIndex`) | concrete classes, write-side `LeiosEbSink` seam only | **master** — pluggable backend |
| Persistence | **`RocksDbLeiosIndex` (default)** + `InMemory`; 10 CFs, WriteBatch, schema-version marker, reopen-parity test | **in-memory only** (sidecar deliberately skipped) | **master** — warm restart, bounded heap |
| Wire | **CIP 4-protocol** (ids 16–19 Announce/BlockNotify/Fetch/Votes) — `PIN-AT-BUILD`, guessed ids, "re-pin before enabling live" | **demo wire** (DemoLeiosNotify 18 / DemoLeiosFetch 19) — what the live testnet speaks | **leios-m8 for live now**; master's CIP path for post-freeze |
| Live-proven | off-chain follower **not** proven vs the real testnet (guessed ids) | **deployed + proven** (live queryLeios on idx.kalxas.com; reuses `network-protocols followInto`) | **leios-m8** |
| On-chain rollback | `LeiosChainProjector` → `LeiosIndex.rollbackTo` (RB cert rows) | `OnChainLeiosIndex` explicit undo-log, k-bounded, throws past k | ~equal; keep master's interface, adopt leios-m8's undo-log tests |
| Query transport | **Ogmios JSON-RPC + REST `/leios/*`** + `status` | Ogmios JSON-RPC only | **master** — dual transport |
| Observability | `LeiosFollowerStatus` heartbeat + `LeiosStats` | lighter | **master** |
| Forward framework | `IndexViewId` (CANONICAL/OBSERVED/CERTIFIED/SPECULATIVE, unwired design marker) | — | **master** (aspirational) |

## Shared gaps (neither has — the real backlog)

1. **RB→cert→EB join** — both store certs opaque; nothing links a certified EB to the RB that
   certifies it. Gated on the cert CDDL freeze (then parse `leiosCert` → certified EB hash → join).
2. **Real signature verification** — both do a structural check only (48-byte G1 shape); no
   BLS12-381 on-curve/quorum check at the index layer.
3. **Real voter identity** — both key participation on the surrogate wire `voterId`, no mapping to
   a pool/stake credential.
4. **Multi-relay diffusion** — both follow a single hardcoded relay endpoint; no failover/peer set.
5. **Positional Dijkstra decode** — both read seg4=leios/seg5=peras positionally (size==6), fragile
   until the Dijkstra block CDDL is pinned.

## The learned design — one unified index, NO flag

Because both share the data model + the `LeiosWireAdapter` seam + the `put*` write shape, this is a
clean graft, not a rewrite — and it needs **no runtime flag** (an earlier draft proposed
`--leios-wire demo|cip`; that is unnecessary, see below):

- **Keep master's spine:** `LeiosIndex` interface + `InMemoryLeiosIndex` + `RocksDbLeiosIndex`
  (default persistence), `LeiosChainProjector` (on-chain, rollback-aware), dual query transport
  (Ogmios + REST), `LeiosFollowerStatus`/`LeiosStats`. The index side is a straight **superset merge**.
- **Graft leios-m8's live demo-wire codec + follow** behind the negotiator, feeding master's
  `LeiosIndex.put{Eb,Votes,EbTxs,DecodeRate}` (leios-m8's `LeiosEbSink` maps 1:1 onto them).
- **Negotiate the wire — do NOT flag it.** The demo wire (`DemoLeiosNotify` 18/`DemoLeiosFetch` 19)
  and the CIP wire (ids 16–19) are **temporally exclusive** and **collide on mux 18/19**, so a relay
  speaks exactly one — it is a property of the *peer*, not an operator choice. The **N2N handshake
  version** selects the codec (the idiomatic Ouroboros pattern): demo-era version → leios-m8's
  `DemoLeiosWireCodec`; frozen-CIP version → master's `LeiosBlockNotify/Fetch/VotesClient`. Today it
  always resolves to demo; post-freeze it resolves to CIP with zero operator action. **One
  `LeiosEbFollower` dispatching to two wire codecs — the name collision dissolves (not two followers).**
- **Adopt leios-m8's undo-log** rollback semantics + tests into the on-chain path.
- **Backlog = the shared gaps** above (RB→cert→EB join, BLS verify, voter identity, multi-relay).

## Rebase implication (settles the RB1 blocker)

master's leios-index is the **superset spine**; leios-m8 contributes the **live demo-wire follow**.
So the bean-index rebase resolution is: **keep master's `leios/` package (`--ours`)** and **graft
only leios-m8's demo-wire follow pieces** (rename leios-m8's `LeiosEbFollower` → `DemoLeiosEbFollower`
to clear the name collision; wire its `LeiosEbSink` onto master's `LeiosIndex`). That is a small,
bounded graft — it drops neither team's best work and unblocks the rebase. Needs the teammate's
sign-off since it touches their design, but it is additive to it, not a replacement.
