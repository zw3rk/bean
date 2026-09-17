---
type: Decision
title: "AR4 fourth-pass review — item dispositions"
date: 2026-08-23
tree: a5675ae6f (base); fixes on fix/ar4-hardening-pass
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# AR4 dispositions

Every finding of `lode/reports/2026-08-23-full-codebase-adversarial-review-fourth-pass-86e62dcbc.md`
was actioned. Most were code-fixed with a test + mutation check (see the `fix(...)` commits on
`fix/ar4-hardening-pass`). This file records the items whose correct disposition is a DOCUMENTED
DECISION rather than a code change — either because the fix is a disproportionate/risky refactor for
a review pass, a design-level change that needs its own ADR, an item already covered by another fix,
or a confirmation that no change is needed. Each says WHY and, where relevant, the recommended
approach and its trigger.

## Code-fixed (for the record; see commits)
AR4-01, AR4-02, AR4-03, AR4-04, AR4-05, AR4-06(c), AR4-07, AR4-08, AR4-09a, AR4-10, AR4-11a,
AR4-11b, AR4-12, AR4-13(parse guard), AR4-14c, AR4-14d, L-01, L-02, L-06, L-08, L-09, L-11,
L-12, L-15, L-16, L-17, L-19.

## Deferred with rationale

**AR4-06(a) — Segment per-record CRC.** The storage-appropriate integrity mechanism (EbTxStore
already has one), but retrofitting `Segment` is a VERSIONED ON-DISK FORMAT migration: a format-version
bump + a reader that accepts both, or a full rebuild of every existing segment. That is its own
workstream, not a review-pass one-liner. Trigger: the next storage-format revision. AR4-06(c) (index
sortedness on open) shipped now as the cheap, format-neutral half.

**AR4-06(b) — header-hash re-verify on read.** Belongs at the block-SERVE boundary (the BlockFetch
server), NOT in storage: storage is content-addressed and must not gain an upward dependency on the
consensus header-hash algorithm. FetchedBlockVerifier already recomputes body_hash on FETCH; the
symmetric verify when RE-SERVING a block from local disk is the recommended add, at the serve path.

