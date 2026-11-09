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
| `cardano.bean.phase2.capture` | `Phase2Validator.java:461` | LIVE | (iii) | dev capture-directory dump |
| `cardano.bean.mempool.trace` | `Mempool.java:95`, `MempoolTxMonitor.java:45`, `MempoolTxProvider.java:66` (3 independent FROZEN copies) | FROZEN ×3 | (iii) | on by default (`"true"`); worth noting 3 copies of one flag exist rather than a shared constant |
| `cardano.bean.mempool.localShedReserve` | `Mempool.java:523` (`localShedReserve`) | INSTANCE | (ii) | mempool sizing, scales with a network's real tx volume/pressure |
| `cardano.bean.mempool.atCapReject` | `Mempool.java:546` (`atCapReject`) | INSTANCE | (ii) | at-cap admission policy |
| `cardano.bean.mempool.atCapShedOldest` | `Mempool.java:587` (`atCapShedOldest`) | INSTANCE | (ii) | I6, default off |
| `cardano.bean.mempool.atCapShedLeafFallback` | `Mempool.java:611` (`atCapShedLeafFallback`) | INSTANCE | (ii) | I8, default off |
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
| `cardano.bean.poolVrfDuplicate.blockEnforce` | `MonitoredRule.java` (`POOL_VRF_DUPLICATE`), as above | INSTANCE (mutable) | (ii) | WS47/WS53, upstream `VRFKeyHashAlreadyRegistered` (Shelley `Pool.hs`, protocol major ≥ 11) judged against the certificate fold; enforced at mempool admission and forge, off by default on the block path (counted and logged) — enforcement rollout posture |
| `cardano.bean.blockBodySize.blockEnforce` | `MonitoredRule.java` (`BLOCK_BODY_SIZE`), sampled per `BlockValidator` (`blockBodySizeEnforce`; `setBlockBodySizeEnforce` mutator) | INSTANCE (mutable) | (ii) | D-BSIZE, BBODY `WrongBlockBodySizeBBODY`: declared `block_body_size` vs the size of the body the header's hash commits; judged once per fetched block on the `--target` and multi-peer follow boundaries; off by default, counted and logged — enforcement rollout posture |
| `cardano.bean.scriptWellFormed.blockEnforce` | `MonitoredRule.java` (`SCRIPT_WELL_FORMED`), as above | INSTANCE (mutable) | (ii) | NDC-2, UTXOW `MalformedScriptWitnesses`/`MalformedReferenceScripts` (Sum 16/17, `Babbage/Rules/Utxow.hs:249-290`): a witness or reference script that does not `deserialiseScript` at the ledger's protocol version; **on by default since `44aaf87ec` (2026-10-27, the NDC-2 graduation after zero soak divergences on all three networks)** (`=false` is the kill-switch back to counted and logged on the block path); admission enforces independently; **Leios Gate B (the fold of a certified, followed EB closure, `LedgerHandleTxApplier`) ALWAYS counts this rule and never enforces it, whatever the property says (owner decision 2026-11-09: upstream `applyLeiosClosure` folds with `ValidateNone`)**; the followed-block path and the Dijkstra hierarchy judge keep the configured posture — enforcement rollout posture |
| `cardano.bean.scan.scriptWellFormed` | `HistoryBlockDecode.java` (`SCRIPT_WELL_FORMED_PROP`) | JVM (read per block) | (i) | NDC-2 count-first evidence for `cardano.bean.scriptWellFormed.blockEnforce`: the history decode scan also judges every Babbage-or-later transaction with `ScriptWellFormedness.describeMalformed` at its block header's major and reports a malformed script as a finding; off by default, one flat decode per distinct Plutus script, so a separate opt-in run; the count over settled history must be zero before the rule is enforced. The judge runs under the plutus release of the node's generation (`Phase2Validator.plutusRules`): a Babbage/Conway block at `LeiosPrototype.active()` (W35 unless overridden, what mainnet/preprod/preview arm); a Dijkstra block (magic-164) REQUIRES `-Dcardano.bean.leios.prototype=<w35|w36|w41>` naming the generation that node arms, else the scan reports one block finding and judges none of its transactions (`HistoryBlockDecode.scanGeneration`) |
| `cardano.bean.delegatorRegistered.blockEnforce` | `MonitoredRule.java` (`DELEG_DELEGATOR_REGISTERED`), as above | INSTANCE (mutable) | (ii) | NDC-4 DELEG, `StakeKeyNotRegisteredDELEG` on a delegation from an unregistered credential (`Conway/Rules/Deleg.hs:284-287`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.delegateePool.blockEnforce` | `MonitoredRule.java` (`DELEG_DELEGATEE_POOL`), as above | INSTANCE (mutable) | (ii) | NDC-4 DELEG, `DelegateeStakePoolNotRegisteredDELEG` (`Deleg.hs:218-222`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.delegateeDRep.blockEnforce` | `MonitoredRule.java` (`DELEG_DELEGATEE_DREP`), as above | INSTANCE (mutable) | (ii) | NDC-4 DELEG, `DelegateeDRepNotRegisteredDELEG` (`Deleg.hs:223-229`, not in the protocol-9 bootstrap phase); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.poolMinCost.blockEnforce` | `MonitoredRule.java` (`POOL_MIN_COST`), as above | INSTANCE (mutable) | (ii) | NDC-4 POOL, `StakePoolCostTooLowPOOL` (`Shelley/Rules/Pool.hs:252-261`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.poolRetireRegistered.blockEnforce` | `MonitoredRule.java` (`POOL_RETIRE_REGISTERED`), as above | INSTANCE (mutable) | (ii) | NDC-4 POOL, `StakePoolNotRegisteredOnKeyPOOL` on a `PoolRetire` (`Pool.hs:308`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.committeeCerts.blockEnforce` | `MonitoredRule.java` (`COMMITTEE_CERTS`), as above | INSTANCE (mutable) | (ii) | NDC-4 committee, GOVCERT `ConwayCommitteeHasPreviouslyResigned`/`ConwayCommitteeIsUnknown` (`Conway/Rules/GovCert.hs:188-207`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.committeeVoters.blockEnforce` | `MonitoredRule.java` (`COMMITTEE_VOTERS`), as above | INSTANCE (mutable) | (ii) | NDC-4 committee, the committee half of GOV `VotersDoNotExist` (Sum 14) and `UnelectedCommitteeVoters` (Sum 18, protocol major 11+; `Conway/Rules/Gov.hs:593-604, 652-664`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govVoteExpiry.blockEnforce` | `MonitoredRule.java` (`GOV_VOTE_EXPIRY`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `VotingOnExpiredGovAction` (`Conway/Rules/Gov.hs:356-362`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govPrevAction.blockEnforce` | `MonitoredRule.java` (`GOV_PREV_ACTION`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `InvalidPrevGovActionId` (`Governance/Proposals.hs:297-333`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govVotersExist.blockEnforce` | `MonitoredRule.java` (`GOV_VOTERS_EXIST`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, the DRep and stake-pool half of `VotersDoNotExist` (`Conway/Rules/Gov.hs:593-604`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govTreasuryAccounts.blockEnforce` | `MonitoredRule.java` (`GOV_TREASURY_ACCOUNTS`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `TreasuryWithdrawalReturnAccountsDoNotExist` (Sum 17, `Conway/Rules/Gov.hs:504-519`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.govGuardrails.blockEnforce` | `MonitoredRule.java` (`GOV_GUARDRAILS`), as above | INSTANCE (mutable) | (ii) | NDC-3 GOV, `InvalidGuardrailsScriptHash` (`Conway/Rules/Gov.hs:420-426`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.plutusTextMemory.blockEnforce` | `MonitoredRule.java` (`PLUTUS_TEXT_MEMORY`), as above | INSTANCE (mutable) | (ii) | NDC-1, plutus `Text` argument memory per builtin semantics variant: characters under A-C, UTF-8 bytes `quot` 4 under D/E (`ExMemoryUsage.hs:325-340`); off by default, counted and logged on the block path; admission enforces where it has an analogue — enforcement rollout posture |
| `cardano.bean.leiosCertCrossEpoch.blockEnforce` | `MonitoredRule.java` (`LEIOS_CERT_CROSS_EPOCH`), read by `HeaderValidator.leiosBlockPathChecks` on each Dijkstra header | LIVE | (ii) | W42-4b D2: a certificate whose announcement is in an earlier epoch. Off by default: counted and logged (`bean_leios_cert_cross_epoch_total`), and the W41 age check still decides. `=true` refuses the header as `LeiosCertWithoutAnnouncement`. The forge (W42-4a) enforces from the start and does not read this property — enforcement rollout posture |
| `cardano.bean.leiosPoolVrfOccurrence.blockEnforce` | `MonitoredRule.java` (`LEIOS_POOL_VRF_OCCURRENCE`), sampled per `LedgerValidator` when `withdrawalPrototype` is at least W42 | INSTANCE (mutable) | (ii) | W42-7-R1 D2: `9df9f98c` `Pool.hs:265-274` occurrence count (exactly one when the VRF is the pool's active or future key, absent otherwise). Off by default on the block path: counted and logged. `=true` refuses the transaction. Admission and the forge re-check enforce from the start and do not read this property. Below W42 the block path still counts `poolVrfDuplicate` — enforcement rollout posture |
| `cardano.bean.leiosInvalidArm.blockEnforce` | `MonitoredRule.java` (`LEIOS_INVALID_ARM`), sampled per `DijkstraLedgerValidator` when the body is at least W42 and `is_valid` is false | INSTANCE (mutable) | (ii) | W42-6 D2: invalid-arm treasury at every level, and the batch non-distinct reference-script cap. Off by default on the block path: counted and logged (`bean_leios_invalid_arm_total`). `=true` refuses the transaction. Admission and Gate B enforce from the start and do not read this property. Below W42 the invalid arm keeps DJINVALID-1 — enforcement rollout posture |
| `cardano.bean.leiosSubtxExunits.blockEnforce` | `MonitoredRule.java` (`LEIOS_SUBTX_EXUNITS`), sampled per `DijkstraLedgerValidator` on the block path when the body is at least W42 | INSTANCE (mutable) | (ii) | W42-5-R1/R2 D2: the W42 total (top plus every sub-transaction) would fail the fee or `ExUnitsTooBigUTxO`. Off by default on the block path: the top's own redeemers are priced, and the total is counted and logged (`bean_leios_subtx_exunits_total`). `=true` refuses the transaction with the total's verdict. Admission and the forge enforce the total from the start and do not read this property. Below W42 the total is the top — enforcement rollout posture |
| `cardano.bean.blockExUnits.blockEnforce` | `MonitoredRule.java` (`BLOCK_EX_UNITS`), sampled per `BlockValidator` | INSTANCE (mutable) | (ii) | Z-BLOCKEXU / IF-BLOCKEXU-4: Alonzo/Conway/Dijkstra BBODY `TooManyExUnits` over the block's top-level transactions. Enforced when `=true` or when `enforce && cardano.bean.ratify.enact=true`; `=false` is the kill-switch back to count-only — enforcement rollout posture |
| `cardano.bean.w36Guard.blockEnforce` | `MonitoredRule.java` (`W36_GUARD_PHASE1`), read by `BlockHierarchyJudge` | LIVE | (ii) | W36GUARD-1 / W4-C303-10: phase-1 validation on folded-only W36 tag-6 guarded transactions on the block path. Off by default (counted and logged via `w36GuardPhase1MonitoredCount`); `=true` refuses the block — enforcement rollout posture |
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

## node-app

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.follow.catchupFastPath` | `CatchupCadence.java:60` (`FAST_PATH_ENABLED`) | **FROZEN (de-frozen in this step)** | (i) | see "Fix 2" below — its own javadoc names the class-load hazard by name |
| `cardano.bean.header.diag` | `PeerHeaderValidator.java:107` (`DIAG`) | FROZEN | (iii) | independent copy of the consensus-module flag above |
| `cardano.bean.peer.leadership` | `PeerHeaderValidator.java:167` (`LEADERSHIP_MODE`) | FROZEN | (ii) | leader-stake threshold rollout mode (off/monitor/enforce) |
| `cardano.bean.peer.leadership.off` | `PeerHeaderValidator.java:169` (same `LEADERSHIP_MODE`) | FROZEN | (ii) | legacy kill-switch, folded into the same resolution |
| `cardano.bean.peer.vrfKeyBinding` | `BootConfigStage.java:269` (via `VrfKeyBinding.PROPERTY`) | LIVE (boot) | (ii) | header VRF-key binding (K-VRFBIND) posture: `enforce` (default) / `monitor` / `off`; any other value aborts the boot; the parsed `VrfKeyBinding` is threaded to the validators, not re-read |
| `cardano.bean.chain-extension.enforce` | `FullNodeMain.java:438` | LIVE (boot) | (ii) | enforcement posture override |
| `cardano.bean.snapshot-roots.enforce` | `BootConfigStage.java:283-285` (`EnforcementPosture.resolvePinnedSnapshotRoots`) | LIVE (boot) | (ii) | F4 pinned Mithril roots. Default ON under the enforce posture since 2026-10-14 (owner: "count first, then flip"; 60 of 60 public snapshots accepted): a `--snapshot` boot on mainnet, preprod or preview verifies the ancillary manifest and the certificate chain against Bean's bundled keys (`node-app/src/main/resources/mithril/vkeys/<net>/`) and a public follower verifies STRICT. `=false` is the kill-switch (any other value keeps it on); the monitor posture turns it off too. A change of Mithril's genesis or ancillary key refuses every new snapshot until Bean ships the new key; see `USAGE.md` |
| `cardano.bean.bootstrap-witness.enforce` | `FullNodeMain.java:444` | LIVE (boot) | (ii) | enforcement posture override |
| `cardano.bean.stake.check` | `FullNodeMain.java:1336` | LIVE (boot) | (iii) | #159 σ-exactness diagnostic, off by default |
| `bean.dns.nonblocking`, `bean.dns.lookup.timeout.ms` | `FullNodeMain.java:1505,1507` | see network-protocols rows | | |
| `cardano.bean.ratify.enact` | `FullNodeMain.java:1819` | LIVE (boot) | (ii) | HE-B1 rollout flip, gated on a soak per its own comment; since WS76 the protocol MAJOR the RATIFY monitor enacts reaches the served pparams, validator, mempool and forge without it (only the other parameters stay gated) |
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
| `cardano.bean.leios.cert.enforce` | `EbFoldingBlockSink.java` (`CERT_ENFORCE_DEFAULT`; per-sink `setCertEnforce`) | FROZEN | (ii) | L-CERT: act on the certificate verdict — reject a CertRB whose certificate is not VALID against bean's ledger committee (INVALID or UNVERIFIABLE). Default OFF: observe-only (owner decision 2026-09-27), verdicts counted on the `leios-cert` status line, certified closure always folds. Gate for turning on: C4 (real magic-164 CertRB fixture + verified-ratio soak) |
| `cardano.bean.leios.cert.structural.enforce` | `EbFoldingBlockSink.java` (`CERT_STRUCTURAL_ENFORCE_DEFAULT`; per-sink `setCertStructuralEnforce`) | FROZEN | (ii) | L-CERT R3: reject a block whose header and body disagree about Leios (upstream `blockMatchesHeader`: `leios_certified` must match the body's certificate, and a body carries a certificate XOR transactions). Default OFF: counted as `malformed` and applied as before |
| `cardano.bean.phase2.enforce` | `FullNodeMain.java:3084, 3966` (2 independent LIVE reads, both boot-time, feeding `EnforcementPosture.resolvePhase2Enforce`) | LIVE (boot) ×2 | (ii) | plus the `Mempool` INSTANCE reader above — **4 total readers of this one key** across the codebase; all consistent (same key, same semantics) but worth knowing before touching it |
| `cardano.bean.replay.parallel` | `FullNodeMain.java:3142` | LIVE (boot) | (i) | serial-vs-parallel from-genesis replay driver, a perf escape hatch |
| `cardano.bean.sync.fastCatchUp` | `node/sync/SettledCatchUpBoot.java` (`PROPERTY`, `enabled`) | LIVE (boot, once) | (i) | the settled catch-up stage over the settled residue of a snapshot boot (fast-sync plan W4). Default `false` in workstream W4; the flip to `true` is W7, after the parity gate. `false` leaves the whole gap to the follower. The old `BEAN_TURBO_RESIDUE` is a deprecated alias that logs one WARNING and changes nothing, except that `0` or `false` forces the stage off. An `Error` inside the stage is not a fallback: it ends the boot. The stage fetches only from the follow set the operator configured: `--peers`, or the governor set (roots first, then public ledger-pool relays) when `--ledger-peers N` is set (closed pool: no PeerSharing refill, no harvested ledger relays). With `--ledger-peers` the minimum of 2 responding peers and the strict majority are counted over public relays (owner decision D9). The settled boundary is a block number: no block above `quorum tip - k` is stored, the handoff above it is refused, and the snapshot height must be agreed by the probed peers |
| `cardano.bean.sync.fastCatchUp.budgetMinutes` | `node/sync/SettledCatchUpBoot.java` (`BUDGET_PROPERTY`, `budgetMillis`) | LIVE (boot, once) | (i) | wall-clock budget of the whole settled catch-up stage, default 180. On expiry the stage ends at WARNING (`bean_sync_fast_catchup_fallback_total{reason="budget"}`), writes no nonce checkpoint, and the follower takes the rest |
| `cardano.bean.sync.timers` | `node/sync/SyncTimers.java` (`PROPERTY`, `fromSystemProperty`), read once in `BootConfigStage.resolve` and carried as `BootConfig.syncTimers` | LIVE (boot, once) | (iii) | Default off; only the value `true` arms it. Per-phase timers of the apply side of the sync path (fast-sync plan W0): the boot replay (`ParallelSettledReplay`, `SettledSinkReplay`), one block through the composed core sink on the replay and on the follow, and the 60 s checkpoint loop. Logs one `[sync-timers]` line per 1,000 applied blocks and one `replay total` line at the end of the boot replay. Every number is a marginal rate between two samples, per block, as `wall ms/cpu ms/alloc KB`: `read`, `decode`, `apply` and its parts `utxo`, `governance` (`gov.undo`, `gov.gov-state` = `GovState.applyAll`, `gov.vote-delegation` = `VoteDelegationState.applyAll`, `gov.rest`), `gov-enact`, `pv-enact`, `sigma`, `mempool`, `ratify`, `apply.other`; then `off.checkpoint-utxo` and `off.checkpoint-ledger` (wall ms of the checkpoint loop per applied block), `gc-pause` and the 1-minute `load`. Catch-up phases (W0, second part), same line and units: multi-peer follow `follow.header-intake`, `follow.header-check`, `follow.body-fetch`, `follow.body-check`, `follow.gate`, `follow.reorg` (and `follow.store` = `follow.reorg` less `apply`), recorded in `MultiPeerFollower` and `ChainDbReorgExecutor`; settled catch-up stage `stage.fetch-wait`, `stage.decode`, `stage.body-check`, `stage.header-check`, `stage.confirm`, `stage.judge`, `stage.store-fold` (and `stage.store`), `stage.handoff`, recorded in `SettledCatchUpStore` and `SettledCatchUpBoot`; the parity drivers print `settled-span`/`tail` total lines. Each call site pays one test of a null span when unset (`Regression_fs_w0_*`). Unset, nothing is installed: no wrapper in the sink fan-out, no clock read; on the path of a block the replay driver tests one flag per batch of 256 blocks and the governance fold one reference per fold; the checkpoint loop tests the flag once for each of its two writes per minute. It changes no state (`SyncTimersWiringTest`). |
| `cardano.bean.follow.staleForkReanchor` | `FullNodeMain.java:4796` | LIVE (boot) | (ii) | Fix 1 rollout mode, gated on the no-relay multi-peer producer path |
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
| `cardano.bean.w36guard.phase1Enforce` | `BlockHierarchyJudge.java` (`W36_GUARD_PHASE1_ENFORCE_PROP`) | LIVE | (ii) | W36GUARD-1 / W4-C303-10: companion switch for enforcing phase-1 checks on folded-only W36 tag-6 guarded transactions on the block path (default off = count-only) |
| `cardano.bean.n2c.maxWholeUtxoBytes` | `SnapshotUtxoLsm.java` (`MAX_WHOLE_UTXO_BYTES_PROPERTY`) | LIVE | (i) | Z-UTXOWHOLE: hard byte ceiling (default 64 MiB) on N2C `GetUTxOWhole` / `GetUTxOByAddress` responses before throwing `WholeUtxoCapExceededException` |
| `cardano.bean.sync.certify.timers` | `node/sync/CertifiedChunkSource.java`, `node/sync/CertifiedChunkStore.java` (`TIMERS_PROPERTY`) | LIVE (boot) | (iii) | Fast-sync W6 per-phase timer diagnostic for certified chunk verification and decode (default off) |
| `cardano.bean.leios.w42.allowIncomplete` | `LeiosLedgerCertVerifier.java` (`ALLOW_INCOMPLETE_PROPERTY`) | LIVE (boot) | (ii) | Leios W42 prototype roll-in escape hatch before W42-10 completion |
| `cardano.bean.forge.skipFallback` | `CommitteeStateSource.java` (`skipFallbackDefault()`, read once per `CommitteeStateSource.of`) | INSTANCE | (ii) | NDC fix5 (L2): default `true`. A point in an epoch whose RATIFY boundary the monitor skipped is answered `FALLBACK` (the forge withholds the governance set until a tallied boundary or a sidecar repairs it); `false` keeps the view `KNOWN` (the skip is still counted and logged). Added after the 2026-08-30 audit |


## node-diagnostics

| Property | Site | Freeze | Cat | Note |
|---|---|---|---|---|
| `cardano.bean.ledger.checkpoint` | `LedgerCheckpointResume.java:100` (`mode()`) | LIVE | (iii) | diagnostics-package feature, opt-in |
| `cardano.bean.ledger.checkpoint.trust` | same, `mode()` | LIVE | (iii) | " |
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
