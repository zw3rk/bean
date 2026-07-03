---
type: Report
title: "node-app CORE findings"
---

# node-app CORE findings

Scope: the full-node accept/follow path and its trust boundaries, EXCLUDING relay/ and the N2C
server. Files actually read: `FullNodeMain.java` (composition root, ~300-540, 186-305, 1830-1895),
`NodeFollower.java` (whole follow/adopt/resume path), `BlockSink.java`, `EnforcementPosture.java`,
`FailOpenDecision.java`, `DeferredRules.java`, `NodeConfig.java`, `NodeBootstrap.java`,
`ReorgCoordinator.java`, `SinglePeerForkReorg.java`, `ChainSelection.java`, `PeerHeaderValidator.java`,
the Mithril download/verify chain (`SnapshotDownloader.java`, `MithrilArchive.java`,
`MithrilSnapshotVerification.java`, `MithrilAggregatorClient.java`, `CardanoDatabaseDigests.java`,
`MithrilAncillaryVerifier.java`, `MithrilCertificateChain.java`, `AncillaryManifest.java`,
`MithrilJson.java`), `ledger-conway/Mempool.java`, and `Phase2Validator`/`LedgerValidator` ordering.

---

### [MEDIUM] Mithril `.tar.zst` extraction has no decompression-size / entry-count / disk-fill cap
- **ID:** MITHRIL-1
- **Location:** node-app/.../mithril/MithrilArchive.java:48-72 (`extractTarZst`), :79-90 (`extractSingleTarZst`); driven by SnapshotDownloader.java:86-96
- **Category:** wire-parsing/DoS
- **Confidence:** high
- **Description:** The untrusted `.tar.zst` snapshot archive is streamed straight to disk with no
  bound on total decompressed bytes, per-entry size, or entry count. `ZstdCompressorInputStream` is
  created with no output-window/size limit, and the `while (getNextEntry())` loop writes every entry
  via `tar.transferTo(os)` unboundedly. `extractSingleTarZst` does `tar.readAllBytes()` into one heap
  array with no ceiling. The archive is explicitly treated as untrusted plumbing (the class Javadoc
  says so), and the download URI itself comes from the aggregator's untrusted JSON
  (`locations[].uri`, MithrilAggregatorClient.preferredUri) — so a malicious/compromised/MITM'd
  aggregator, or a hijacked CDN object, can serve a zstd bomb or a tar with millions of entries. The
  content-correctness verification (Ed25519 ancillary sig + STM chain) happens only AFTER extraction
  (SnapshotDownloader step ⑤ and later at boot), so it cannot prevent resource exhaustion during the
  extraction itself.
- **Impact:** A hostile aggregator/CDN fills the disk (`make snapshot` / in-node bootstrap) or OOMs
  the JVM (`extractSingleTarZst`) before any signature check runs — a bootstrap-time DoS. Fail-closed
  guarantees only content, not resource use.
- **Recommendation:** Cap total decompressed bytes and entry count (e.g. reject once written bytes
  exceed a per-network ceiling, and once entry count exceeds a small bound); cap each entry's declared
  size against the tar entry size; use a bounded read for `extractSingleTarZst`. Abort + delete the
  partial layout on breach.

