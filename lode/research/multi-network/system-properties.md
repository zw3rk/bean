# System-property audit (A4 of the de-static plan)

Verified against work/plan-a-destatic, base 666e3bfc0, 2026-08-30.

## Methodology

Every `-D` **system property** read in production `src/main` (across all 18 Gradle
subprojects that have one) whose key starts with `cardano.bean.` or `bean.`. This
audit does **not** cover:

- `BEAN_*` **environment variables** (`NodeConfig.parseIntEnv`, `isEnvTrue`, and
  several ad-hoc `System.getenv` reads elsewhere) — a separate mechanism, out of
  scope for this step.
- CLI flags parsed by `NodeConfig` into the `NodeConfig` record — those are already
  an explicit, versioned config surface, not the "hidden global" problem this audit
  is about.

Exact commands used (adjust the module glob as needed to re-run):

```sh
# every literal-string property read
grep -rnE '(System\.getProperty|Boolean\.getBoolean|Long\.getLong|Integer\.getInteger)\(' \
    --include="*.java" */src/main | grep -E '"(cardano\.bean|bean)\.'

# reads that pass a named String constant instead of an inline literal (must be
# traced back to the constant's declaration by hand)
grep -rnE '\.(getProperty|getBoolean|getLong|getInteger)\(\s*[A-Za-z_][A-Za-z0-9_]*\s*[,)]' \
    --include="*.java" */src/main | grep -v '".*"'

# the config-parser wart this step fixes
grep -n "System.setProperty" node-app/src/main/java/com/zw3rk/bean/node/NodeConfig.java
```

**Result: 96 distinct property keys**, at 102 read call sites (75 inline-literal +
27 read via a named constant, several constants read from more than one call site).
This is well above the plan's own "~58 + ~14" estimate — that estimate under-counted;
do not carry either number forward without re-grepping.

### Classification columns