**AR4-09c — sodium per-thread scratch retains the largest-ever input.** The scratch uses
`Arena.ofAuto`, whose memory frees only when the whole arena (the thread's `Scratch`) is unreachable
— per-allocation reclaim is impossible in that model. It is bounded per-thread on a BOUNDED platform
pool and GC-reclaimed on thread death, so the pressure is real but bounded. The correct fix is a
confined-arena-per-oversized-call, exactly as the virtual-thread path already does; scoped there.

**AR4-13 — EBB arm + delegation supersession.** The parse() crash guard shipped. The EBB arm
(returns Valid for any tag-0 blob without epoch-boundary/body-proof/prev-hash checks) and untracked
heavyweight-delegation supersession are VALIDATION gaps, not crash surfaces, and are unreachable —
no production path constructs a ByronObft verdict today. MUST be closed before any from-genesis Byron
wiring; that wiring is the trigger.

**AR4-14a — consensus→network upward edge.** `consensus` depends on `network-protocols` for
wire/domain types (ConsensusProtocol, EbForge). Removing it means relocating those shared types to a
common module — an ADR-level move. Accepted for now: it is a types-only edge, and the ledger (the
layer that must stay pure) is guarded by the new AR4-14c rule.
*(2026-09-16: AR4-14c is `ArchitectureTest.networkDoesNotLeakIntoLedgerConway`,
`node-app/src/test/java/com/zw3rk/bean/node/ArchitectureTest.java:113-134` — a source-text
scan of `ledger-conway/src/main/java` for `com.zw3rk.bean.network.`, run by `:node-app:test`.
It guards that one module in that one direction and nothing else; see the enforcement correction
below before reading "guarded" more broadly.)*

**AR4-14b — consensus as a second composition root.** consensus consumes storage SPIs + ledger +
network, making it a de-facto composition root beside node-app. This is an architectural shape, not
a defect; untangling it is an ADR-level refactor. Recorded, not done.

**AR4-14e — logging facade.** 633 `System.out/err` sites and no slf4j on the main classpath. Migrating
to a facade is a large, mechanical, separate change with its own review; it is not a bug fix. The 4
`printStackTrace(System.err)` sites are intentional full-trace diagnostics on genuinely-unexpected
failures, consistent with the codebase's System.err convention, and are left as-is pending the facade
decision.

**L-03 — CborReader zero-copy slice aliasing. DECIDED 2026-09-17: accept aliasing under a
documented contract; the owning-copy API already exists.** The recorded trigger ("if this class
grows external consumers") has fired — `:cbor` is a published family artifact exposed via
bean-platform — so the disposition is resolved here rather than deferred again.

Two measurements changed the answer from the one this entry originally assumed:

1. **The owning-copy API is already shipped.** `CborSegments.bytes(MemorySegment)` is the module's
   single owning-copy entry point and is public. Nothing new has to be built; what was missing was
   a *contract* telling consumers when they must call it.
2. **The failure is loud, not silent.** Every off-heap source in this repository is mapped through
   an `Arena` scoped to a try-with-resources block (`SnapshotUtxoLsm.scanTable`,
   `RawUtxoBootstrap.fromTables`, `SnapshotRawUtxoBootstrap`), so a retained slice throws
   `IllegalStateException` on access after close and `WrongThreadException` off-thread. The
   "corrupts silently" framing above predates the JDK foreign-memory safety net and is withdrawn.
   Silent corruption would require a *reused* heap array under a live slice; no decode path reuses
   one today.

**Decision.** The aliasing stands (it is the hot path), and the contract is now normative in
`CborReader`'s class javadoc under "Slice lifetime": a returned segment is valid only for the
duration of the decode call that produced it, and anything retained past that must be copied via
`CborSegments.bytes`. The definite/indefinite asymmetry — alias vs fresh copy from the same call —
is called out there explicitly, because it is the part a caller cannot infer from the return type.

**Standing trigger.** Introducing a buffer pool or any reused backing array in front of a decoder
reintroduces the silent-corruption class and voids this disposition; that change must revisit L-03
and ship the wrapping API instead.

**L-04 — CborWriter canonical map ordering.** Currently SAFE: txids hash the original wire bytes, not
a re-encode, so map order is never bean's responsibility on the hashing path. An ordering assertion
would guard a future misuse; not needed while the invariant holds.

**L-05 — BlsVote demo vote keys derivable from public pool ids.** Forgeable BY CONSTRUCTION, but this
is the PRE-w32 / demo-wire path; the live w32 committee uses each pool's on-chain-REGISTERED leios_key
(the sigma-7 work), not the pool-id-derived demo key. Removal is tied to fully retiring
LeiosVoteCaster.fromPoolId; tracked with the demo-wire retirement.

**L-07 — MuxChannel frameStack retains a deep-message cursor.** Bounded: the existing depth guard
(MAX_CBOR_FRAME_DEPTH 2^16) caps frameStack at ~512 KiB per channel, on the HEAP (GC-reclaimed on
channel death). A shrink-to-baseline after each message would reclaim the transient spike; optional
refinement, not a leak.

**L-10 — RelayAuth untimed pre-auth receive.** The DoS half is now covered by AR4-04: the pre-auth
receive goes through StreamBearer.readFully, which enforces the 60 s per-SDU wall-clock deadline, so
a dribbling pre-auth peer is torn down. The RELAY-8 no-channel-binding MITM window is a separate
cryptographic limitation, documented and standing.

**L-13 — ForgeLoop leader-VRF cache trusts frozen σ.** Self-orphan / telemetry only (a wrong cached σ
makes bean forge a block it then can't get adopted); no accept-side or peer effect. Left as-is.

**L-14 — MultiPeerSelection flag-gated fork-choice deviations.** Safe while the gates hold
(equal-height-abandon, staleForkReanchor). The gating IS the control; documented so it is not removed
casually.

**L-18 — Mithril resolve-validate-then-dial TOCTOU.** Blunted by HTTPS + hostname cert match (a DNS
rebind lands on a host whose cert won't validate). A resolve-then-pin-the-IP would close the residual
window; low priority given the TLS blunting.

**L-20 — god classes** (MultiPeerFollower 5182 ln, FullNodeMain 4753, Mempool 3145,
LeiosProducerService 2977). Change-isolation risk, not a defect. A split is a large refactor with its
own review; recorded, not done in a hardening pass.

**L-21 — CborDiagnostic referenced only by its own test.** It is a diagnostic RENDERER in the
PUBLISHED `cbor` module — legitimately useful public API for downstream consumers of that library.
Removing it is a breaking change to a published surface for no benefit; kept as intentional public API.

**L-22 — repo residue.** `lode/` and `cddl/` are INTENTIONAL tracked trees (the research/decisions
record and the CDDL specs), not orphans. The "empty husks" the report names (bean-commons,
relay-runtime, sentry-*, …) are gitignored `build/` residue of removed modules, not tracked source —
absent from settings.gradle.kts already. Nothing tracked to delete.

## Confirmed — no change (the report's own refutations, re-verified in bean source)

**R1 — forged body_size omits the outer CBOR array header: REFUTED.** BlockBody.size() = Σ of the
four segment lengths, matching upstream `bBodySize` (`serialize' v . encCBORGroup`, no outer header).
Confirmed at BlockBody.java.

**R2 — native timelock invalid_hereafter off-by-one: REFUTED.** NativeScript uses
`validityEnd <= h.slot()` for InvalidHereafter (and `i <= j` for InvalidBefore), matching upstream
`ltePosInfty` which permits equality. Confirmed at NativeScript.java.

## Enforcement corrections and later dispositions (2026-09-16)

Added after the AR4 pass, on the same principle as the rest of this file: an item whose correct
disposition is a documented decision is recorded here, with its reason and its trigger. These two
come from the Bean Hardening Plan T3 / finding F1 — three ADRs asserted build-graph enforcement
that no longer exists.

**ENF-01 — "enforced at the build graph" is withdrawn for ADR-0009; ADR-0008's gate survives.**
Several dispositions above lean on the idea that module layering is mechanically gated. Precisely
what is and is not gated, verified against this tree:

- *Gone.* Split commit `ee45c36b1` (2026-08-02, *refactor(split): retain only zw3rk node source*)
  deleted `scripts/check-dependency-direction.sh` (1173 lines), its 999-line test, their fixtures,
  the layer table `config/architecture/module-layers.tsv` (41 rows), and the `make verify-rules`
  aggregate that ran them (`ee45c36b1^:Makefile:765`; `dep-direction-check` at
  `ee45c36b1^:Makefile:746-747`). There is no `verify-rules` target here — `Makefile:21-25` is the
  whole `.PHONY` set, and `scripts/tech-debt-check.sh:6-7` says so in prose.
- *Alive.* The ADR-0008 native-access gate, `scripts/check-native-access.sh`, run by
  `make policy-check` (`Makefile:112`) and in CI (`.github/workflows/ci.yml:46-49`), with its
  self-test run by `make boundary-check` (`Makefile:74`).
- *Alive, narrower than it reads.* The three `ArchitectureTest` rules —
  `consensusDoesNotLeakIntoLedgerConway` (`ArchitectureTest.java:96-111`),
  `networkDoesNotLeakIntoLedgerConway` (`:113-134`, AR4-14c) and
  `cryptoFfiSodiumConsumersAreExactlyTheDeclaredSet` (`:137-193`). They are source-text scans in
  the unit-test suite, not policy gates, and they cover one module (`ledger-conway`) plus one
  package prefix (`com.zw3rk.bean.crypto.sodium.`).
- *Pending, do not cite as enforcement.* A replacement dependency-direction gate is being written
  in parallel with this entry; at the time of writing `scripts/check-dependency-direction.sh` and
  `config/architecture/module-layers.tsv` exist in the working tree as untracked files, wired into
  no `Makefile` target.

Full record in the amended Updates of [ADR-0008](0008-confine-native-access.md) and
[ADR-0009](0009-extract-consensus-module.md). **Trigger:** when the replacement gate lands, name
its target in all three places and delete the "pending" wording.

**ADR8-DEV-1 — `BlsVote` violated ADR-0008 Decision item 1 (wrong package). RETIRED 2026-09-16
(T9/F5c): the split package is gone.** ADR-0008 item 1 gives the native leaf the package
`com.zw3rk.bean.crypto.sodium`; `BlsVote` declared `package com.zw3rk.bean.crypto;` from
inside `crypto-ffi-sodium`, split-packaging with `:crypto` and putting a native-reaching type
outside the prefix the consumer manifest rule scans (`ArchitectureTest.java:59`, `:137-193`).

*Outcome.* Closed by splitting the type along the line the harm followed rather than by relocating
it wholesale — `BlsVote` made no native call of its own; every curve operation went through
`Bls12381`. The blst-backed half is now
`crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/sodium/SodiumBlsVote.java` (the package
item 1 names), implementing a latched `BlsVote.Backend`; the curve-free half — sizes, `PopDst` and
the `cardano.bean.leios.pop.dst` flip, the scalar derivations, the malformed-input rejections —
stays as `crypto/src/main/java/com/zw3rk/bean/crypto/BlsVote.java`, pure JVM. `crypto-ffi-sodium`
declares nothing in `com.zw3rk.bean.crypto` any more, in main or test sources, so the
disposition's stated worry — 73 tracked files naming `BlsVote` — cost nothing: every one of them
keeps the name it had. The weaker alternative the disposition described (widening the rule to key on
the module) was not needed. The matching `Vrf` seam landed at the same time, and `consensus` left
`config/architecture/crypto-sodium-consumers.txt` as a consequence. Related: **L-05** above, which
retires the demo-wire half of `BlsVote` on a different trigger, and is unaffected — that half now
lives in `SodiumBlsVote` plus its `BlsVote` facade methods.