### [MEDIUM] Snapshot ancillary verification is fail-OPEN when the manifest/chain is absent
- **ID:** MITHRIL-2
- **Location:** MithrilSnapshotVerification.java:74-78, :116-121, :249-255 (`warnUnverified`, non-throwing); NodeBootstrap.java:67
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** `verifyOrWarn` aborts the boot only when a manifest is *present but invalid*. When
  no `ancillary_manifest.json` is found (or no `certificate-chain.json`), it prints a warning and
  RETURNS — the snapshot is then loaded and trusted unverified. Same for a missing digests file
  (informational only). The code itself flags this as an intended non-breaking gap ("Tighten to
  fail-closed once persistence lands"). Any snapshot placed without the downloader's artifacts — a
  hand-copied dir, an interrupted download, or an attacker who drops state+tables into the expected
  path while omitting the manifest — is loaded as canonical with zero cryptographic verification and
  only a log line.
- **Impact:** An attacker with write access to the snapshot dir (or who can influence what snapshot
  files exist) can substitute an arbitrary ledger state/UTxO that the node then trusts as the
  bootstrap base — a silent trust bypass with no `--insecure-snapshot` flag required.
- **Recommendation:** Make absence fail-closed by default: require a manifest (+ chain) unless
  `--insecure-snapshot` is explicitly set. Turn `warnUnverified` into a thrown exception gated behind
  the insecure flag, matching the missing-vkey branch that already throws.

### [MEDIUM] Mempool phase-2 evaluation runs under the global lock BEFORE the ExUnits cap
- **ID:** MEMPOOL-1
- **Location:** ledger-conway/Mempool.java:486 (`synchronized admit`), :841-909 (`validate`: `validatePhase2` at :851-856 precedes `applyTransaction`/`requireFeeAndSize` at :890-902); LedgerValidator.java:225 shows `requireExUnits` is only reached inside the apply path, i.e. after the mempool has already evaluated scripts
- **Category:** concurrency / resource-exhaustion
- **Confidence:** medium
- **Description:** `admit()` is fully `synchronized`, and for a Plutus tx it calls
  `validatePhase2` → `Phase2Validator.evaluateScripts` (real CEK evaluation of attacker-supplied
  scripts) *before* the `maxTxExUnits` cap is enforced. In the block-adoption path
  (`LedgerValidator.applyBlockTransaction`) `requireExUnits` correctly runs before `evaluatePhase2`
  (line 225 before 228), but the mempool's own `validate()` invokes phase-2 directly and reaches the
  ExUnits check only later via `applyTransaction`. Evaluation is restricting-mode (bounded by the
  redeemer's *declared* budget), which is attacker-controlled and can be set above `maxTxExUnits`; the
  1 MiB `MAX_TX_BYTES` gate bounds bytes but not CPU. A stream of submissions declaring large
  budgets serialises expensive CEK runs under the one mempool monitor.
- **Impact:** A peer/local client can stall all mempool operations (admit, snapshot, txIds, forge
  draw, revalidate) by submitting txs whose declared redeemer budget forces long CEK evaluations
  before the cheap ExUnits rejection would fire — a lock-contention DoS on the shared mempool.
- **Recommendation:** Enforce `requireExUnits` (declared budget ≤ `maxTxExUnits`) BEFORE evaluating
  phase-2 in the mempool path, mirroring the block path; consider evaluating scripts outside the
  monitor (evaluate first, then take the lock only to store).

### [LOW] Mempool capacity-pressure eviction is FIFO — no fee/value priority (spam displaces valid txs)
- **ID:** MEMPOOL-2
- **Location:** ledger-conway/Mempool.java:976-988 (`evictToFit`, removes `accepted.get(0)` = oldest)
- **Category:** resource-exhaustion / logic-bug
- **Confidence:** medium
- **Description:** When the 4 MiB byte budget is full, `evictToFit` drops the OLDEST admitted txs to
  make room for an incoming one, regardless of fee. This deliberately deviates from cardano-node
  (which hard-rejects when full) as an "anti-wedge backstop". Because admission is otherwise
  unauthenticated and unbounded in rate, an attacker who floods cheap valid txs continuously evicts
  earlier legitimate txs (including a local `cardano-cli` submission) before they can be forged.
- **Impact:** Transaction-censorship / griefing: a spam flood can push out a targeted honest tx from
  the forge/diffuse set. Low severity given the small budget and that it never admits invalid txs,
  but it is an availability weakness on the forging path.
- **Recommendation:** Evict by lowest fee-per-byte (or refuse when full for higher-fee-per-byte
  incoming only), so a spam flood cannot displace higher-value txs; and/or rate-limit per-peer
  admission.

### [LOW] Single-peer fork buffer accumulates unboundedly from one peer before the depth check
- **ID:** NODE-1
- **Location:** SinglePeerForkReorg.java:112 (`branch` list), :195-228 (`offer` appends with no size cap), :236-267 (`decide`); the `>k` refusal is only in `ChainDb.switchToFork`, reached after buffering
- **Category:** resource-exhaustion
- **Confidence:** medium
- **Description:** On the single-peer `--target` producer path, a followed block that forks below our
  tip is buffered into `branch`. `offer` appends every continuation with no explicit length bound; the
  `k`-deep refusal (`REJECTED_TOO_DEEP`) is enforced only inside `switchToFork`, which is called
  *after* the whole competing branch has been accumulated. A peer can keep serving a branch that stays
  strictly shorter than our tip (so `decide` returns `BUFFERED`) while it grows without limit — each
  buffered `ForkBlock` holds a cloned raw block. Blocks are body-hash-verified before offer, so they
  aren't arbitrary junk, but the peer controls how long the buffer grows.
- **Impact:** A single malicious/faulty upstream on the `--target` path can grow the reorg buffer in
  heap unbounded (each entry a full block), a slow memory-exhaustion DoS specific to the producer
  follow. Multi-peer path is unaffected (own machinery).
- **Recommendation:** Cap `branch` size at `k` (2160) in `offer` and return `REJECTED_TOO_DEEP` /
  `reset()` when exceeded, before buffering more — don't rely on the post-hoc `switchToFork` refusal.

### [LOW] Aggregator-controlled URL fetched with `URI.create`; JSON/certificate responses buffered unbounded
- **ID:** MITHRIL-3
- **Location:** MithrilAggregatorClient.java:106-111 + :118-139 (`preferredUri` from untrusted JSON), :147-161 (`getBytes` — full `byte[]`, no size cap), :163-178 (`getStream` — no timeout), :74-90 (chain walk up to 20000 certs, each an unbounded `getBytes`)
- **Category:** wire-parsing/DoS / auth/trust-boundary (SSRF-adjacent)
- **Confidence:** medium
- **Description:** The archive/certificate URLs are taken from the aggregator's untrusted JSON and
  passed to `URI.create(url).GET()`. Response bodies (`getBytes`) are read fully into heap with no
  size limit; `getStream` (archive download) sets no request timeout at all (only `getBytes` does).
  The certificate-chain walk is capped at 20000 certs but each cert fetch is an unbounded buffered
  read. The aggregator base is a hardcoded HTTPS host (limiting SSRF), but a malicious/compromised
  aggregator or CDN can return oversized bodies (OOM) or a never-completing archive stream (hang).
- **Impact:** Bootstrap-time OOM (oversized cert/artifact JSON) or an indefinitely hung download
  (`getStream` with no timeout) driven by a hostile aggregator/CDN. Content is still re-verified, so
  this is availability-only.
- **Recommendation:** Add a request timeout to `getStream`; bound `getBytes` response size; validate
  that location URIs use https and an expected host set before fetching.

### [INFO] `-D` / kill-switches that relax consensus-critical checks
- **ID:** NODE-2
- **Location:** PeerHeaderValidator.java:105-106 (`cardano.bean.peer.leadership.off` disables the leader-stake threshold in multi-peer follow); EnforcementPosture.java:61-63 + FullNodeMain.java:516-518 (`cardano.bean.phase2.enforce=false` forces phase-2 monitor-only while header/phase-1 still enforce); Mempool.java:811-812 (`cardano.bean.phase2.enforce=false` reverts mempool to refusing all Plutus txs); NodeConfig.java:209/224/365 (`BEAN_ENFORCE_VALIDATION=0` / `--monitor` reverts all follow-path enforcement to monitor)
- **Category:** auth/trust-boundary / logic-bug
- **Confidence:** high
- **Description:** Several documented switches weaken validation. `cardano.bean.peer.leadership.off`
  turns off the VRF leader-stake threshold on the multi-peer accept path (ocert/KES/VRF still run) —
  an interim workaround for the #156 σ drift, default-on. `BEAN_ENFORCE_VALIDATION=0`/`--monitor`
  makes the whole follow path monitor-only (header + phase-1 + phase-2 log divergences instead of
  rejecting). These are honestly surfaced in the startup posture banner (EnforcementPosture) and the
  DeferredRules banner, and default to the safe (enforcing) side, so this is INFO not a defect — but
  it is the intended set of "relax safety" levers an operator (or a bad launch script) can flip, and
  worth explicit review in any deployment.
- **Impact:** With `leadership.off` or `--monitor`, the node accepts headers/blocks it would
  otherwise reject; on the single-peer path a bad header is only logged, so a producer could build on
  an unvalidated tip. Contained by the defaults and the multi-peer topology being the recommended
  enforcing one.
- **Recommendation:** Keep the banners; add a loud persistent warning while any relaxation is active,
  and track closing `leadership.off` (#156) so the leader-stake check is not shipped disabled.

---

## Notes / things that looked OK
- **Block-body integrity on the accept path is solid.** `validateFetchedBlock`
  (NodeFollower.java:1160-1185) checks decode + era + expected header hash + `block_body_hash` match,
  so a peer cannot substitute a different body under an announced header (CONS-3). `persistFollowedBlock`
  is store-first/ledger-gated and rolls the chain store back if `applyBlock` throws (no store-leads-ledger).
- **Reorg state restoration is careful.** `ReorgCoordinator.reorg` does the atomic `switchToFork`
  first (chain untouched if refused), then sink rollback+re-apply, and on a mid-branch apply failure
  rolls BOTH chain and sinks back to the last fully-applied block to avoid a silent gap-skip (σ-drift
  #35). `PeerHeaderValidator` has a proper bounded undo-log for nonce/epoch/opcert on rollback, plus a
  per-slot idempotency guard against double-folding VRF into η.
- **Mithril crypto verification is genuine and layered** (MithrilCertificateChain: STM multi-sig per
  cert + AVK chaining + protocol-parameter chaining + genesis Ed25519 against a pinned vkey;
  AncillaryManifest: streamed SHA-256 per file + Ed25519 over the canonical manifest hash; beacon +
  digests binding to the loaded snapshot). MithrilJson has a depth cap (1024). Path traversal in tar
  extraction is guarded (`resolveWithinBase`), and commons-compress writes symlink entries as regular
  files (no symlink-follow write escape).
- **Mempool** is fully `synchronized`, byte-bounded (4 MiB), with a pre-decode 1 MiB size gate
  (POOL-6), a 1024 vkey-witness cap (POOL-2), TTL backstop, idempotent dedup, defensive `byte[]`
  copies on the `Tx` record, and an observer that can't break admission. Full-vs-relaxed validation
  and the LENIENT sentry mode never admit invalid txs to the forge/diffuse set.
- **Resume/overlay invariant** (`resumeStart`/`resumeFor`/`shouldRealignOverlay`) correctly resumes
  from the earlier of chain-store tip and overlay applied point, with the #74 cross-restart heal gated
  to the first connection only. `NodeConfig` parsing is strict (unknown arg throws) and enforce-mode
  is default-on with a documented kill-switch. Keys are loaded from files (not args/env) and not logged.