- **Freeze** — when the `-D` is actually consulted:
  - `FROZEN` — a `private/public static final` field, read exactly once at class
    load. Setting the property after the owning class has loaded (including via
    `System.setProperty` at runtime) has **no effect**.
  - `INSTANCE` — read in a constructor (or an instance-field initializer), so it is
    fixed for the lifetime of one object but a **new** object picks up a changed
    property. In a long-lived single-instance object (most of these) this behaves
    like FROZEN in practice; the distinction matters mainly for tests, which
    routinely construct a fresh instance per case.
  - `LIVE` — read fresh on every call via `System.getProperty`/`Boolean.getBoolean`/
    etc., no caching. A `LIVE (boot-time)` note means the call site happens to run
    exactly once per process today (inside `FullNodeMain.main()`'s linear
    composition-root code, or a batch tool's `main()`), so it is *functionally*
    one-shot despite having no structural reason it must stay that way.
- **Category** — what the property's correct value is a property OF:
  - **(i) process-global** — infra/perf/ops knobs whose correct value does not
    depend on which chain bean is following (thread-pool sizes, HTTP timeouts,
    output-path overrides, native-library paths).
  - **(ii) per-network** — the value's *correct* setting is a property of the
    network (enforcement rollout posture, Leios-only knobs, slot-length-relative
    windows, mempool sizing relative to a network's real tx volume). These are the
    rows a real multi-network composition root (A7, not started) would need to key
    by network rather than read once process-wide.
  - **(iii) diagnostic/test-only** — RCA dumps, trace toggles, capture/replay tool
    switches, dev-only verification harnesses. Off by default everywhere; never a
    live-producer behavioural difference.

Several rows are genuinely arguable between (i) and (ii) (see per-row notes); the
column records this audit's call, not an unappealable ruling.

---

## consensus

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `bean.forge.log.decisions` | `ForgeLoop.java:449` (`LOG_DECISIONS_DEFAULT`) | FROZEN | (iii) | default for a `volatile` instance field (`logDecisions`) a caller can flip later; the *default's* source is frozen |
| `cardano.bean.header.diag` | `HeaderValidator.java:64` (`DIAG`) | FROZEN | (iii) | same key also frozen independently in `PeerHeaderValidator` and `LedgerState` (3 separate FROZEN copies, see below) |
| `cardano.bean.leios.seat.order` | `LeiosCommittee.java:157` (`SEAT_ORDER`) | FROZEN | (ii) | Leios-only; "resolved once at class load" per its own javadoc |
| `cardano.bean.leios.recovery.log` | `LeiosVoteTally.java:116` (`LOG_RECOVERY`) | FROZEN | (iii) | "loud by default; off in tests" |
| `cardano.bean.leios.invalidLogBudget` | `LeiosVoteTally.java:382` (`INVALID_LOG_BUDGET`) | FROZEN | (iii) | log-volume ceiling, pinned by a regression per its own comment |
| `cardano.bean.sigma.fold.enforce` | `LedgerStateTracker.java:116` (`foldFailureEnforce`) | INSTANCE | (ii) | σ-fold-failure enforcement posture — the textbook "differs by network rollout stage" case |
| `cardano.bean.tracker.resumediag` | `LedgerStateTracker.java:179` (`RESUME_DIAG`) | FROZEN | (iii) | |

## crypto-ffi-sodium

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.libsodium.path` | `SodiumLibrary.java:56` | FROZEN-in-effect | (i) | must resolve before the native library loads; **explicit non-goal**, never touch |
| `cardano.bean.libblst.path` | `Bls12381.java:119` | FROZEN-in-effect | (i) | same reason |
| `cardano.bean.libsecp256k1.path` | `NodeDistributionNativeSmokeMain.java:37` (via `requiredLibrary`) | LIVE (tool, once) | (iii) | the distribution-bundle self-check tool, not the live node's own path — no other reader of this key exists |

## ledger-conway

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.rewards.attribution` | `RewardsCalculator.java` (`ATTRIBUTION_PROPERTY`, `ATTRIBUTION`) | FROZEN | (iii) | Default false: fill `Result#shares`, one entry per credited reward (~1.3 M on mainnet), and let the accounting fold write each pool's leader/member computed vs paid split (`pool-reward-split.csv`) to reconcile per-pool totals with an indexer. Off allocates nothing. Diagnostic only. |
| `cardano.bean.ledger.pinSelfCheck` | `LedgerState.java` (`pinSelfCheck`, static volatile) | FROZEN | (iii) | HC21, default false (tests turn it on): after each journaled block, check that a fresh pin at the block's start point reads exactly that state, and re-check a bounded set of pins after every commit and rollback; a mismatch throws `AssertionError`. Test/verification harness only: it records the start state of every journaled block. |
| `cardano.bean.phase2.capture` | `Phase2Validator.java:461` | LIVE | (iii) | dev capture-directory dump |
| `cardano.bean.mempool.trace` | `Mempool.java:95`, `MempoolTxMonitor.java:45`, `MempoolTxProvider.java:66` (3 independent FROZEN copies) | FROZEN ×3 | (iii) | on by default (`"true"`); worth noting 3 copies of one flag exist rather than a shared constant |
| `cardano.bean.mempool.localShedReserve` | `Mempool.java:523` (`localShedReserve`) | INSTANCE | (ii) | mempool sizing, scales with a network's real tx volume/pressure |
| `cardano.bean.mempool.atCapReject` | `Mempool.java:546` (`atCapReject`) | INSTANCE | (ii) | at-cap admission policy |
| `cardano.bean.mempool.atCapShedOldest` | `Mempool.java:587` (`atCapShedOldest`) | INSTANCE | (ii) | I6, default off |
| `cardano.bean.mempool.atCapShedLeafFallback` | `Mempool.java:611` (`atCapShedLeafFallback`) | INSTANCE | (ii) | I8, default off |
| `cardano.bean.mempool.capacityBackpressure` | `FullNodeMain.java:379` (`overriddenMempoolCapacityBackpressure()`, the one resolver), called by `MempoolBoot.java:93` and per ingest by `MempoolTxConsumer.java:198` (via `configuredCapacityBackpressure()`, :96) | LIVE | (ii) | at-cap admission policy: park submitters until space instead of evicting (upstream's blocking addTx); default off |
| `cardano.bean.mempool.backpressureWaitMillis` | `FullNodeMain.java:403` (`overriddenMempoolBackpressureWaitMillis()`), called by `MempoolBoot.java:104` | LIVE (boot-time) | (ii) | park budget for capacity back-pressure; default 0 = no time limit (as upstream), negative rejected at boot; only meaningful with `capacityBackpressure` on |
| `cardano.bean.mempool.reval.noop` | `Mempool.java:679` (`revalNoopDetector`) | INSTANCE | (iii) | a "noop detector" — dev diagnostic |
| `cardano.bean.mempool.reval.shadow` | `Mempool.java:686` (`revalShadowEvery`) | INSTANCE | (iii) | shadow-revalidation sampling, diagnostic |
| `cardano.bean.phase2.enforce` | `Mempool.java:3495` (`phase2Enforce`, has a `setPhase2Enforce` mutator too) | INSTANCE (mutable) | (ii) | see also the 3 independent `FullNodeMain` reads of the same key below — 4 total readers of one key |
| `cardano.bean.stake.watchcred` | `LedgerState.java:681` (`WATCH_CRED`, FROZEN) **and** `FullNodeMain.java:1384` (live re-read, same default `""`) | FROZEN + LIVE (2 readers) | (iii) | the LIVE re-read cannot see a value set after `LedgerState` classloads it — dormant inconsistency (nothing calls `setProperty` for this key today, so it is latent, not active) |
| `cardano.bean.freeze.perpool` | `LedgerState.java:2073` (`PERPOOL_DIAG`) | FROZEN | (iii) | |
| `cardano.bean.ru.diag` | `LedgerState.java:2081` (`RU_DIAG`) | FROZEN | (iii) | |
| `cardano.bean.pool.watch` | `LedgerState.java:2088` (`POOL_WATCH`) | FROZEN | (iii) | |
| `cardano.bean.strict-wire.enforce` | `StrictWireValidation.java` (`ENFORCE_PROPERTY`) | LIVE | (ii) | enforcement rollout posture |
| `cardano.bean.script-plan.enforce` | `ScriptPurposePlan.java` (`ENFORCE_PROPERTY`), read by `Mempool` (admission and forge) and `BlockValidator` (`scriptPlanEnforce`) | LIVE | (ii) | **on by default**: `=false` is the kill-switch. WS65 (2026-10-01) flipped admission and forge; E2 (owner ruling 2026-10-14) flipped the node's enforcing block validator, which raises the plan on each leg it judges. A `LedgerValidator` nobody raises, and the other callers of `enforcementConfigured()`, stay opt-in (`=true`) — enforcement rollout posture |
| `cardano.bean.script-plan.count` | `ScriptPurposePlan.java` (`COUNT_PROPERTY`) | LIVE | (ii) | L-DISJ family count mode on the block path where the plan is not enforced; on by default since WS65 (`=false` turns counting off). A failure is counted and logged and the transaction still applies. Does not enable enforcement |
| `cardano.bean.scriptIntegrity.enforce` | `Mempool.java` (`scriptIntegrityEnforce`, has a `setScriptIntegrityEnforce` mutator too) | INSTANCE (mutable) | (ii) | L-SDH mempool `script_data_hash` check; on by default (`"true"`) — admission cannot fork the chain |
| `cardano.bean.scriptIntegrity.blockEnforce` | `LedgerValidator.java` (`SCRIPT_INTEGRITY_BLOCK_ENFORCE`) | INSTANCE | (ii) | L-SDH block-path enforcement; **WS65 (2026-10-01, owner decision): on by default** now that a follow soak (3,450 real mainnet/preprod/preview txs) showed zero mismatches — `=false` is the kill-switch back to count-only — enforcement rollout posture |
| `cardano.bean.treasuryValue.blockEnforce` | `MonitoredRule.java` (`TREASURY_VALUE`), sampled per `LedgerValidator` (`blockEnforced`; `setBlockEnforce` mutator) | INSTANCE (mutable) | (ii) | ISVALID-GAPS item 1, `ConwayTreasuryValueMismatch` on the block path; **WS65 (2026-10-01, owner decision): on by default** (`=false` is the kill-switch back to count-only); the mempool always enforces — enforcement rollout posture |
| `cardano.bean.wdrlDelegated.blockEnforce` | `MonitoredRule.java` (`WITHDRAWALS_DELEGATED`), as above | INSTANCE (mutable) | (ii) | ISVALID-GAPS item 2, `ConwayWdrlNotDelegatedToDRep` (PV10+) on the block path; **WS65 (2026-10-01, owner decision): on by default** (`=false` is the kill-switch back to count-only) — enforcement rollout posture |
| `cardano.bean.invalidTxRules.blockEnforce` | `MonitoredRule.java` (`INVALID_TX_RULES`), as above | INSTANCE (mutable) | (ii) | ISVALID-GAPS item 3, the UTXO/UTXOW rules upstream also runs on an `is_valid = false` tx; **WS65 (2026-10-01, owner decision): on by default** (`=false` is the kill-switch back to count-only) — enforcement rollout posture |
| `cardano.bean.refScriptBlockCap.blockEnforce` | `MonitoredRule.java` (`REF_SCRIPT_BLOCK_CAP`), as above | INSTANCE (mutable) | (ii) | ISVALID-GAPS item 4, Conway BBODY `BodyRefScriptsSizeTooBig`; **WS65 (2026-10-01, owner decision): on by default** (`=false` is the kill-switch back to count-only) — enforcement rollout posture |
| `cardano.bean.outputAddress.blockEnforce` | `MonitoredRule.java` (`OUTPUT_ADDRESS`), as above | INSTANCE (mutable) | (ii) | L-NET-POINTER, the per-era `fromCborBothAddr` address decode where it is stricter than the old shape check (header bits, trailing bytes from PV7, 32/16/16-bit pointer from PV9); off by default, counted and logged; admission always enforces — enforcement rollout posture |
| `cardano.bean.ledger.babbageOutputsAtV7` | `ConwayOutputCodec.java` (`BABBAGE_AT_V7_PROPERTY`, `babbageAtV7Configured()`) | LIVE (read once per Babbage body) | (ii) | Babbage outputs at decoder version 7: a Babbage block decoded by its era arm (`TxPartGrammar.decoderVersionOfBlockArm(6) = 7`; chunk replay, history scan, Babbage-tagged mempool submission) has its outputs' addresses judged as upstream's `fromCborRigorousBothAddr True` (no trailing bytes, unbounded pointer) instead of the lenient 6; default **true** since the count-first scan of real Babbage history was clean (0 disagreements: mainnet chunks 3347-6188, PreProd 163-3184, Preview 59-12920), `false` restores the lenient reading; Alonzo and earlier, era-unknown readers and stored outputs are unaffected |
| `cardano.bean.poolVrfDuplicate.blockEnforce` | `MonitoredRule.java` (`POOL_VRF_DUPLICATE`), as above | INSTANCE (mutable) | (ii) | WS47/WS53, upstream `VRFKeyHashAlreadyRegistered` (Shelley `Pool.hs`, protocol major ≥ 11) judged against the certificate fold; enforced at mempool admission and forge, off by default on the block path (counted and logged) — enforcement rollout posture |
| `cardano.bean.poolBlsDuplicate.blockEnforce` | `MonitoredRule.java` (`POOL_BLS_DUPLICATE`), as above | INSTANCE (mutable) | (ii) | W49, upstream `BlsKeyAlreadyRegistered` (Dijkstra `Pool.hs:250-268`, cardano-ledger #6226) judged against the certificate fold's BLS-key maps plus the live tip ownership source; enforced at mempool admission and forge, off by default on the block path (counted and logged) — enforcement rollout posture |
| `cardano.bean.blockBodySize.blockEnforce` | `MonitoredRule.java` (`BLOCK_BODY_SIZE`), sampled per `BlockValidator` (`blockBodySizeEnforce`; `setBlockBodySizeEnforce` mutator) | INSTANCE (mutable) | (ii) | D-BSIZE, BBODY `WrongBlockBodySizeBBODY`: declared `block_body_size` vs the size of the body the header's hash commits; judged once per fetched block on the `--target` and multi-peer follow boundaries; off by default, counted and logged — enforcement rollout posture |
| `cardano.bean.scriptWellFormed.blockEnforce` | `MonitoredRule.java` (`SCRIPT_WELL_FORMED`), as above | INSTANCE (mutable) | (ii) | NDC-2, UTXOW `MalformedScriptWitnesses`/`MalformedReferenceScripts` (Sum 16/17, `Babbage/Rules/Utxow.hs:249-290`): a witness or reference script that does not `deserialiseScript` at the ledger's protocol version; **on by default since `44aaf87ec` (2026-10-27, the NDC-2 graduation after zero soak divergences on all three networks)** (`=false` is the kill-switch back to counted and logged on the block path); admission enforces independently; **Leios Gate B (the fold of a certified, followed EB closure, `LedgerHandleTxApplier`) ALWAYS counts this rule and never enforces it, whatever the property says (owner decision 2026-11-09: upstream `applyLeiosClosure` folds with `ValidateNone`)**; the followed-block path and the Dijkstra hierarchy judge keep the configured posture — enforcement rollout posture |
| `cardano.bean.scan.scriptWellFormed` | `HistoryBlockDecode.java` (`SCRIPT_WELL_FORMED_PROP`) | JVM (read per block) | (i) | NDC-2 count-first evidence for `cardano.bean.scriptWellFormed.blockEnforce`: the history decode scan also judges every Babbage-or-later transaction with `ScriptWellFormedness.describeMalformed` at its block header's major and reports a malformed script as a finding; off by default, one flat decode per distinct Plutus script, so a separate opt-in run; the count over settled history must be zero before the rule is enforced. The judge runs under the plutus release of the node's generation (`Phase2Validator.plutusRules`): a Babbage/Conway block at `LeiosPrototype.active()` (W35 unless overridden, what mainnet/preprod/preview arm); a Dijkstra block (magic-164) REQUIRES `-Dcardano.bean.leios.prototype=<w42|w49>` naming the generation that node arms (w42 with its w43/w44/w45 aliases on the prototype line, w49 on the rc-2026w49 chain), else the scan reports one block finding and judges none of its transactions (`HistoryBlockDecode.scanGeneration`) |
| `cardano.bean.delegatorRegistered.blockEnforce` | `MonitoredRule.java` (`DELEG_DELEGATOR_REGISTERED`), as above | INSTANCE (mutable) | (ii) | NDC-4 DELEG, `StakeKeyNotRegisteredDELEG` on a delegation from an unregistered credential (`Conway/Rules/Deleg.hs:284-287`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.delegateePool.blockEnforce` | `MonitoredRule.java` (`DELEG_DELEGATEE_POOL`), as above | INSTANCE (mutable) | (ii) | NDC-4 DELEG, `DelegateeStakePoolNotRegisteredDELEG` (`Deleg.hs:218-222`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.delegateeDRep.blockEnforce` | `MonitoredRule.java` (`DELEG_DELEGATEE_DREP`), as above | INSTANCE (mutable) | (ii) | NDC-4 DELEG, `DelegateeDRepNotRegisteredDELEG` (`Deleg.hs:223-229`, not in the protocol-9 bootstrap phase); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.poolMinCost.blockEnforce` | `MonitoredRule.java` (`POOL_MIN_COST`), as above | INSTANCE (mutable) | (ii) | NDC-4 POOL, `StakePoolCostTooLowPOOL` (`Shelley/Rules/Pool.hs:252-261`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.poolRetireRegistered.blockEnforce` | `MonitoredRule.java` (`POOL_RETIRE_REGISTERED`), as above | INSTANCE (mutable) | (ii) | NDC-4 POOL, `StakePoolNotRegisteredOnKeyPOOL` on a `PoolRetire` (`Pool.hs:308`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.committeeCerts.blockEnforce` | `MonitoredRule.java` (`COMMITTEE_CERTS`), as above | INSTANCE (mutable) | (ii) | NDC-4 committee, GOVCERT `ConwayCommitteeHasPreviouslyResigned`/`ConwayCommitteeIsUnknown` (`Conway/Rules/GovCert.hs:188-207`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.committeeVoters.blockEnforce` | `MonitoredRule.java` (`COMMITTEE_VOTERS`), as above | INSTANCE (mutable) | (ii) | NDC-4 committee, the committee half of GOV `VotersDoNotExist` (Sum 14) and `UnelectedCommitteeVoters` (Sum 18, protocol major 11+; `Conway/Rules/Gov.hs:593-604, 652-664`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govVoteExpiry.blockEnforce` | `MonitoredRule.java` (`GOV_VOTE_EXPIRY`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `VotingOnExpiredGovAction` (`Conway/Rules/Gov.hs:356-362`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govPrevAction.blockEnforce` | `MonitoredRule.java` (`GOV_PREV_ACTION`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `InvalidPrevGovActionId` (`Governance/Proposals.hs:297-333`, `Conway/Rules/Gov.hs:564-566` at a8202cd7f3); **on by default since 2026-11-14** (owner "fix and flip"; Opus review F1 of fr/govaction-cbor), `=false` is the kill-switch back to count-only. Refuses on the block path only what it can judge: a parent tabled under another purpose is refused with or without roots (an action id fixes its purpose); no parent beside an enacted root is refused only with the roots known (a leg across a boundary or a stale RATIFY chain has none) and only for a root an exact source gave (snapshot `pRoots`), a root only bean's own RATIFY tally vouches for is counted (R1); a named parent that is neither the root nor tabled nor an earlier proposal of the transaction rests on bean's tabled set and is counted, never refused. Admission enforces regardless (and refuses what it cannot judge). Real-data counts before the flip: preprod e314 soak (110474 blocks) judged 6 / 0 divergences, preview e1443 (36951 blocks) 15 / 0, mainnet e656 (118105 blocks) 0 / 0, preprod e257 (cabol-midnight store, 19378 blocks) 0 / 0 |
| `cardano.bean.govVotersExist.blockEnforce` | `MonitoredRule.java` (`GOV_VOTERS_EXIST`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, the DRep and stake-pool half of `VotersDoNotExist` (`Conway/Rules/Gov.hs:593-604`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govVoteOrder.blockEnforce` | `MonitoredRule.java` (`GOV_VOTE_ORDER`), judged in `BlockValidator.governanceDivergences` | INSTANCE (mutable) | (ii) | CN12, `GovActionsDoNotExist` across the transactions of one block (`Conway/Rules/Gov.hs:592`): a vote may name only a parent-state action or one proposed by the same or an earlier valid transaction; off by default (OWNER 2026-12-06, count-first), counted and logged on the block path, `=true` refuses the block |
| `cardano.bean.foldInvalidBootstrapWitness.enforce` | `FoldWitnessRule.java` (`ENFORCE_INVALID_BOOTSTRAP_PROPERTY`), read per transaction in the import fold | PROCESS | (ii) | CN6, `InvalidWitnessesUTXOW` for a bootstrap witness whose signature does not verify when no consumed output needs it; off by default (OWNER 2026-12-06, count-first): the fold counts it always (`FoldWitnessRule.invalidUnneededBootstrapWitnesses`, printed by `ImportFoldSpanMain`), `=true` refuses the transaction |
| `cardano.bean.auxScriptsWellFormed.blockEnforce` | `MonitoredRule.java` (`AUX_SCRIPTS_WELL_FORMED`), judged in `AuxiliaryDataRules.requireAuxiliaryScriptsWellFormed` | INSTANCE (mutable) | (ii) | CN4, `InvalidMetadata` for a Plutus script in `#6.259` auxiliary data (keys 2-5) that does not deserialise (`validateTxAuxData`, `Alonzo/TxAuxData.hs:363-372`); off by default (OWNER 2026-12-06, count-first): counted (`LedgerValidator.auxScriptDisagreementCount`) and logged on every path and admitted, `=true` refuses the transaction. Static Dijkstra level judges read the process property |
| `cardano.bean.govTreasuryAccounts.blockEnforce` | `MonitoredRule.java` (`GOV_TREASURY_ACCOUNTS`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `TreasuryWithdrawalReturnAccountsDoNotExist` (Sum 17, `Conway/Rules/Gov.hs:504-519`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govGuardrails.blockEnforce` | `MonitoredRule.java` (`GOV_GUARDRAILS`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `InvalidGuardrailsScriptHash` (`Conway/Rules/Gov.hs:420-426`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.plutusTextMemory.blockEnforce` | `MonitoredRule.java` (`PLUTUS_TEXT_MEMORY`), as above | INSTANCE (mutable) | (ii) | NDC-1, plutus `Text` argument memory per builtin semantics variant: characters under A-C, UTF-8 bytes `quot` 4 under D/E (`ExMemoryUsage.hs:325-340`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.leiosCertCrossEpoch.blockEnforce` | `MonitoredRule.java` (`LEIOS_CERT_CROSS_EPOCH`), read by `HeaderValidator.leiosBlockPathChecks` on each Dijkstra header | LIVE | (ii) | W42-4b D2: a certificate whose announcement is in an earlier epoch. Off by default: counted and logged (`bean_leios_cert_cross_epoch_total`), and the W41 age check still decides. `=true` refuses the header as `LeiosCertWithoutAnnouncement`. The forge (W42-4a) enforces from the start and does not read this property — enforcement rollout posture |
| `cardano.bean.leiosPoolVrfOccurrence.blockEnforce` | `MonitoredRule.java` (`LEIOS_POOL_VRF_OCCURRENCE`), sampled per `LedgerValidator` when `withdrawalPrototype` is at least W42 | INSTANCE (mutable) | (ii) | W42-7-R1 D2: `9df9f98c` `Pool.hs:265-274` occurrence count (exactly one when the VRF is the pool's active or future key, absent otherwise). Off by default on the block path: counted and logged. `=true` refuses the transaction. Admission and the forge re-check enforce from the start and do not read this property. Below W42 the block path still counts `poolVrfDuplicate` — enforcement rollout posture |
| `cardano.bean.leiosInvalidArm.blockEnforce` | `MonitoredRule.java` (`LEIOS_INVALID_ARM`), sampled per `DijkstraLedgerValidator` when the body is at least W42 and `is_valid` is false | INSTANCE (mutable) | (ii) | W42-6 D2: invalid-arm treasury at every level, and the batch non-distinct reference-script cap. Off by default on the block path: counted and logged (`bean_leios_invalid_arm_total`). `=true` refuses the transaction. Admission and Gate B enforce from the start and do not read this property. Below W42 the invalid arm keeps DJINVALID-1 — enforcement rollout posture |
| `cardano.bean.leiosSubtxExunits.blockEnforce` | `MonitoredRule.java` (`LEIOS_SUBTX_EXUNITS`), sampled per `DijkstraLedgerValidator` on the block path when the body is at least W42 | INSTANCE (mutable) | (ii) | W42-5-R1/R2 D2: the W42 total (top plus every sub-transaction) would fail the fee or `ExUnitsTooBigUTxO`. Off by default on the block path: the top's own redeemers are priced, and the total is counted and logged (`bean_leios_subtx_exunits_total`). `=true` refuses the transaction with the total's verdict. Admission and the forge enforce the total from the start and do not read this property. Below W42 the total is the top — enforcement rollout posture |
| `cardano.bean.blockExUnits.blockEnforce` | `MonitoredRule.java` (`BLOCK_EX_UNITS`), sampled per `BlockValidator` | INSTANCE (mutable) | (ii) | Z-BLOCKEXU / IF-BLOCKEXU-4: Alonzo/Conway/Dijkstra BBODY `TooManyExUnits` over the block's top-level transactions. Enforced when `=true` or when `enforce && cardano.bean.ratify.enact` (on by default since C5-PP); `=false` is the kill-switch back to count-only — enforcement rollout posture |
| `cardano.bean.pastHorizon.blockEnforce` | `LedgerValidator.java` (`PAST_HORIZON_BLOCK_ENFORCE_PROP`) and `BlockValidator.java` | LIVE | (ii) | X67 / W4-S304-1: Plutus validity-interval `TimeTranslationPastHorizon` on the block path when no explicit `ForecastHorizon` is attached. Off by default (counted in O(1) via `pastHorizonMonitoredCount`); `=true` enforces the per-block horizon — enforcement rollout posture |


## network-protocols

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.txsub2.ingest.pipeline` | `TxSubmission2Server.java:81` (`PIPELINE_DEFAULT`) | FROZEN | (i) | opt-in perf path, process-wide default |
| `cardano.bean.txsub2.ingest.response.seconds` | `TxSubmission2Server.java:191` (`IdlePolicy.seconds("response",…)`) | LIVE | (ii) | re-read on **every** `IdlePolicy.defaults()` call, i.e. every inbound connection without an explicit policy — anti-wedge timing tuned to a network's tx-flood profile |
| `cardano.bean.txsub2.ingest.peerIdle.seconds` | same, `seconds("peerIdle",…)` | LIVE | (ii) | " |
| `cardano.bean.txsub2.ingest.hardIdle.seconds` | same, `seconds("hardIdle",…)` | LIVE | (ii) | " |
| `cardano.bean.txsub2.ingest.poll.seconds` | same, `seconds("poll",…)` | LIVE | (ii) | " |
| `cardano.bean.txsub.trace` | `TxSubmission2Client.java:62` (`TXSUB_TRACE`) | FROZEN | (iii) | on by default |
| `cardano.bean.txdiffuse.hex` | `TxSubmission2Client.java:72` (`DIFFUSE_HEX`) | FROZEN | (iii) | off by default, verbose hex dump |
| `bean.dns.resolver.threads` | `LedgerPeerDiscovery.java:52` (`RESOLVER_THREADS`) | FROZEN | (i) | sizes the shared `RESOLVE_POOL` (A6: verified safe, process-wide by design) |
| `bean.dns.lookup.timeout.ms` | `LedgerPeerDiscovery.java:63` (`PER_LOOKUP_TIMEOUT_MILLIS`), `SystemDnsResolver.java:50` (`DNS_TIMEOUT_MILLIS`), `FullNodeMain.java:1507` (LIVE, boot-time) | FROZEN ×2 + LIVE (boot) | (i) | **this is exactly the NodeConfig `System.setProperty` wart** — `--dns-timeout-ms` writes this key, and only works because `parse()` happens to run before `LedgerPeerDiscovery`/`SystemDnsResolver` classload; see the fix below |
| `bean.dns.round.timeout.ms` | `LedgerPeerDiscovery.java:67` (`DEFAULT_OVERALL_BUDGET_MILLIS`) | FROZEN | (i) | same wart family (not itself set by `--dns-*`, but frozen the same way) |
| `bean.dns.nonblocking` | `FullNodeMain.java:1505` (LIVE, boot-time) | LIVE (boot) | (i) | set by `--dns-nonblocking`; read once at composition time so no freeze hazard here |
| `cardano.bean.leios.notify.rotate` | `LeiosEbFollower.java` (`NOTIFY_ROTATE_PROPERTY`) | LIVE | (ii) | Leios-only |
| `cardano.bean.leios.notify.diag` | `LeiosNotifyDiag.java` (`DIAG_PROPERTY`) | LIVE | (ii) | Leios-only |

## node-app

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.n2c.lsq.pastPoints` | `LocalStateQueryDispatcher.java` (`PAST_POINTS_PROPERTY`); read by `PastPointWiring.wire` (fixes the mode) and by `pastPointsEnabled()` per acquire | LIVE (boot) | (i) | HC21, default false: LocalStateQuery acquires of any point in the volatile window, answered at that point. Off keeps upstream-compatible tip-only acquires and records no typed priors. Set at launch only: the journal's typed priors and the resolver are fixed at boot. Flip only after a zero-disagreement oracle (count first, then flip). |
| `cardano.bean.n2c.lsq.pastPointShadow` | `LocalStateQueryDispatcher.java` (`SHADOW_PROPERTY`); read once by `PastPointWiring.wire` | LIVE (boot) | (iii) | HC21, default false; ignored when `pastPoints` is on. Binds the resolver without serving: each granted tip acquire is pinned and compared with the live answer while the tip holds, exported as `bean_lsq_pin_shadow_queries_total{result=…}`. Captures are released when the tip moves or by a 5 s idle sweep. Evidence for the `pastPoints` flip. |
| `cardano.bean.follow.catchupFastPath` | `CatchupCadence.java:60` (`FAST_PATH_ENABLED`) | **FROZEN (de-frozen in this step)** | (i) | see "Fix 2" below — its own javadoc names the class-load hazard by name |
| `cardano.bean.header.diag` | `PeerHeaderValidator.java:107` (`DIAG`) | FROZEN | (iii) | independent copy of the consensus-module flag above |
| `cardano.bean.peer.leadership` | `PeerHeaderValidator.java:167` (`LEADERSHIP_MODE`) | FROZEN | (ii) | leader-stake threshold rollout mode (off/monitor/enforce) |
| `cardano.bean.peer.leadership.off` | `PeerHeaderValidator.java:169` (same `LEADERSHIP_MODE`) | FROZEN | (ii) | legacy kill-switch, folded into the same resolution |
| `cardano.bean.peer.vrfKeyBinding` | `BootConfigStage.java:269` (via `VrfKeyBinding.PROPERTY`) | LIVE (boot) | (ii) | header VRF-key binding (K-VRFBIND) posture: `enforce` (default) / `monitor` / `off`; any other value aborts the boot; the parsed `VrfKeyBinding` is threaded to the validators, not re-read |
| `cardano.bean.chain-extension.enforce` | `FullNodeMain.java:438` | LIVE (boot) | (ii) | enforcement posture override |
| `cardano.bean.snapshot-roots.enforce` | `BootConfigStage.java:283-285` (`EnforcementPosture.resolvePinnedSnapshotRoots`) | LIVE (boot) | (ii) | F4 pinned Mithril roots. Default ON under the enforce posture since 2026-10-14 (owner: "count first, then flip"; 60 of 60 public snapshots accepted): a `--snapshot` boot on mainnet, preprod or preview verifies the ancillary manifest and the certificate chain against Bean's bundled keys (`node-app/src/main/resources/mithril/vkeys/<net>/`) and a public follower verifies STRICT. `=false` is the kill-switch (any other value keeps it on); the monitor posture turns it off too. A change of Mithril's genesis or ancillary key refuses every new snapshot until Bean ships the new key; see `USAGE.md` |
| `cardano.bean.bootstrap-witness.enforce` | `FullNodeMain.java:444` | LIVE (boot) | (ii) | enforcement posture override |
| `cardano.bean.boot.timers` | `BootTimers.java:54` (`PROPERTY`) | LIVE (once, boot) | (ii) | Default off. `true` emits one `[boot-timers]` line (wall ms, RSS) per wrapped large-UTxO boot phase; diagnostic only, no behaviour change. |
| `cardano.bean.stake.check` | `FullNodeMain.java:1336` | LIVE (boot) | (iii) | #159 σ-exactness diagnostic, off by default |
| `bean.dns.nonblocking`, `bean.dns.lookup.timeout.ms` | `FullNodeMain.java:1505,1507` | see network-protocols rows | | |
| `cardano.bean.ratify.enact` | `Enact.ratifyEnactConfigured` (read in `GovernanceBoot.buildRatifyMonitor`, `ValidationStage`, `BlockValidator`, `MonitoredRule`, `RatifyEnactShadow`) | LIVE (boot) | (ii) | Default ON since C5-PP (2026-11-14): the parameters the RATIFY monitor enacts at each boundary are the ones the block validator, the multi-peer gate, the mempool/forge and N2C use, as upstream's `curPParams` (preprod raised `maxTxExUnits.mem` to 17.5M at epoch 305 and a snapshot-frozen 16.5M refused those blocks). `=false` is the escape hatch: the snapshot's parameters stay, and where the monitor enacted others a divergence under the held ones is unjudged (held), not refused |
| `cardano.bean.ratify.shadow` | `RatifyEnactShadow.java` (`PROPERTY`, read once in `attach`, called from `ValidationStage.arm`) | LIVE (boot) | (iii) | RATIFY-enact shadow ("count, then flip", owner 2026-11-02): records the full enactment `ratify.enact` would apply at each boundary and checks it against chain evidence; count only, default on, `=false` is the kill-switch; see `USAGE.md` |
| `cardano.bean.ratify.shadow.csv` | `RatifyEnactShadow.java` (`CSV_PROPERTY`, read once in `attach`) | LIVE (boot) | (iii) | where the shadow's per-epoch CSV goes (default `<db>/ratify-enact-shadow.csv`), the input of `scripts/ratify-shadow-check.py` |
| `cardano.bean.leios.closure.stallMillis` | `FullNodeMain.java:2107` (`liveClosureStallMillis`) | LIVE (boot) | (ii) | Leios-only, current active work area (leios-closure-multisource-repair) |
| `cardano.bean.leios.closure.prefetch.parallelism` | `LeiosClosurePrefetchPool.java` (`PARALLELISM_PROPERTY`, read in `resolveParallelism()`, called once per pool at `FoldSinkStage.build`) | LIVE (boot, effectively FROZEN per pool instance) | (i) | WS85: global bound on concurrent background EB-closure prefetches (default 4) — a throughput/concurrency knob, not a network-correctness one |
| `cardano.bean.leios.closure.prefetch.perPeer` | `LeiosClosurePrefetchPool.java` (`PER_PEER_PROPERTY`, read in `resolvePerPeer()`, same call site) | LIVE (boot, effectively FROZEN per pool instance) | (i) | WS85: bound on concurrent prefetches toward the primary closure source (default 2); same category as above |
| `cardano.bean.leios.cert.journal` | `LeiosCertJournal.java` (`PROPERTY`; read once when `LeiosLedgerCertVerifier` is built) | LIVE (boot) | (iii) | WS72/WS93 diagnostic, default unset = off: appends one JSON line per judged Leios certificate (epoch, parent, verdict, bitfield) to the named file. Measurement only; never changes a verdict. |
| `cardano.bean.mithril.<entity>.mode` (`msd`, `csd`, `ctx`, `cdb`; prefix `cardano.bean.mithril.`) | `MithrilEntityFlags.java` (`PROPERTY_PREFIX` + entity + `PROPERTY_SUFFIX`, resolved once at signer start) | LIVE (boot) | (i) | Mithril full-signer rollout flag per signed entity: `off` / `shadow` / `sign`. Defaults: `sign` for MithrilStakeDistribution (which never honours `off`), `off` for the other three. An unrecognised value falls back to that entity's default with an ERROR line. Plan: `lode/plan/2026-10-04-mithril-full-signer-implementation.md`. |
| `cardano.bean.mithril.<entity>.reenable` (`csd`, `ctx`, `cdb`; `msd` is ignored) | `MithrilEntityFlags.java` (`REENABLE_SUFFIX`, `reenableRequested`), applied in `MithrilEntityWiring.java` before the entities are built | LIVE (boot) | (i) | One-shot operator re-enable. `true` (trimmed, case-insensitive; any other value is false) clears that entity's persisted disable under `<db>/mithril/policy` at wiring, whatever its origin (MANUAL, fault, or automatic), and logs at WARNING the previous origin and reason. Without it a disable survives restarts. Default unset. Remove it after the boot: left set, it clears the next fault at the next restart too. Never applies to MithrilStakeDistribution (it cannot be disabled). Only read when at least one entity is not `off` (otherwise nothing is wired). Runbook: `lode/runbooks/mithril-full-signer.md`. |
| `cardano.bean.mithril.metrics.timers.enabled` | `MithrilMetrics.java` (read once at construction); `history/BackfillTimers.java` (`PROPERTY`, read once at `MithrilHistoryBackfillMain` start) | LIVE (boot) | (iii) | Default off. Enables the per-entity Mithril phase timers (tail build, map root, digest, mark read, beacon-visible→POST). In the off-box history backfill tool it enables the per-phase timers (fetch wait, download+unpack, SHA-256, decode, reconstruction, range append, fsync, digest append, cursor save), a 60 s progress line with the marginal chunks/s, and the final phase table. Instrumentation only. |
| `cardano.bean.mithril.csd.guard-blocks` | `CsdBoundaryGuard.java` (`MIN_BLOCKS_PROPERTY`, read once when the entities are wired at signer start) | LIVE (boot) | (i) | Default `5`. A `CardanoStakeDistribution` is signed only once the chain tip is at least this many blocks past the first block of the new epoch, so a shallow rollback across the boundary cannot revise the mark after a signature was posted (plan section 9). A negative or non-numeric value falls back to the default. Only read when `cardano.bean.mithril.csd.mode` is not `off`. |
| `cardano.bean.leios.eb.enforce` | `FullNodeMain.java:2140` | LIVE (boot) | (ii) | Leios-only EB validation gate mode |
| `cardano.bean.leios.cert.enforce` | `EbFoldingBlockSink.java` (`liveCertEnforce`, `CERT_ENFORCE_DEFAULT`; per-sink `setCertEnforce`, wired in `FoldSinkStage`) | LIVE (boot) | (ii) | L-CERT / F5: act on the certificate verdict — refuse a freshly applied CertRB whose certificate is not VALID against bean's ledger committee (INVALID, or UNVERIFIABLE: no committee or no known announcing parent), as upstream `Forker.applyBlock` (ouroboros-consensus `1f2984cc` `Forker.hs:641-667`). Default ON (owner 2026-11-14); `false` (trimmed, case-insensitive) observes only: verdicts counted on the `leios-cert` status line and the certified closure folds. Not acted on while the node reapplies its own chain (boot replays before `FinishStage` arms the shared `LeiosCertEnforceGate`, and the deep re-anchor re-derive), as upstream `ReapplyVal` skips the check. Only boots with `--leios` (LF1) |
| `cardano.bean.leios.cert.structural.enforce` | `EbFoldingBlockSink.java` (`liveStructuralEnforce`, `CERT_STRUCTURAL_ENFORCE_DEFAULT`; per-sink `setCertStructuralEnforce`, wired in `FoldSinkStage`) | LIVE (boot) | (ii) | L-CERT R3 / F5: reject a block whose header and body disagree about Leios (upstream `blockMatchesHeader`: `leios_certified` must match the body's certificate, and a body carries a certificate XOR transactions). Production default ON; `false` counts the mismatch as `malformed` and applies the block. Like `cardano.bean.leios.cert.enforce`, not acted on while the node reapplies its own chain (`LeiosCertEnforceGate`). The sink's own field default stays opt-in for test compositions. Only boots with `--leios` (LF1) |
| `cardano.bean.phase2.enforce` | `FullNodeMain.java:3084, 3966` (2 independent LIVE reads, both boot-time, feeding `EnforcementPosture.resolvePhase2Enforce`) | LIVE (boot) ×2 | (ii) | plus the `Mempool` INSTANCE reader above — **4 total readers of this one key** across the codebase; all consistent (same key, same semantics) but worth knowing before touching it |
| `cardano.bean.replay.parallel` | `FullNodeMain.java:3142` | LIVE (boot) | (i) | serial-vs-parallel from-genesis replay driver, a perf escape hatch |
| `cardano.bean.sync.fastCatchUp` | `node/sync/SettledCatchUpBoot.java` (`PROPERTY`, `enabled`) | LIVE (boot, once) | (i) | the settled catch-up stage over the settled residue of a snapshot boot (fast-sync plan W4). Default `false` in workstream W4; the flip to `true` is W7, after the parity gate. `false` leaves the whole gap to the follower. The old `BEAN_TURBO_RESIDUE` is a deprecated alias that logs one WARNING and changes nothing, except that `0` or `false` forces the stage off. An `Error` inside the stage is not a fallback: it ends the boot. The stage fetches only from the follow set the operator configured: `--peers`, or the governor set (roots first, then public ledger-pool relays) when `--ledger-peers N` is set (closed pool: no PeerSharing refill, no harvested ledger relays). With `--ledger-peers` the minimum of 2 responding peers and the strict majority are counted over public relays (owner decision D9). The settled boundary is a block number: no block above `quorum tip - k` is stored, the handoff above it is refused, and the snapshot height must be agreed by the probed peers |
| `cardano.bean.sync.fastCatchUp.budgetMinutes` | `node/sync/SettledCatchUpBoot.java` (`BUDGET_PROPERTY`, `budgetMillis`) | LIVE (boot, once) | (i) | wall-clock budget of the whole settled catch-up stage, default 180. On expiry the stage ends at WARNING (`bean_sync_fast_catchup_fallback_total{reason="budget"}`), writes no nonce checkpoint, and the follower takes the rest |
| `cardano.bean.sync.timers` | `node/sync/SyncTimers.java` (`PROPERTY`, `fromSystemProperty`), read once in `BootConfigStage.resolve` and carried as `BootConfig.syncTimers` | LIVE (boot, once) | (iii) | Default off; only the value `true` arms it. Per-phase timers of the apply side of the sync path (fast-sync plan W0): the boot replay (`ParallelSettledReplay`, `SettledSinkReplay`), one block through the composed core sink on the replay and on the follow, and the 60 s checkpoint loop. Logs one `[sync-timers]` line per `cardano.bean.sync.timers.sampleEvery` applied blocks (default 1,000; round 11: `=1` prints every block), one trailing line at shutdown (round 11 JVM hook), and one `replay total` line at the end of the boot replay. Every number is a marginal rate between two samples, per block, as `wall ms/cpu ms/alloc KB`: `read`, `decode`, `apply` and its parts `utxo`, `governance` (`gov.undo`, `gov.gov-state` = `GovState.applyAll`, `gov.vote-delegation` = `VoteDelegationState.applyAll`, `gov.rest`), `gov-enact`, `pv-enact`, `sigma`, `mempool`, `ratify`, `apply.other`; then `off.checkpoint-utxo` and `off.checkpoint-ledger` (wall ms of the checkpoint loop per applied block), `gc-pause` and the 1-minute `load`. Catch-up phases (W0, second part), same line and units: multi-peer follow `follow.header-intake`, `follow.header-check`, `follow.body-fetch`, `follow.body-check`, `follow.handoff` (round 11: fetch task to follow-thread wait, wall only), `follow.gate`, `follow.reorg` (and `follow.store` = `follow.reorg` less `apply`), recorded in `MultiPeerFollower` and `ChainDbReorgExecutor`; settled catch-up stage `stage.fetch-wait`, `stage.decode`, `stage.body-check`, `stage.header-check`, `stage.confirm`, `stage.judge`, `stage.store-fold` (and `stage.store`), `stage.handoff`, recorded in `SettledCatchUpStore` and `SettledCatchUpBoot`; the parity drivers print `settled-span`/`tail` total lines. Each call site pays one test of a null span when unset (`Regression_fs_w0_*`). Unset, nothing is installed: no wrapper in the sink fan-out, no clock read; on the path of a block the replay driver tests one flag per batch of 256 blocks and the governance fold one reference per fold; the checkpoint loop tests the flag once for each of its two writes per minute. It changes no state (`SyncTimersWiringTest`). |
| `cardano.bean.sync.timers.sampleEvery` | `node/sync/SyncTimers.java` (`SAMPLE_EVERY_PROPERTY`, `sampleEvery()`), read once at boot in `fromSystemProperty`; also drives the gate-summary cadence (`timers.sampleEveryBlocks()`) | LIVE (boot, once) | (iii) | Round 11: applied blocks between two `[sync-timers]` lines, so `=1` prints every block. Default 1,000 (unchanged); unset, blank or unparsable means the default; below 1 clamps to 1. Only read when `cardano.bean.sync.timers=true`; zero cost when the timers are off. |
| `cardano.bean.validation.timers` | `node/sync/ValidationTimers.java` (`PROPERTY`, `fromSystemProperty`), armed per driver (`GenesisReplayMain`, `TurboChunkSyncMain`) and on the node boot for the header probe (`FullNodeMain.installBootGuards` → `HeaderValidator.setProbe`) | LIVE (boot, once; tool drivers read it at start) | (iii) | Default off; only the value `true` arms it. The from-genesis validation-cost split: per-phase wall timers accumulated over a window of 1,000 applied blocks and logged as marginal ms per block (`[validation-timers] window`), plus a trailing partial window and a `total` line at the end of the run (and at shutdown). One window carries block, transaction and script counts (Plutus witness-set scripts by language, native scripts, evaluated redeemers). Phases: `hdr.*` (one header through `HeaderValidator.verify`: `decode`, `vrf`, `kes`, `opcert`, `leader`; recorded only where headers are validated — the follow path), `body.*` (one block through the validating fold: `decode`, `witness-vkey` Ed25519 batch, `witness-rule` including bootstrap verifies, `native` (no from-genesis path judges native scripts yet: always zero), `plutus` phase-2 evaluation, `utxo` transition, `rules` value conservation), `chain.link` (turbo batch continuity) and `store.commit` (batch append plus fsync). The phases of one level are sequential spans, so they sum to at most the window wall (except `body.plutus` in the parallel soak, which is summed worker time and can exceed wall). Each call site pays one null test when unset (`ValidationTimersTest`, `ValidationTimersReplayTest`, `HeaderValidatorProbeTest`). |
| `cardano.bean.follow.staleForkReanchor` | `FullNodeMain.java:4796` | LIVE (boot) | (ii) | Fix 1 rollout mode, gated on the no-relay multi-peer producer path |
| `cardano.bean.follow.crossingRejoin` | `MultiPeerFollower.java` (`CROSSING_REJOIN_MODE_PROP` → `crossingRejoinMode`) | INSTANCE (resolved once at construction, immutable thereafter per its own javadoc) | (ii) | Phase-2c crossing-rejoin rollout mode (forge-on-partition guard (a)), gated on the no-relay multi-peer producer abandon path: OFF (default) is byte-identical to the pre-2c path, MONITOR logs the would-be rejoin without acting, ENFORCE rejoins at the crossing |
| `cardano.bean.forge.readiness.warnMillis` | `MempoolPruneBlockSink.java:428` (`READINESS_WARN_MILLIS`) | FROZEN | (iii) | an observability warn-threshold, not behaviour-changing |
| `cardano.bean.follow.stall.millis` | `NodeFollower.java:149` (`followStallMillis()`) | LIVE | (ii) | single-peer follow stall window; slot-time-relative, so network-dependent in principle |
| `cardano.bean.liveness.window.millis` | `MultiPeerFollower.java:550` (`LIVENESS_STALL_WINDOW_MILLIS`) | FROZEN | (ii) | **one of the "four frozen windows" — explicit non-goal, LEFT ALONE** (see below) |
| `cardano.bean.delivery.drought.window.millis` | `MultiPeerFollower.java:569` (`STALL_DELIVERY_DROUGHT_MILLIS`) | FROZEN | (ii) | same non-goal group |
| `cardano.bean.follow.failopen.off` | `MultiPeerFollower.java:675` (`FAIL_OPEN_ENABLED`) | FROZEN | (ii) | same non-goal group |
| `cardano.bean.forge.partitionVetoConfirmFires` | `MultiPeerFollower.java` (`PARTITION_CONFIRM_FIRES_PROP` → `partitionConfirmFires`) | INSTANCE (resolved once at construction, immutable thereafter per its own javadoc) | (ii) | same non-goal group (the 4th "window" — actually INSTANCE-frozen, not class-load FROZEN; see note under "Left alone" below) |
| `cardano.bean.mempool.trace` | `MempoolTxMonitor.java:45` | FROZEN | (iii) | independent copy, see ledger-conway |
| `cardano.bean.nonce.verify.statefile` | `HeaderMonitor.java:292` | INSTANCE | (iii) | the gated nonce-verify diagnostic (memory: "verification oracle") |
| `cardano.bean.nonce.verify.slot` | `HeaderMonitor.java:293` | INSTANCE | (iii) | " |
| `cardano.bean.phase2.parallel` | `GenesisReplayMain.java:239` | LIVE (tool) | (iii) | batch replay tool config |
| `cardano.bean.replay.offheap` | `GenesisReplayMain.java:317` | LIVE (tool) | (iii) | " |
| `cardano.bean.replay.heapProbe` | `node/replay/HeapProbe.java` (`EVERY`), installed by `GenesisReplayMain` | LIVE (tool) | (iii) | Default off (0); `N` > 0 samples the from-genesis replay every N chunks, and needs `cardano.bean.replay.heapProbeDir`. Each sample writes the replay's live and carried UTxO counts, the heap used after a forced GC, `GC.heap_info` and the full `GC.class_histogram`. Measurement aid; changes no validation state. Forwarded to the `genesisReplay` JVM. |
| `cardano.bean.replay.heapProbeDir` | `node/replay/HeapProbe.java` (`DIR`) | LIVE (tool) | (iii) | Output directory of the heap probe; the probe stays off when it is unset. |
| `cardano.bean.replay.heapProbeCensus` | `node/replay/HeapProbe.java` (`CENSUS`), `FieldCensus.java` | LIVE (tool) | (iii) | Default off; `true` makes each heap-probe sample also write `census-chunk-N.txt`, a read-only reflective walk from the phase-2 soak giving field path, type, element count and one sample key/value class for every Map, Collection and large array held by bean objects. |
| `cardano.bean.replay.compactVerify` | `node/replay/CompactUtxoMap.java` (constructor) | LIVE (tool) | (iii) | Default off; `true` round-trips every put of the phase-2 soak's compact carried-UTxO map against `entryOf`, for verification at a large slowdown. Harness only; no ledger, costing or evaluation change. |
| `cardano.bean.ratify.explain` | `GenesisStakingReplay.java:92` (`RATIFY_EXPLAIN`) | FROZEN | (iii) | |
| `cardano.bean.sync.fetch.deadline.millis` | `FromGenesisSync.java:154` | LIVE | (i) | from-genesis catch-up safety timeout |
| `cardano.bean.sync.header.deadline.millis` | `FromGenesisSync.java:158` | LIVE | (i) | " |
| `cardano.bean.sync.hedge.overdue` | `node/sync/OverdueHedge.java` (`fromProperties`, `configuredOn`) | LIVE (boot, once) | (i) | overdue-fetch hedge of the from-genesis head unit. Default `false` (OFF; owner decision 2026-11-24: flip only after a long-span A/B shows it faster); only the value `true` enables it. Enabled, the head unit's attempt is copied to another worker once it has run `k` x the median latency of the last 128 successful fetches; the first finisher deposits. A positive `abPeriodSec` selects the A/B schedule regardless of this key |
| `cardano.bean.sync.hedge.abPeriodSec` | `node/sync/OverdueHedge.java` (`fromProperties`) | LIVE (boot, once) | (iii) | default 0 (no schedule). When positive, the run alternates OFF and ON arms every N seconds (OFF first), whatever the default or `.overdue` say: the one property an A/B needs. The unit timers' `S` rows carry the arm as `hedge_on` |
| `cardano.bean.sync.hedge.k` | `node/sync/OverdueHedge.java` (`fromProperties`) | LIVE (boot, once) | (i) | default 3: overdue period = `k` x median fetch latency (floor `.minMillis`); each further copy waits one more period. Inert while the hedge is off |
| `cardano.bean.sync.hedge.minMillis` | `node/sync/OverdueHedge.java` (`fromProperties`) | LIVE (boot, once) | (i) | default 10000: floor of the overdue period. Inert while the hedge is off |
| `cardano.bean.sync.hedge.maxCopies` | `node/sync/OverdueHedge.java` (`fromProperties`) | LIVE (boot, once) | (i) | default 3: at most this many hedge copies of one head unit. Inert while the hedge is off |
| `cardano.bean.sync.hedge.*` | `node/sync/OverdueHedge.java` | LIVE (boot, once) | (i) | the five `cardano.bean.sync.hedge.` keys above (`overdue`, `abPeriodSec`, `k`, `minMillis`, `maxCopies`), read by prefix concatenation; the hedge is OFF by default |
| `cardano.bean.sync.unitTimers` | `node/sync/SyncUnitTimers.java` (`PROPERTY`) | LIVE (boot, once) | (iii) | default unset (off). A file path: times every from-genesis unit fetch and every store wait (`S` row per wait, `H` row per overdue-hedge copy). Diagnostic only |
| `cardano.bean.sync.checkpointEveryBlocks` | `node/sync/ChainStore.java` (`checkpointEveryBlocks`) | LIVE (boot, once) | (i) | default 100000, minimum 1000: stored blocks between two fold checkpoints; a shorter interval bounds the store on a small disk |
| `cardano.bean.sync.epochProbe` | `node/sync/ChainStore.java` (`epochProbe`), `EpochLedgerProbe.fromProperty` | LIVE (boot, once) | (iii) | default unset (off). A file path: writes the fold's UTxO at every epoch boundary. Diagnostic only |
| `cardano.bean.mempool.trace` | `MempoolTxProvider.java:66` | FROZEN | (iii) | 3rd independent copy |
| `cardano.bean.mempool.ingest.cap` | `MempoolTxConsumer.java:52` (`defaultCap()`, cached into the constructed instance's field; also independently re-readable via public `configuredCap()` for a coherence check) | INSTANCE (+ LIVE via `configuredCap()`) | (ii) | ingest-flood ceiling, network-tx-volume-dependent |
| `cardano.bean.mempool.ingest.shedThrough` | `MempoolTxConsumer.java:73` (same dual pattern via `configuredShedThrough()`) | INSTANCE (+ LIVE) | (ii) | " |
| `cardano.bean.forge.partitionVeto` | `ProducerWiring.java` (`PARTITION_VETO_PROP`) | LIVE | (ii) | producer partition-veto mode |
| `cardano.bean.mempool.bytes` | `FullNodeMain.java` (`MEMPOOL_BYTES_PROP`) | LIVE (boot) | (ii) | mempool byte-cap override |
| `cardano.bean.mempool.txcount` | `FullNodeMain.java` (`MEMPOOL_TXCOUNT_PROP`) | LIVE (boot) | (ii) | mempool tx-count-cap override |
| `cardano.bean.mempool.maxAgeSlots` | `FullNodeMain.java` (`MEMPOOL_MAX_AGE_SLOTS_PROP`) | LIVE (boot) | (ii) | slot-based aging — definitionally network-slot-length-dependent |
| `cardano.bean.leios.closure.peers` | `LeiosClosureSourceResolver.java` (`CLOSURE_PEERS_PROPERTY`) | LIVE | (ii) | Leios-only |
| `cardano.bean.leios.eb.park.fallback.millis` | `LeiosParkFallbackTracker.java` (`FALLBACK_WINDOW_PROPERTY`) | LIVE | (ii) | Leios-only |
| `cardano.bean.leios.eb.serveUpstream` | `LeiosEbFollower.java` (`SERVE_UPSTREAM_PROPERTY`) | LIVE | (ii) | Leios-only |
| `cardano.bean.forge.protocol-major` | `ForgeServeMain.java` (`FORGE_PROTOCOL_MAJOR_PROP`) | LIVE | (ii) | **must equal the network's enacted protocol major** (see its own javadoc) — the clearest (ii) in the whole audit. Superseded for the real node by `NodeConfig`'s `--producer-protocol-major` CLI arg; this raw `-D` remains the standalone `forge-serve` dev-tool's own path |
| `cardano.bean.forge.scheduleBuildThreads` | `LeadershipSchedule.java` (`THREADS_PROP`) | LIVE | (i) | thread-pool sizing, a machine property not a chain property |
| `cardano.bean.n2c.maxWholeUtxoBytes` | `SnapshotUtxoLsm.java` (`MAX_WHOLE_UTXO_BYTES_PROPERTY`) | LIVE | (i) | Z-UTXOWHOLE: hard byte ceiling (default 64 MiB) on N2C `GetUTxOWhole` / `GetUTxOByAddress` responses before throwing `WholeUtxoCapExceededException` |
| `cardano.bean.sync.certify.timers` | `node/sync/CertifiedChunkSource.java`, `node/sync/CertifiedChunkStore.java` (`TIMERS_PROPERTY`) | LIVE (boot) | (iii) | Fast-sync W6 per-phase timer diagnostic for certified chunk verification and decode (default off) |
| `cardano.bean.leios.w42.allowIncomplete` | `LeiosLedgerCertVerifier.java` (`ALLOW_INCOMPLETE_PROPERTY`) | LIVE (boot) | (ii) | Leios W42 prototype roll-in escape hatch before W42-10 completion |
| `cardano.bean.forge.skipFallback` | `CommitteeStateSource.java` (`skipFallbackDefault()`, read once per `CommitteeStateSource.of`) | INSTANCE | (ii) | NDC fix5 (L2): default `true`. A point in an epoch whose RATIFY boundary the monitor skipped is answered `FALLBACK` (the forge withholds the governance set until a tallied boundary or a sidecar repairs it); `false` keeps the view `KNOWN` (the skip is still counted and logged). Added after the 2026-08-30 audit |


## node-diagnostics

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.ledger.checkpoint` | `LedgerCheckpointResume.java:103` (`mode()`) | LIVE | (iii) | Settled ledger checkpoints (VERIFY mode alone). Off by default; a non-archival `--history-retention` sets it to `true` at boot unless the operator set this or `.trust` (`HistoryRetention.implyLedgerCheckpoints`, owner 2026-11-22) |
| `cardano.bean.ledger.checkpoint.trust` | same, `mode()` | LIVE | (iii) | With the switch above, TRUST: a restart resumes σ, governance, η and the UTxO overlay at the checkpoint. Implied with the switch by a non-archival `--history-retention`, as above |
| `cardano.bean.ledger.checkpoint.shareStats` | `LedgerStage.java:296` (`startShareStatsLog`) | FROZEN | (iii) | CKD instrumentation, default off: every 10 minutes, one line with both trackers' indexed outputs and how many of the settled tracker's entries are the live tracker's instances (measures the checkpointer dedupe; diagnostics only) |
| `cardano.bean.ledger.checkpoint.heapGauges` | `LedgerStage.java:239` (`startHeapGauges`) | FROZEN | (iii) | CKD instrumentation, default off: per-structure size gauges for the settled tracker and checkpointer on `/metrics` (`bean_checkpoint_*`: live+settled indexed outputs, credentials, tabled proposals, DRep delegations, registered DReps, checkpointer resumable slot; scrape-safe O(1) reads, diagnostics only) |
| `cardano.bean.mithril.verify.maxMetadataBytes` | `BoundedFileReader.java` (`MAX_METADATA_BYTES_PROPERTY`) | LIVE | (i) | Z-MITHRILOOM / IF-MITH-2: upper bound (default 64 MiB) on regular metadata/manifest/certificate-chain files read during Mithril snapshot download and verification |

## node-diffusion

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `bean.relayAuth.minCounter` | `RelayAuth.java:114` (`configuredMinCounter()`; also has a `BEAN_RELAY_AUTH_MIN_COUNTER` env fallback) | LIVE | (ii) | relay-auth cert policy, plausibly network-scoped (different networks, different trusted certs) |
| `bean.relayAuth.revokedAuthVKeys` | `RelayAuth.java:122` (`configuredRevokedAuthVKeys()`; env fallback `BEAN_RELAY_AUTH_REVOKED_VKEYS`) | LIVE | (ii) | " |
| `bean.relay.blockPush` | `RelayBlockPush.java:156` (`enabled()`; env fallback `BEAN_RELAY_BLOCK_PUSH`) | LIVE | (i) | SW-2 rollout flag, lockstep-deploy discipline, not network-specific in intent |
| `cardano.bean.leios.relay.serveVotes` | `RelayUpstreamClient.java` (`SERVE_LEIOS_VOTES_PROPERTY`; checked in `serve()` per (re)connection) | LIVE | (i) | PLAN-RELAY-leios-carriage.md §5: serve our cast votes (mux 18, votes-only) on the authenticated `--relay` backhaul. Default OFF; harmless when on for a non-Leios network (no layer supplied ⇒ no-op) |
| `bean.diffusion.csv` | `DiffusionTracker.java` (`DIFFUSION_CSV_PROPERTY`) | LIVE (once, at `DiffusionTracker` construction) | (i) | path override; `MetricsCsvPath` already auto-scopes the *default* path by network, so the override itself is a pure ops escape hatch |
| `cardano.bean.relay.promotionTimeoutMillis` | `RelayUpstreamClient.java` (`PROMOTION_TIMEOUT_PROPERTY`, read in `promotionTimeoutMillis()`) | LIVE | (i) | N-PROMO: failure bound (ms, default 30 000) on waiting for the relay to promote the backhaul; sized from the relay's own handshake+auth and RELAY-7 bounds, not from the network |
| `cardano.bean.diffusion.tentativeHeaders` | `TentativeHeaderPipelining.java` (`ENABLE_PROPERTY`, read live in `enabled()`) | LIVE | (i) | P0 kill-switch for tentative-header diffusion pipelining: `false` restores the pure post-commit serve path (publication inert, readers byte-identical to before). Default `true` |
| `cardano.bean.relay.proxyPerIpCap` | `RelayServer.java` (`PROXY_PER_IP_CAP_PROP`) | INSTANCE (mutable) | (i) | Z-PROXYIPCAP / IF-MUX-2: enforce the per-IP connection cap on real client IPs parsed from PROXY-v2 headers behind trusted forwarders (default off = shadow count via `proxiedOverIpCapCount`) |

## node-observability-api

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.log.debug` | `BeanConsoleLogger.java:45` (`DEBUG`) | FROZEN | (iii) | |

## plutus-uplc

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.rca.bsdump` | `BuiltinCostModel.java:126` | LIVE | (iii) | **hot-path re-read** — checked on every `EQUALS_BYTESTRING`/`LESS_THAN_EQUALS_BYTESTRING` builtin call in the CEK evaluator, not just at startup; harmless (off by default, RCA-only) but worth knowing before assuming "diagnostic ⇒ free" |
| `cardano.bean.cek.tally` | `CostModel.java:107` (tally map field init) | INSTANCE | (iii) | per-category CEK budget diagnostic |
| `cardano.bean.cek.trace` | `CekMachine.java:635` (`TRACE`) | FROZEN | (iii) | |

## storage

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.utxorun.skipSortCheck` | `UtxoRun.java:97` (`SKIP_SORT_CHECK`) | FROZEN | (i) | off by default; only meaningful on the huge from-genesis analytics index, a deployment-shape choice not a network one |

## node-app: Mithril bootstrap (dynamic-key helpers)

The five `cardano.bean.mithril.http.*` timeouts/caps are `private static final` FIELDS on
`MithrilAggregatorClient`, each initialized via `longProp(...)` in the class's static
initializer — read exactly **once, at class-load** (a JVM-lifetime event), never per client
construction and never per request. (Corrected 2026-08-30: an earlier revision of this row
described them as "LIVE (once, per client construction)"/"constructor-time field
initializers", but the actual declarations are static fields, not instance fields set from a
constructor — `private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(longProp(...))`
and the four siblings beside it.)

The five `cardano.bean.mithril.extract.*` limits are genuinely different: `private static long
longProp(String key, long fallback)` there is invoked fresh from
`MithrilArchive.ExtractLimits.defaults()` — a plain static **method**, re-evaluated on every
call — so each is read once per `MithrilArchive` extraction (`make snapshot`/startup), not
class-load-frozen. Neither group is a hot path (Mithril bootstrap runs once per `make
snapshot`/startup, not per block).

| Property | Freeze | Cat |
|---|---|---|
| `cardano.bean.mithril.http.connectTimeoutSeconds` | FROZEN (class-load, static field) | (i) |
| `cardano.bean.mithril.http.metaTimeoutSeconds` | " | (i) |
| `cardano.bean.mithril.http.archiveResponseTimeoutSeconds` | " | (i) |
| `cardano.bean.mithril.http.metaMaxBytes` | " | (i) |
| `cardano.bean.mithril.http.maxRedirects` | " | (i) |
| `cardano.bean.mithril.extract.maxTotalBytes` | LIVE (once, per extract call) | (i) |
| `cardano.bean.mithril.extract.maxEntryBytes` | " | (i) |
| `cardano.bean.mithril.extract.maxSingleEntryBytes` | " | (i) |
| `cardano.bean.mithril.extract.maxEntries` | " | (i) |
| `cardano.bean.mithril.extract.maxRatio` | " | (i) |
| `cardano.bean.mithril.extract.ratioFloorBytes` | " | (i) |

All ten are zip-bomb/timeout safety ceilings for the Mithril snapshot download —
generic ops safety knobs, not chain-content-dependent, hence (i).

## node-app: forge/telemetry CSV path overrides

All resolved through `MetricsCsvPath.fromProperty(key, network, baseFilename)`,
which already **auto-scopes the default path by network** (`forge-metrics.csv` →
`forge-metrics-preview.csv`) — the property itself is only the *override*, read
once per call site (each a one-shot path-resolution, not a hot path).

| Property | Owner | Freeze | Cat |
|---|---|---|---|
| `bean.forge.csv` | `ProducerService.FORGE_CSV_PROPERTY` | LIVE (once) | (i) |
| `bean.ledslot.csv` | `ProducerService.LED_SLOT_CSV_PROPERTY` | LIVE (once) | (i) |
| `bean.diffusion.csv` | `DiffusionTracker.DIFFUSION_CSV_PROPERTY` | LIVE (once) | (i) |
| `bean.forge.adoption.ledger.csv` | `ForgeAdoptionLedger.ADOPTION_LEDGER_CSV_PROPERTY` | LIVE (once) | (i) |
| `bean.leios.vote.ledger.csv` | `LeiosVoteLedger.VOTE_LEDGER_CSV_PROPERTY` | LIVE (once) | (i) |

(`bean.diffusion.csv` listed once here and once under node-diffusion — same key,
consolidated.)

## node-app: N2N egress (rc-2026w44 scheduler parity)

Read once at boot by `EgressSettings.resolve` (`node-app/.../egress/EgressSettings.java`). The
budget itself follows the network's node config key `EgressBudgetMbps` (upstream default 250 Mb/s
when absent); the property only overrides it. See USAGE.md "N2N egress scheduling".

The node config is found and parsed once by `NodeConfigFile.locate` in `BootConfigStage.resolve`
(`node-app/.../NodeConfigFile.java`): `--node-config`, else `cardano.bean.nodeConfig`, else the
`config.json` beside `--shelley-genesis`. The egress budget, the tx-submission logic
(`TxSubmissionLogicVersion`, `TxSubmissionInitDelay`) and the EB sizing
(`LeiosAdaptiveEndorsements`) all read that one document.

| Property | Owner | Freeze | Cat |
|---|---|---|---|
| `cardano.bean.egress.budgetMbps` | `EgressSettings.BUDGET_PROPERTY` | LIVE (once, boot) | (i) |
| `cardano.bean.egress.meter` | `EgressSettings.METER_PROPERTY` | LIVE (once, boot) | (i) |
| `cardano.bean.egress.meterIntervalSeconds` | `EgressSettings.METER_INTERVAL_PROPERTY` | LIVE (once, boot) | (i) |
| `cardano.bean.egress.localRootExpress` | `EgressSettings.EXPRESS_PROPERTY` | LIVE (once, boot) | (i) |
| `cardano.bean.nodeConfig` | `NodeConfigFile.PROPERTY` | LIVE (once, boot) | (i) |

## Keys added since the audit (ratchet catch-up, 2026-11-12)

Keys read as literals in `src/main` that postdate the 2026-08-30 tables above, documented so
`scripts/check-config-key-docs.sh` reaches zero. Freeze and category columns are this pass's call;
`LIVE (once, boot)` marks a read inside a method that wiring calls at startup, not a full caller trace.
Most Leios and forge tunables are default-off or shadow/monitor; the Note column states which.

### consensus

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.forge.protocolMinor` | `BlockForge.java:70` (`PROTOCOL_MINOR_PROPERTY`) | LIVE (once, boot) | (i) | Default 67 (`BEAN_PROTOCOL_MINOR`); integer in 0..Integer.MAX_VALUE stamped as the header protocol-version minor. An invalid value throws, so it fails the boot (resolved in `ProducerService`). |
| `cardano.bean.kesCanonicalOnly` | `HeaderValidator.java:535` (`KES_CANONICAL_ONLY_PROPERTY`, `kesCanonicalOnly()`) | LIVE | (i) | Boolean, default on (M5, 2026-11-14): a header whose KES signature verifies only over a non-canonical wire body, not over the canonical re-encoding upstream signs (`serialize'`), is refused as upstream does and counted in `bean_consensus_kes_wire_only_total`. `false` is the escape hatch that accepts it again (any other value keeps the refusal). |
| `cardano.bean.leios.cert.indefinite` | `LeiosCertVerifier.java:144` (`ACCEPT_INDEFINITE_PROPERTY`) | LIVE | (ii) | Boolean, default false (count-first, ZD116): an indefinite-framed 2-element certificate is refused and counted by the dispatcher check. `true` accepts it. |
| `cardano.bean.segwit.indefinite.grammar` | `SegwitBlock.java:56` (`GRAMMAR_COUNT_PROPERTY`) | LIVE | (i) | Default false; boolean, read per decode (line 204). When true enforces the segment count for indefinite-length arm 2-7 blocks (ZD115); when false disagreements are only counted and rate-limit logged (monitor).

### crypto

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.leios.pop.dst` | `BlsVote.java:593` (`POP_DST_PROPERTY`, `ACTIVE_POP_DST`) | FROZEN | (ii) | `sig` (default, pre-#695) or `pop` (post-#695) BLS proof-of-possession domain tag; anything else is a hard error. Also read per call by `LeiosPopDst.java:65` in `consensus` as the generation-aware operator override. |

### ledger-byron

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.byron.address.enforce` | `ByronTx.java` (`ADDRESS_ENFORCE_PROPERTY`, `addressEnforced()`) | LIVE | (i) | Default ON since 2026-11-15 (ZD M1 count, then flip): a Byron TxOut address that fails the checks bean shares with upstream's address decode (`decodeCrcProtected`: definite tag-24 payload, matching CRC, definite 28-byte root, HC49 canonical attributes, address type 0 or 2) fails the block decode, as upstream's decode does. Zero refusals on the Mithril-certified mainnet Byron chunks 0-207 (2,400,911 txs) and preprod Byron chunks 0-4 with the switch on. `false` (trimmed, case-insensitive) is the escape hatch back to count and log; any other value keeps the refusal. |

### ledger-conway

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.genesis.seed.zeroOutputs` | `LedgerAccountingGenesisSeed.java:801` (`KEEP_ZERO_OUTPUTS_PROPERTY`) | LIVE | (ii) | Default off (boolean); when true, a zero-lovelace genesis output is seeded as an output as upstream does. Off drops and counts them; count-first, flips after zero disagreements on preview and preprod. |
| `cardano.bean.ledger.bodyDumpMaxBytes` | `ConwayTx.java:700` (`BODY_DUMP_MAX_BYTES`) | FROZEN | (iii) | Integer bytes, default 512: cap on the raw tx body dumped on a decode failure. Only matters when `bodyDumpOnFailure` is on. |
| `cardano.bean.ledger.bodyDumpOnFailure` | `ConwayTx.java:697` (`BODY_DUMP_ON_FAILURE`) | FROZEN | (iii) | Boolean, default false: log the raw transaction body bytes when body decoding fails. Diagnostic only; it logs tx bytes, so keep off outside testnets. |
| `cardano.bean.mempool.evictExpiredPromptly` | `Mempool.java:4917` (`EVICT_EXPIRED_PROMPTLY_PROP`) | FROZEN | (i) | Default true (kill switch); `false` disables prompt eviction of expired txs at admission and by `MempoolExpiryTicker`. Read once into `EVICT_EXPIRED_PROMPTLY_DEFAULT` at class load, then copied to each mempool instance.
| `cardano.bean.mempool.reval.confirmedSet` | `Mempool.java:1622` | INSTANCE | (iii) | Default false; boolean, initial value of the mempool field `reconcileConfirmedSet` (test seam `setReconcileConfirmedSet`). Javadoc marks the confirmed-set reconcile path KNOWN UNSOUND (shadow divergence seen) and not beneficial: do not arm.
| `cardano.bean.mempool.shedRootProbeBudget` | `CapacityPolicy.java:314` | INSTANCE | (i) | Default 0 (unbounded, previous behaviour); int, max held entries the at-cap shed root walk may probe before giving up to the bounded outcome. Read per `AtCapIncrementalShed` instance.
| `cardano.bean.plutus.traceFailures` | `Phase2Validator.java` (`TRACE_FAILURES_PROPERTY`) | LIVE | (iii) | Default false; boolean, read per failed redeemer. When true a failed redeemer is re-run once on the plain interpreter with a trace log and its `trace` messages (at most 64 / 4096 chars) are appended to its phase-2 failure explanation; the verdict is the first run's. Debug only (HC31). CLI: `--plutus-trace-failures`.
| `cardano.bean.plutus.shadow` | `Phase2Validator.java:1384` (`TIER_SHADOW`) | FROZEN | (iii) | Default false; shadow. When true every tiered Plutus evaluation is also run on the plain baseline, divergences are logged, and the baseline result is used.
| `cardano.bean.validationCostProbe` | `ValidationCostProbe.java:49` (`ENABLED`) | FROZEN | (iii) | Default false; boolean, read once at class load. When true records thread-confined work counters and inclusive phase timers for validation (raw lookup, decode, phase1, phase2, state apply, asset hashing); folded away when false.
| `cardano.bean.ledger.freeze.diag` | `LedgerState.java` (`FREEZE_DIAG_PROPERTY`, read by `freezeDiagEnabled()`) | LIVE | (iii) | Default false; boolean, read per mark. Breaks down each self-frozen mark's total into its components (#156 diagnostic); split from `cardano.bean.header.diag` (P6) so flipping the header flag no longer spams the freeze log |
| `cardano.bean.mempool.atCapPolicy` | `CapacityPolicy.java` (`resolveAtCapPolicy()`, `applyAtCapPolicy`) | INSTANCE | (ii) | `shed` (default when no legacy at-cap flag is present: I6 + I8 armed, bounded I9), `reject` (I5 armed) or `legacy` (both disarmed), case-insensitive. A malformed explicit value throws `IllegalArgumentException` at startup. An explicitly present legacy flag (`atCapShedOldest`, `atCapShedLeafFallback`, `atCapReject`) still overrides its own knob (Owner Decision 5B) |

### network-mux

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.mux.egress` | `EgressScheduling.java` (`PROPERTY`, read by `configured()`) | INSTANCE | (i) | HC59: `round-robin` (default, upstream network-mux 0.11.0.0 muxer: one SDU per writer per turn, FIFO) or `priority` (bean's high/low gate: ChainSync/BlockFetch/KeepAlive ahead of tx-submission/Leios, best-effort may wait indefinitely). Read when each `Mux` is built; a malformed value refuses boot in `EgressSettings.resolve`, elsewhere falls back to the default with a WARNING. Independent of the node-wide `cardano.bean.egress.*` budget. |

### network-protocols

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.blockfetch.maxBurstBytes` | `BlockFetchServer.java:196` (`DEFAULT_MAX_BURST_BYTES`) | INSTANCE | (i) | Default 2 x the max range bytes; per-peer burst budget in bytes before serve pacing applies (NET-16). Read when a server builds its `ByteRateLimiter`; enforcing, not a shadow flag. |
| `cardano.bean.blockfetch.maxBytesPerSec` | `BlockFetchServer.java:197` (`DEFAULT_MAX_SERVE_BYTES_PER_SEC`) | INSTANCE | (i) | Default 8 MiB/s; sustained per-peer BlockFetch serve rate in bytes per second (NET-16). Read when a server builds its `ByteRateLimiter`; the constructor overload wins for tests. |
| `cardano.bean.chainsync.canAwaitMs` | `ChainSyncTimeouts.java:46` (`PROP_CAN_AWAIT_MS`) | LIVE | (i) | Default 10000 ms (upstream value); ChainSync CanAwait timeout. Active unless `chainsync.timeouts=off`. |
| `cardano.bean.chainsync.mustReplyMaxMs` | `ChainSyncTimeouts.java:48` (`PROP_MUST_REPLY_MAX_MS`) | LIVE | (i) | Default 911000 ms (upstream value); upper bound of the random post-AwaitReply MustReply wait. Must be >= the min or construction throws. |
| `cardano.bean.chainsync.mustReplyMinMs` | `ChainSyncTimeouts.java:47` (`PROP_MUST_REPLY_MIN_MS`) | LIVE | (i) | Default 601000 ms (upstream value); lower bound of the random post-AwaitReply MustReply wait. Enforcing by default since 2026-11-10. |
| `cardano.bean.chainsync.serverIdleTimeoutMillis` | `ChainSyncResponder.java:81` (`DEFAULT_IDLE_TIMEOUT_MILLIS`) | INSTANCE | (i) | Default 3373000 ms (upstream idle timeout); how long a peer holding agency may stay silent before the responder exits. A value <= 0 means untimed; read when a responder is constructed. |
| `cardano.bean.chainsync.timeouts` | `ChainSyncTimeouts.java:45` (`PROP_SWITCH`) | LIVE | (i) | Default on; `off` is the kill switch restoring the unbounded post-AwaitReply wait everywhere (also checked in `ChainSyncClient` and `ChainSyncPipeline`). |
| `cardano.bean.keepalive.serverIdleTimeoutMillis` | `KeepAliveServer.java:45` (inline literal) | LIVE | (i) | Long ms, default 97000 (`DEFAULT_IDLE_TIMEOUT_MILLIS`); overrides the KeepAlive server idle timeout. Non-positive means untimed; huge values are clamped by `millisToNanos`. |
| `cardano.bean.leios.closure.deferMillis` | `LeiosEbFollower.java:93` (`CLOSURE_DEFER_MILLIS_PROPERTY`) | LIVE (once, boot) | (i) | Long ms, default `LeiosClosurePuller.DEFER_MILLIS` (2000): defer-then-pull wait of the closure ladder, read when the puller is built (`LeiosEbFollower:622`). Malformed values keep the default. |
| `cardano.bean.leios.closure.deferProbe` | `ClosureDeferProbe.java:43` (`PROPERTY`) | LIVE (once, first use) | (iii) | Boolean, default false: one `⏱️ closure-defer` line per bare EB offer (BlockTxsOffer arrival vs defer, winner path, wall-clock closure latency). Diagnostic only. |
| `cardano.bean.leios.closure.hedgeMs` | `LeiosClosureHedge.java` (`HEDGE_MS_PROPERTY`) | LIVE (once, boot) | (i) | Long ms, default 250: a racing in-window rung without a winner adds one more eligible source per interval, mid-race closure offers join, and a standing on-offer pull not done within it starts the race. 0 disables (old behaviour); malformed or negative keeps the default. Read when the follower builds its puller. |
| `cardano.bean.leios.closure.inWindowReplyMs` | `LeiosClosureHedge.java` (`IN_WINDOW_REPLY_MS_PROPERTY`) | LIVE (once, boot) | (i) | Long ms, default 1500: per-reply bound of in-window rungs and the offer-directed dial, and the standing on-offer pull budget. Malformed or below 1 keeps the default. |
| `cardano.bean.leios.closure.offerExclusive` | `LeiosClosureSources.java:412` (`OFFER_EXCLUSIVE_PROPERTY`) | LIVE (once, boot) | (i) | Boolean, default false: once a closure offer exists for an EB, collapse the dial wave to the offering peer (no blind dials). Read once per `racingDialer`; opt-in until measured. |
| `cardano.bean.leios.closure.offerOnly` | `LeiosClosureSources.java:413` (`OFFER_ONLY_PROPERTY`) | LIVE (once, boot) | (i) | Boolean, default false: never dial a peer that has not offered the EB (stricter than `offerExclusive`; dials nothing without an offer, so it can starve acquisition). Read once per `racingDialer`. |
| `cardano.bean.leios.closure.raceWidth` | `LeiosEbFollower.java:1107` (`CLOSURE_RACE_WIDTH_PROPERTY`) | LIVE (once, boot) | (i) | Int, default 8 (`CLOSURE_RACE_WIDTH_DEFAULT`): sources an in-window ladder rung dials at once. 1 or malformed below 1 restores one source per rung (rotating dialer). Read at `LeiosEbFollower:596`. |
| `cardano.bean.leios.closure.reuseLinks` | `LeiosFetchLinks.java:113` (`REUSE_PROPERTY`) | LIVE | (i) | Default true (only `false` disables): pull a closure a ring peer offered over that peer's standing intake link instead of a fresh dial. Needs offer intake; also read in `LeiosBootWiring` at boot. |
| `cardano.bean.leios.closure.rungsMillis` | `LeiosEbFollower.java:1131` (`CLOSURE_RUNGS_MILLIS_PROPERTY`) | LIVE (once, boot) | (i) | Comma list of ms offsets, default `0,1000,2000,5000,15000,30000` (`LeiosClosurePuller.RUNG_OFFSETS_MILLIS`): closure ladder rung times. Bad entries are skipped; an empty or all-invalid list keeps the default. |
| `cardano.bean.leios.closurePullTimers` | `ClosurePullTimers.java:138` (`PROPERTY`) | LIVE (once, boot) | (iii) | Boolean, default false: install per-closure-pull timer lines and a summary (`propertyOn`). Diagnostic only. |
| `cardano.bean.leios.ebPhaseTimers` | `EbPhaseTimers.java:78` (`PROPERTY`) | LIVE (once, boot) | (iii) | Boolean, default false: per-EB phase timer line (build, store, first offer, serve) 60 s after publish (`propertyOn`). Diagnostic only. |
| `cardano.bean.leios.notify.ebLagTrace` | `LeiosRelayStore.java:1583` (`EB_LAG_TRACE`) | FROZEN | (iii) | Boolean, default false: log how long an EB-class announcement or offer waited between log append and the subscriber's serving thread. Measurement only. |
| `cardano.bean.leios.notifyPipelineDepth` | `LeiosNotifyWindow.java:118` (`DEPTH_PROPERTY`) | LIVE | (i) | Pipelined LeiosNotify request depth per connection, default `DEFAULT_DEPTH`, clamped to 1..100. 0, 1, `false` or `off` gives the single-request loop; read for each new connection. |
| `cardano.bean.leios.offer.intake` | `LeiosOfferIntake.java:85` (`INTAKE_PROPERTY`) | LIVE (once, boot) | (i) | Boolean, default false: master arm for multi-peer offer intake (extra sockets, offer book, vote dedup gate). Read in `LeiosBootWiring:325`; off is today's exact behaviour. |
| `cardano.bean.leios.pull.profile` | `LeiosEbFollower.java:3159` (`PULL_PROFILE`) | FROZEN | (iii) | Boolean, default false: emit one pull-profile log line per closure fetch. Diagnostic only. |
| `cardano.bean.leios.vote.hopTrace.sample` | `LeiosVoteBuffer.java:119` (`HOP_TRACE_SAMPLE`) | FROZEN | (iii) | Long, default 20, floor 1: sample 1-in-N for `vote.hopTrace`. Only used when hop tracing is on. |
| `cardano.bean.leios.vote.hopTrace` | `LeiosVoteBuffer.java:116` (`HOP_TRACE`) | FROZEN | (iii) | Boolean, default false: sampled per-hop trace of votes passing the vote buffer. Diagnostic only. |
| `cardano.bean.leios.vote.trace.node` | `LeiosVoteTrace.java:290` (inline literal) | LIVE | (iii) | String, default `local`: node label for vote trace lines; the `FLY_REGION` environment variable takes precedence. Diagnostic only. |
| `cardano.bean.leios.vote.trace.seats` | `LeiosVoteTrace.java:296` (inline literal, `fromSystemProperty`) | LIVE (once, boot) | (iii) | Seat allow-list CSV, `own` or `all`; default unset means tracing off. Selects which committee seats get VTRACE lines. |
| `cardano.bean.leios.votePathTimers` | `VotePathTimers.java:60` (`PROPERTY`) | LIVE (once, boot) | (iii) | Default false; boolean. When true `LeiosProducerService` installs the process-wide timers that split announce-to-vote time into fetch, validate, window wait, sign and emit (one vote-path log line per EB). Diagnostic only; no verdict change.
| `cardano.bean.n2c.inlineCertifiedEbTxs` | `LocalChainSyncServer.java:53` (`INLINE_PROPERTY`) | INSTANCE | (i) | Default true (only `false` disables); `false` sends every block as stored (no CertRB inlining, no CertRB disconnect). Read via `inlineEnabled()` in the server constructor.
| `cardano.bean.txsub2.ingest.` | `TxSubmission2Server.java:203` (`IdlePolicy.seconds`) | LIVE | (i) | Prefix, not a key: `cardano.bean.txsub2.ingest.<name>.seconds` with name `response` (default 60), `peerIdle` (600), `hardIdle` (7200) or `poll` (30), long seconds. Read in `IdlePolicy.defaults()`; non-positive disables the idle bounds, `response` falls back to its default, `poll` is rejected. Related: `cardano.bean.txsub2.ingest.pipeline` (default false, FROZEN at `TxSubmission2Server.java:79`, opt-in consumer pipelining).

### node-app

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.eta.boundaryReconcile` | `FromGenesisEpochNonce.java:126` (`BOUNDARY_RECONCILE_PROPERTY`) | LIVE | (ii) | Default on (boolean); refolds the epoch nonce from the local canonical chain at each epoch rollover and forges with that (#198b). `false` opts out. |
| `cardano.bean.fromgenesis.boundaryReconcileAsync` | `FromGenesisEpochNonce.java` (`BOUNDARY_RECONCILE_ASYNC_PROPERTY`) | LIVE | (i) | Default true (P3-B): the epoch-rollover store reconciliation of the from-genesis η runs on a shared daemon worker instead of the block-adoption thread, and heals the live fold only on a divergence in the same epoch. `false` restores the synchronous reconcile (the η read right after the boundary block is then already the store fold). Only read when `cardano.bean.eta.boundaryReconcile` is on |
| `cardano.bean.jitWarmup` | `NodeJitWarmup.java` (`ENABLED_PROPERTY`, read by `startAsync()`) | LIVE (boot-time) | (i) | Default true; `false` skips the asynchronous JIT warmup (crypto, CBOR, UPLC, mempool) on a low-priority daemon thread, so the first block runs cold. Warmup failures never abort boot |
| `cardano.bean.mempool.prune.async` | `MempoolPruneBlockSink.java` (`ASYNC_PROP`, read by `asyncEnabledByDefault()`) | LIVE (boot-time) | (i) | Default true: the live boot (`NodeBootstrap.composeFollowSink`) runs the mempool reconcile on one serialized FIFO worker off the block-adoption path; reorg-in-flight and readiness flags clear on the worker after the drain. `false` keeps the synchronous reconcile. Directly constructed sinks stay synchronous |
| `cardano.bean.follow.failopen.quorum` | `MultiPeerFollower.java:719` (`FAIL_OPEN_QUORUM`) | FROZEN | (i) | Default 3 (`FailOpenDecision.DEFAULT_QUORUM`), clamped to >= 2 so a lone bad peer is still banned; distinct-peer quorum for the seedless fail-open path (#77). |
| `cardano.bean.follow.fetch.stall.millis` | `NodeFollower.java:182` (`DEFAULT_FOLLOW_FETCH_STALL_MILLIS`) | LIVE | (i) | Default 60000 ms (long); how long one batch body-fetch may be in flight before the stall watchdog stops crediting it as progress (A-MED-07). |
| `cardano.bean.follow.stall.sample.millis` | `NodeFollower.java:165` (`DEFAULT_FOLLOW_STALL_SAMPLE_MILLIS`) | LIVE | (i) | Default 2000 ms (long); how often the follow stall watchdog samples the chain tip. Companion of `follow.stall.millis` (12000 ms window). |
| `cardano.bean.forge.certifyingEbBudgetMs` | `ForgeCertifyingEbBudget.java:49` (`PROPERTY`) | LIVE | (i) | Default 400 ms (long); time budget for the EB work of a certifying forge; 0 turns it off, unparsable gives the default, large values saturate at `MAX_MS`. Not a hard deadline. |
| `cardano.bean.forge.ebAdaptive.upstream.` | `LeiosAdaptiveEndorsements.java:101` (`OVERRIDE_PREFIX`) | INSTANCE (once, boot) | (i) | Prefix, not a key: `.decrease`, `.increase`, `.minScale` override the upstream adaptive-endorsement config (defaults 0.8, 0.02, 0.1); the driver also reads `.caughtUpSlots` (1200), `.certWaitMs` (1500) and `.trace` (boolean, default off, `ProducerWiring.java:3345` FROZEN). Shadow-style per `ebAdaptive`. |
| `cardano.bean.forge.ebAdaptive` | `ForgeEbAdaptive.java:84` (`MODE_PROPERTY`) | INSTANCE (once, boot) | (i) | Default `shadow`: computes and logs the adaptive EB tx cap it would use without applying it; `apply` uses the learned cap; `off` installs nothing. Unknown values fall back to shadow; `apply` is never the default. |
| `cardano.bean.forge.ebClosureBytesRange` | `ForgeEbSizeRange.java:41` (`RANGE_PROPERTY`) | LIVE | (iii) | Default unset = off; `<min>-<max>` bytes, one closure byte limit drawn uniformly per EB and keyed by slot, clamped to the live EB tx-bytes limit. Experiment knob; malformed value means off. |
| `cardano.bean.forge.ebClosureBytesSeed` | `ForgeEbSizeRange.java:42` (`SEED_PROPERTY`) | LIVE | (iii) | Default unset (SecureRandom); long seed for the `ebClosureBytesRange` RNG, for tests. |
| `cardano.bean.forge.ebCompositionSeed` | `ForgeEbComposition.java:80` (`SEED_PROPERTY`) | LIVE | (iii) | Default unset (SecureRandom); long seed for the EB composition RNG, for tests. |
| `cardano.bean.forge.ebComposition` | `ForgeEbComposition.java:81` (`COMPOSITION_PROPERTY`) | LIVE | (iii) | Default off; `joint` draws a target (tx count, closure bytes) point per EB and selects toward both, and then `ebSelection` is ignored. Experiment knob that changes forged EB content. |
| `cardano.bean.forge.ebJointTxBytes` | `ForgeEbComposition.java:82` (`JOINT_TX_BYTES_PROPERTY`) | LIVE | (iii) | Default `220-16384` (min-max served bytes per tx); bounds the per-tx size assumed by the `ebComposition=joint` region. Only used when joint is on. |
| `cardano.bean.forge.ebMaxClosureBytes` | `ForgeEbCap.java:43` (`MAX_BYTES_PROPERTY`) | LIVE | (i) | Default 0 = off (long bytes); keeps a prefix of the EB overflow whose served tx sizes sum within the cap. Absent, negative or non-numeric means off; enforcing when set. |
| `cardano.bean.forge.ebMaxTxs` | `ForgeEbCap.java:42` (`MAX_TXS_PROPERTY`) | LIVE | (i) | Default 0 = off (long); keeps at most N transactions of the EB overflow, as a mempool-order prefix. Absent, negative or non-numeric means off; enforcing when set. |
| `cardano.bean.forge.ebNetwork` | `ForgeEbNetworkStats.java:79` (`MODE_PROPERTY`) | INSTANCE (once, boot) | (i) | Default on in shadow-style steering (`off`, `false` or `0` disables); learns per-size EB certification stats from network outcomes. Sub-keys `ebNetwork.<name>` override its constants, `ebNetwork.steer` selects steering. |
| `cardano.bean.forge.ebSelection` | `ForgeEbComposition.java:79` (`SELECTION_PROPERTY`) | LIVE | (iii) | Default `fifo` (mempool order); `mixed` draws fifo, largest-first or smallest-first per EB. Experiment knob; the EB is not re-validated in the new order. |
| `cardano.bean.forge.ebTxCountRange` | `ForgeEbComposition.java:78` (`COUNT_PROPERTY`) | LIVE | (iii) | Default unset = off; `<min>-<max>` draws a target EB tx count log-uniformly per EB, replacing the `ebMaxTxs` cap for that EB. Experiment knob. |
| `cardano.bean.forge.emptyOnUnreconciled` | `ProducerWiring.java:434` (`EMPTY_ON_UNRECONCILED`) | LIVE (once, boot) | (i) | Default off (boolean); when true, a led slot with the mempool behind the tip forges an empty body instead of skipping the slot (#204). |
| `cardano.bean.forge.phaseTimers` | `ForgePhaseTimers.java:45` (`PROP`) | FROZEN | (iii) | Default off (boolean); per-phase timer lines for the forge body build and EB reservation. Instrumentation only, no behaviour change; read into a static at class load (also re-read at line 178). |
| `cardano.bean.forge.poisonBench` | `ProducerWiring.java:1529` (`POISON_BENCH`) | LIVE (once, boot) | (i) | Default off (boolean); excludes benched (repeatedly refused) txs from forged bodies and the EB overflow. Poison detection and alarm are always on; only this filter is gated. |
| `cardano.bean.forge.prebuildAdaptiveLead` | `ForgePrebuildLead.java:49` (`ADAPTIVE_PROPERTY`) | LIVE | (i) | Default true; `false` keeps the pre-build lead at the base `prebuildMs` instead of sizing it from recent build times. |
| `cardano.bean.forge.prebuildCertifying` | `CertifyingPrebuild.java:64` (`PROPERTY`) | LIVE (once, boot) | (i) | Default true; `false` turns off the pre-built certifying-EB variant (checked at `ProducerWiring.java:2528`). |
| `cardano.bean.forge.prebuildEb` | `ForgeBodyPrebuild.java:67` (`EB_PROPERTY`) | LIVE | (i) | Default off (boolean); also pre-builds the Endorser Block with the RB body (plan item 2). |
| `cardano.bean.forge.prebuildMaxLeadMs` | `ForgePrebuildLead.java:46` (`MAX_LEAD_PROPERTY`) | LIVE | (i) | Default 1000 ms (long, min 0); upper cap on the adaptive pre-build lead. Non-numeric keeps the default. |
| `cardano.bean.forge.prebuildMs` | `ForgeBodyPrebuild.java:59` (`PROPERTY`) | INSTANCE | (i) | Default 400 ms (long); milliseconds before the slot boundary to start the body pre-build; 0 disables it. |
| `cardano.bean.forge.prebuildRearmMinMs` | `ForgeBodyPrebuild.java:86` (`REARM_MIN_PROPERTY`) | LIVE | (i) | Default 150 ms (long, min 0); least time a re-armed build is assumed to need; with less time left the slot packs fresh. Only matters when `prebuildRearm` is on. |
| `cardano.bean.forge.prebuildRearm` | `ForgeBodyPrebuild.java:79` (`REARM_PROPERTY`) | LIVE | (i) | Default off (boolean); re-runs the pre-build when the mempool reconciles to a new point before the slot (plan item 4a). |
| `cardano.bean.forge.reconcileWait` | `ForgeReconcileWait.java:49` (`PROPERTY`) | LIVE (once, boot) | (i) | Default 0 = off (ms from slot start, long); waits for the mempool reconcile signal before the readiness check vetoes a led slot (E27). The check is re-run after the wait, so #204 is not weakened. |
| `cardano.bean.forge.speculativeParent` | `SpeculativeShadow.java:71` (`PROPERTY`) | LIVE | (i) | Default `off`; `shadow` builds a speculative body on the pending parent and only compares it with the real forge, counting disagreements; `on` behaves as `shadow` today: nothing forges the speculative body, and the boot line reports `shadow(on requested, speculative forge not wired)` (`ForgeFastPaths.java:108`). |
| `cardano.bean.forge.txFacts` | `ForgeTxFacts.java:33` (`PROPERTY`) | LIVE | (i) | Default on (since 2026-11-04); `false` restores the old path that re-derives reference-script and EB closure facts per build. Other values warn once and keep the default. |
| `cardano.bean.forge.waitForPendingMs` | `ForgePendingWait.java:34` (`PROPERTY`) | LIVE (once, boot) | (i) | Default 400 ms (long); at a led slot waits for a validated-but-unadopted block before forging on the newest tip; 0 disables the wait and the stale-tip skip. Enforcing. |
| `cardano.bean.fromgenesis.pparams` | `FromGenesisParamFollower.java:86` (`PROPERTY`) | LIVE | (ii) | Default `network`; `genesis-scalars` keeps the old frozen parameter posture for a from-genesis boot (read via `overriddenToGenesisScalars`). |
| `cardano.bean.fromgenesis.rbPlutus` | `ProducerWiring.java:311` (`FROM_GENESIS_RB_PLUTUS_PROPERTY`) | LIVE | (ii) | Default off (boolean); lets script-bearing txs into from-genesis ranking blocks (otherwise they go to the EB overflow). Phase-2 differential counts verdicts first (H1, count only). |
| `cardano.bean.genesisparams.shadow` | `GenesisParamShadow.java:196` (`PROPERTY`) | LIVE (once, boot) | (i) | Default on; only the value `false` (case-insensitive) turns off the genesis-parameter shadow comparison of the parameter consumers (read by `LedgerStage` at ledger boot). Shadow only, it does not change ledger decisions. |
| `cardano.bean.judge.governanceCreditedAccounts` | `BlockValidator.java:485` (`JUDGE_GOVERNANCE_CREDITED_PROPERTY`) | LIVE (volatile) | (i) | Default false (count first, then flip). Q6: judge a first-leg withdrawal from an account the boundary's governance outcome can credit (a pending proposal's return account, a tabled treasury withdrawal's target) when the boundary view ran with that outcome (A14); off keeps the FS-J2 abstention. `BlockValidator.governanceCreditedJudged()` counts the judged cases (not yet exported on /metrics); flip only after that count shows no disagreement on real data. |
| `cardano.bean.leios.announce.fromHeader` | `MultiPeerFollower.java:1120` (`ANNOUNCE_FROM_HEADER`) | FROZEN | (i) | Boolean, default false (off): register a Leios announcement at header-validation time, before the RB is adopted. Opt-in because the RB may still lose a fork. |
| `cardano.bean.leios.certEmbedBudgetMs` | `LeiosCertEmbed.java:127` (inline literal) | INSTANCE | (i) | Long ms, default 50 (`DEFAULT_BUDGET_MS`): time budget for certificate embedding; an unparsable value keeps the default. |
| `cardano.bean.leios.certEmbedPools` | `LeiosCertEmbed.java:135` (inline literal) | INSTANCE | (i) | Comma list of pool-id hex prefixes (8 to 56 hex chars) or `*`, default empty: the pools whose certificates may be embedded. Invalid entries are dropped with a warning. |
| `cardano.bean.leios.certEmbed` | `LeiosCertEmbed.java:124` (inline literal; read via `fromProperties`) | INSTANCE | (i) | String, default `proven` (any value but `full`, case-insensitive): which certificates the forge embeds in a block; `full` widens it beyond proven-only. Built in `ProductionStage:297` and `LeiosProducerService:519`; see `certEmbedPools` and `certEmbedBudgetMs`. |
| `cardano.bean.leios.certShadow` | `LeiosProducerService.java:509` (`CERT_SHADOW`) | FROZEN | (i) | Boolean, default true (only `false` disables): shadow-verify a certificate over every collected vote on its own thread and count it. Shadow only, never embedded. |
| `cardano.bean.leios.closure.announceDeferMillis` | `FullNodeMain.java:1658` (`ANNOUNCE_CLOSURE_DEFER_PROPERTY`) | LIVE (once, boot) | (i) | Long ms >= 0, read in `LeiosBootWiring:369`. Default 2000 when offer intake is armed, otherwise 0. Delays the first closure dial after an announcement. A malformed value keeps the default. |
| `cardano.bean.leios.closure.targetLast` | `LeiosClosureSourceResolver.java:70` (`TARGET_LAST_PROPERTY`) | LIVE (once, boot) | (i) | Boolean, default false: demote `--target` off the first rung of the closure ladder so the first configured closure peer leads. Opt-in until measured. |
| `cardano.bean.leios.closureLatency` | `LeiosClosureLatency.java:167` (`PROPERTY`) | INSTANCE | (iii) | Boolean, default false: record closure-latency histograms on `/metrics`. Off, every record call returns early. Measurement only, changes no decision. |
| `cardano.bean.leios.forge.declinePlainRb` | `LeiosProducerService.java:1209` (`declinePlainRb`) | INSTANCE | (i) | Boolean, default false (matches upstream): `true` declines a leader slot whose plain RB would end an open EB. Settable at runtime via `setDeclinePlainRb` (tests/ops). |
| `cardano.bean.leios.forge.ebRequiresReachableQuorum` | `LeiosProducerService.java:1232` (`EB_REQUIRES_REACHABLE_QUORUM_PROPERTY`) | INSTANCE | (i) | Default true like upstream (only `false` disables): announce no EB while the keyed committee seats cannot reach quorum. `false` is the pre-w45 behaviour. |
| `cardano.bean.leios.offer.book.points` | `LeiosBootWiring.java:330` (inline literal) | LIVE (once, boot) | (i) | Int, default `LeiosOfferBook.DEFAULT_MAX_TRACKED_POINTS`: capacity of the offer book. Only read when offer intake (`cardano.bean.leios.offer.intake`) is armed. |
| `cardano.bean.leios.probe.ingest.sample` | `LeiosIngestProbe.java:201` (`INGEST_SAMPLE_PROPERTY`) | LIVE (once, boot) | (iii) | Sampling 1-in-N for the ingest probe lines, default 20 (`DEFAULT_SAMPLE`); only used when `probe.ingest` is on. |
| `cardano.bean.leios.probe.ingest` | `LeiosIngestProbe.java:194` (`INGEST_PROPERTY`) | LIVE (once, boot) | (iii) | Boolean, default false: per-RB ingest-stage timing probe (sampled lines), built in `ProducerWiring:5032`. Diagnostic only. |
| `cardano.bean.leios.probe.maxTracked` | `LeiosIngestProbe.java:110` (`MAX_TRACKED`) | FROZEN | (iii) | Int, default 256, floor 2: in-flight RB cap of the ingest probe; lower it to see no-vote misses sooner. |
| `cardano.bean.leios.probe.unknownRb.sample` | `LeiosIngestProbe.java:202` (`UNKNOWN_RB_SAMPLE_PROPERTY`) | LIVE (once, boot) | (iii) | Sampling 1-in-N for the unknown-RB probe lines, default 20 (`DEFAULT_SAMPLE`); only used when `probe.unknownRb` is on. |
| `cardano.bean.leios.probe.unknownRb` | `LeiosIngestProbe.java:195` (`UNKNOWN_RB_PROPERTY`) | LIVE (once, boot) | (iii) | Boolean, default false: probe half that reports votes for unknown RBs (sampled). Diagnostic only. |
| `cardano.bean.leios.relay.serveFull` | `ProductionStage.java:405` (inline literal) | LIVE (once, boot) | (i) | Boolean, default false: serve the swarm link the full Leios store (EB offers and closures) instead of the votes-only layer. Off avoids the large EB-offer seed on a fresh subscription. |
| `cardano.bean.leios.vote.dedup.size` | `LeiosBootWiring.java:340` (inline literal) | LIVE (once, boot) | (i) | Int, default `LeiosVoteDedupGate.DEFAULT_CAPACITY`: capacity of the vote dedup gate. Only read when offer intake is armed; without intake the gate is disabled. |
| `cardano.bean.leios.vote.opensMs` | `LeiosVoteWindowWatch.java:56` (`OPENS_PROPERTY`) | INSTANCE | (i) | Long ms in 0..2^32-1, unset by default (the governed window is used): pins the vote-window opening after the announcing slot onset (only delays). Malformed or out-of-range refuses the boot under `--leios`; a differing window is warned and gauged each epoch. Built by `fromSystemProperties` in `LeiosProducerService:3129` and `BootConfigStage:238`. |
| `cardano.bean.leios.vote.splitBatches` | `LeiosProducerService.java:1195` (`splitVoteBatches`) | INSTANCE | (iii) | Boolean, default false: experiment that splits the own-vote batch. Runtime-settable via `setSplitVoteBatches`; not expected to change the outcome. |
| `cardano.bean.leios.vote.validate` | `FullNodeMain.java:357` (`VOTE_VALIDATE_PROP`) | LIVE (once, boot) | (i) | `off`, `monitor` or `enforce`; default and any unrecognized value is monitor (read in `LeiosBootWiring:86`). Selects the vote-time closure check mode; enforce is owner-gated. Leios-only boot property. |
| `cardano.bean.leios.vote.windowMs` | `LeiosVoteWindowWatch.java:59` (`WINDOW_PROPERTY`) | INSTANCE | (i) | Long ms in 0..2^32-1, unset by default (governed window used): pins the vote-window length after it opens. Same validation and reporting as `vote.opensMs`. |
| `cardano.bean.locli.resourcesMillis` | `LocliTraceHookup.java:96` (`RESOURCES_MILLIS_PROP`) | LIVE (once, boot) | (iii) | Default 5000 ms; long, period between locli `Resources` trace snapshots. Read in `resourcesPeriod()` when the resources loop starts; an invalid value is logged and ignored.
| `cardano.bean.log.timestamps` | `StdioTimestamps.java:53` (`PROPERTY`) | LIVE (once, boot) | (i) | Default true (timestamp prefix on stdout/stderr lines); `false` gives byte-identical passthrough. Read by `enabled()` when the stdio streams are wrapped.
| `cardano.bean.mempool.forwardRollbackSkipRevalidate` | `MempoolPruneBlockSink.java:123` (`FORWARD_ROLLBACK_SKIP_PROP`) | FROZEN | (i) | Default true (kill switch); `false` restores the rollback-time `Mempool.revalidate()` on every forward adoption. Read once at class load and logged once per JVM.
| `cardano.bean.mempool.paramshadow.sample` | `MempoolParamShadow.java:63` (`SAMPLE_PROPERTY`) | LIVE (once, boot) | (iii) | Default 1 (judge every tx); int, judge one tx in N, minimum 1, invalid value gives 1. A sampled run cannot gate the flip to enforce.
| `cardano.bean.mempool.paramshadow` | `MempoolParamShadow.java:60` (`PROPERTY`) | LIVE (once, boot) | (iii) | Default on (only `false` switches it off); shadow. Judges each first-time mempool admission verdict against the enacted (B1) parameters on a daemon worker and counts disagreements; it does not change admission.
| `cardano.bean.mempool.reconcileTimers` | `AdoptionPhaseTimers.java:81` (`PROP`) | FROZEN | (iii) | Default false; boolean, read once into `AdoptionPhaseTimers.ENABLED` (also `MempoolPruneBlockSink.RECONCILE_TIMERS`). When true logs the adoption bracket length and per-phase timers of the coordinator and mempool sink; diagnostic only.
| `cardano.bean.mithril.http.archiveStallSeconds` | `MithrilAggregatorClient.java:59` | FROZEN | (i) | Default 120 s; long, stall deadline for the Mithril snapshot archive download. Read into a static final at class load.
| `cardano.bean.mithril.http.certMaxBytes` | `MithrilAggregatorClient.java:67` (`CERT_MAX_BYTES`) | FROZEN | (i) | Default 8 MiB; long bytes, cap on one certificate response body during the chain walk. Read into a static final at class load.
| `cardano.bean.mithril.http.chainMaxBytes` | `MithrilAggregatorClient.java:72` (`CHAIN_MAX_BYTES`) | FROZEN | (i) | Default 64 MiB; long bytes, cap on the total downloaded certificate chain (matches the boot-time file cap). Read into a static final at class load.
| `cardano.bean.multipeer.ledgerGate.timing` | `MultiPeerGateTiming.java:35` (`PROPERTY`) | LIVE (once, boot) | (iii) | Default false; boolean. When true installs a recorder of gate total, phase-1, phase-2 and ancestor-state reconstruction latency (up to 100000 samples). Never changes a verdict. Round 11: when the sync timers are also armed, one `[gate-timers]` summary line per timers interval (gate total, phase-1, phase-2, reconstruct, decode-rest, as marginal wall ms per block) is printed to the timers sink (`ChainDbReorgExecutor.maybeEmitGateSummary`).
| `cardano.bean.multipeer.ledgerGate.ancestorDiag` | `AncestorDiag.java` (`PROPERTY`) | LIVE (per held fork) | (iii) | Default false; boolean. When true, every fork the multi-peer branch ledger gate cannot judge logs one `ancestorDiag` line naming exactly which ancestor lookup failed (`wiring`, `accounts.lookupAt`, `governance.govStateAt`, `certs.certStateAt`, `utxo.handleAt`, `params.protocolParamsForEpoch`, `validator.forkForEpoch`, `params.uncertain`, or the slot→epoch schedule via the branch context) and the retained range of every wired store at that moment (UTxO handle window, σ journal window, governance checkpoint window, recorded per-epoch parameters). Diagnostic only: it never changes a verdict, a counter, or the verdict detail; unarmed, no carrier is allocated and no store range is read. |
| `cardano.bean.multipeer.ledgerGate` | `MultiPeerBranchLedgerGate.java:160` (`MODE_PROPERTY`) | LIVE (once, boot) | (i) | Default `enforce` since C5 (2026-11-14; was `monitor`); values `off`, `monitor`, `enforce`; unset, blank or unrecognised resolves to `enforce`. Enforce judges a multi-peer branch synchronously before adopting it and refuses a phase-1 divergence (phase-2 only if `cardano.bean.phase2.enforce` also enforces); a branch it cannot judge is held (`HELD_UNJUDGED`: not adopted, not banned, re-judged next round). `monitor` (escape hatch) judges asynchronously after adopting. Only an explicit `enforce` (`requestedMode()`) refuses to boot without a BlockValidator; the default then degrades with the NOT INSTALLED line. Read by `configuredMode()` at boot wiring. On a from-genesis node `enforce` makes the hard-fork base consensus-visible: a branch can then be refused on the from-genesis base (`GovernanceBoot.wireHardForkBase`, seeded from conway-genesis and the RATIFY monitor; G1 follow-up L2), whereas `monitor` and the from-genesis MONITOR-mode `BlockValidator` never refuse chain data on it. With `enforce` the default (C5), that depends on the monitor-derived base being right (G1 follow-up M1/L1).
| `cardano.bean.n2c.certRbClosureWaitMillis` | `N2cCertRbClosures.java:69` (`WAIT_PROPERTY`) | INSTANCE | (i) | Default 120000 ms; long, longest wait for the fold to finish a CertRB closure before the N2C server serves an inlined CertRB. Read when the closure resolver is constructed.
| `cardano.bean.n2c.certRbTimers` | `N2cCertRbStats.java:47` (`TIMERS_PROPERTY`) | INSTANCE | (iii) | Default false; boolean. When true records serve-time histograms (inline build time, closure lookup, bytes served) for N2C CertRBs; off records nothing.
| `cardano.bean.n2c.parkSliceMs` | `LocalStateQueryDispatcher.java:972` | FROZEN | (i) | Default 1000 ms; long, how often a parked N2C query checks its client connection is still open. Read into a static final at class load.
| `cardano.bean.n2c.parkUntilLedgerMs` | `LocalStateQueryDispatcher.java:967` | FROZEN | (i) | Default 1800000 ms (30 min); long, longest a ledger-dependent N2C query parks waiting for boot to bind the ledger before answering as before. Read into a static final at class load.
| `cardano.bean.n2c.strictEraMatch` | `LocalStateQueryDispatcher.java:81` | FROZEN | (i) | Default true (only `false`, any case, disables); boolean. HC4b (OWNER 2026-11-16, upstream semantics): a Conway `QueryIfCurrent` on a Dijkstra ledger (and a Dijkstra one on any other ledger) gets the upstream era-mismatch reply, like every other era mismatch. `false` is the escape hatch: it serves both eras on either ledger (#99) for a client that hard-codes era 6 (bean-wallet before bean-ops fix/wallet-current-era asked GetCurrentEra); counted and logged once. Read at class load. |
| `cardano.bean.n2c.utxoScanCoalesce` | `ByAddressBatcher.java:149` (`COALESCE_PROPERTY`) | INSTANCE | (i) | Operational kill switch, default true (only `false` disables). True: concurrent `GetUTxOByAddress` queries share one full UTxO scan (the LSQ-collapse fix, 2026-11-14). False: one scan per query, the pre-fix cost; queries of closed N2C clients are still dropped. Read once per `SnapshotUtxoLsm` at construction, so a change needs a restart. |
| `cardano.bean.n2c.utxoScanLog` | `ByAddressScanMetrics.java:57` (`LOG_PROPERTY`) | INSTANCE | (iii) | Default false; boolean. When true, logs one INFO line per by-address scan (answered, deferred, dropped-closed, waiting, took). It is written outside the batcher lock. The backlog WARN (16 or more waiting, at most once a minute) is always on. Read once per `SnapshotUtxoLsm` at construction. |
| `cardano.bean.tag8.spoolDir` | `DebugEpochStateSplice.java` (`SPOOL_DIR_PROPERTY`); read by `tag8SpoolDir()` per streamed tag-8 scan | INSTANCE | (i) | Unset/blank (default): the JVM temp dir. Set to a directory to spool the streamed tag-8 UTxO scan there instead — the spool holds the whole packed UTxO (GB-scale on mainnet), so it needs a volume with room. The directory must exist and be writable, or the scan refuses. |
| `cardano.bean.n2c.tag8timings` | `DebugEpochStateTimings.java:31` (`PROPERTY`); read per tag-8 serve | INSTANCE | (i) | Default off (unset/anything-but-`true`). When `true`, the tag-8 serve records a phase breakdown (gather vs UTxO scan vs finish/emit plus entry count and section bytes) and logs one line per serve; this is the B3 mainnet measurement instrumentation. When off, a serve takes one extra object allocation and no time calls. |
| `cardano.bean.n2c.maxDebugEpochStateBytes` | `DebugEpochStateSplice.java` (`maxUtxoSectionBytes()`); read per materialised tag-8 serve | INSTANCE | (i) | The materialised tag-8 UTxO section cap. Default: heap-relative (`max(16 MB, maxHeap/8)`, 256 MB ceiling). Override with an explicit byte count; clamped to `[1, Integer.MAX_VALUE - 8]`. |
| `cardano.bean.n2c.maxStreamedDebugEpochStateBytes` | `DebugEpochStateSplice.java` (`maxStreamedUtxoSectionBytes()`); read per streamed tag-8 scan | INSTANCE | (i) | The streamed tag-8 UTxO section cap. Default: 8 GiB. Override with an explicit byte count; clamped to `[1, Long.MAX_VALUE]`. |
| `cardano.bean.param.refuseGenesisFallback` | `ParamScheduleAuthority.java:67` (`REFUSE_PROPERTY`) | LIVE (once, boot) | (i) | Default false (count first, then refuse); boolean. When true a block producer on a genesis-fallback Leios parameter schedule fails the boot with `Refused`; when false it logs ERROR and exports gauge 0. Read at `ValidationStage.java:299`.
| `cardano.bean.phase2.differential.neverCarriedHorizonSlots` | `Phase2InclusionDifferential.java:90` (`HORIZON_PROPERTY`) | INSTANCE | (iii) | Default 4200 slots (3600 mempool age-out plus 600 margin); long. A departed tx is classed `admitted_never_carried` only after this many slots without a carry. Diagnostic counter; invalid value logged and default used.
| `cardano.bean.phase2.oracle.magic` | `Phase2SubmitOracle.java:65` (`MAGIC_PROPERTY`) | LIVE (once, boot) | (iii) | No default; network magic of the reference node. The oracle is off unless both this and `phase2.oracle.socket` are set. Diagnostic: submits bean-judged txs to a Haskell node and crosses accept/reject.
| `cardano.bean.phase2.oracle.retryDelayMs` | `Phase2SubmitOracle.java:73` (`RETRY_PROPERTY`) | INSTANCE | (iii) | Default 20 minutes (1200000 ms); long, retry delay for the phase-2 submit oracle (retry queue capped at 256). Read in the oracle constructor.
| `cardano.bean.phase2.oracle.socket` | `Phase2SubmitOracle.java:64` (`SOCKET_PROPERTY`) | LIVE (once, boot) | (iii) | No default; unix socket path of a Haskell reference node. Off unless set together with `phase2.oracle.magic`. Submissions are real LocalTxSubmission submissions; none of it is on the admission path.
| `cardano.bean.phase2.oracle.timeoutMs` | `Phase2SubmitOracle.java:66` (`TIMEOUT_PROPERTY`) | LIVE (once, boot) | (iii) | Default 10000 ms; long, per-submission reply deadline for the phase-2 submit oracle; a timeout is counted, the connection closed and the worker backs off (1 s doubling to 60 s).
| `cardano.bean.reanchor.sameSlotHashTie` | `TrustedPeerReanchorPolicy.java:112` (`HASH_TIE_PROPERTY`) | LIVE | (i) | Default false (count and log only); boolean. When true a same-fields, different-hash tie at equal height counts as a divergence and the trusted-peer reanchor redirects (enforce). Read by a static helper at each use.
| `cardano.bean.scan.enactedMajors` | `EnactedMajors.java:61` (`PROPERTY`) | LIVE | (iii) | No default; path to a table file (`firstSlot major` lines) of enacted protocol majors for the history decode scan. Unset means unknown, so the scan judges both candidate majors. Read from file on every `fromProperty()` call; only used when `cardano.bean.scan.scriptWellFormed` is true.
| `cardano.bean.txsub.initDelay.seconds` | `TxSubmissionLogicSelection.java:51` (`INIT_DELAY_PROPERTY`) | LIVE (once, boot) | (i) | Default from the node config `TxSubmissionInitDelay`, else upstream 60 s; long seconds, TxSubmission V2 initial delay. Precedence over the config value; applies only to the V2 logic.
| `cardano.bean.txsub.logic` | `TxSubmissionLogicSelection.java:48` (`LOGIC_PROPERTY`) | LIVE (once, boot) | (i) | Default from the node config `TxSubmissionLogicVersion`, else upstream V1; selects TxSubmission logic version. Precedence: `--txsub-logic`, this property, config, default.

### node-diagnostics

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.mithril.stm.maxSigners` | `MithrilStmVerifier.java:132` | LIVE | (i) | Default 8192; int, max single signatures in one STM concatenation proof; non-positive falls back to 8192. Emergency override of a DoS bound; the verifier rejects above it.
| `cardano.bean.mithril.stm.maxTotalIndexes` | `MithrilStmVerifier.java:121` | LIVE | (i) | Default 1000000; long, max total lottery-index evaluations across all signers of one certificate; non-positive falls back to the default. Emergency override of a DoS bound.
| `cardano.bean.mithril.verify.maxChainCertificates` | `MithrilCertificateChain.java:61` | LIVE | (i) | Default 20000; int, max certificates in a Mithril chain (walk and persisted-chain verify); non-positive falls back to the default. Emergency override of a DoS bound.
| `cardano.bean.snapshot.generations.keep` | `SnapshotGeneration.java:253` | LIVE | (i) | Default 2 (CURRENT plus previous); int, number of snapshot generations kept on disk. A value below 1 disables pruning.

### node-diffusion

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.leios.relay.replayOnReconnect` | `RelayUpstreamClient.java:141` (`REPLAY_ON_RECONNECT_PROPERTY`) | LIVE | (i) | Default true (only `false` disables): on each backhaul reconnect, re-offer our own recent announcements and vote batches on the new LeiosNotify session, bounded. Read when the leios responders start. |

### plutus-uplc

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.plutus.ir` | `CompiledProgram.java:51` (`ENABLE_PROPERTY`) | LIVE | (i) | Default false; boolean, read on each `enabled()` call. Cuts in the compiled-IR evaluation tier (compiled after 4 uses of a decoded entry); also a prerequisite for `cardano.bean.plutus.region`.
| `cardano.bean.plutus.prefix` | `PrefixTemplate.java:58` (`ENABLE_PROPERTY`) | LIVE | (i) | Default true; `false` cuts the prefix-template tier. Read on each `enabled()` call.
| `cardano.bean.plutus.programCache.bytes` | `PlutusProgramCache.java:216` | FROZEN | (i) | Default 4 MiB; long weight budget in bytes of the decoded-program CLOCK cache (negative clamps to 0). Read into a static final at class load.
| `cardano.bean.plutus.region` | `CompiledRegion.java:68` (`ENABLE_PROPERTY`) | LIVE | (i) | Default false; boolean, read on each `enabled()` call. Cuts in the L3 compiled-region tier (JIT on a background compiler thread); only serves inside the compiled tier, so `cardano.bean.plutus.ir` must also be true.
| `cardano.bean.uplc.profile.mode` | `UplcProfile.java:671` | LIVE | (iii) | Default `counts` (exact event counts and histograms); `timing` adds decoder phase timings and sampled builtin timings. Read when a profile window is installed; only effective with `cardano.bean.uplc.profile=true`.
| `cardano.bean.uplc.profile.sampleShift` | `UplcProfile.java:157` | LIVE | (iii) | Default 6 (one timing sample per 64 calls); int, valid range 1..30, invalid text gives 6. Only used in `timing` mode of the UPLC profiler.
| `cardano.bean.uplc.profile` | `Builtins.java:44` (`PROFILE`) | FROZEN | (iii) | Default false; boolean, static final per instrumented class (also `BuiltinCbor.java:100`, `CekMachine.java:4194`). When true cache and copy hooks record into the thread-confined `UplcProfile` collector; JIT eliminates the hooks when off.

### storage

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.ebTxs.compactBytesPerSecond` | `EbTxStore.java:256` (`COMPACT_RATE_PROPERTY`) | LIVE | (i) | Default 128 MiB/s (long); paces the unlocked bulk copy of an EB-tx store rewrite or drain; <= 0 is unpaced. Read at each compaction. |
| `cardano.bean.ebTxs.compactGarbageRatio` | `EbTxStore.java:281` (`COMPACT_GARBAGE_RATIO_PROPERTY`) | LIVE | (i) | Default 0.25; a collection rewrites the store only when dropped records reach this fraction of the file bytes. A value outside the open interval (0,1) or non-numeric is ignored. |
| `cardano.bean.ebTxs.compactMinFreeBytes` | `EbTxStore.java:246` (`COMPACT_MIN_FREE_PROPERTY`) | LIVE | (i) | Default 10 GiB (long); bytes that must stay free on the volume after a rewrite, else the rewrite is deferred. Read at each compaction. |
| `cardano.bean.ebTxs.drainChunkBytes` | `EbTxStore.java:269` (`DRAIN_CHUNK_PROPERTY`) | LIVE | (i) | Default 32 MiB (long, minimum 1); bytes a drain moves per locked step, so writers wait at most one step. |

---

## Fix 1: the config-parser-mutates-globals wart (`NodeConfig` `--dns-*`)

`NodeConfig.parse()` (`node-app/src/main/java/com/zw3rk/bean/node/NodeConfig.java`)
has three cases that call `System.setProperty` directly:

```java
case "--dns-resolver-threads" -> System.setProperty("bean.dns.resolver.threads", args[++i]);
case "--dns-timeout-ms" -> System.setProperty("bean.dns.lookup.timeout.ms", args[++i]);
case "--dns-nonblocking" -> System.setProperty("bean.dns.nonblocking", "true");
```

This only works because `parse()` happens to run, in every real invocation, before
`LedgerPeerDiscovery`/`SystemDnsResolver` classload and freeze `bean.dns.resolver.threads`/
`bean.dns.lookup.timeout.ms` into `static final` fields — an **undocumented load-order
dependency**. A second `parse()` call in the same JVM (which nothing in production does
today, but which a test harness or a future multi-network composition root plausibly
would) silently no-ops: the classes are already loaded, the statics are already frozen,
and the new `--dns-*` value is accepted by `parse()` without error yet has zero effect.

**Fix**: before each `setProperty`, if the key is already set to a **different**
value, throw `IllegalArgumentException` naming both values — turning a silent
misconfiguration into a loud startup error, without changing behaviour for every
call site that (as today) only ever calls `parse()` once. See
`node-app/src/main/java/com/zw3rk/bean/node/NodeConfig.java` and
`NodeConfigTest` for the TDD test (`@AfterEach` clears the three keys so test order
cannot leak a value across cases).

## Fix 2: de-freezing `CatchupCadence.FAST_PATH_ENABLED`

`node-app/src/main/java/com/zw3rk/bean/node/CatchupCadence.java`'s own javadoc
already names the hazard: *"Cached at class-load, matching every other
`-Dcardano.bean.*` runtime flag in this codebase … set once at JVM launch, never
mutated at runtime."* Converted the `private static final boolean FAST_PATH_ENABLED`
to a `private static boolean fastPathEnabled()` method reading the property on every
call — the one flag this step de-freezes, per the plan's explicit scope. See
`CatchupCadenceTest` for the TDD test (set the property mid-test, assert the new
value is honoured without a class reload — impossible with the old `static final`).

---

## Left alone (explicit non-goals — do NOT touch in a later step without re-reading this doc)

- **Crypto library paths** (`cardano.bean.libsodium.path`, `cardano.bean.libblst.path`):
  must freeze before the native library loads. De-freezing either is not just
  unnecessary, it is actively wrong — the native handle cannot be swapped once
  `System.load` has run.
- **Every (iii) diagnostic/test-only row above**: RCA dumps, trace flags, capture
  tools, the nonce-verify harness, the ledger-checkpoint diagnostics feature. None
  of these are on a live-producer path in their default (off) state, and none
  benefit from being made instance-scoped for a hypothetical future multi-network
  process — a diagnostic you turn on, you turn on for the whole process.
- **`MultiPeerFollower`'s four tuning knobs** (`LIVENESS_STALL_WINDOW_MILLIS`,
  `STALL_DELIVERY_DROUGHT_MILLIS`, `FAIL_OPEN_ENABLED`, and
  `partitionConfirmFires`/`PARTITION_CONFIRM_FIRES_PROP`): touching the
  conviction/fail-open windows on a live producer is a liveness risk for zero
  present value (single-network JVM, no caller needs per-instance values today).
  Note for whoever eventually revisits this: the first three are true `static
  final` class-load FROZEN; `partitionConfirmFires` is actually resolved once
  **per `MultiPeerFollower` instance** at construction (`INSTANCE`, not
  class-load `FROZEN`) — its own javadoc already says so ("resolved once … at
  construction (immutable thereafter)"). The plan's "four frozen windows" phrase
  is accurate in spirit (all four are effectively fixed for the process's one
  long-lived follower instance) but not literally uniform in mechanism; don't
  assume a class-load freeze exists for `partitionConfirmFires` if a later step
  ever needs to reason about it precisely.
- **(ii)-class properties are NOT migrated into `NodeConfig`** in this step. That
  is a real ops-interface change (a new CLI surface, changed deployment scripts)
  and explicitly out of scope for A4.
- **No property key is renamed or removed.** Live deployment scripts set several
  of these (`bean.forge.csv`, `bean.dns.*`, the `*.enforce` family, etc.) by name.

## Open questions this audit surfaces (not resolved here)

- `cardano.bean.phase2.enforce` has **4 independent readers** (`Mempool` instance
  field + 2 `FullNodeMain` boot-time reads + this doc's own cross-reference) that
  all happen to agree today. A future refactor consolidating them should verify
  all 4 call sites first — that is exactly the kind of silent-drift risk this
  audit exists to name.
- `cardano.bean.mempool.trace` and `cardano.bean.header.diag` are each frozen
  **independently in 3 (resp. 2–3) separate classes** rather than through one
  shared constant. Harmless today (same default, same semantics) but a future
  edit to one copy's default would silently diverge from its siblings.
- `cardano.bean.stake.watchcred` has one `FROZEN` reader (`LedgerState`) and one
  `LIVE` reader (`FullNodeMain`) of the *same key* — currently dormant (nothing
  sets it at runtime) but structurally the same class of bug Fix 1 makes loud for
  the `--dns-*` case. Not fixed here (out of the plan's explicit A4 scope: only
  the `--dns-*` `NodeConfig` wart and the one `CatchupCadence` de-freeze).

## Shared infrastructure — verified safe (A6 of the de-static plan)

Three process-wide static executors were audited and found deliberately,
justifiably shared — not "hidden global state" in the sense the rest of this
plan is fixing, but shared *infrastructure* whose cost model genuinely wants one
instance per process rather than one per network. Each now carries the sentence
*"Safe to share across co-resident networks: holds no per-network state; sizing
is process-wide by design."* appended to its existing javadoc. No behaviour
change, no tests (document-only step).

- **`Mux.WRITE_WATCHDOG`**
  (`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java`) — the
  one shared daemon `ScheduledThreadPoolExecutor` that arms every egress
  write-timeout (MUX-W1). Its own pre-existing javadoc already documents why
  sharing is deliberate: "shared state is allowed only with a documented
  performance rationale, and this is it" — a per-connection or per-message
  watchdog thread is exactly the cost this design avoids. Holds no
  per-connection (hence no per-network) state; each scheduled task closes over
  its own bearer.
- **`LedgerPeerDiscovery.RESOLVE_POOL`**
  (`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/peerselection/LedgerPeerDiscovery.java`)
  — the dedicated fixed platform-thread pool (size `RESOLVER_THREADS`, tunable
  via `-Dbean.dns.resolver.threads`; see the property table above) that isolates
  blocking, uninterruptible native DNS resolution from the shared virtual-thread
  carriers (TP-2, the #104 carrier-explosion fix). A per-network copy would
  multiply platform threads for no benefit — DNS resolution has no per-network
  semantics to begin with (a hostname is a hostname regardless of which chain a
  peer serves).
- **`MultiPeerFollower.REORG_FETCH_POOL`**
  (`node-app/src/main/java/com/zw3rk/bean/node/MultiPeerFollower.java`) —
  the shared virtual-thread-per-task executor reorg body-fetches run on, so a
  budget timeout can abandon a hung read without blocking `selectionMonitor`.
  Virtual threads are cheap enough that "sizing is process-wide by design" here
  means "no fixed pool size to multiply" rather than a literal thread-count
  knob — the design point is the same: one shared unbounded-supply executor,
  not one per network.

**Explicit non-goal**: do NOT convert any of these three to per-instance
executors "for symmetry" with the rest of this plan's de-static work. A
per-network `RESOLVE_POOL` multiplies platform threads for a resource (DNS)
that has no per-network identity; a per-mux write watchdog thread is precisely
what the shared timer's whole design exists to avoid re-introducing.

## CLI flag and environment defaults (not `-D` properties)

This registry covers `-D` properties. A default that flips a fast path on is
recorded here too, so the fast/slow pairing stays in one place.

| Flag / env | Read site | Default | Backup | Notes |
|---|---|---|---|---|
| `--follow-pipeline-depth <N>` / `BEAN_FOLLOW_PIPELINE_DEPTH` | `NodeConfig.java` (`followPipelineDepth`, bounds 1 to 1024) | **16** (was 1; fast sync plan W1, owner directive 2026-10-07) | `1`, the synchronous consume loop | The boot banner prints `follow pipeline depth: N`. `MultiPeerConfig.Builder` keeps 1 (library default for unit fixtures). |
