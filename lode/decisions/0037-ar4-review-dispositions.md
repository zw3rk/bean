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

**L-03 — CborReader zero-copy slice aliasing.** Type-system-unenforced; retaining a slice past the
source buffer's reuse corrupts silently. No current caller does; the guard is a discipline note
(already partly in the javadoc). A wrapping/owning-copy API is the structural fix if this class grows
external consumers.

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

**ADR8-DEV-1 — `BlsVote` violates ADR-0008 Decision item 1 (wrong package).** ADR-0008 item 1
gives the native leaf the package `com.zw3rk.bean.crypto.sodium`.
`crypto-ffi-sodium/src/main/java/com/zw3rk/bean/crypto/BlsVote.java:17` declares
`package com.zw3rk.bean.crypto;`, split-packaging with `:crypto`
(`crypto/src/main/java/com/zw3rk/bean/crypto/`, 14 types). Two harms: it blocks a JPMS module
descriptor, and it puts a native-reaching type outside the prefix the consumer manifest rule scans
(`ArchitectureTest.java:59`, `:137-193`), so that rule cannot see a module that reaches the leaf
through `com.zw3rk.bean.crypto.BlsVote`. Not currently exploited — every live consumer
(`consensus`, `node-app`, `node-diagnostics`) is already on
`config/architecture/crypto-sodium-consumers.txt`, and the ledger modules only name the type in
javadoc and error strings (`ledger-conway/.../PoolParameters.java:235-246`,
`ledger-conway/.../LeiosKeyRegistrationCert.java:41`,
`ledger-dijkstra/.../DijkstraLedgerValidator.java:255`) while declaring no dependency on it
(`ledger-conway/build.gradle.kts:10-21`, `ledger-dijkstra/build.gradle.kts:9-16`).

*Disposition:* fix by moving the type to `com.zw3rk.bean.crypto.sodium` — mechanical, but 73
tracked Java files name `BlsVote` (24 main sources, 49 tests/integration tests across
`crypto-ffi-sodium`, `consensus`, `node-app`, `node-diagnostics`), so it is a deliberate change,
not a drive-by. The weaker alternative — widening the `ArchitectureTest` rule to
key on the owning *module* instead of the package prefix — closes harm (b) only and leaves the
split package. **Trigger:** the next change to `BlsVote`'s API, any JPMS module-descriptor work, or
— whichever comes first — a *fourth* module acquiring a `BlsVote` reference. Until then the
deviation is recorded, not accepted as correct. This entry is deliberately disposition-only: a
concurrent change may already be moving the file, in which case retire this entry rather than
re-doing the move. Related: **L-05** above, which retires the demo-wire half of `BlsVote` on a
different trigger.
