---
type: Review
title: "Tech-debt sweep #5 (2026-06-16)"
---

# Tech-debt sweep #5 (2026-06-16)

Rule-7 sweep (`make tech-debt-check` DUE: baseline 648, current ~776 — 128 commits).
Method: three parallel read-only analysts (dead code, file-size, coverage/smells), each
cross-checking against the code; findings re-verified before acting. **Headline: the
codebase is lean and TDD-disciplined** — runtime deps are clean (rule 10), there is no
mutable static state, no swallowed exceptions in core code, and coverage is good. The
actionable debt was small; most large items are correctly ADR-gated or owned by an
active concurrent stream and were recorded rather than touched.

## Done this sweep

- **Removed verified-dead code** (zero references anywhere, calm areas):
  `node-app/.../relay/LoggingTxConsumer.java` (superseded by `MempoolTxConsumer`; audit
  POOL-10) and `testkit/.../TestKit.java` (an empty placeholder).
- **Closed a real rule-10 coverage hole:** `crypto/.../SchnorrBip340.java` (the BIP-340
  Schnorr composition behind Plutus `verifySchnorrSecp256k1Signature`) had no asserting
  test of its own — only a non-asserting indirect one. Added `SchnorrBip340Test` with
  the official `bitcoin/bips` `bip-0340/test-vectors.csv`: 3 valid vectors accepted, 4
  distinct invalid failure-modes + a tampered signature rejected. Passes.

## Verified-but-NOT-acted (recorded, by design)

- **Agent false positive caught:** `Ratio.abs()`/`negate()` were flagged dead but are
  **used** by `Lottery.java:59,77` (Mithril STM lottery) — not removed.
- **Dead but in the M5 team's hot files → flagged for that stream, not touched:**
  `Builtins.determinePosLen` / `Builtins.stripLeadingZeros` (private, unused — sweep
  them with the future `DataCbor` extraction); `IncrementalStake.byCredential()` (unused
  public accessor).
- **Intentional staged/unwired code (owner decision, not cruft):**
  `crypto-ffi-sodium/SchnorrBip340Native` (future libsecp256k1 migration);
  `node-app/HeaderFirstFollow` (superseded by `MultiPeerFollower`, kept per the
  chain-selection plan); the `network-protocols/peerselection` + `peersharing` packages
  (not-yet-wired governor — `MuxConnectionManager`/`ChurnScheduler`/`PeerSharing*` are
  the strongest removal candidates if the prototype is dropped).
- **Test-only public methods (low value):** `DRepStakeDistribution.stakeOf(DRep)`,
  `VolatileDb.get(long)`.

## Backlog (ADRs / owning streams)

- **File size (>1000 lines).** `UtxoGraphView` (1098, bean-wallet — flag for the wallet
  team: extract `UtxoGraphNodes` static drawing + `CoinControlSend`); `FullNodeMain`
  (1010 — the 477-line `main()`; extract a `NodeArgs` record + `private static` helpers,
  coordinate with the producer-spine owner); **ADR-gated (written):**
  `LedgerValidator` (1205 — split UTXO vs UTXOW, [ADR-0015](../decisions/0015-split-ledger-validator-utxo-utxow.md))
  and `Builtins` (2904 — extract the ~650-line Data-CBOR codec to `DataCbor`,
  [ADR-0016](../decisions/0016-extract-data-cbor-from-builtins.md)); both Proposed,
  implementation gated on the M5 churn settling. **Leave
  (cohesive):** `ConwayTx` (1269), `ScriptContextBuilder` (1018, 18 over), `UplcParser`
  (1411 — only a ~120-line `builtinName` table is cleanly extractable; marginal).
- **`MmappedUtxo` retirement (STOR-9).** Functionally superseded by `RawUtxoStore`, but
  still reachable via the `-Dcardano.bean.experimental.mmapUtxo` opt-in — a deliberate
  retirement decision for the storage owner (ADR-0010 says lossy: drops multi-assets,
  mislabels script credentials), not a blind delete.
- **TODOs (2 genuine, both documented forward work):** `ChainSyncServer` S18
  (consolidate with `LocalChainSyncServer`); `SnapshotUtxo` (build an address index for
  sub-linear by-address `query utxo`).
- **Smells (flags, no behaviour change made):** the unconditional `[txsub]`
  `System.out.println` in `TxSubmission2Client` is a relied-upon diffusion trace — gate
  behind a debug flag if/when desired; `SyncEngine.java:98` empty catch (bean-wallet)
  wants a one-line rationale; three mithril/node bug-fix regressions live as named
  methods in `*Test` rather than the `regression/` directory (coverage is real — a
  rule-9 convention drift only).

## Dimensions confirmed clean

- **Dependencies (rule 10):** runtime deps = BouncyCastle (`crypto`) + commons-compress
  & zstd-jni (`node-app`, ADR-0014) + JMH (`benchmark`). No unsanctioned runtime dep.
- **Docs (`make docs-check`):** green; a full doc/ADR reconciliation pass landed just
  before this sweep.
- **Static state / exceptions:** no mutable static fields; no swallowed exceptions in
  core modules.
