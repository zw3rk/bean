# Full-codebase quality & architecture review handoff — 2026-08-23

Review only. No remediation is authorized or implemented.

## Identity

- Branch: `fix/ar2-followups-20260820`
- HEAD: `86e62dcbc1827caaa9a10cecf8266e6b6a440745`
- Full report: `lode/reports/2026-08-23-code-quality-architecture-review.md`
- Scope: all 18 included modules (~472k lines Java). Six parallel deep-dive reviews; the
  highest-severity claims were independently re-verified against source and are marked
  `[VERIFIED]` in the report. All file:line anchors are valid at this HEAD only.
- Only writes for this review: the full report above and this handoff.

## Verdict

Overall B+. Culture (RCA-anchored comments, issue-named regressions, fail-closed defaults,
supply-chain rigor) and foundations (cbor, storage, crypto-ffi-sodium, build governance) are
production-grade. The debt is concentrated and structural, not diffuse:

1. Composition root collapsed — `FullNodeMain.main` = one 3,206-line method;
   `MultiPeerFollower` = 5,182 lines / ≥8 responsibilities; `startBlockProducer` = ~40 params.
2. Systemic cross-module duplication (22 inventoried families), with several copies already
   diverged — one divergence is a verified durability gap.
3. No logging seam (324 production println sites) and no typed configuration surface.
4. Three parallel rollback-capable-UTxO stories; ~1.8k lines of it appear production-dead.
5. No era abstraction — each era addition fans out to ~15 hand-discovered touchpoints.

## Verified defects surfaced by the review

- `DEF-1 [VERIFIED]`: `PraosNonceCheckpoint.writeTo` lacks payload fsync + directory fsync;
  every sibling implementation forces both. Divergent copy of a ten-times-duplicated pattern.
- `DEF-2 [VERIFIED]`: `SnapshotUtxoLsm.rollbackTo` below-frontier restore replays per-key overlay
  mutations unstaged; mid-replay failure leaves partial state with bookkeeping advanced.
- `DEF-3`: slot-only idempotency guard in `applyDiff` compares slots, not hashes (multi-leader
  slots); invariant lives in caller while class advertises multi-fork support.
- `DEF-4`: `RollbackUtxoStore` facade + most of its support machinery has no production consumer.
- `DEF-5`: blanket `RuntimeException` swallows route decoder bugs into fail-closed self-heal.
- `DEF-6`: blocking work inside consensus chokepoints (`selectionMonitor` fetch; forgeSlot's
  synchronized region consults a gate that waits on TipEvents).

These need their own triage/owner decision before code changes; they motivate TRANCHE-2.

## Recommended implementation order (tranches)

0. Safety net: record a clean `make check` baseline; no source changes.
1. Mechanical de-duplication (low risk): PeerConnection.open, responder harness, MuxChannel
   wait-loop unification, shared hex/bytes helpers, CooloffPolicy/timing constants,
   FullNodeMain-internal dedup, ProducerService CSV collapse. Byte-for-byte behavior preserved.
2. Durability unification: decide DEF-4, then one `DurableFile.publish()` replacing all ten
   atomic-publication copies (fixes DEF-1 structurally), staged/journalled rollback restore
   (fixes DEF-2), `(slot,hash)` guard (DEF-3), narrowed catches (DEF-5), gate consultation moved
   outside the forge monitor (DEF-6).
3. Composition-root decomposition: boot-phase objects out of main(), MultiPeerFollower carved
   along existing seams (public API unchanged), ProducerSpec record + ForgeGateChain,
   FromGenesisSync stages, LeiosProducerService/ForgeLoop splits, RelayServer/
   OutboundN2nCaptureTransport splits, diffusion policy re-homed behind an interface.
4. Seams: System.Logger seam (zero-dep, fits no-third-party posture) migrated module by module,
   typed RuntimeFlags at boot, sealed LedgerEra, version catalog + conventions-plugin cleanup,
   BuiltinCbor collapsed onto :cbor, package-cycle/split-package fixes, demo isolation,
   telescoping constructors → config records.

Guardrail for all tranches: move RCA comments verbatim when moving code; keep dependency
direction and boundary tests green; format only edited files.

## Decisions needed from the owner

- Authorize tranches (each is independently landable) and their order.
- DEF-4 direction: wire RollbackUtxoStore as the canonical durable UTxO story, or excise it.
- LocalStateQueryServer fault policy: equalize with the other responders or document divergence.
- Whether the logging seam lands in bean-platform or as an extension of node-observability-api.
- Timing for the sealed-era refactor relative to completing Dijkstra support.
- Disposition of stale non-inventoried root directories (delete vs leave).

No production systems, credentials, networks, pushes, publications, or deployments were touched.
Readiness unchanged: `READY_ZW3RK_NODE_ONLY`.
