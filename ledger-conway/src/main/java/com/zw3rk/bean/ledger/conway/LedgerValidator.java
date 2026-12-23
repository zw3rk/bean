/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Applies transactions forward against a UTxO ({@code TxIn -> coin}), enforcing the Conway phase-1
 * checks implemented so far:
 *
 * <ul>
 *   <li><b>inputs exist</b> — every input is in the UTxO;
 *   <li><b>witnesses (UTXOW)</b> — see {@link WitnessValidator}, which this class owns and invokes:
 *       every vkey witness verifies over the tx id; every required signer (key-locked inputs'
 *       payment credentials plus the explicit required_signers) has a matching witness; and every
 *       native script locking a spent input is satisfied (Plutus/reference scripts are deferred);
 *   <li><b>value conservation</b> — ADA ({@code Σ input coin + withdrawals + cert refunds == Σ
 *       output coin + fee + cert deposits + donation}, including stake-key and explicit Conway
 *       certificate deposits) and native assets ({@code Σ output − Σ input == mint} per asset);
 *   <li><b>min-fee</b> — {@code fee >= txSize*minFeeA + minFeeB} (when PParams given);
 *   <li><b>max size</b> — {@code txSize <= maxTxSize} (when PParams given);
 *   <li><b>min-UTxO</b> — each output holds {@code >= (160 + serializedSize) * coinsPerUTxOByte}
 *       (when PParams given);
 *   <li><b>network id</b> — output addresses are on the expected network (when configured);
 *   <li><b>validity interval</b> — the containing block's slot lies within {@code [invalid_before,
 *       invalid_hereafter)} (when a slot is supplied).
 * </ul>
 *
 * On success the inputs are spent and the outputs added, so a later transaction in the same block
 * can spend an earlier one's output. A transaction marked invalid (phase-2-failed) instead consumes
 * its collateral and produces its collateral return, keeping the UTxO consistent. A tx carrying a
 * pool registration is excluded from the <em>ADA</em> conservation check, because its deposit
 * depends on registered-pool state we do not track (asset conservation still applies).
 *
 * <p><b>Thread safety:</b> The UTxO map passed to this validator is <em>shared mutable state</em>.
 * Callers must either synchronize externally (e.g. the {@code synchronized} blocks in {@link
 * Mempool}) or provide a snapshot/copy of the UTxO when concurrent access is possible. This class
 * performs no internal synchronization.
 *
 * <p><b>The {@link AdmissionRules} seam.</b> This class <em>is</em> the Conway implementation of
 * that interface: the body-only phase-1 predicates it runs inline are also reachable by name, so a
 * sibling era can run the identical code on a body it validates itself rather than copying the
 * rules. See {@link AdmissionRules} for what the set contains and what is deliberately outside it.
 */
public final class LedgerValidator implements AdmissionRules {

  private static final System.Logger LOG = System.getLogger(LedgerValidator.class.getName());

  private static final HexFormat HEX = HexFormat.of(); // reused on the validation path

  private final Map<Transaction.Input, UtxoEntry> utxo;
  private final ProtocolParams pparams; // null => skip the fee/size/min-UTxO checks
  private final int networkId; // -1 => skip the network-id check
  // GOV: resolves a referenced gov-action id to its tabled action when no GovState is pinned, for
  // the vote checks. Defaults to "unknown". On chain data an unresolved action defers (an
  // incomplete view never refuses a followed block) unless the state is required; an admission
  // validator (enforceRegistrationRules) refuses a vote it cannot resolve (G2).
  private final java.util.function.Function<Governance.GovActionId, Optional<Governance.GovAction>>
      govActionResolver;
  private GovState govState;
  private boolean govStateRequired;
  // Phase-2: the network's slot→POSIX SlotTime for the ScriptContext validity interval. Null →
  // phase-2 emits RAW SLOTS in txInfoValidRange (wrong unit), so time-checking validators falsely
  // fail and a phase-2 tx is mis-applied as invalid (collateral). Wire it (forNetwork) on every
  // production path. See lode/research/plutus/phase2-live-differential.md.
  private final SlotTime slotTime;
  private ForecastHorizon forecastHorizon;
  private BlockDiff recorder; // non-null while recording a block's net diff

  // ADR-0015: the UTXOW half of the LEDGER rule. Constructed with this validator's shared
  // utxo/networkId state (not a copy of it), so the witness rules see the same intra-block UTxO
  // evolution they saw when they lived inline here.
  private final WitnessValidator witnesses;

  // HE-B4: the live CertState (CertStateTracker.state()), wired per block. When present, the
  // pool-registration deposit is accounted in conservation — a first registration pays poolDeposit,
  // a re-registration pays nothing (distinguished by CertState.isPoolRegistered). Default null →
  // pool-registration txs keep their conservation carve-out (no behaviour change, no false-reject),
  // so this is safe to ship before the CertState seed (B2.6) + the cardano-node cross-check land.
  private CertState certState;

  /**
   * NDC-4 (PLAN 6.16): the accumulator whose live view {@link #certState} is, once this validator
   * has folded an accepted transaction's certificates. Null while {@link #certState} is what {@link
   * #setCertState} was given. A fold per accepted transaction copied the whole state each time.
   */
  private CertState.Accumulator certAccumulator;

  private boolean certStateRequired;

  /** D-POP: this validator's own tag-19 PoP verifier; null => the process-wide installed one. */
  private LeiosKeyRegistrationRule.PossessionProofVerifier leiosPopVerifier;

  /**
   * live reward-account state for the withdrawal drain rule; null => rule not enforceable (#204).
   */
  private RewardAccountView rewardAccounts;

  /** pass-scoped overlay pinned by {@link #pinAccounts}; null => resolve per transaction (#204). */
  private RewardAccountView.Overlay pinnedAccounts;

  // B11 (LED-5): phase-2 is MONITOR-ONLY on the followed block path (§M5). For a followed block the
  // chain's is_valid flag is authoritative for the state transition; bean's own phase-2 verdict
  // must
  // never override it. We still evaluate phase-2 and count any disagreement (phase2.valid() !=
  // blockTx.valid()) as a monitor signal so a bean-side phase-2 desync (e.g. a flat-decode
  // divergence) is observable — WITHOUT letting it change which inputs are spent. Never enforced.
  // Accessed under the same external synchronisation as the rest of this validator's per-block
  // state
  // (see the class Javadoc's thread-safety note), so a plain long suffices.
  private long phase2Divergences = 0;
  private long phase2Reuses;
  private long phase2Evaluations;

  long phase2ReuseCount() {
    return phase2Reuses;
  }

  long phase2EvaluationCount() {
    return phase2Evaluations;
  }

  // ADR-05/06/07 owner gate. Sampled at construction like StrictWireValidation; the setter is the
  // explicit runtime/test seam. Default OFF (the un-raised opt-in
  // ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, P1) until the settled-history differential is
  // clear.
  private boolean scriptPlanEnforce = ScriptPurposePlan.enforcementConfigured();

  /** NDC-2: see {@link #setScriptWellFormedDeferred}. */
  private boolean scriptWellFormedDeferred;

  /** NDC-2: see {@link #setScriptWellFormedMonitored}. Off: admission enforces. */
  private boolean scriptWellFormedMonitored;

  /**
   * NDC-A14: the last {@link Transaction} reference judged by {@link #judgeScriptsWellFormed} in
   * admission mode ({@code !scriptWellFormedMonitored}), with its {@link WitnessSet} reference.
   * {@code Mempool.validate} calls {@link #requireScriptsWellFormed} and then {@link
   * #applyTransaction} on the same validator instance with the same references; the second
   * judgement would flat-decode the same scripts again, so a reference-identity hit skips it.
   * Reference equality only — an equal-but-rebuilt transaction is re-judged.
   */
  private Transaction lastWellFormedTx;

  /** NDC-A14: the {@link WitnessSet} reference judged alongside {@link #lastWellFormedTx}. */
  private WitnessSet lastWellFormedWitness;

  /**
   * NDC-2: the PlutusV4 witness scripts of the judged level ({@link WitnessSet} does not carry
   * them), judged by {@link ScriptWellFormedness} like any other witness script. Empty before
   * rc-2026w41.
   */
  private List<WitnessSet.PlutusScript> plutusV4WellFormedScripts = List.of();

  /**
   * The property for {@link #scriptIntegrityEnforce}: a kill-switch since WS65 (2026-10-01, owner
   * decision — {@code =false} reverts to count-only); before that it was a pure opt-in ({@code
   * =true} required).
   */
  public static final String SCRIPT_INTEGRITY_BLOCK_ENFORCE =
      "cardano.bean.scriptIntegrity.blockEnforce";

  /**
   * WS64: the {@link #lastEnforcedCause} value a block-path L-SDH rejection is tagged with (L-SDH
   * has its own enforce switch — {@link #SCRIPT_INTEGRITY_BLOCK_ENFORCE} — rather than a {@link
   * MonitoredRule}, so it is not one of that enum's names).
   */
  public static final String SCRIPT_INTEGRITY_CAUSE = "SCRIPT_INTEGRITY";

  /**
   * L-SDH: whether a {@code script_data_hash} mismatch on the block path rejects the transaction.
   * The hash binds every live cost-model parameter, so a stale bean cost model would have turned
   * this rule into a reject of every Plutus transaction in every block — WS65 (2026-10-01, owner
   * decision): enforced by default now that a follow soak (SYNTHETIC-SOAK, 3,450 real
   * mainnet/preprod/preview transactions) showed zero mismatches. {@code
   * -Dcardano.bean.scriptIntegrity.blockEnforce=false} is the kill-switch back to count-only
   * ({@link #scriptIntegrityDivergenceCount()}); the mempool enforces unconditionally,
   * independently of this flag.
   */
  private boolean scriptIntegrityEnforce = defaultScriptIntegrityEnforce();

  /** {@link #scriptIntegrityEnforce}'s default: true unless explicitly set to {@code false}. */
  private static boolean defaultScriptIntegrityEnforce() {
    String value = System.getProperty(SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    return value == null || Boolean.parseBoolean(value);
  }

  /** L-SDH monitor counter: block transactions whose declared {@code script_data_hash} differed. */
  private long scriptIntegrityDivergences = 0;

  /** L-SDH: transactions whose hash could be compared (a match or a mismatch). */
  private long scriptIntegrityJudged = 0;

  private final List<String> scriptIntegrityDetails = new ArrayList<>();

  /** L-DISJ count mode: transactions the block path built a script-purpose plan for. */
  private long scriptPlanJudged = 0;

  /** L-DISJ count mode: plans that failed. Enforcement still throws instead of counting. */
  private long scriptPlanDivergences = 0;

  private final List<String> scriptPlanDetails = new ArrayList<>();

  /**
   * Enable or disable L-SDH enforcement on the block path (see {@link #scriptIntegrityEnforce}).
   */
  public void setScriptIntegrityEnforce(boolean enforce) {
    this.scriptIntegrityEnforce = enforce;
  }

  /** L-SDH: block transactions whose declared {@code script_data_hash} differed from bean's. */
  public long scriptIntegrityDivergenceCount() {
    return scriptIntegrityDivergences;
  }

  /** L-SDH: block transactions whose {@code script_data_hash} was compared. */
  public long scriptIntegrityJudgedCount() {
    return scriptIntegrityJudged;
  }

  /** Each L-SDH mismatch message, including the tx id. */
  public List<String> scriptIntegrityDivergenceDetails() {
    return List.copyOf(scriptIntegrityDetails);
  }

  /**
   * Block-path script-purpose plan. Enforcement rejects. Count mode ({@link
   * ScriptPurposePlan#COUNT_PROPERTY}) records a failure and returns null, so acceptance stays the
   * default-off path. Both off returns null without building the plan.
   */
  ScriptPurposePlan.Plan followScriptPlan(Transaction tx, WitnessSet witnesses) {
    if (scriptPlanEnforce) {
      return ScriptPurposePlan.enforce(
          tx,
          witnesses,
          utxo,
          true,
          protocolMajor,
          Set.of(),
          guards,
          orderedGuards,
          plutusV4WitnessScripts,
          null,
          effectiveMajor(),
          nativeScriptMemo);
    }
    if (!ScriptPurposePlan.countConfigured()) {
      return null;
    }
    scriptPlanJudged++;
    try {
      ScriptPurposePlan.build(
          tx,
          witnesses,
          utxo,
          protocolMajor,
          Set.of(),
          guards,
          orderedGuards,
          plutusV4WitnessScripts,
          null,
          effectiveMajor(),
          nativeScriptMemo);
    } catch (ValidationException violation) {
      scriptPlanDivergences++;
      scriptPlanDetails.add(violation.getMessage());
      LOG.log(
          System.Logger.Level.WARNING,
          "[ledger] ⚠ script-plan divergence: "
              + violation.getMessage()
              + " (monitor-only, L-DISJ; -D"
              + ScriptPurposePlan.COUNT_PROPERTY
              + "=true counts)");
    }
    return null;
  }

  /** Transactions the block-path script-purpose plan actually built under count mode. */
  public long scriptPlanJudgedCount() {
    return scriptPlanJudged;
  }

  /** Count-mode script-purpose plan failures. Zero while count mode is off. */
  public long scriptPlanDivergenceCount() {
    return scriptPlanDivergences;
  }

  /** Each count-mode script-purpose failure, tx id included in the message. */
  public List<String> scriptPlanDivergenceDetails() {
    return List.copyOf(scriptPlanDetails);
  }

  /** ISVALID-GAPS: the {@link MonitoredRule}s this validator enforces on the block path. */
  private final Set<MonitoredRule> blockEnforced = configuredBlockEnforcement();

  /** ISVALID-GAPS: block-path violations counted per {@link MonitoredRule} while not enforced. */
  private final Map<MonitoredRule, Long> monitoredDivergences =
      new java.util.EnumMap<>(MonitoredRule.class);

  /** Times each monitored rule compared a concrete value, as opposed to returning unjudged. */
  private final Map<MonitoredRule, Long> monitoredJudged =
      new java.util.EnumMap<>(MonitoredRule.class);

  /** Count-mode failure messages. Each one names the tx, except the block reference-script cap. */
  private final Map<MonitoredRule, List<String>> monitoredDetails =
      new java.util.EnumMap<>(MonitoredRule.class);

  private static Set<MonitoredRule> configuredBlockEnforcement() {
    Set<MonitoredRule> on = java.util.EnumSet.noneOf(MonitoredRule.class);
    for (MonitoredRule rule : MonitoredRule.values()) {
      if (rule.enforcementConfigured()) {
        on.add(rule);
      }
    }
    return on;
  }

  /**
   * NDC-11: whether {@code rule} rejects on the block path. Count-only rules (this is false) must
   * never attach errors to {@link ValidationException#additionalStructuredErrors()}.
   */
  private boolean isRuleEnforced(MonitoredRule rule) {
    return blockEnforced.contains(rule);
  }

  /** Enable or disable block-path enforcement of {@code rule} (see {@link MonitoredRule}). */
  public void setBlockEnforce(MonitoredRule rule, boolean enforce) {
    if (enforce) {
      blockEnforced.add(rule);
    } else {
      blockEnforced.remove(rule);
    }
  }

  /** The block-path violations of {@code rule} this validator counted instead of rejecting. */
  public long monitoredDivergenceCount(MonitoredRule rule) {
    return monitoredDivergences.getOrDefault(rule, 0L);
  }

  /** Times {@code rule} compared a value on this validator. An early return is not a judgement. */
  public long monitoredJudged(MonitoredRule rule) {
    return monitoredJudged.getOrDefault(rule, 0L);
  }

  /** Count-mode failure messages for {@code rule}. */
  public List<String> monitoredDivergenceDetails(MonitoredRule rule) {
    return List.copyOf(monitoredDetails.getOrDefault(rule, List.of()));
  }

  private void noteJudged(MonitoredRule rule) {
    monitoredJudged.merge(rule, 1L, Long::sum);
  }

  /**
   * Fold counts another validator accumulated for {@code rule} into this one's. For a caller whose
   * judgement runs in short-lived delegates (the Dijkstra hierarchy judge builds one Conway
   * validator per level, and the leg's validator is what {@code BlockValidator} reads), without
   * this fold the evidence would be lost. Counts only: the delegate has already enforced or not.
   */
  public void foldMonitored(
      MonitoredRule rule, long judged, long divergences, List<String> details) {
    if (judged != 0) {
      monitoredJudged.merge(rule, judged, Long::sum);
    }
    if (divergences != 0) {
      monitoredDivergences.merge(rule, divergences, Long::sum);
    }
    if (!details.isEmpty()) {
      monitoredDetails.computeIfAbsent(rule, ignored -> new ArrayList<>()).addAll(details);
    }
  }

  /**
   * WS64: which individually-enforced rule most recently rejected a transaction in the block pass
   * now in progress — a {@link MonitoredRule#name()}, {@link #SCRIPT_INTEGRITY_CAUSE}, or {@code
   * null} when none has (yet). Reset at {@link #beginBlock}.
   *
   * <p>This is a side channel, not part of the thrown {@link ValidationException}: the per-tx loop
   * that calls {@link #applyBlockTransaction} ({@code BlockValidator.divergencesInAccountsPass})
   * catches that exception and keeps going (collecting every transaction's divergence, not just the
   * first), so the exception OBJECT that caused a later block-level reject is long gone by the time
   * the caller decides whether to reject at all — that decision also depends on the GENERAL enforce
   * posture ({@code BlockValidator.enforce}), which this method does not see. Setting this
   * unconditionally on an enforced rule's violation (rather than only when the block is actually
   * rejected) is deliberately conservative: {@code BlockValidator.check} reads it only on the path
   * where it is ABOUT to throw, so a false-positive "cause" is impossible — it is simply unread
   * when the general switch keeps the block in monitor mode.
   *
   * <p>Only the LAST rule to fire is kept: a block with more than one kind of enforced violation
   * attributes the rejection to the last one, which is a forensics aid (point at ONE lead) rather
   * than a complete account — the full per-tx detail (every rule's message) is still in {@code
   * check()}'s own divergence list.
   */
  private String lastEnforcedCause;

  /** WS64: see {@link #lastEnforcedCause}. */
  public Optional<String> lastEnforcedBlockRejectionCause() {
    return Optional.ofNullable(lastEnforcedCause);
  }

  /**
   * The slot of the block this validator is judging, or -1 when none was declared. Set by the block
   * path per block ({@link #noteBlockSlot}); read only to attribute the committee rules'
   * divergences (NDC-B18).
   */
  private long blockSlot = -1L;

  /**
   * NDC-B18: declare the slot of the block about to be judged. A committee divergence is then
   * recorded with it, so a count taken across an epoch boundary or on a fork leg can be read, and
   * excluded, by slot.
   */
  public void noteBlockSlot(long slot) {
    this.blockSlot = slot;
  }

  /**
   * The detail line of a count-mode divergence. The committee rules judge a state that changes at
   * epoch boundaries and differs between fork legs, so their lines carry the slot of the block
   * (NDC-B18); the other rules keep their message as it was.
   */
  private String slotAttributed(MonitoredRule rule, String message) {
    boolean committee =
        rule == MonitoredRule.COMMITTEE_CERTS || rule == MonitoredRule.COMMITTEE_VOTERS;
    return committee && blockSlot >= 0 ? "slot " + blockSlot + ": " + message : message;
  }

  /**
   * Run a block-path {@code check} for {@code rule}. A violation rejects only when the rule is
   * enforced; otherwise it is counted and logged, and the transaction applies as the chain says.
   */
  private void blockMonitored(MonitoredRule rule, Runnable check) {
    try {
      check.run();
    } catch (ValidationException violation) {
      if (blockEnforced.contains(rule)) {
        lastEnforcedCause = rule.name(); // WS64 forensics — see the field javadoc
        throw violation;
      }
      recordMonitoredDivergence(rule, violation);
    }
  }

  /**
   * Count and log a block-path divergence of {@code rule} without refusing the block: what {@link
   * #blockMonitored} does for a rule that is not enforced, and what a verdict that rests on an
   * incomplete record gets even when the rule is (see the GOV_PREV_ACTION call in {@link
   * #requireGovernanceProposals}).
   */
  private void recordMonitoredDivergence(MonitoredRule rule, ValidationException violation) {
    monitoredDivergences.merge(rule, 1L, Long::sum);
    monitoredDetails
        .computeIfAbsent(rule, ignored -> new ArrayList<>())
        .add(slotAttributed(rule, violation.getMessage()));
    LOG.log(
        System.Logger.Level.WARNING,
        "[ledger] ⚠ "
            + rule
            + " divergence: "
            + violation.getMessage()
            + (blockEnforced.contains(rule)
                ? " (counted, not refused: the verdict rests on bean's tabled set)"
                : " (monitor-only; -D" + rule.property() + "=true enforces)"));
  }

  /**
   * ISVALID-GAPS item 1: the ledger treasury ({@code casTreasury}) a declared {@code
   * current_treasury_value} is compared with.
   */
  @FunctionalInterface
  public interface TreasuryView {
    /**
     * The treasury in force during {@code epoch}, or empty when this view does not hold that
     * epoch's treasury. A negative {@code epoch} asks for the current treasury.
     */
    OptionalLong treasuryInEpoch(long epoch);
  }

  /**
   * null => the treasury is unknown: chain data leaves the rule unjudged, an admission validator
   * refuses a declaration (G3).
   */
  private TreasuryView treasury;

  private boolean treasuryBlockPath;

  /**
   * Wire the treasury {@link #requireTreasuryValue} compares against; null is "unknown" (inert on
   * chain data, refused on an admission validator, G3).
   */
  public void setTreasury(TreasuryView treasury) {
    this.treasury = treasury;
  }

  /**
   * ISVALID-GAPS item 2: whether a stake credential's account is registered and delegates to a DRep
   * (a registered DRep, or one of the two predefined ones).
   */
  @FunctionalInterface
  public interface DRepDelegationView {
    boolean isDRepDelegated(Credential staker);
  }

  /** null => the withdrawals-delegated rule is not judged. */
  private DRepDelegationView drepDelegations;

  /**
   * DRep-delegation changes made by the transactions this validator accepted, so a later
   * transaction in the same block or pass sees them. {@code true} = delegated.
   */
  private final Map<Credential, Boolean> drepDelegationEffects = new HashMap<>();

  /** Wire the DRep delegations {@link #requireWithdrawalsDelegated} reads; null leaves it inert. */
  public void setDRepDelegations(DRepDelegationView drepDelegations) {
    this.drepDelegations = drepDelegations;
  }

  /**
   * The credentialed-DRep → delegator set {@code clearDRepDelegations} reads. Null leaves an {@code
   * unreg_drep} unable to name its delegators. An empty answer is not "nobody delegates": the
   * boolean view above still decides a withdrawal.
   */
  public interface DRepDelegatorIndex {
    Set<Credential> delegatorsOf(Credential drep);

    /** True only when this stake credential's DRep delegation was cleared. Never inferred. */
    boolean cleared(Credential staker);
  }

  private DRepDelegatorIndex drepDelegatorIndex;

  /** Wire {@link #drepDelegatorIndex}. Null leaves the clear unable to name delegators. */
  public void setDRepDelegatorIndex(DRepDelegatorIndex drepDelegatorIndex) {
    this.drepDelegatorIndex = drepDelegatorIndex;
  }

  /**
   * BEAN-AR-20260818-41 — the ENACTED protocol major, or {@link
   * Phase2Validator#DEFAULT_PROTOCOL_MAJOR} when no caller supplied one.
   *
   * <p>Script costing depends on it: at PV10 a V3 script must be costed under cost-model variant C,
   * at PV11 under E, so a wrong value mis-costs scripts and false-rejects budget-marginal ones at
   * admission. This used to be the constant, unconditionally.
   *
   * <p>The right source is the SERVED pparams array, whose index-12 protocol version {@code
   * Enact.applyHardFork} maintains on enactment — i.e. the version the chain has actually enacted.
   * Deliberately NOT the block header's {@code protocolMajor}: that is the SIGNALLED version, which
   * producers stamp to vote a fork in while the network still runs the lower rules, and bean's own
   * CONS-10 note records that trusting it already produced a false positive on Preview signalling
   * PV12 over enacted PV11.
   *
   * <p>Defaulting to the constant keeps every unwired path byte-identical to before.
   */
  private int protocolMajor = Phase2Validator.DEFAULT_PROTOCOL_MAJOR;

  /** Supply the enacted protocol major (see {@link #protocolMajor}). */
  public void setProtocolMajor(int enactedMajor) {
    this.protocolMajor = enactedMajor;
  }

  /**
   * The birth era's protocol-major low (9 Conway, 12 Dijkstra), 0 when the boot has no birth era:
   * the floor for the era-indexed rules. Upstream indexes several validation rules by era, not by
   * the enacted ledger major — the transaction decoder ({@code eraDecoder}), the per-block
   * ref-script cap (Conway's Bbody runs it unconditionally), the empty-redeemer default of {@code
   * script_data_hash} (the era's lowest version), the Plutus script-context validity closure
   * (Conway always uses the exclusive upper bound), the pointer-address parse (rigorous from
   * Conway), the withdrawals-delegated check (binding at every Conway major but the bootstrap 9),
   * and the duplicate-certificate pointer index (own index from Conway). A Conway-born chain at
   * major 8 therefore judges all of them as Conway. Rules upstream gates on the ledger version
   * itself — the bootstrap phase ({@code pvMajor == 9}), DRep thresholds, cost-model variants,
   * PlutusV3 context features — keep reading {@link #protocolMajor}.
   */
  private int eraFloorMajor = 0;

  /**
   * The judging era's representative major: the birth-era floor above the enacted major. On a chain
   * without a birth era this is the enacted major, so every rule below behaves exactly as before;
   * on a Conway-born chain at major 8 it is 9 (Conway).
   */
  private int effectiveMajor() {
    return Math.max(eraFloorMajor, protocolMajor);
  }

  /**
   * Wire the era floor (see {@link #eraFloorMajor}). Boot-time only: the genesis follower's attach
   * (monitor validator) and the leg opening (follow validators) call it once, and the mempool
   * re-arms every validator it builds from its own floor (its validator constructor, the forge
   * scratch re-judge, the retention recheck).
   */
  public void setEraFloorMajor(int floor) {
    this.eraFloorMajor = Math.max(0, floor);
  }

  /** The protocol major this validator judges under (see {@link #protocolMajor}). */
  public int protocolMajor() {
    return protocolMajor;
  }

  /**
   * Q10 — what GOV compares a {@code HardForkInitiation}'s version with ({@link
   * #requireHardForkSuccessor}), as of the state the validator's transactions are judged against:
   * the enacted protocol version (upstream {@code pp ^. ppProtocolVersionL}) and the enacted
   * hard-fork root (upstream {@code st ^. pRootsL}, its {@code grHardForkL}).
   *
   * <p>The version is handed over whole, beside {@link #protocolMajor}, because the major alone
   * cannot tell a repeated or skipped minor from its successor. The two must name the same instant:
   * a base whose major is not the major this validator judges under is not used.
   *
   * @param enacted the enacted protocol version, major and minor
   * @param root the id of the last hard-fork action governance enacted; empty when there is none
   * @param boundaryPending the state this was read from has not crossed an epoch boundary the
   *     judged transactions are past (the first block of an epoch, judged before the fold enters
   *     that epoch): the boundary may have enacted a hard fork this value does not show
   */
  public record HardForkBase(
      Governance.ProtocolVersion enacted,
      Optional<Governance.GovActionId> root,
      boolean boundaryPending) {

    public HardForkBase {
      java.util.Objects.requireNonNull(enacted, "enacted");
      java.util.Objects.requireNonNull(root, "root");
    }

    /** A base read from the state the judged transactions follow directly. */
    public HardForkBase(Governance.ProtocolVersion enacted, Optional<Governance.GovActionId> root) {
      this(enacted, root, false);
    }

    /** This base, marked as read before an epoch boundary the judged transactions are past. */
    public HardForkBase beforeBoundary() {
      return boundaryPending ? this : new HardForkBase(enacted, root, true);
    }
  }

  /**
   * Null: nobody supplied one. {@link #requireHardForkSuccessor} then refuses only a non-successor
   * of a tabled parent, and an admission validator also refuses what it cannot judge (G1).
   */
  private HardForkBase hardForkBase;

  /**
   * Supply the enacted protocol version and hard-fork root (see {@link HardForkBase}), or {@code
   * null} when they are not known. Unset, a {@code HardForkInitiation} is judged only against a
   * tabled parent, and refused on an admission validator otherwise (G1).
   */
  public void setHardForkBase(HardForkBase base) {
    this.hardForkBase = base;
  }

  /**
   * NDC-3/NDC-4 (GOV): what the enacted governance state says about the roots a proposal chains
   * from and the constitution's guardrails script, as of the state the validator's transactions are
   * judged against.
   *
   * <p>{@code roots} are the enacted roots of the four lineages (cardano-ledger {@code a8202cd7f3}
   * {@code pRootsL}, the {@code GovRelation}); {@code guardrailScriptHash} is the enacted
   * constitution's guardrails script ({@code constitutionGuardrailsScriptHashL}, {@code
   * Rules/Ledger.hs:432}), empty when the constitution names none, <b>{@code null} when it is not
   * known</b> (the roots can be known without it, and the guardrails are then not judged). Both are
   * read from one state. An absent view is not "genesis" and not "no guardrails": prev-action
   * chaining then judges only what no root can change, and the guardrails are not judged.
   *
   * <p>{@code ownTallyRoots} (GOV_PREV_ACTION R1): the purposes whose root only bean's own RATIFY
   * tally vouches for (it differs from the root an exact source — a snapshot's {@code pRoots} —
   * gave). A wrong tally there would make "no parent beside an enacted root" refuse a block the
   * network accepted, so the block path counts that verdict for those purposes instead of refusing
   * it; admission is strict regardless. Empty: every root is exact.
   */
  public record EnactedGovView(
      GovStateChecks.PrevRoots roots,
      Optional<byte[]> guardrailScriptHash,
      java.util.Set<RatifyRules.Purpose> ownTallyRoots) {

    public EnactedGovView {
      java.util.Objects.requireNonNull(roots, "roots");
      guardrailScriptHash =
          guardrailScriptHash == null ? null : guardrailScriptHash.map(byte[]::clone);
      ownTallyRoots =
          ownTallyRoots == null ? java.util.Set.of() : java.util.Set.copyOf(ownTallyRoots);
    }

    /** Every root exact (from a snapshot, or a test). */
    public EnactedGovView(GovStateChecks.PrevRoots roots, Optional<byte[]> guardrailScriptHash) {
      this(roots, guardrailScriptHash, java.util.Set.of());
    }
  }

  /** Null: nobody supplied one. See {@link EnactedGovView}. */
  private EnactedGovView enactedGovView;

  /** Supply the enacted roots and guardrails (see {@link EnactedGovView}), or null when unknown. */
  public void setEnactedGovView(EnactedGovView view) {
    this.enactedGovView = view;
  }

  /**
   * The slot an admission-path check is judged at ({@code VotingOnExpiredGovAction} needs the
   * current epoch, and admission has no slot of its own, unlike a block). Read on every judgement,
   * so a live source follows the mempool's clock. A negative answer, or no source, is "unknown".
   */
  private java.util.function.LongSupplier admissionSlot;

  /** Wire the admission slot source (see {@link #admissionSlot}); null leaves expiry unjudged. */
  public void setAdmissionSlotSource(java.util.function.LongSupplier admissionSlot) {
    this.admissionSlot = admissionSlot;
  }

  /**
   * How a GOV rule that binds at admission is run. {@link #armedGate} runs it where the
   * registration rules are armed (the mempool and the forge re-check, never chain data), and the
   * block path passes {@link #blockMonitored} so the same rule is counted before it is enforced.
   */
  @FunctionalInterface
  private interface GovGate {
    void judge(MonitoredRule rule, Runnable check);
  }

  /**
   * Admission: the rule runs, and refuses, only on a validator armed for the registration rules.
   */
  private final GovGate armedGate =
      (rule, check) -> {
        if (this.registrationRules) {
          check.run();
        }
      };

  /** Count a verdict and refuse with it; an unjudged verdict does neither. */
  private void settle(MonitoredRule rule, GovTxRules.Verdict verdict) {
    if (verdict.judged()) {
      noteJudged(rule);
    }
    if (verdict.refusal() != null) {
      throw verdict.refusal();
    }
  }

  /** The epoch of {@code slot}, or empty when the slot or the slot-to-epoch map is unknown. */
  private OptionalLong judgementEpoch(OptionalLong slot) {
    long at =
        slot.isPresent()
            ? slot.getAsLong()
            : admissionSlot == null ? -1L : admissionSlot.getAsLong();
    if (epochOfSlot == null || at < 0) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(epochOfSlot.applyAsLong(at));
  }

  /**
   * L-PRET — the network's absolute-slot → epoch map, or {@code null} when the composition root has
   * not wired one.
   *
   * <p>The POOL rule bounds a {@code pool_retirement} certificate's declared epoch against the
   * <em>current</em> epoch, which no other rule in this validator needs, so it is the one piece of
   * chain context that has to be supplied. It is a function of the slot rather than a fixed epoch
   * because the slot is already threaded through both rule sequences (the block's own slot on the
   * follow path, the mempool's effective slot at admission) — one seam, no second thing to keep in
   * step with the tip.
   *
   * <p>{@code null} leaves {@link #requirePoolRetirementEpoch} inert, the same posture every other
   * optional context here takes ({@code certState}, {@code govState}). It is never a licence to
   * skip the rule: the worst an unwired root can do is accept what it accepted before.
   */
  private java.util.function.LongUnaryOperator epochOfSlot;

  /** Wire the slot → epoch map the pool-retirement bound needs (see {@link #epochOfSlot}). */
  public void setEpochOfSlot(java.util.function.LongUnaryOperator epochOfSlot) {
    this.epochOfSlot = epochOfSlot;
  }

  /**
   * The most recently judged validation slot (GOV23-2): the slot the active transaction is judged
   * at. Recorded whenever a rule entry point runs with a present non-negative slot, so the
   * committee-term check ({@link #requireCommitteeTermEpoch}) judges added members against the
   * current epoch even on paths (like {@link #applyTransaction}) that carry no slot of their own.
   * Empty until the first such call.
   */
  private OptionalLong validationSlot = OptionalLong.empty();

  /**
   * Remember {@code slot} as the active validation slot when it names one (present and
   * non-negative); a missing or negative slot leaves the previous value untouched.
   */
  private void recordValidationSlot(OptionalLong slot) {
    if (slot != null && slot.isPresent() && slot.getAsLong() >= 0) {
      validationSlot = slot;
    }
  }

  /**
   * Live pool-VRF-key-hash ownership, for {@link #requirePoolVrfKeyNotDuplicated}. Mirrors {@link
   * TreasuryView}: one query method over mutable parent ledger state, supplied by the composition
   * root rather than copied in.
   */
  public interface PoolVrfKeyHashSource {
    /**
     * The pool id (hex), other than {@code excludePoolIdHex}, currently registered — or staged in a
     * pending re-registration — with VRF key hash {@code vrfHex} (hex). Empty when no other pool
     * holds it.
     */
    Optional<String> owner(String vrfHex, String excludePoolIdHex);

    /**
     * How many references to {@code vrfHex} pools outside {@code excludePoolIds} hold: one for each
     * registered pool's active key, plus one for a future key that differs from that pool's active
     * key. {@code -1} when this source cannot count. The W42 rule then falls back to {@link
     * #owner}, which can see only one other holder.
     */
    default int occurrencesExcluding(String vrfHex, Set<String> excludePoolIds) {
      return -1;
    }
  }

  /** null => {@link #requirePoolVrfKeyNotDuplicated} is not judged (unknown is not a mismatch). */
  private PoolVrfKeyHashSource poolVrfKeyHashSource;

  /**
   * Wire the live VRF-ownership source (see {@link #poolVrfKeyHashSource}); null leaves it inert.
   */
  public void setPoolVrfKeyHashSource(PoolVrfKeyHashSource source) {
    this.poolVrfKeyHashSource = source;
  }

  /**
   * The live BLS-key ownership source: the pool id (hex), other than {@code excludePoolIdHex},
   * currently registered — or staged in a pending re-registration — with BLS public-key hash {@code
   * blsKeyHashHex} (hex of blake2b-256 over the canonical 192-byte key, {@code hashBlsKey}). Empty
   * when no other pool holds it. Backs {@code BlsKeyAlreadyRegistered} (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6226">#6226</a>, {@code
   * Dijkstra/Rules/Pool.hs:250-268}): the W49 {@code psBlsKeyHashes} membership, queried against
   * the parent tip exactly like {@link PoolVrfKeyHashSource#owner}.
   */
  public interface PoolBlsKeyHashSource {
    Optional<String> owner(String blsKeyHashHex, String excludePoolIdHex);
  }

  /** null => {@link #requirePoolBlsKeyNotDuplicated} is not judged (unknown is not a mismatch). */
  private PoolBlsKeyHashSource poolBlsKeyHashSource;

  /**
   * Wire the live BLS-ownership source (see {@link #poolBlsKeyHashSource}); null leaves it inert.
   */
  public void setPoolBlsKeyHashSource(PoolBlsKeyHashSource source) {
    this.poolBlsKeyHashSource = source;
  }

  /**
   * Which amount test the withdrawal rule applies. See {@link #requireWithdrawals(Transaction,
   * RewardAccountView.AccountFacts, WithdrawalRule)}.
   */
  public enum WithdrawalRule {
    /**
     * {@code declared == balance} — Shelley's {@code withdrawalsThatDoNotDrainAccounts}, still the
     * rule for Conway, for {@code prototype-2026w35}, and for a Dijkstra {@code prototype-2026w36}
     * transaction in Plutus legacy mode.
     */
    EXACT_DRAIN,
    /**
     * {@code declared <= balance} — {@code withdrawalsThatExceedAccountBalance}, the Dijkstra
     * {@code prototype-2026w36} rule for a NON-legacy transaction.
     */
    UP_TO_BALANCE,
    /**
     * {@code declared == 0 || declared == balance} — CIP-0159 (cardano-ledger issue #6329, PR
     * #6362), the Dijkstra rule for a Plutus-legacy transaction once a generation's ledger pin has
     * it ({@link LeiosPrototype#zeroWithdrawalsInLegacyMode()}, from W51A / cardano-node 11.3.0;
     * the rc-2026w51 pin does not): a zero withdrawal is a no-op that leaves any balance (e.g. a
     * direct deposit) intact, a full withdrawal still drains exactly, and any other non-zero amount
     * fails as {@link #EXACT_DRAIN} does ({@code IncompleteWithdrawals}).
     */
    ZERO_OR_EXACT_DRAIN
  }

  /**
   * The Leios prototype generation whose WITHDRAWAL semantics this validator applies. Default
   * {@link LeiosPrototype#NONE} — not a Leios generation, so {@code !atLeast(W42)} and therefore
   * Conway's unconditional exact drain. Every construction site that does not arm it stays
   * byte-identical to the previous W35 default, and the Conway era can never acquire the Dijkstra
   * rule by accident. A decoded Dijkstra body still passes {@link LeiosPrototype#NONE} or a later
   * generation explicitly.
   *
   * <p>Captured here rather than read from {@link LeiosPrototype#active()} because the
   * authoritative source is the DECODED BODY's own generation ({@code
   * DijkstraTransaction.prototype}) — per transaction, derived from the bytes, and therefore
   * incapable of applying Leios (W42) semantics to a pre-W42 or Conway transaction. Only the
   * composition roots that have no decoded Dijkstra body in hand (the mempool, the dry run, the
   * phase-1 follow monitor) fall back to the armed value, exactly as the decoders do in {@code
   * decode(byte[])}.
   */
  private LeiosPrototype withdrawalPrototype = LeiosPrototype.NONE;

  /**
   * NDC-A12: the plutus release generation {@link #judgeScriptsWellFormed} decodes scripts under,
   * or {@code null} for the process-wide {@link LeiosPrototype#active()} (what Conway phase 2
   * reads). A Dijkstra per-level delegate is armed with its transaction's own generation, the one
   * {@code DijkstraPhase2} evaluates with ({@code top.prototype()}), so a script's well-formedness
   * and its evaluation read one plutus release.
   */
  private LeiosPrototype wellFormedGeneration;

  /** Judge script well-formedness under {@code generation}; null restores the process default. */
  public void setWellFormedGeneration(LeiosPrototype generation) {
    this.wellFormedGeneration = generation;
  }

  /** The generation script well-formedness is judged under (see {@link #wellFormedGeneration}). */
  public LeiosPrototype wellFormedGeneration() {
    return wellFormedGeneration == null ? LeiosPrototype.active() : wellFormedGeneration;
  }

  /** Arm this validator with {@code prototype}'s withdrawal semantics (see the field javadoc). */
  public void setWithdrawalPrototype(LeiosPrototype prototype) {
    this.withdrawalPrototype = prototype == null ? LeiosPrototype.NONE : prototype;
  }

  /**
   * One transaction level's contribution to upstream's <b>recursive</b> {@code getScriptsProvided}
   * — its witness set, the inputs whose resolved entries may carry a reference script ({@code
   * referenceInputs ∪ inputs}, i.e. {@link Transaction#readInputs()}), and the view those inputs
   * resolve against.
   *
   * <p>It exists because {@code getDijkstraScriptsProvided} for a {@code TopTx} unions {@code
   * getBabbageScriptsProvided} over the top transaction AND every sub-transaction ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:166-185} at cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0}; {@code Dijkstra.hs:128-130} states it outright),
   * while {@code getScriptsNeeded} stays per body ({@code UTxO.hs:187-197}). A hierarchical caller
   * therefore hands one of these per sub-transaction, and the needed set remains the parent's.
   *
   * <p>A level whose witness set could not be typed passes {@code null} — it contributes only its
   * reference scripts. That is sound here: an untypeable Dijkstra witness set defers the whole
   * transaction a few rules later, so no verdict can rest on the difference.
   */
  public record ProvidedScripts(
      WitnessSet witnessSet,
      List<Transaction.Input> readInputs,
      Map<Transaction.Input, UtxoEntry> resolved) {
    public ProvidedScripts {
      witnessSet = witnessSet == null ? new WitnessSet(List.of()) : witnessSet;
      readInputs = List.copyOf(readInputs);
      resolved = Map.copyOf(resolved);
    }
  }

  /**
   * The withdrawal rule this validator applies to {@code tx}: {@link WithdrawalRule#UP_TO_BALANCE}
   * only under {@code prototype-2026w36} AND only for a non-legacy transaction; {@link
   * WithdrawalRule#EXACT_DRAIN} otherwise.
   *
   * <p>Public because the mempool has to CACHE this verdict at admission: it is a function of the
   * transaction's resolved reference scripts, and by the time a held transaction is re-checked
   * those entries may be gone — recomputing then could silently drop to the permissive branch.
   */
  public WithdrawalRule withdrawalRuleFor(Transaction tx, WitnessSet witnessSet) {
    return withdrawalRuleFor(tx, witnessSet, List.of());
  }

  /**
   * As above, for a HIERARCHICAL transaction: {@code subLevels} carries each sub-transaction's
   * share of upstream's recursive provided set (see {@link ProvidedScripts}). Pass {@link
   * List#of()} for a standalone transaction.
   */
  public WithdrawalRule withdrawalRuleFor(
      Transaction tx, WitnessSet witnessSet, List<ProvidedScripts> subLevels) {
    return withdrawalRule(withdrawalPrototype, tx, witnessSet, utxo, subLevels);
  }

  /**
   * {@link #withdrawalRuleFor} against an explicit generation and resolved-input view.
   *
   * <pre>
   *   mode(tx) = EXACT_DRAIN          when pre-W42
   *            = ZERO_OR_EXACT_DRAIN  when zeroWithdrawalsInLegacyMode() and plutusLegacyMode(tx)
   *                                   (CIP-0159; from W51A — not in the rc-2026w51 pin)
   *            = EXACT_DRAIN          when atLeast(w42) and plutusLegacyMode(tx)
   *            = UP_TO_BALANCE        when atLeast(w42) and not plutusLegacyMode(tx)
   * </pre>
   *
   * The comparison is {@code atLeast(W42)}: the up-to-balance rule arrived in w36 and W42 keeps it
   * unless its own revision changes it, so a later generation is never read as pre-W42 here (see
   * {@link LeiosPrototype}, "Comparing generations"). A generation that changes the withdrawal
   * semantics must change this test when it is implemented.
   */
  public static WithdrawalRule withdrawalRule(
      LeiosPrototype prototype,
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo) {
    return withdrawalRule(prototype, tx, witnessSet, utxo, List.of());
  }

  /** {@link #withdrawalRule(LeiosPrototype, Transaction, WitnessSet, Map)} over a hierarchy. */
  public static WithdrawalRule withdrawalRule(
      LeiosPrototype prototype,
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<ProvidedScripts> subLevels) {
    // A transaction that withdraws nothing never reaches the amount test, so the needed-set scan
    // behind plutusLegacyMode would be built for a verdict nobody reads. Answering the trivial case
    // here keeps the mode a pure function of the transaction while leaving the common path alone.
    if (tx.withdrawalEntries().isEmpty() || !prototype.atLeast(LeiosPrototype.W42)) {
      return WithdrawalRule.EXACT_DRAIN;
    }
    return WitnessValidator.plutusLegacyMode(tx, witnessSet, utxo, subLevels)
        ? (prototype.zeroWithdrawalsInLegacyMode()
            ? WithdrawalRule.ZERO_OR_EXACT_DRAIN
            : WithdrawalRule.EXACT_DRAIN)
        : WithdrawalRule.UP_TO_BALANCE;
  }

  /**
   * Whether {@code tx} is in Dijkstra's <b>Plutus legacy mode</b>: a script it needs resolves, in
   * its own provided scripts or in a sub-transaction's ({@code subLevels}), to a Plutus script of
   * language V1, V2 or V3. See {@link WitnessValidator#plutusLegacyMode} for the definition and its
   * upstream source.
   *
   * <p>Public, and independent of the withdrawals, for the hierarchical caller (Q6): legacy mode
   * also decides whether the top transaction must conserve value on its own ({@code
   * ValueNotConservedInLegacyMode}), and {@link #withdrawalRuleFor} answers without computing the
   * mode when the transaction withdraws nothing.
   */
  public static boolean plutusLegacyMode(
      Transaction tx,
      WitnessSet witnessSet,
      Map<Transaction.Input, UtxoEntry> utxo,
      List<ProvidedScripts> subLevels) {
    return WitnessValidator.plutusLegacyMode(tx, witnessSet, utxo, subLevels);
  }

  /**
   * LF4 (rc-2026w41 step 7b): the datum hashes, lowercase hex, that the top transaction of a
   * hierarchy may also carry as supplemental datums in {@link #requireInputsAndWitnesses}: its
   * sub-transactions' ({@link ScriptPurposePlan#build(Transaction, WitnessSet, Map, int, Set)}).
   * Empty everywhere else, which is every earlier rule.
   */
  private Set<String> hierarchySupplementalDatumHashes = Set.of();

  /** Set {@link #hierarchySupplementalDatumHashes}; {@code null} clears it. */
  public void setHierarchySupplementalDatumHashes(Set<String> datumHashes) {
    this.hierarchySupplementalDatumHashes =
        datumHashes == null ? Set.of() : Set.copyOf(datumHashes);
  }

  /**
   * A19: mark this validator as judging one level of a Dijkstra sub-transaction hierarchy, and give
   * it {@code scripts}, the native scripts the whole hierarchy provides by hex script hash ({@link
   * #providedNativeScripts} of every level).
   *
   * <p>In a hierarchy the missing- and extraneous-script tests are one equality over every level
   * (cardano-ledger {@code d93c6546}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:252-277}), so {@link
   * #requireInputsAndWitnesses} no longer runs them per level; the caller runs {@link
   * #requireHierarchyScriptWitnesses} once. A native script a level needs is still evaluated on
   * that level, against its own signers and validity interval, from the scripts any level provides
   * ({@code Utxow.hs:260}, {@code Rules/SubUtxow.hs:246}).
   */
  /**
   * The per-hierarchy native-script memo this validator judges through ({@code null} = no
   * cross-level cache, every level's own deduplication still applies). One instance is shared by
   * the parent and every sub-transaction of a Dijkstra hierarchy ({@code
   * DijkstraLedgerValidator} creates and wires it), so a native script evaluated on one level is
   * not re-evaluated on the next unless an input the script actually reads changed — see {@link
   * NativeScriptMemo} for the projection and why a hit is the uncached verdict. Both native
   * evaluators read it: the witness rule ({@link WitnessValidator}) and the script-purpose plan
   * ({@link ScriptPurposePlan}).
   */
  private NativeScriptMemo nativeScriptMemo;

  public void setNativeScriptMemo(NativeScriptMemo memo) {
    this.nativeScriptMemo = memo;
    witnesses.setNativeScriptMemo(memo);
  }

  /** The hierarchy memo wired by {@link #setNativeScriptMemo}, or {@code null} outside one. */
  public NativeScriptMemo nativeScriptMemo() {
    return nativeScriptMemo;
  }

  public void setHierarchyScripts(Map<String, NativeScript> scripts) {
    witnesses.setHierarchyNativeScripts(scripts);
    // DJK23-1: retain the hierarchy-wide map for the script-purpose plan as well, so
    // requireInputsAndWitnesses judges cross-level native-script provision like
    // requireHierarchyScriptWitnesses does.
    this.hierarchyScripts = scripts == null ? null : Map.copyOf(scripts);
  }

  /**
   * The hierarchy-wide native scripts by hex hash (DJK23-1), or {@code null} outside a hierarchy.
   * See {@link #setHierarchyScripts}.
   */
  private Map<String, NativeScript> hierarchyScripts;

  /** See {@link #setGuards}. */
  private Set<Credential> guards = Set.of();

  /**
   * T14: the guards (Dijkstra body key 14) of the transaction this validator judges. A native
   * script's {@code script_require_guard} arm is satisfied when its credential is one of them
   * (cardano-ledger {@code a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
   * Scripts.hs:598}; {@code validateDijkstraNativeScript} reads the level's own {@code
   * guardsTxBodyL}, {@code Dijkstra/Tx.hs:343-352}). Unset, a transaction has no guards, as every
   * Conway transaction. Both native-script evaluators read them: the witness rule and the
   * script-purpose plan ({@link ScriptPurposePlan#build(Transaction, WitnessSet, Map, int, Set,
   * Set)}).
   */
  public void setGuards(Set<Credential> guards) {
    this.guards = guards == null ? Set.of() : Set.copyOf(guards);
    witnesses.setGuards(this.guards);
  }

  /** See {@link #setPlutusV4WitnessScripts}. */
  private List<WitnessSet.PlutusScript> plutusV4WitnessScripts = List.of();

  /**
   * The era's phase 2 for a block transaction this validator's {@link Phase2Validator} cannot
   * judge: one that can run a PlutusV4 reference script ({@link
   * Phase2Validator#hasPlutusV4ReferenceScript}). Implemented in {@code node-app} over {@code
   * ledger-dijkstra}'s {@code DijkstraPhase2}, which {@code ledger-conway} cannot depend on.
   */
  @FunctionalInterface
  public interface EraPhase2 {
    /**
     * The era's phase-2 verdict on {@code blockTx}.
     *
     * @param utxo the state the transaction's inputs and reference inputs resolve in
     * @param slotTime the slot-to-time map phase 2 judges the validity interval with
     */
    Phase2Validator.Result evaluate(
        ConwayBlockBody.BlockTransaction blockTx,
        Map<Transaction.Input, UtxoEntry> utxo,
        ProtocolParams pparams,
        SlotTime slotTime,
        int protocolMajor);
  }

  /** See {@link #setEraPhase2}; null judges every transaction with {@link Phase2Validator}. */
  private EraPhase2 eraPhase2;

  /**
   * Install the era's phase 2 (see {@link EraPhase2}). {@link #applyBlockTransaction} hands it
   * every transaction that can run a PlutusV4 reference script, instead of {@link
   * Phase2Validator}, and binds is_valid to its verdict exactly as to the Conway one. Unset (every
   * pre-Dijkstra and non-Leios path), a transaction never holds a PlutusV4 reference script.
   */
  public void setEraPhase2(EraPhase2 eraPhase2) {
    this.eraPhase2 = eraPhase2;
  }

  /**
   * The era's phase-2 verdict on {@code blockTx} when it can run a PlutusV4 reference script and an
   * era phase 2 is installed; null otherwise.
   */
  private Phase2Validator.Result eraPhase2(
      ConwayBlockBody.BlockTransaction blockTx, OptionalLong slot) {
    if (eraPhase2 == null
        || blockTx.witnessSet().redeemers().isEmpty()
        || !Phase2Validator.hasPlutusV4ReferenceScript(blockTx.tx(), utxo)) {
      return null;
    }
    phase2Evaluations++;
    return eraPhase2.evaluate(blockTx, utxo, pparams, phase2SlotTime(slot), protocolMajor);
  }

  /** See {@link #setOrderedGuards}. */
  private List<Credential> orderedGuards = List.of();

  /**
   * PLT-3: the same guards as {@link #setGuards}, in credential order (key-hash guards counted), so
   * {@link ScriptPurposePlan} can index GUARD script needs — and GUARD redeemers — the way {@code
   * dijkstraRedeemerPointerInverse} does. Unset, the plan covers no guarding needs, as for every
   * Conway transaction.
   */
  public void setOrderedGuards(List<Credential> orderedGuards) {
    this.orderedGuards = orderedGuards == null ? List.of() : List.copyOf(orderedGuards);
  }

  /**
   * One level's share of a hierarchy's provided native scripts — see {@link #setHierarchyScripts}.
   */
  public static Map<String, NativeScript> providedNativeScripts(
      Transaction tx, WitnessSet witnessSet, Map<Transaction.Input, UtxoEntry> utxo) {
    return WitnessValidator.providedNativeScripts(tx, witnessSet, utxo);
  }

  /**
   * A19: the missing- and extraneous-script tests of a Dijkstra hierarchy, judged once over its
   * {@code levels} (the top transaction first), each paired with the witness set at the same index
   * of {@code witnessSets}, against {@code utxo}, which resolves every level's inputs. See {@link
   * WitnessValidator#requireHierarchyScriptWitnesses}.
   */
  public static void requireHierarchyScriptWitnesses(
      List<Transaction> levels,
      List<WitnessSet> witnessSets,
      Map<Transaction.Input, UtxoEntry> utxo) {
    WitnessValidator.requireHierarchyScriptWitnesses(levels, witnessSets, utxo);
  }

  /**
   * {@link #requireHierarchyScriptWitnesses(List, List, Map)} where the level at index {@code i}
   * also witnesses the PlutusV4 scripts {@code plutusV4WitnessScripts.get(i)} (see {@link
   * #setPlutusV4WitnessScripts}).
   */
  public static void requireHierarchyScriptWitnesses(
      List<Transaction> levels,
      List<WitnessSet> witnessSets,
      List<? extends Collection<WitnessSet.PlutusScript>> plutusV4WitnessScripts,
      Map<Transaction.Input, UtxoEntry> utxo) {
    List<Set<String>> hashes = new ArrayList<>(plutusV4WitnessScripts.size());
    for (Collection<WitnessSet.PlutusScript> level : plutusV4WitnessScripts) {
      hashes.add(scriptHashesOf(level));
    }
    WitnessValidator.requireHierarchyScriptWitnesses(levels, witnessSets, hashes, utxo);
  }

  /**
   * J4 (Plutus V4 step L6): the PlutusV4 scripts the judged transaction's witness set carries in
   * key 8 ({@code ? 8 : nonempty_set<plutus_v4_script>}, rc-2026w41 only), which {@link WitnessSet}
   * does not hold. The TX-10 missing- and extraneous-script tests count them as witness scripts, as
   * upstream's scripts map holds every witness-set script key (cardano-ledger {@code 505fa722},
   * {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:657-664}, read by {@code
   * babbageMissingScripts}, {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/
   * Utxow.hs:215-223}). Unset (every transaction before rc-2026w41), there are none.
   */
  public void setPlutusV4WitnessScripts(Collection<WitnessSet.PlutusScript> scripts) {
    // PLT6-1: retain the scripts themselves, not only their hashes. The TX-10 missing/extraneous
    // tests count the hashes (see WitnessValidator); the script-purpose plan binds the scripts as
    // the providers of the purposes they serve (see followScriptPlan, applyTransaction,
    // requireInputsAndWitnesses).
    this.plutusV4WitnessScripts =
        scripts == null ? List.of() : List.copyOf(new ArrayList<>(scripts));
    witnesses.setPlutusV4WitnessHashes(scripts == null ? Set.of() : scriptHashesOf(scripts));
    setPlutusV4ScriptsForWellFormedness(scripts);
  }

  /**
   * NDC-2: the PlutusV4 witness scripts {@link #requireScriptsWellFormed} judges, and nothing else.
   * {@link #setPlutusV4WitnessScripts} sets them too, and also feeds the TX-10 witness-hash rules;
   * a caller whose level must keep its TX-10 behaviour (a hierarchy level, judged against the
   * hierarchy's scripts) calls only this.
   */
  public void setPlutusV4ScriptsForWellFormedness(Collection<WitnessSet.PlutusScript> scripts) {
    this.plutusV4WellFormedScripts = scripts == null ? List.of() : List.copyOf(scripts);
  }

  private static Set<String> scriptHashesOf(Collection<WitnessSet.PlutusScript> scripts) {
    Set<String> hashes = new HashSet<>();
    for (WitnessSet.PlutusScript script : scripts) {
      hashes.add(HexFormat.of().formatHex(script.scriptHash()));
    }
    return hashes;
  }

  /** Enable or disable the authoritative script-purpose acceptance checks (default: disabled). */
  public void setScriptPlanEnforce(boolean enforce) {
    this.scriptPlanEnforce = enforce;
  }

  /** Enable or disable authoritative Byron/bootstrap witness checks (default: disabled). */
  public void setBootstrapWitnessEnforce(boolean enforce) {
    witnesses.setBootstrapWitnessEnforce(enforce);
  }

  /** Wrap a (mutable) UTxO map — typically loaded from a snapshot. */
  public LedgerValidator(Map<Transaction.Input, UtxoEntry> utxo) {
    this(utxo, null);
  }

  /** As above, with protocol parameters so the fee/size/min-UTxO rules are enforced. */
  public LedgerValidator(Map<Transaction.Input, UtxoEntry> utxo, ProtocolParams pparams) {
    this(utxo, pparams, -1);
  }

  /**
   * As above, also requiring output addresses to be on {@code networkId} (0 testnet, 1 mainnet).
   */
  public LedgerValidator(
      Map<Transaction.Input, UtxoEntry> utxo, ProtocolParams pparams, int networkId) {
    this(utxo, pparams, networkId, id -> Optional.empty());
  }

  /**
   * As above, with the network {@link SlotTime} so phase-2 builds POSIX {@code txInfoValidRange}.
   */
  public LedgerValidator(
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      int networkId,
      SlotTime slotTime) {
    this(utxo, pparams, networkId, id -> Optional.empty(), slotTime);
  }

  /**
   * As above, with a governance-action resolver (the live {@link GovState}) so the GOV {@code
   * DisallowedVoters} check can look up each voted action's type. {@code id -> Optional.empty()}
   * (the default of the other constructors) leaves the vote checks unjudged on chain data; an
   * admission validator refuses the votes it cannot resolve (G2).
   */
  public LedgerValidator(
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      int networkId,
      java.util.function.Function<Governance.GovActionId, Optional<Governance.GovAction>>
          govActionResolver) {
    this(utxo, pparams, networkId, govActionResolver, null);
  }

  /**
   * As above, with the network {@link SlotTime} so phase-2 builds {@code txInfoValidRange} in POSIX
   * time (the ledger's unit). {@code null} {@code slotTime} emits raw slots (legacy/tests).
   */
  public LedgerValidator(
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      int networkId,
      java.util.function.Function<Governance.GovActionId, Optional<Governance.GovAction>>
          govActionResolver,
      SlotTime slotTime) {
    this.utxo = utxo;
    this.pparams = pparams;
    this.networkId = networkId;
    this.govActionResolver = govActionResolver;
    this.slotTime = slotTime;
    this.witnesses = new WitnessValidator(utxo, networkId);
    this.witnesses.setPoolOwnersRequired(this::poolOwnersWitnessRequired);
  }

  /**
   * Whether the transaction being judged is phase-2 valid; the default, and every non-block path.
   * See {@link #setPhase2Valid}.
   */
  private boolean phase2Valid = true;

  /**
   * Declare the phase-2 outcome of the (top-level) transaction this validator judges. From {@link
   * LeiosPrototype#W49} a phase-2-invalid transaction needs no pool owner's signature at any level
   * ({@code validateDijkstraNeededWitnesses}, cardano-ledger {@code 7e72138b} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:512-527}, also used by SubUtxow:
   * the sub-levels take the top level's flag). Earlier generations and Conway ignore it.
   */
  public void setPhase2Valid(boolean phase2Valid) {
    this.phase2Valid = phase2Valid;
  }

  /**
   * Whether the owners of {@code registration} must sign its transaction.
   *
   * <p>From {@link LeiosPrototype#W49} (cardano-ledger {@code 7e72138b}) they need not when the
   * certificate only changes the pool's BLS key, re-registers its pending parameters unchanged, or
   * un-retires it: {@code Dijkstra/UTxO.hs:170-171} passes {@code poolOwnersWitnessRequired} to
   * {@code getConwayWitsVKeyNeededWith} ({@code Conway/UTxO.hs:196-207}), which hands it to {@code
   * getShelleyWitsVKeyNeededNoGovWith} ({@code Shelley/UTxO.hs}, the {@code owners} union). Every
   * earlier generation, Conway and the W42 line require them always. Without a wired {@link
   * CertState} the answer stays "required".
   */
  private boolean poolOwnersWitnessRequired(Cert.PoolRegister registration) {
    if (!withdrawalPrototype.atLeast(LeiosPrototype.W49)) {
      return true;
    }
    if (!phase2Valid) {
      return false; // validateDijkstraNeededWitnesses: Phase2Invalid -> const False
    }
    if (certState == null) {
      return true;
    }
    return certState.poolOwnersWitnessRequired(registration);
  }

  /**
   * Start recording the net {@link LedgerDiff} for a block. Subsequent apply-transaction calls
   * accumulate their UTxO changes (an output created and re-spent within the block nets out);
   * {@link #endBlock} returns the diff.
   */
  public void beginBlock() {
    recorder = new BlockDiff();
    // WS64: forget which individually-enforced rule last rejected a transaction in a PREVIOUS
    // block's pass — see lastEnforcedCause.
    lastEnforcedCause = null;
  }

  /**
   * Declare that this block's vkey witnesses were already verified together (in parallel) by the
   * caller, so the per-tx UTXOW check may skip the redundant serial Ed25519 re-verify. Pass {@code
   * true} only after {@link Witnessing#allVkeyWitnessesValid} returned {@code true} for every
   * transaction in the block (the orchestrator's batch pre-pass); leave it {@code false} (the
   * default) to verify per-tx as usual. This is purely a performance hint — it never changes which
   * blocks are accepted: a {@code false} batch result leaves this {@code false}, so the per-tx path
   * still runs and pinpoints the offending transaction.
   */
  public void setVkeyWitnessesPreVerified(boolean preVerified) {
    witnesses.setVkeyWitnessesPreVerified(preVerified);
  }

  /**
   * Wire the live {@link CertState} (HE-B4) so the pool-registration deposit can be accounted in
   * value conservation. With it set (and protocol parameters available), a pool-registration tx is
   * conservation-checked — a first registration must balance with {@code poolDeposit} on the
   * produced side, a re-registration with none. Unset (the default) keeps the conservation
   * carve-out for pool-registration txs (the pre-CertState behaviour), so this never false-rejects.
   */
  public void setCertState(CertState certState) {
    this.certState = certState;
    this.certAccumulator = null; // a state given from outside is not ours to write into
  }

  /**
   * D-POP: this validator's own tag-19 proof-of-possession verifier, taking precedence over the
   * process-wide one {@link LeiosKeyRegistrationRule#install} provides. Production relies on the
   * installed one; this exists for callers (and tests) that must pin a specific predicate.
   */
  public void setLeiosPossessionProofVerifier(
      LeiosKeyRegistrationRule.PossessionProofVerifier verifier) {
    this.leiosPopVerifier = verifier;
  }

  /**
   * Make certificate-dependent validation fail closed if its parent state is unavailable.
   * Production full-validation construction sites arm this after wiring their state source; bare
   * validators retain the historical test/tool posture.
   */
  public void requireCertState() {
    this.certStateRequired = true;
  }

  /**
   * The <b>registration rules</b>: the CERTS and GOV rules whose verdict is not a function of the
   * transaction but of who is registered in the state it is applied to. They are what a held
   * transaction stops satisfying when another transaction lands first, so the mempool judges them
   * at admission, after every adopted block and before signing.
   *
   * <p>{@link #of} names the rule a refusal came from, so the mempool can count refusals per rule.
   * That count is how a gap in bean's own record shows: a record that misses a registration refuses
   * every transaction that needs it, and those refusals land here.
   */
  public enum RegistrationRule {
    /** GOVCERT {@code ConwayDRepNotRegistered}: {@code unreg_drep_cert} of an absent DRep. */
    DREP_NOT_REGISTERED,
    /** DELEG {@code StakeKeyNotRegisteredDELEG}: a deregistration of an absent stake account. */
    STAKE_NOT_REGISTERED,
    /** DELEG {@code StakeKeyRegisteredDELEG}: a registration of an existing stake account. */
    STAKE_ALREADY_REGISTERED,
    /** GOVCERT {@code ConwayDRepAlreadyRegistered}: {@code reg_drep_cert} of a registered DRep. */
    DREP_ALREADY_REGISTERED,
    /**
     * DELEG {@code StakeKeyHasNonZeroAccountBalanceDELEG}: a deregistration of an account that
     * still holds a reward balance.
     */
    STAKE_NONZERO_BALANCE,
    /** GOV {@code VotersDoNotExist}: a vote by a DRep that is not registered. */
    VOTER_NOT_REGISTERED,
    /**
     * DELEG {@code DelegateeStakePoolNotRegisteredDELEG} (Sum 6): a stake delegation to a pool that
     * is not registered ({@code Conway/Rules/Deleg.hs:218-222} at cardano-ledger {@code
     * a8202cd7f3}). NDC-4 DELEG.
     */
    DELEGATEE_POOL_NOT_REGISTERED,
    /**
     * DELEG {@code DelegateeDRepNotRegisteredDELEG} (Sum 5): a vote delegation to a DRep that is
     * not registered ({@code Conway/Rules/Deleg.hs:223-229}). NDC-4 DELEG.
     */
    DELEGATEE_DREP_NOT_REGISTERED,
    /**
     * POOL {@code StakePoolNotRegisteredOnKeyPOOL} (Sum 0): a {@code PoolRetire} of a pool that is
     * not registered ({@code Shelley/Rules/Pool.hs:308}). NDC-4 POOL.
     */
    POOL_NOT_REGISTERED,
    /**
     * GOVCERT {@code ConwayCommitteeIsUnknown} (Sum 5): a hot-key authorisation or resignation of a
     * cold credential that is neither a committee member nor proposed ({@code
     * Conway/Rules/GovCert.hs:188-207}). NDC-4 committee.
     */
    COMMITTEE_UNKNOWN,
    /**
     * GOVCERT {@code ConwayCommitteeHasPreviouslyResigned} (Sum 3): an authorisation or resignation
     * of a cold credential that already resigned ({@code Conway/Rules/GovCert.hs:188-207}). NDC-4
     * committee.
     */
    COMMITTEE_RESIGNED,
    /**
     * GOV {@code UnelectedCommitteeVoters} (Sum 18): a committee hot credential that is not an
     * elected committee member may not vote, from protocol major 11 ({@code
     * Conway/Rules/Gov.hs:478-481, 652-664} at cardano-ledger {@code a8202cd7f3}; {@code
     * Era.hs:262-263}). NDC-4 committee. Pre-seeded by R0; {@link #of} names it from {@link
     * ConwayApplyTxErr.UnelectedCommitteeVoters}, and, below protocol major 11, from the
     * mempool-only {@link ConwayApplyTxErr.MempoolFailure} text (see {@code
     * requireNotUnelectedBeforeEleven}).
     */
    COMMITTEE_VOTER_UNELECTED;

    /** The registration rule {@code refusal} came from, or empty for any other rule. */
    public static Optional<RegistrationRule> of(ValidationException refusal) {
      return refusal
          .structuredError()
          .flatMap(
              error ->
                  switch (error) {
                    case ConwayApplyTxErr.DRepNotRegistered ignored ->
                        Optional.of(DREP_NOT_REGISTERED);
                    case ConwayApplyTxErr.StakeKeyNotRegistered ignored ->
                        Optional.of(STAKE_NOT_REGISTERED);
                    case ConwayApplyTxErr.StakeKeyAlreadyRegistered ignored ->
                        Optional.of(STAKE_ALREADY_REGISTERED);
                    case ConwayApplyTxErr.DRepAlreadyRegistered ignored ->
                        Optional.of(DREP_ALREADY_REGISTERED);
                    case ConwayApplyTxErr.StakeKeyNonZeroBalance ignored ->
                        Optional.of(STAKE_NONZERO_BALANCE);
                    case ConwayApplyTxErr.VotersDoNotExist ignored ->
                        Optional.of(VOTER_NOT_REGISTERED);
                    case ConwayApplyTxErr.DelegateeStakePoolNotRegistered ignored ->
                        Optional.of(DELEGATEE_POOL_NOT_REGISTERED);
                    case ConwayApplyTxErr.DelegateeDRepNotRegistered ignored ->
                        Optional.of(DELEGATEE_DREP_NOT_REGISTERED);
                    case ConwayApplyTxErr.PoolNotRegistered ignored ->
                        Optional.of(POOL_NOT_REGISTERED);
                    case ConwayApplyTxErr.UnknownCommitteeMember ignored ->
                        Optional.of(COMMITTEE_UNKNOWN);
                    case ConwayApplyTxErr.CommitteeHasPreviouslyResigned ignored ->
                        Optional.of(COMMITTEE_RESIGNED);
                    case ConwayApplyTxErr.UnelectedCommitteeVoters ignored ->
                        Optional.of(COMMITTEE_VOTER_UNELECTED);
                    case ConwayApplyTxErr.MempoolFailure f when f.isUnelectedVotersPolicy() ->
                        Optional.of(COMMITTEE_VOTER_UNELECTED);
                    default -> Optional.empty();
                  });
    }
  }

  /** Whether this validator judges the {@link RegistrationRule}s. See the arming method. */
  private boolean registrationRules;

  /** pass-scoped DRep membership pinned by {@link #pinDRepRegistrations}; null => none wired. */
  private CertState.DRepRegistrations drepRegistrations;

  /**
   * Arm the {@link RegistrationRule}s on this validator. Only the mempool and the pre-sign forge
   * re-check arm them.
   *
   * <p>Opt-in, and not implied by a wired {@link CertState}, because {@link #applyTransaction} and
   * {@link #requireParentStateRules} are also how chain data is judged: the Dijkstra delegate folds
   * certified closure transactions through them. A refusal there rejects what the network already
   * accepted, and these rules refuse on a gap in bean's own record (a DRep missing after a restore
   * from an old checkpoint reads as not registered). In the mempool a wrong refusal only keeps a
   * transaction out of bean's own block.
   *
   * <p>Armed with nothing pinned, the rules are inert unless {@link #requireCertState} made missing
   * parent state fail closed, the same posture {@link #requireGovernanceProposals} takes.
   *
   * <p>The arming also makes three GOV/LEDGER rules fail closed where their state is unknown
   * (G1-G3): an unjudged {@code HardForkInitiation} ({@link #requireHardForkSuccessor}), a vote on
   * an action no governance state resolves ({@link #requireVoteActionsAndBootstrap}) and an
   * uncompared {@code current_treasury_value} ({@link #requireTreasuryValue}) are refused rather
   * than admitted and forged. So an armed mempool wired without a governance source refuses every
   * vote, and one without a treasury view (a node whose ledger state holds no pots) refuses every
   * treasury declaration (F4). Production wiring has both: {@code
   * StatefulValidationWiring.wireGovernanceValidation} sets the source and arms {@link
   * #requireGovState} together, and the treasury view is the ledger state tracker's pots.
   *
   * <p>The same holds for the parent rule ({@code InvalidPrevGovActionId}, every purpose): an armed
   * validator treats its governance state as the tabled set, and refuses a proposal whose parent it
   * cannot place without the governance state or the enacted roots ({@link EnactedGovView}). Known
   * residual, where a verdict can differ from upstream's only if bean's own record is behind: a
   * from-genesis node resumed from a checkpoint whose parameters were already lifted to 9.0 at the
   * Conway translation does not know that version was assumed (configuration-triggered devnets
   * only). The enacted roots are withheld while the RATIFY monitor's chain is stale (a skipped
   * boundary), so then every purposed proposal is refused here.
   */
  public void enforceRegistrationRules() {
    this.registrationRules = true;
  }

  /**
   * Pin the DRep registrations one multi-transaction pass judges against: the tip snapshot plus the
   * transactions the pass already accepted. {@link #applyTransaction} folds an accepted transaction
   * in; a driver that keeps a transaction without applying it folds it in itself ({@link
   * CertState.DRepRegistrations#applyValidated}), as for {@link #pinAccounts}. Null unpins.
   */
  public void pinDRepRegistrations(CertState.DRepRegistrations drepRegistrations) {
    this.drepRegistrations = drepRegistrations;
  }

  /**
   * Whether a {@link RegistrationRule} reads the DRep registrations for {@code tx}. A pass over
   * such a transaction needs {@link #drepCredentials} resolved at the tip.
   */
  public static boolean readsDRepRegistrations(Transaction tx) {
    // Indexed, no iterator: every pass asks this of every held transaction, and nearly all of them
    // carry neither a certificate nor a vote.
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      Cert cert = certs.get(i);
      if (cert instanceof Cert.RegDRep
          || cert instanceof Cert.UnRegDRep
          || cert instanceof Cert.UpdateDRep
          || delegateeDRepOf(cert) != null) {
        return true;
      }
    }
    if (!tx.governance().votes().isEmpty()) {
      for (Governance.Voter voter : tx.governance().votes().keySet()) {
        if (drepOf(voter) != null) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * NDC-4 DELEG: the registered-DRep credential a delegation certificate targets, or null for any
   * other certificate, a delegation without a credentialed DRep, and {@code DRepAlwaysAbstain} /
   * {@code DRepAlwaysNoConfidence}.
   */
  private static Credential delegateeDRepOf(Cert cert) {
    return switch (cert) {
      case Cert.DelegStaking d -> CertStateSource.delegateeDRep(d.delegatee());
      case Cert.RegDeleg r -> CertStateSource.delegateeDRep(r.delegatee());
      default -> null;
    };
  }

  /**
   * The DRep credential {@code voter} votes as, or null when it is a committee member, a stake
   * pool, or a hash no credential can carry.
   */
  private static Credential drepOf(Governance.Voter voter) {
    byte[] hash = voter.hash();
    if (hash.length != 28) {
      return null;
    }
    return switch (voter.role()) {
      case DREP_KEY -> Credential.keyHash(hash);
      case DREP_SCRIPT -> Credential.scriptHash(hash);
      case CC_HOT_KEY, CC_HOT_SCRIPT, POOL_KEY -> null;
    };
  }

  /**
   * Add to {@code into} the DRep credentials {@code tx} votes as: the ones GOV's {@code
   * VotersDoNotExist} looks up in the certificate state.
   */
  public static void collectDRepVoters(Transaction tx, Set<Credential> into) {
    if (tx.governance().votes().isEmpty()) {
      return;
    }
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      Credential drep = drepOf(voter);
      if (drep != null) {
        into.add(drep);
      }
    }
  }

  /** The DRep credentials the {@link RegistrationRule}s look up at the tip for {@code txs}. */
  public static Set<Credential> drepCredentials(Collection<Transaction> txs) {
    Set<Credential> dreps = new LinkedHashSet<>();
    for (Transaction tx : txs) {
      for (Cert cert : tx.certificates().certs()) {
        switch (cert) {
          case Cert.RegDRep registration -> dreps.add(registration.drep());
          case Cert.UnRegDRep deregistration -> dreps.add(deregistration.drep());
          case Cert.UpdateDRep update -> dreps.add(update.drep());
          case Cert.DelegStaking delegation -> addDelegateeDRep(dreps, delegation.delegatee());
          case Cert.RegDeleg registration -> addDelegateeDRep(dreps, registration.delegatee());
          default -> {
            // No other certificate is judged against the DRep registrations.
          }
        }
      }
      for (Governance.Voter voter : tx.governance().votes().keySet()) {
        Credential drep = drepOf(voter);
        if (drep != null) {
          dreps.add(drep);
        }
      }
    }
    return dreps;
  }

  private static void addDelegateeDRep(Set<Credential> into, Cert.Delegatee delegatee) {
    Credential drep = CertStateSource.delegateeDRep(delegatee);
    if (drep != null) {
      into.add(drep);
    }
  }

  /**
   * Whether a {@link RegistrationRule} reads the registered stake accounts for {@code tx}. A pass
   * over such a transaction needs {@link #collectStakeCredentials} resolved at the tip.
   */
  public static boolean readsStakeRegistrations(Transaction tx) {
    // Indexed, no iterator: asked of every held transaction on every pass.
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      Cert cert = certs.get(i);
      // NDC-4 DELEG: a delegation reads its delegator's registration too (DelegStaking).
      if (cert instanceof Cert.RegStaking
          || cert instanceof Cert.RegDeleg
          || cert instanceof Cert.UnRegStaking
          || cert instanceof Cert.DelegStaking) {
        return true;
      }
    }
    return false;
  }

  /**
   * NDC-4 DELEG / POOL: whether a {@link RegistrationRule} reads the registered stake pools for
   * {@code tx}: a delegation to a pool ({@code DelegateeStakePoolNotRegisteredDELEG}) or a
   * retirement ({@code StakePoolNotRegisteredOnKeyPOOL}). A pool registration is listed too, as its
   * effect is what a later certificate of the same pass is judged against. A pass over such a
   * transaction needs {@link CertStateSource#poolIdsFor} resolved at the tip.
   */
  public static boolean readsPoolRegistrations(Transaction tx) {
    // Indexed, no iterator: asked of every held transaction on every pass.
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      switch (certs.get(i)) {
        case Cert.PoolRegister ignored -> {
          return true;
        }
        case Cert.PoolRetire ignored -> {
          return true;
        }
        case Cert.DelegStaking d -> {
          if (CertStateSource.delegateePool(d.delegatee()) != null) {
            return true;
          }
        }
        case Cert.RegDeleg r -> {
          if (CertStateSource.delegateePool(r.delegatee()) != null) {
            return true;
          }
        }
        default -> {
          // No other certificate reads the registered pools.
        }
      }
    }
    return false;
  }

  /**
   * Add to {@code into} the stake credentials the {@link RegistrationRule}s look up at the tip for
   * {@code tx}: the union a pass resolves before {@link #requireStakeRegistrations(Transaction,
   * RewardAccountView.AccountFacts)} can judge it.
   */
  public static void collectStakeCredentials(Transaction tx, Set<Credential> into) {
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      switch (certs.get(i)) {
        case Cert.RegStaking registration -> into.add(registration.stake());
        case Cert.RegDeleg registration -> into.add(registration.stake());
        case Cert.UnRegStaking deregistration -> into.add(deregistration.stake());
        case Cert.DelegStaking delegation -> into.add(delegation.stake());
        default -> {
          // No other certificate is judged against the registered accounts.
        }
      }
    }
  }

  /**
   * Whether a rule reads the constitutional-committee state for {@code tx} (NDC-4 committee): a
   * hot-key authorisation or resignation certificate (tags 14/15, GOVCERT), or a vote cast by a
   * committee hot credential (GOV). A pass over such a transaction needs the committee in its
   * {@link CertState} snapshot ({@link CertState#committee()}), else the rule fails closed under
   * {@link #requireCertState}.
   */
  public static boolean readsCommitteeState(Transaction tx) {
    // Indexed, no iterator: asked of every held transaction on every pass.
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      Cert cert = certs.get(i);
      if (cert instanceof Cert.AuthHotCommittee || cert instanceof Cert.ResignColdCommittee) {
        return true;
      }
    }
    if (!tx.governance().votes().isEmpty()) {
      for (Governance.Voter voter : tx.governance().votes().keySet()) {
        if (hotOf(voter) != null) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The committee hot credential {@code voter} votes as, or null when it is a DRep, a stake pool,
   * or a hash no credential can carry. The {@link Governance.Role} ordinal is the wire voter tag (0
   * hot key, 1 hot script).
   */
  private static Credential hotOf(Governance.Voter voter) {
    byte[] hash = voter.hash();
    if (hash.length != 28) {
      return null;
    }
    return switch (voter.role()) {
      case CC_HOT_KEY -> Credential.keyHash(hash);
      case CC_HOT_SCRIPT -> Credential.scriptHash(hash);
      case DREP_KEY, DREP_SCRIPT, POOL_KEY -> null;
    };
  }

  /** Pin the exact parent/pass-local governance state used for vote validation. */
  public void setGovState(GovState govState) {
    this.govState = govState;
  }

  /** Make unresolved governance actions fail closed on live validation paths. */
  public void requireGovState() {
    this.govStateRequired = true;
  }

  /**
   * Fold one already-validated transaction into this pass's certificate overlay, with no view the
   * caller keeps in step. Kept for callers that fold only here; the mempool uses {@link
   * #replayCertificateEffects(Transaction, CertState)}.
   */
  void replayCertificateEffects(Transaction tx) {
    replayCertificateEffects(tx, null);
  }

  /**
   * Fold one already-validated transaction into this pass's certificate overlay.
   *
   * <p>{@code callerView} is the view of the caller's own accumulator AFTER the caller folded
   * {@code tx} into it ({@code Mempool.foldIntoCertStatePass}), or null when the caller folds
   * nowhere else. The accumulator's maps are live, so a validator holding an earlier view of it
   * already sees the transaction through them. The committee is not: it is an immutable value a
   * tag-14/15 certificate replaces, and {@link CertState.Accumulator#state()} then hands out a
   * fresh view. A validator that kept the old view would judge every later committee vote and
   * certificate of the pass against the committee as it was before this transaction (NDC fix2, item
   * 1), so the new view replaces the old one here.
   */
  void replayCertificateEffects(Transaction tx, CertState callerView) {
    if (certState != null && certState.isLive() && !ownsCertState()) {
      // The caller handed this validator the live state of its own accumulator
      // (Mempool.beginAccountsPass) and folds every replayed transaction into it before calling
      // here, so folding again would only repeat it on a copy. The DRep-delegation overlay is the
      // validator's own and is still advanced.
      if (callerView != null && callerView.isLive()) {
        // Same accumulator, fresh view: take the committee the caller's fold reached.
        certState = callerView;
      }
      recordDRepDelegationEffects(tx);
      return;
    }
    // Backlog (NDC-4 review, pre-existing with the immutable fold): once applyTransaction has
    // accepted a certificate transaction this validator owns its own accumulator, and the caller's
    // applyDelta of that same transaction reaches here and folds it a second time. Every fold is
    // idempotent except PoolRegister, whose repeat stages the pool's own vrf as its future vrf
    // for the rest of the pass; the pass is discarded at the next beginAccountsPass. Skipping the
    // repeat needs the validator to remember the last transaction it folded; not done here.
    recordCertificateEffects(tx);
  }

  /** Whether {@link #certState} is the live view of this validator's own accumulator. */
  private boolean ownsCertState() {
    return certAccumulator != null && certAccumulator.state() == certState;
  }

  /** Fold one already-validated transaction into this pass's governance overlay. */
  void replayGovernanceEffects(Transaction tx) {
    recordGovernanceEffects(tx);
  }

  /**
   * L-NET: the W-2 created-output address-shape rule on its own, for the forge-time re-check of a
   * packed subset. Skipped, as everywhere, when this validator has no expected network ({@code -1}
   * test mode).
   */
  public void requireCreatedOutputAddresses(Transaction tx) {
    requireOutputAddresses(tx, false);
  }

  /**
   * Re-check the rules whose verdict depends on mutable parent ledger state, without applying the
   * transaction. Mempool incremental revalidation and final forge-subset selection use this seam
   * after establishing that the transaction's inputs resolve against their progressive UTxO view.
   *
   * <p>Pool registrations repeat value conservation because their deposit changes when the pool
   * enters or leaves the registered set. Proposals repeat return-account membership; votes repeat
   * action resolution. Those facts may have changed, or may have been supplied by a mempool
   * predecessor omitted from the packed subset.
   */
  public void requireParentStateRules(Transaction tx) {
    if (tx.certificates().poolRegistration()) {
      requireValueConservation(tx);
    }
    requireLevelStateRules(tx);
  }

  /**
   * {@link #requireParentStateRules} without its value conservation: the rules of that seam for a
   * caller that conserves value by itself, over more than one level. That caller is {@code
   * DijkstraLedgerValidator}'s hierarchy path, where a level need not balance on its own and a
   * level's certificates never reach {@link #applyTransaction} (N17).
   *
   * <p>A pool registration changes what a transaction owes, which is why {@link
   * #requireParentStateRules} conserves again for one. It changes nothing about the other rules
   * here: POOL judges the registration's VRF key, and GOV judges the proposals and the votes of the
   * same transaction, with a registration beside them or without (cardano-ledger {@code
   * a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:265-267}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:460-631}; {@code
   * cardano-ledger-conway-1.22.1.0}, {@code Pool.hs:269-271}, {@code Gov.hs:471-643}).
   */
  public void requireLevelStateRules(Transaction tx) {
    if (tx.certificates().poolRegistration()) {
      // POOL Sum 4, 5, 3, 6 in upstream order (Shelley/Rules/Pool.hs:220-260 at 9df9f98c: network,
      // metadata hash, minimum cost, VRF uniqueness), so the reported failure matches. Shared by
      // Dijkstra's poolTransition (Dijkstra/Rules/Pool.hs), and a Dijkstra hierarchy level reaches
      // only this method (its certificates never reach applyTransaction; ZD2).
      requirePoolRewardAccountNetwork(tx);
      requirePoolMetadataHash(tx);
      // NDC-4: the minimum cost is a pure function of the parameters, but they move at an epoch
      // boundary, so a held registration is re-checked here like the VRF key.
      requirePoolMinCostArmed(tx);
      // WS47 / W42-7-R1: re-check VRF uniqueness. Incremental mempool revalidation and the
      // forge-subset re-check reach this through requireParentStateRules, and
      // DijkstraLedgerValidator's per-level path calls it directly. Under W42 the check is the
      // occurrence count.
      requirePoolVrfKey(tx);
    }
    // The registration rules an armed validator judges (the mempool, the forge re-check): the tip
    // may have gained or lost the DRep a held certificate names. Inert on every other validator.
    requireDelegateePoolsRegistered(tx); // NDC-4: the pool a held delegation names may have retired
    requireDRepRegistrations(tx);
    requirePoolRetirementsRegistered(tx); // NDC-4: or the pool a held retirement names
    if (!tx.governance().votes().isEmpty()) {
      // NDC-B4: GOV runs the unelected-voters test before the proposal fold (Gov.hs:478-481 against
      // :568-570), so its structured failure is the first one reported.
      requireElectedCommitteeVoters(tx); // GOV Sum 18 (pv > 10)
    }
    if (!tx.governanceProposals().isEmpty()) {
      requireGovernanceProposals(tx, armedGate);
    }
    if (!tx.governance().votes().isEmpty()) {
      requireVotersRegistered(tx);
      requirePoolVotersExist(tx, armedGate); // NDC-4: GOV VotersDoNotExist, stake pools
      requireNotUnelectedBeforeEleven(tx); // the MEMPOOL rule's policy (pv <= 10), after GOV's
      requireVoteActionsAndBootstrap(tx);
      requireVotesNotExpired(tx, armedGate, OptionalLong.empty()); // NDC-3: GOV Sum 9
      requireDisallowedVoters(tx);
    }
  }

  /**
   * {@inheritDoc}
   *
   * <p>The {@link AdmissionRules} seam over the rules this validator already runs inline — the same
   * private methods, in the same era, reached by name instead of by copy. It exists so {@code
   * DijkstraLedgerValidator}'s per-level path can bind the identical predicates to a {@code
   * sub_transaction_body} without entering {@link #applyTransaction} (which would impose per-level
   * value conservation, and Dijkstra conserves in the aggregate).
   *
   * <p>Adding a rule to this set is therefore a decision for <em>both</em> eras. That is the point:
   * the five that used to be mirrored drifted once already, and the drift (the withdrawal half of
   * {@link #requireNetwork}) was an over-acceptance — the hierarchy path admitted what the
   * single-level path rejected.
   */
  @Override
  public void requireOutputRules(Transaction tx) {
    requireMinUtxo(tx);
    requireValueSize(tx);
    requireNetwork(tx);
    requireOutputAddresses(tx, false);
    requireBodyNetworkId(tx);
  }

  /**
   * {@inheritDoc}
   *
   * <p>{@link #requireExUnits} stays separately public: the mempool calls it on its own, before
   * phase-2 evaluation, and that ordering is a DoS guard rather than a rule-set membership (LED-1 /
   * C2 / POOL-02).
   */
  @Override
  public void requireTransactionCaps(Transaction tx, WitnessSet witnessSet) {
    requireTransactionCaps(tx, witnessSet == null ? List.of() : witnessSet.redeemers());
  }

  /**
   * {@link #requireTransactionCaps(Transaction, WitnessSet)} over an explicit redeemer list. At W42
   * a hierarchy passes the top's redeemers plus every sub-transaction's, so {@code
   * ExUnitsTooBigUTxO} reports that total. The collateral-input count and the reference-script cap
   * stay the level's own.
   */
  public void requireTransactionCaps(Transaction tx, List<WitnessSet.Redeemer> redeemers) {
    requireExUnits(tx, redeemers);
    requireCollateralInputs(tx);
    // RUL-03. Reached from the Dijkstra hierarchy driver's top level as well as Conway.
    //
    // RUL-81: the bound is the parameter set's governed `maxRefScriptSizePerTx` (pparam 35) when
    // its served array carries one (Dijkstra), else Conway's constant 204_800 — so a governance
    // raise relaxes it instead of turning into a false reject on the live producer. For a
    // hierarchy this measures the PARENT level alone, which never exceeds the batch total; the
    // Dijkstra driver adds the batch-scoped `batchNonDistinctRefScriptsSize` check itself.
    requireRefScriptSizeCap(tx);
  }

  /**
   * Wire the live reward-account state (#204) so the withdrawal drain rule ({@code
   * testIncompleteAndMissingWithdrawals}) can be enforced: every withdrawal must name a registered
   * account and must withdraw that account's <em>entire</em> current balance.
   *
   * <p>This is <b>not</b> an opt-in switch for the rule: {@link #requireWithdrawalsDrainAccounts}
   * fails closed on its own, rejecting any transaction that carries a withdrawal while no view is
   * wired. Callers therefore cannot bypass the rule by forgetting to wire it — the worst a missing
   * view can do is refuse withdrawal-bearing transactions. Withdrawal-free transactions (the vast
   * majority of fixtures) never consult it, which is why this stays optional rather than becoming a
   * required constructor argument on all six constructors.
   *
   * <p>Must be wired once, before the validator is used. Sharing one validator across threads while
   * re-pointing this is unsupported, exactly as for {@link #setCertState}.
   */
  public void setRewardAccounts(RewardAccountView rewardAccounts) {
    this.rewardAccounts = rewardAccounts;
  }

  /**
   * Pin one {@link RewardAccountView.Overlay} for a multi-transaction <b>pass</b> — mempool
   * revalidation, a rebuild, block validation, or forge packing — so every transaction in that pass
   * is judged against one instant <em>plus the effects of the transactions the pass already
   * accepted</em>. Pass {@code null} to unpin, which callers must do in a {@code finally} so a
   * later single-transaction admission resolves fresh state again.
   *
   * <p>A pass needs both halves. <b>Atomicity</b>: resolving per transaction lets a followed block
   * land mid-pass, so transaction A is judged at version N and B at N+1 — the pass then describes
   * no single ledger instant, and its verdicts cannot all be true of the state it is about to build
   * a block against. <b>Sequencing</b>: two transactions can each withdraw the same funded account,
   * and judged independently against one frozen snapshot both look like complete drains — so both
   * are admitted and packed, the first empties the account, and the second's withdrawal is an
   * {@code IncompleteWithdrawals} failure that invalidates the whole block. The overlay's base
   * supplies the first, its accumulated effects the second.
   *
   * <p>Those effects are folded in <b>by this validator</b>, on the successful-apply path — callers
   * do not have to remember to do it. See {@link #recordAccountEffects}.
   *
   * <p>The base snapshot must cover every account the pass can touch — {@link
   * RewardAccountView.Accounts#covers} turns an incomplete union into a loud failure rather than a
   * silent wrong rejection (#204).
   *
   * <p>Public because a pass is not always driven by <em>one</em> validator. Where each transaction
   * needs its own resolved-input map — the Dijkstra/Leios EB closure fold — the validator is
   * necessarily per transaction while the overlay must still be shared, so the driver builds the
   * overlay once with {@link #openAccountsPass} and pins that same instance into each. Building the
   * union by hand instead is a caller bug that {@code covers} reports loudly, never a silent
   * verdict.
   */
  public void pinAccounts(RewardAccountView.Overlay pinnedAccounts) {
    this.pinnedAccounts = pinnedAccounts;
  }

  /**
   * Resolve the reward accounts every transaction in {@code txs} withdraws from or, from Dijkstra
   * {@code prototype-2026w36} on, pays a direct deposit into (Q22), in <b>one</b> batch against
   * {@code view}, and return a fresh pass overlay over the result — or {@code null} when there is
   * no view wired or no transaction names an account (both leave the per-transaction fail-closed
   * path in charge).
   *
   * <p>This is the union builder, factored out so that a driver whose validators are necessarily
   * per-transaction can still share one instant and one accumulated overlay across the whole pass.
   * It is the only supported way to obtain the argument to {@link #pinAccounts}: assembling a union
   * by hand risks omitting an account, which {@code covers} then reports as a caller bug rather
   * than silently answering "unregistered" and rejecting a valid withdrawal (#204).
   */
  public static RewardAccountView.Overlay openAccountsPass(
      RewardAccountView view, Collection<Transaction> txs) {
    if (view == null) {
      return null;
    }
    Set<Credential> union = new LinkedHashSet<>();
    for (Transaction tx : txs) {
      // ZD126: and the stake credentials its certificates are judged against, which covers() holds
      // this pass to (registeredAccount), as the mempool and forge-retention unions do.
      collectStakeCredentials(tx, union);
      for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
        Credential credential = Addresses.rewardAccountCredential(w.rewardAccount());
        if (credential != null) {
          union.add(credential); // a malformed account is a rule verdict, not something to resolve
        }
      }
      // Q22: a Dijkstra direct deposit (prototype-2026w36 on) asks whether its account is
      // registered once the level's certificates apply, which an earlier transaction of the pass
      // can change; a Conway transaction carries none.
      for (Transaction.DirectDeposit deposit : tx.directDeposits()) {
        Credential credential = Addresses.rewardAccountCredential(deposit.rewardAccount());
        if (credential != null) {
          union.add(credential);
        }
      }
      // HC8: a Dijkstra account_balance_intervals (keys 26/27) reads an account it never changes.
      union.addAll(tx.accountReads());
    }
    return union.isEmpty() ? null : new RewardAccountView.Overlay(view.lookup(union));
  }

  /**
   * Open a multi-transaction account pass over {@code txs}, resolving every reward account any of
   * them withdraws from in one batch against the wired {@link RewardAccountView} and pinning an
   * overlay over the result. Each transaction this validator then accepts folds its own drains and
   * registrations in, so transaction N+1 is judged against what N did.
   *
   * <p>This is the seam for a pass driver <em>outside</em> this package whose pass runs on
   * <b>one</b> validator — block validation, forge packing. It builds the credential union itself
   * via {@link #openAccountsPass} rather than taking one, so a caller cannot assemble an incomplete
   * union and have an account it forgot come back as a bogus "unregistered" verdict. A no-op when
   * no view is wired (the rule then fails closed per transaction, as always) or when nothing in
   * {@code txs} withdraws.
   *
   * <p>Where a pass instead needs a validator <em>per</em> transaction — the Leios EB closure fold,
   * whose transactions each need their own resolved-input map — call {@link #openAccountsPass}
   * directly and {@link #pinAccounts} the one resulting overlay into each validator.
   *
   * <p>Pair with {@link #endAccountsPass()} when the validator outlives the pass (#204).
   */
  public void beginAccountsPass(Collection<Transaction> txs) {
    pinnedAccounts = openAccountsPass(rewardAccounts, txs);
  }

  /** Close the pass opened by {@link #beginAccountsPass}, so later work resolves fresh state. */
  public void endAccountsPass() {
    pinnedAccounts = null;
  }

  /**
   * Fold a just-applied transaction's reward-account effects into the pinned pass overlay, so the
   * next transaction in the pass is judged against the state it will actually meet on-chain. A
   * no-op outside a pass (nothing pinned), and outside a pass there is nothing to sequence — each
   * admission resolves live state for itself.
   *
   * <p>Called from the <b>apply</b> paths only, after every rule has passed, so a rejected
   * transaction leaves no trace in the overlay. Deliberately invoked here rather than by the pass
   * driver: making the caller remember to fold effects in is the same "a construction site forgot
   * to wire it" bypass class this issue already had to close once for {@link #setRewardAccounts},
   * and the cost of forgetting is a self-invalidated block (#204).
   */
  private void recordAccountEffects(Transaction tx) {
    if (pinnedAccounts != null) {
      pinnedAccounts.applyValidated(tx);
    }
  }

  /**
   * Advance the pass-local certificate view only after a transaction has been accepted. This makes
   * a later registration in the same rebuild/block see an earlier accepted registration as a
   * re-registration, while a rejected transaction contributes no state.
   */
  private void recordCertificateEffects(Transaction tx) {
    if (certState != null && pparams != null && !tx.certificates().isEmpty()) {
      if (!ownsCertState()) {
        // First accepted certificate of this state: copy it once, then fold in place. A live
        // state given from outside is copied too, so this validator never writes into it.
        certAccumulator = new CertState.Accumulator(certState);
        certState = certAccumulator.state();
      }
      certAccumulator.apply(tx.certificates(), pparams.keyDeposit(), pparams.poolDeposit(), 0L);
      // The maps are live, the committee is an immutable value a tag-14/15 certificate replaces:
      // re-read the view so a later transaction of the pass sees the new committee (NDC-4 K).
      certState = certAccumulator.state();
    } else if (certState != null && !tx.certificates().isEmpty()) {
      // Explicit deposits and registration membership still advance without parameters. Legacy
      // registrations have an unknown deposit; retaining their membership prevents double refunds.
      certState =
          certState.applyCertificates(
              tx.certificates(), CertState.DEPOSIT_UNKNOWN, CertState.DEPOSIT_UNKNOWN, 0L);
    }
    recordDRepDelegationEffects(tx);
  }

  /**
   * Pass-local vote target. Absent = not moved this pass. Empty = left every credentialed DRep.
   * Present = delegated to that DRep by an earlier transaction of this pass.
   */
  private final Map<Credential, Optional<Credential>> passDrepTarget = new HashMap<>();

  /**
   * ISVALID-GAPS item 2: fold an accepted transaction's certificates into {@link
   * #drepDelegationEffects}. A (re-)registered or deregistered account has no DRep delegation
   * (upstream creates or removes the account); a vote delegation sets one.
   *
   * <p>WS11: {@code unreg_drep} clears every delegator of that DRep before a later transaction is
   * judged. cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/GovCert.hs:244-254} {@code
   * clearDRepDelegations} sets {@code dRepDelegationAccountStateL} to {@code Nothing} for each
   * member of {@code drepDelegs}. The names come from {@link #drepDelegatorIndex} plus moves
   * already recorded in this pass. An empty index clears nobody — empty is unknown, not "no
   * delegators".
   */
  private void recordDRepDelegationEffects(Transaction tx) {
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegStaking r -> {
          drepDelegationEffects.put(r.stake(), false);
          passDrepTarget.put(r.stake(), Optional.empty());
        }
        case Cert.UnRegStaking u -> {
          drepDelegationEffects.put(u.stake(), false);
          passDrepTarget.put(u.stake(), Optional.empty());
        }
        case Cert.RegDeleg r -> {
          boolean votes = delegatesVote(r.delegatee());
          drepDelegationEffects.put(r.stake(), votes);
          if (votes) {
            passDrepTarget.put(r.stake(), Optional.ofNullable(credentialedDrep(r.delegatee())));
          }
        }
        case Cert.DelegStaking d -> {
          if (delegatesVote(d.delegatee())) {
            drepDelegationEffects.put(d.stake(), true);
            passDrepTarget.put(d.stake(), Optional.ofNullable(credentialedDrep(d.delegatee())));
          }
        }
        case Cert.UnRegDRep u -> clearDelegatorsOf(u.drep());
        default -> {}
      }
    }
  }

  /** Credentialed DRep of a vote delegatee, or null for abstain / no-confidence. */
  private static Credential credentialedDrep(Cert.Delegatee delegatee) {
    Cert.DRep drep =
        switch (delegatee) {
          case Cert.Delegatee.Vote v -> v.drep();
          case Cert.Delegatee.StakeVote v -> v.drep();
          default -> null;
        };
    return drep instanceof Cert.DRep.Cred cred ? cred.credential() : null;
  }

  /**
   * Mark every stake credential that still delegates to {@code drep} as not delegated, for later
   * transactions in this pass or block.
   */
  private void clearDelegatorsOf(Credential drep) {
    Set<Credential> who = new LinkedHashSet<>();
    if (drepDelegatorIndex != null) {
      who.addAll(drepDelegatorIndex.delegatorsOf(drep));
    }
    for (Map.Entry<Credential, Optional<Credential>> e : passDrepTarget.entrySet()) {
      if (e.getValue().isPresent() && drep.equals(e.getValue().get())) {
        who.add(e.getKey());
      }
    }
    who.removeIf(
        staker -> {
          Optional<Credential> moved = passDrepTarget.get(staker);
          return moved != null && (moved.isEmpty() || !drep.equals(moved.orElse(null)));
        });
    for (Credential staker : who) {
      drepDelegationEffects.put(staker, false);
      passDrepTarget.put(staker, Optional.empty());
    }
  }

  private static boolean delegatesVote(Cert.Delegatee delegatee) {
    return delegatee instanceof Cert.Delegatee.Vote
        || delegatee instanceof Cert.Delegatee.StakeVote;
  }

  /**
   * Conway LEDGER applies CERTS before GOV. Compute that post-certificate state without publishing
   * it: a transaction rejected by GOV must contribute no certificate effects to the pass.
   */
  private CertState certStateAfterCertificates(Transaction tx) {
    if (certState == null || tx.certificates().isEmpty()) {
      return certState;
    }
    if (pparams == null) {
      // No deposits to record, but the committee fold needs none: keep it advancing in a pass.
      return certState.withCommittee(certState.committee().applyCerts(tx.certificates().certs()));
    }
    return certState.applyCertificates(
        tx.certificates(), pparams.keyDeposit(), pparams.poolDeposit(), 0L);
  }

  private void recordGovernanceEffects(Transaction tx) {
    if (govState != null && !tx.governance().isEmpty()) {
      govState = govState.applyTx(tx.txId(), tx.governance());
    }
  }

  /**
   * B11 (LED-5): the number of followed block transactions whose bean phase-2 verdict disagreed
   * with the chain's {@code is_valid} flag. This is a <b>monitor-only</b> signal (§M5) — such a
   * disagreement never changes which inputs are spent (the chain flag is authoritative); it only
   * surfaces a bean-side phase-2 desync. Counted per validator instance over its lifetime.
   */
  public long phase2DivergenceCount() {
    return phase2Divergences;
  }

  /** Finish recording and return the block's net diff (empty if recording was not started). */
  public LedgerDiff endBlock() {
    if (recorder == null) {
      throw new IllegalStateException("endBlock() called without a matching beginBlock()");
    }
    LedgerDiff diff = recorder.toDiff();
    recorder = null;
    return diff;
  }

  /** Validate and apply a block transaction without a slot (skip the validity-interval check). */
  public void applyBlockTransaction(ConwayBlockBody.BlockTransaction blockTx) {
    applyBlockTransaction(blockTx, OptionalLong.empty(), null);
  }

  /** As above, with the containing block's {@code slot} so the validity interval is checked. */
  public void applyBlockTransaction(ConwayBlockBody.BlockTransaction blockTx, long slot) {
    applyBlockTransaction(blockTx, OptionalLong.of(slot), null);
  }

  /** Block-local completed Phase-2 work; null requests ordinary sequential validation. */
  public void applyBlockTransaction(
      ConwayBlockBody.BlockTransaction blockTx, long slot, PrevalidatedPhase2 prevalidated) {
    // Defensive boundary if this final class is ever opened; Dijkstra owns a separate path.
    if (getClass() != LedgerValidator.class) {
      applyBlockTransaction(blockTx, slot);
      return;
    }
    applyBlockTransaction(blockTx, OptionalLong.of(slot), prevalidated);
  }

  private void applyBlockTransaction(ConwayBlockBody.BlockTransaction blockTx, OptionalLong slot) {
    applyBlockTransaction(blockTx, slot, null);
  }

  private void applyBlockTransaction(
      ConwayBlockBody.BlockTransaction blockTx,
      OptionalLong slot,
      PrevalidatedPhase2 prevalidated) {
    boolean priorPhase2Valid = phase2Valid;
    phase2Valid = blockTx.valid();
    try {
      applyBlockTransaction0(blockTx, slot, prevalidated);
    } finally {
      phase2Valid = priorPhase2Valid;
    }
  }

  private void applyBlockTransaction0(
      ConwayBlockBody.BlockTransaction blockTx,
      OptionalLong slot,
      PrevalidatedPhase2 prevalidated) {
    recordValidationSlot(slot);
    Transaction tx = blockTx.tx();
    // Redeemer-container rules are applied by the era decoder that parsed the witness bytes.
    // This path does not re-parse them: a block fixture's placeholder bytes are not a witness map,
    // and a catch around that re-parse fails open on malformed input.
    // These hold regardless of the phase-2 outcome (checked in UTXO, before scripts).
    requireValidityInterval(tx, slot);
    requireMaxTxSize(blockTx.size());
    // L-EXU: the declared execution-unit cap binds BEFORE the fee rule prices those same units,
    // mirroring the order the mempool already runs (LED-1). Upstream's UTXO rule accumulates its
    // failures rather than short-circuiting, so which of the two a doubly-bad transaction reports
    // is bean's choice; capping first keeps the priced aggregate bounded by a protocol parameter
    // instead of by the wire domain. It is a defence in depth, not the fix: maxTxExUnits is unset
    // on tool/test parameters and absent from the admission overload, which is why the min-fee
    // arithmetic below is exact on its own.
    requireExUnits(tx, blockTx.witnessSet()); // ExUnitsTooBigUTxO
    // feesOK is unconditional — the min-fee binds even when invalid (M-4). L-FEE: the witness set
    // is passed so the execution-unit term (txscriptfee) is charged on the block path too.
    // R5-S1-005: the reference-script total is measured once for the block transaction.
    long refScriptsBytes = referenceScriptsSize(tx);
    requireMinFee(
        tx,
        blockTx.size(),
        blockTx.witnessSet() == null ? List.of() : blockTx.witnessSet().redeemers(),
        refScriptsBytes);
    // TX-8: the UTXO-rule size/budget limits hold regardless of the phase-2 outcome.
    //
    // As on the admission path, the AdmissionRules members are spelled out here rather than
    // routed through the seam, so this path's rejection order is untouched. Adding a rule to this
    // sequence means adding it to the seam too, else the Dijkstra per-level path drops it.
    requireValueSize(tx); // OutputTooBigUTxO
    requireCollateralInputs(tx); // TooManyCollateralInputs
    // A certificate declaring the wrong deposit/refund coin (BEAN-AR-20260818-04) and a pool
    // retirement outside (cepoch, cepoch + eMax] (L-PRET) are CERTS failures — DELEG and POOL.
    // Upstream runs CERTS only on the Phase2Valid arm of LEDGER (cardano-ledger a8202cd7f3,
    // Conway/Rules/Ledger.hs:377, `certStateAfterCERTS <- trans @(EraRule "CERTS" era)` inside
    // `if tx ^. isPhase2ValidTxL == Phase2Valid`; Alonzo/Babbage gate DELEGS the same way at
    // Alonzo/Rules/Ledger.hs:122-134), so neither binds on a chain-invalid tx (RUL-03-ISVALID).
    // Upstream's unconditional UTXO conservation prices deposits from pparams, not from the
    // declared coin, so it does not reach them either. Kept at this position so a chain-valid tx
    // reports them in the same order as before.
    if (blockTx.valid()) {
      // NDC-4 POOL Sum 0: upstream tests membership before the epoch bound (Pool.hs:308 precedes
      // :309-321). Count-only (MonitoredRule), like every NDC-4 rule on the block path.
      blockMonitored(MonitoredRule.POOL_RETIRE_REGISTERED, () -> monitorPoolRetirements(tx));
      requireCertificateDeposits(tx);
      // Refunds counted by conservation must belong to an account that still exists at this
      // certificate's position. Admission's opt-in flag must not bypass this on a wired block.
      if (certState != null) {
        requireStakeRegistrations(tx, true);
        requireDRepRegistrations(tx, true);
      }
      // NDC-4 DELEG: Deleg.hs:283-299 (delegator, delegatee pool, delegatee DRep), count-only.
      blockMonitored(
          MonitoredRule.DELEG_DELEGATOR_REGISTERED, () -> requireDelegatorsRegistered(tx));
      blockMonitored(MonitoredRule.DELEG_DELEGATEE_POOL, () -> monitorDelegateePools(tx));
      blockMonitored(MonitoredRule.DELEG_DELEGATEE_DREP, () -> requireDelegateeDRepsRegistered(tx));
      requirePoolRetirementEpoch(tx, slot);
      requirePoolRewardAccountNetwork(tx); // WrongNetworkPOOL: a POOL rule, so this arm only
      requirePoolMetadataHash(tx); // PoolMedataHashTooBig: a POOL rule too (E1)
      // NDC-4 POOL Sum 3: upstream runs it after the metadata hash, before the VRF test. Count-only
      // until a soak over real history shows no disagreement (MonitoredRule.POOL_MIN_COST).
      blockMonitored(MonitoredRule.POOL_MIN_COST, () -> requirePoolMinCost(tx));
      // LF4: POOL Sum 7 BlsKeyInvalidProofOfPossession, rc-2026w41 only; upstream runs it after the
      // metadata hash and before the VRF uniqueness (Dijkstra/Rules/Pool.hs:252-261 at 505fa722).
      requirePoolBlsKeyPossession(tx, blockTx.bodyBytes());
      // WS47: POOL Sum 6 VRFKeyHashAlreadyRegistered — count-and-log on the follow path, like every
      // other newly-added rule pending soak evidence (MonitoredRule); a canonical block the network
      // already accepted must never be rejected here. Enforced unconditionally at admission/forge
      // (applyTransaction, requireParentStateRules) instead. Under W42 the occurrence count is a
      // separate monitored rule (W42-7-R1, D2); the pre-W42 exemption stays on POOL_VRF_DUPLICATE.
      if (withdrawalPrototype.atLeast(LeiosPrototype.W42)) {
        blockMonitored(
            MonitoredRule.LEIOS_POOL_VRF_OCCURRENCE, () -> requireW42PoolVrfOccurrence(tx));
        // W49: POOL tag 8 BlsKeyAlreadyRegistered — count-and-log on the follow path, like the
        // VRF-occurrence rule above; enforced unconditionally at admission/forge instead
        // (requirePoolVrfKey). A canonical block the network already accepted must never be
        // rejected here.
        if (withdrawalPrototype.atLeast(LeiosPrototype.W49)) {
          blockMonitored(
              MonitoredRule.POOL_BLS_DUPLICATE, () -> requirePoolBlsKeyNotDuplicated(tx));
        }
      } else {
        blockMonitored(MonitoredRule.POOL_VRF_DUPLICATE, () -> requirePoolVrfKeyNotDuplicated(tx));
      }
      // NDC-4 committee: GOVCERT Sum 3/5 on the tag-14/15 certificates, then the committee voters
      // (GOV Sum 18 from major 11, Sum 14). Count-only, and silent while the committee is unwired.
      blockMonitored(MonitoredRule.COMMITTEE_CERTS, () -> judgeCommitteeCertificates(tx));
      blockMonitored(MonitoredRule.COMMITTEE_VOTERS, () -> judgeCommitteeVotersOnBlock(tx));
    }
    // requireExUnits (ExUnitsTooBigUTxO) used to sit here; L-EXU hoisted it above requireMinFee.
    //
    // RUL-03 ConwayTxRefScriptsSizeTooBig — chain-VALID only (RUL-03-ISVALID). It is a LEDGER
    // rule, not a UTXO rule, and upstream runs it inside the Phase2Valid arm
    // (cardano-ledger a8202cd7f3, Conway/Rules/Ledger.hs:377-381; Dijkstra :419-423):
    //   if tx ^. isPhase2ValidTxL == Phase2Valid
    //     then do ... runTest $ validateRefScriptSize pp (utxoState ^. utxoL) tx
    // A canonical block may carry an is_valid=false tx over the cap; checking it here rejected a
    // block every stock node adopts (the #156 false-reject class). Kept at this position so a
    // chain-valid tx still reports it first. Admission keeps it unconditionally: the mempool
    // refuses is_valid=false outright (M-ISVALID), so every admitted tx is on the valid arm.
    //
    // ISVALID-GAPS item 1: validateTreasuryValue is the check upstream runs just before it, on the
    // same arm. Monitor-only here until real data shows it never disagrees (MonitoredRule).
    if (blockTx.valid()) {
      blockMonitored(MonitoredRule.TREASURY_VALUE, () -> requireTreasuryValue(tx, slot));
      requireRefScriptSizeCap(tx, refScriptsBytes);
    }
    // AR4-03: these UTXO rules are UNCONDITIONAL upstream (Babbage Rules/Utxo.hs runs them before
    // the is_valid split in UTXOS), but bean ran them only on the chain-VALID branch below — so a
    // chain-invalid tx skipped bad-inputs (spend∪ref existence), input-set-empty, wrong-network and
    // output-too-small. A chain-invalid tx whose regular/reference inputs do not exist then
    // consumed
    // only its collateral in bean while invalidating the whole block upstream: a mempool
    // accept-divergence and a producer self-orphan. Hoisted here so both branches bind. No
    // false-reject risk on a canonical followed block — the network already validated these, so
    // they
    // pass by construction; only adversarial/non-canonical txs are newly rejected.
    // (Collateral-input
    // existence is covered by requireCollateralRules on the redeemers-bearing arm and by
    // requireCollateralInputsResolve on the redeemer-less arm, for both is_valid arms —
    // L-COLW, NDC-5 (a); value size/too-big is already pre-split above.)
    requireInputs(tx); // BadInputsUTxO (spend∪ref) + InputSetEmptyUTxO
    requireNetwork(tx); // WrongNetwork (outputs + withdrawal reward accounts)
    requireOutputAddresses(tx, true); // L-NET-POINTER: the tightening is monitored
    // C11: upstream does not decode a proposal whose return account is no account address, so the
    // block is refused on the chain-invalid arm too, where no GOV rule runs.
    requireProposalReturnAccounts(tx);
    requireBodyNetworkId(tx); // tx-body network id
    requireMinUtxo(tx); // BabbageOutputTooSmallUTxO
    // D-AUX: UTXOW's auxiliary-data binding. Unconditional, because UTXOW sits above UTXOS where
    // the is_valid split happens, so it binds on the chain-invalid branch too.
    requireAuxiliaryData(blockTx.bodyBytes(), blockTx.auxBytes());
    // NDC-2: UTXOW's script well-formedness (validateScriptsWellFormed: MalformedScriptWitnesses /
    // MalformedReferenceScripts), after the metadata test and before the script-integrity hash in
    // upstream's order (Babbage Rules/Utxow.hs:389-397). Above the is_valid split, so it binds on
    // the chain-invalid arm too.
    if (blockTx.valid() && isRuleEnforced(MonitoredRule.SCRIPT_WELL_FORMED)) {
      try {
        judgeScriptsWellFormed(tx, blockTx.witnessSet(), true);
      } catch (ValidationException wellformed) {
        // TX-10 preempts a well-formedness refusal on the chain-valid arm: upstream judges
        // babbageMissingScripts ahead of validateScriptsWellFormed (Dijkstra Utxow.hs:277 before
        // :301, pin d93c6546; the admission path spells the same order out), so an unneeded
        // malformed script reports ExtraneousScripts first and the block path agrees with
        // admission. The script-purpose plan preempts it too: missingRequiredDatums and
        // hasExactSetOfRedeemers run ahead of validateScriptsWellFormed (Babbage Utxow.hs:372, :376
        // before :394, a8202cd7f3), and admission judges the plan before well-formedness, so a
        // datum-less V2 spend of a malformed script reports UnspendableUTxONoDatumHash on both
        // paths. Only an enforcing plan preempts; a count-mode plan refuses nothing. The order is
        // admission's and upstream's (native scripts, TX-10, plan, signatures — L5, Babbage
        // Utxow.hs:364-387), and every check here is read-only.
        witnesses.requireNativeScripts(tx, blockTx.witnessSet(), tx.inputs());
        witnesses.requireScriptWitnesses(tx, blockTx.witnessSet(), tx.inputs());
        if (scriptPlanEnforce) {
          followScriptPlan(tx, blockTx.witnessSet());
        }
        witnesses.requireVkeyWitnesses(tx, blockTx.witnessSet());
        lastEnforcedCause = MonitoredRule.SCRIPT_WELL_FORMED.name();
        throw wellformed;
      }
    } else {
      blockMonitored(
          MonitoredRule.SCRIPT_WELL_FORMED,
          () -> judgeScriptsWellFormed(tx, blockTx.witnessSet(), true));
    }
    // BEAN-AR2-02 — feesOK Part 2 (Babbage Rules/Utxo.hs:194-196 at 9edd1c66):
    //   unless (null $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL) $
    //     validateTotalCollateral pp txBody utxoCollateral
    // binds on EVERY redeemers-bearing tx, is_valid irrelevant. Ordered AFTER the ExUnits cap so
    // the cheap attacker-declared-budget gate keeps firing first (LED-1/C2/POOL-02); upstream's
    // STS accumulates every failure, so the relative order of two rejections is free.
    // NDC-5 (a), vector 00052: the split runs for BOTH is_valid arms, ahead of the phase-2 verdict.
    // UTXO (feesOK, then validateBadInputsUTxO over allInputs) sits below UTXOW and above UTXOS,
    // where the is_valid claim is judged, so a chain-invalid tx whose collateral does not resolve
    // is BadInputsUTxO, not the tag mismatch. No verdict moves: applyInvalid re-runs
    // requireCollateralRules for the same transaction (idempotent, read-only), and the only code
    // between here and there (followScriptPlan, requireScriptIntegrity, evaluatePhase2) mutates
    // no state; requireCollateralInputsResolve fails a subset of what requireCollateralRules does.
    if (blockTx.valid()) {
      // D-POP: the tag-19 proof of possession is a CERTS rule, and LEDGER runs CERTS only for
      // IsValid True (Conway Rules/Ledger.hs:361, Dijkstra :392). Judging it on a chain-invalid
      // transaction would reject a block the network accepts.
      requireLeiosKeyRegistrations(tx, false);
    }
    if (!blockTx.witnessSet().redeemers().isEmpty()) {
      // NDC-11 (00124): on the chain-invalid arm, when the collateral rules refuse and
      // INVALID_TX_RULES is enforced, the UTXO conservation check is still judged (read-only,
      // against the unchanged pre-tx state) and collected alongside the primary refusal.
      try {
        requireCollateralRules(tx);
      } catch (ValidationException primary) {
        if (!blockTx.valid() && isRuleEnforced(MonitoredRule.INVALID_TX_RULES)) {
          try {
            requireInvalidTxUtxoRules(blockTx);
          } catch (ValidationException secondary) {
            throw primary.withAdditionalStructuredErrors(secondary.allStructuredErrors());
          }
        }
        throw primary;
      }
    } else {
      // L-COLW. requireCollateralRules is the only thing that resolves collateral against the
      // UTxO, and upstream gates it on the redeemers — but `validateBadInputsUTxO utxo allInputs`
      // is NOT gated, and allInputs includes the collateral. Cover the redeemer-less hole.
      requireCollateralInputsResolve(tx);
    }
    // The chain-INVALID branch still re-runs requireCollateralRules in applyInvalid
    // (unconditionally, see its javadoc), after witnesses.
    boolean reuse = prevalidated != null && matches(prevalidated, tx, blockTx.witnessSet(), slot);
    // Count-only planning has observable counters/logs and deliberately returns no plan.
    ScriptPurposePlan.Plan scriptPlan =
        reuse && scriptPlanEnforce
            ? prevalidated.plan()
            : followScriptPlan(tx, blockTx.witnessSet());
    // L-SDH: UTXOW's script_data_hash binding. Like D-AUX above, it sits above the is_valid split.
    requireScriptIntegrity(blockTx, scriptPlan);
    // M5: evaluate Plutus phase-2 scripts. Deferred-authorized for now — all scripts
    // pass until full ScriptContext construction and per-redeemer evaluation is wired.
    // A transaction that can run a PlutusV4 reference script is judged by the era's phase 2
    // (#setEraPhase2): this evaluator has no PlutusV4 context, and failing that script here would
    // contradict the network (tx 6d9361fd, block 90becbee, slot 1310571, magic 164).
    Phase2Validator.Result phase2 = eraPhase2(blockTx, slot);
    if (phase2 != null) {
      // judged by the era's rules; a prevalidated Conway verdict is never used for it
    } else if (reuse) {
      phase2Reuses++;
      monitorPhase2Horizon(tx, blockTx.witnessSet(), slot);
      phase2 = prevalidated.result();
    } else {
      phase2 = evaluatePhase2(tx, blockTx.witnessSet(), scriptPlan, slot);
    }
    noteTextMeasure(tx, blockTx, phase2);
    // The is_valid claim against bean's phase-2 verdict. With the script-purpose plan built
    // (scriptPlan != null: the node's block path and mempool enforce the plan unless
    // -Dcardano.bean.script-plan.enforce=false, BlockValidator.scriptPlanEnforceDefault and
    // Mempool; a bare LedgerValidator leaves it off) a disagreement REFUSES the transaction:
    // upstream full validation re-judges the claim on a followed block and fails a mismatch with
    // ValidationTagMismatch (cardano-ledger a8202cd7f3 Babbage/Rules/Utxos.hs:201-222, reached
    // from BBODY through consensus tickThenApply, Ledger/Abstract.hs:202-221); only the trusted
    // replay path (tickThenReapply) skips it. Without the plan (ScriptPurposePlan enforcement
    // switched off) the verdict is not authoritative, so B11 (LED-5) keeps the old posture there:
    // the mismatch is counted and logged as a monitor signal (a bean-side phase-2 desync), the
    // chain's flag decides the transition, and only a tx that carries Plutus artefacts counts,
    // matching BlockValidator.phase2Divergences.
    if (scriptPlan != null && phase2.valid() != blockTx.valid()) {
      throw new ValidationException(
          "declared is_valid="
              + blockTx.valid()
              + " disagrees with script-purpose verdict="
              + phase2.valid()
              + " in tx "
              + id(tx));
    }
    if (blockTx.witnessSet().hasPlutus() && phase2.valid() != blockTx.valid()) {
      phase2Divergences++;
      LOG.log(
          System.Logger.Level.WARNING,
          "[ledger] ⚠ phase-2 divergence tx "
              + id(tx)
              + ": chain is_valid="
              + blockTx.valid()
              + " bean phase-2 valid="
              + phase2.valid()
              + " (monitor-only, not enforced — LED-5)");
    }
    // The CHAIN's is_valid decides apply-valid/apply-invalid (a disagreeing verdict with the plan
    // built was refused above). A chain-invalid tx consumes its collateral (not its inputs); with
    // the plan off, a chain-valid tx applies even when bean's phase-2 disagreed (the counted
    // divergence above is the only signal it raises).
    if (!blockTx.valid()) {
      applyInvalid(blockTx); // chain-invalid: collateral is consumed, not the inputs
      return;
    }
    // requireInputs / requireNetwork / requireBodyNetworkId / requireMinUtxo now run
    // unconditionally before the is_valid split (AR4-03); the valid branch continues with the
    // spend-set-dependent rules only.
    // L5: UTXOW in upstream's order (Babbage Utxow.hs:364-387): failing native scripts, TX-10
    // (extraneous then missing), then the signatures.
    witnesses.requireNativeScripts(tx, blockTx.witnessSet(), tx.inputs());
    witnesses.requireScriptWitnesses(tx, blockTx.witnessSet(), tx.inputs()); // TX-10
    witnesses.requireVkeyWitnesses(tx, blockTx.witnessSet());
    // #204: upstream runs the withdrawal drain rule BEFORE DELEGS/UTXOW, so it sees pre-tx account
    // balances. Ahead of conservation here for the same reason — and because conservation adds the
    // tx-DECLARED withdrawal to both sides and so can never detect a short withdrawal itself.
    //
    // ISVALID-GAPS item 2: validateWithdrawalsDelegated runs before the drain rule upstream, on
    // the pre-certificate accounts. Monitor-only here until real data shows it never disagrees.
    // NDC-11 (00125): on the enforced arm the drain rule is still judged (read-only) and
    // collected; the count-only arm attaches nothing.
    if (isRuleEnforced(MonitoredRule.WITHDRAWALS_DELEGATED)) {
      try {
        requireWithdrawalsDelegated(tx);
      } catch (ValidationException primary) {
        lastEnforcedCause = MonitoredRule.WITHDRAWALS_DELEGATED.name();
        throw withDrainSecondary(primary, tx, blockTx.witnessSet());
      }
    } else {
      blockMonitored(MonitoredRule.WITHDRAWALS_DELEGATED, () -> requireWithdrawalsDelegated(tx));
    }
    requireWithdrawals(tx, withdrawalRuleFor(tx, blockTx.witnessSet()));
    requireValueConservation(tx);
    requireGovernanceProposals(tx, this::blockMonitored); // GOV: deposit + reward-account network
    // NDC-3/NDC-4 (GOV): the voter and expiry rules count here (MonitoredRule) until soak evidence
    // flips them; admission enforces the same rules (applyTransaction).
    blockMonitored(MonitoredRule.GOV_VOTERS_EXIST, () -> requireVotersExistOnBlock(tx));
    requireVoteActionsAndBootstrap(tx); // GOV: action exists, bootstrap-phase voters
    requireVotesNotExpired(tx, this::blockMonitored, slot);
    requireDisallowedVoters(tx); // GOV: voter role allowed for the voted action type
    spendAndProduce(tx);
    // #204: only the chain-VALID branch reaches here — a chain-invalid tx returned above via
    // applyInvalid, and consumes collateral only, so it drains no account and registers nothing.
    recordAccountEffects(tx);
    recordCertificateEffects(tx);
    recordGovernanceEffects(tx);
  }

  /**
   * D-AUX — UTXOW's {@code auxiliary_data_hash} binding, on the <b>block</b> path.
   *
   * <p>This rule used to exist only in {@code Mempool}; no block path consumed {@link
   * ConwayBlockBody.BlockTransaction#auxBytes()} at all. A block whose transaction declared {@code
   * auxiliary_data_hash = H} while carrying data hashing to {@code H'} was therefore rejected by
   * cardano-node and applied by bean — a silent follow onto a chain the network abandons.
   *
   * <p><b>What upstream does.</b> {@code Shelley/Rules/Utxow.hs:436-454} (cardano-ledger {@code
   * a8202cd7f3}):
   *
   * <pre>{@code
   * case (txBody ^. auxDataHashTxBodyL, tx ^. auxDataTxL) of
   *   (SNothing, SNothing) -> pure ()
   *   (SJust mdh, SNothing) -> failure $ MissingTxMetadata mdh
   *   (SNothing, SJust md') -> failure $ MissingTxBodyMetadataHash (hashTxAuxData md')
   *   (SJust mdh, SJust md') -> sequenceA_
   *     [ failureUnless (hashTxAuxData md' == mdh) $ ConflictingMetadataHash ...
   *     , failureUnless (validateTxAuxData cache pv md') InvalidMetadata ]
   * }</pre>
   *
   * Alonzo ({@code Rules/Utxow.hs:376}), Babbage ({@code :389}) and Dijkstra ({@code :297}) all
   * reach it through {@code runTestOnSignal $ Shelley.validateMetadata pp stAnnTx}, and UTXOW is
   * <em>above</em> UTXOS — where the {@code is_valid} split happens — so it binds on the
   * phase-2-invalid branch too. Hence the unconditional call site, before the split.
   *
   * <p><b>The size half is version-gated, and that is not a detail.</b> The {@code text/bytes .size
   * (0..64)} metadatum bound lives in the decoder, {@code Cardano/Ledger/Metadata.hs:154-184},
   * under {@code checkSizes = dv > natVersion @2}. At protocol major 2 — Shelley — an over-64-byte
   * leaf is canonical on-chain data, so enforcing the bound unconditionally would false-reject real
   * Shelley-era history on a from-genesis fold. Only the size half consults {@link #protocolMajor};
   * the hash binding carries no such gate and is checked at every version.
   *
   * <p><b>So is the label half (E8).</b> The metadata is a {@code Map Word64 Metadatum}, and {@code
   * decodeMap} fails on a repeated key from decoder version 9 and keeps the last value before it
   * ({@link MetadataLabels}). A Conway or Dijkstra transaction that repeats a label does not decode
   * upstream, so its block is refused here; a Shelley to Babbage block that carries one is
   * canonical history and keeps folding.
   *
   * @param bodyBytes the verbatim {@code transaction_body} CBOR, or {@code null} when unavailable
   *     (the rule is then a no-op — it cannot read the declared hash)
   * @param rawAuxiliaryData the verbatim {@code auxiliary_data} CBOR, or {@code null} when the
   *     transaction carries none
   */
  public void requireAuxiliaryData(byte[] bodyBytes, byte[] rawAuxiliaryData) {
    requireAuxiliaryData(
        bodyBytes,
        rawAuxiliaryData,
        protocolMajor,
        isRuleEnforced(MonitoredRule.AUX_SCRIPTS_WELL_FORMED));
  }

  /** CN4: malformed auxiliary-data Plutus scripts counted (and refused or admitted) so far. */
  public static long auxScriptDisagreementCount() {
    return AuxiliaryDataRules.auxScriptDisagreementCount();
  }

  /**
   * {@link #requireAuxiliaryData(byte[], byte[])} with the protocol major supplied explicitly, for
   * the era validators that own their own version state ({@code DijkstraLedgerValidator}). Only the
   * metadatum size bound and the distinct-label rule consult it; see the instance method's javadoc
   * for why.
   *
   * <p>The remaining rules are protocol-version gated (see {@link AuxiliaryDataRules}): {@code
   * #6.259} auxiliary-map key {@code 5} ({@code plutus_v4_script}) is admitted only from protocol
   * major 12, and a duplicate outer {@code #6.259} map key is refused from protocol major 12.
   */
  public static void requireAuxiliaryData(
      byte[] bodyBytes, byte[] rawAuxiliaryData, int protocolMajor) {
    requireAuxiliaryData(
        bodyBytes,
        rawAuxiliaryData,
        protocolMajor,
        MonitoredRule.AUX_SCRIPTS_WELL_FORMED.enforcementConfigured());
  }

  private static void requireAuxiliaryData(
      byte[] bodyBytes, byte[] rawAuxiliaryData, int protocolMajor, boolean enforceScripts) {
    if (bodyBytes == null || !isKeyedMap(bodyBytes)) {
      // No readable transaction_body, so there is no declared hash to bind to. Unreachable on any
      // production path: these are the very bytes ConwayTx.decodeBody consumed, and a body it
      // refused is contained as !decoded() and never applied. It IS reachable from unit tests that
      // pair a hand-built Transaction with placeholder body bytes. Anything map-shaped goes through
      // the rule below, including a malformed key 7 — upstream's AuxiliaryDataHash decoder fails on
      // a non-hash32 there too, so propagating that refusal is the matching verdict.
      return;
    }
    AuxiliaryDataRules.requireAuxiliaryData(
        bodyBytes, rawAuxiliaryData, protocolMajor, enforceScripts);
  }

  /**
   * NDC-2: UTXOW's {@code validateScriptsWellFormed} (cardano-ledger {@code a8202cd7f3} {@code
   * Babbage/Rules/Utxow.hs:249-290}): every Plutus witness script and every output /
   * collateral-return reference script must deserialise at the ledger's protocol version, else
   * {@code MalformedScriptWitnesses} (Sum 16) / {@code MalformedReferenceScripts} (Sum 17). See
   * {@link ScriptWellFormedness} for what "valid" means and where the phase-2 boundary lies.
   * Admission calls this directly, so it enforces; the Conway block path runs {@link
   * #judgeScriptsWellFormed} inside {@link #blockMonitored} and counts a judgement for {@link
   * MonitoredRule#SCRIPT_WELL_FORMED}.
   */
  void requireScriptsWellFormed(Transaction tx, WitnessSet witnessSet) {
    if (scriptWellFormedMonitored) {
      // A Dijkstra block-path judge reaches this through requireInputsAndWitnesses: count-first.
      blockMonitored(
          MonitoredRule.SCRIPT_WELL_FORMED, () -> judgeScriptsWellFormed(tx, witnessSet, true));
    } else {
      // Admission: enforced, and no counter touched (admission validators may be shared).
      // NDC-A14: Mempool.validate judges and then applyTransaction re-judges the same references
      // on this instance — a reference-identity hit skips the second flat-decode.
      if (tx == lastWellFormedTx && witnessSet == lastWellFormedWitness) {
        return;
      }
      judgeScriptsWellFormed(tx, witnessSet, false);
      lastWellFormedTx = tx;
      lastWellFormedWitness = witnessSet;
    }
  }

  private void judgeScriptsWellFormed(Transaction tx, WitnessSet witnessSet, boolean count) {
    // The generation phase 2 itself reads (Phase2Validator.evaluateScripts on Conway, the
    // transaction's own on a Dijkstra level, NDC-A12): one plutus release for a script's
    // well-formedness and its evaluation.
    ScriptWellFormedness.Verdict verdict =
        ScriptWellFormedness.judge(
            tx, witnessSet, plutusV4WellFormedScripts, protocolMajor, wellFormedGeneration());
    if (count && verdict.judged() > 0) {
      noteJudged(MonitoredRule.SCRIPT_WELL_FORMED);
    }
    ScriptWellFormedness.raiseIfMalformed(tx, verdict);
  }

  /**
   * NDC-2: leave {@link #requireScriptsWellFormed} out of {@link #requireInputsAndWitnesses}; the
   * caller runs {@link #requireDeferredScriptsWellFormed} later. For the top transaction of a
   * Dijkstra hierarchy, whose aggregate missing / extraneous script test runs after the
   * sub-transactions.
   */
  public void setScriptWellFormedDeferred(boolean deferred) {
    this.scriptWellFormedDeferred = deferred;
  }

  /**
   * NDC-2: the script well-formedness test a {@link #setScriptWellFormedDeferred deferred}
   * validator left out of {@link #requireInputsAndWitnesses}. The Dijkstra hierarchy judge calls it
   * for the top transaction after the aggregate missing / extraneous script test, as UTXOW orders
   * them (Utxow.hs:277 then :301, pin d93c6546).
   */
  public void requireDeferredScriptsWellFormed(Transaction tx, WitnessSet witnessSet) {
    requireScriptsWellFormed(tx, witnessSet);
  }

  /**
   * NDC-2: route {@link #requireScriptsWellFormed} through {@link
   * MonitoredRule#SCRIPT_WELL_FORMED}'s count-first posture instead of enforcing it. For a caller
   * that judges a followed BLOCK through {@link #requireInputsAndWitnesses} or {@link
   * #applyTransaction} (the Dijkstra hierarchy judge); admission leaves it off and enforces.
   */
  public void setScriptWellFormedMonitored(boolean monitored) {
    this.scriptWellFormedMonitored = monitored;
    // NDC-A14: the cached admission judgement was made under the other mode — drop it.
    this.lastWellFormedTx = null;
    this.lastWellFormedWitness = null;
  }

  /**
   * L-SDH on the block path: compare the declared {@code script_data_hash} with the one bean
   * computes. A mismatch rejects only when {@link #scriptIntegrityEnforce} is on; otherwise it is
   * counted and logged, and the transaction applies as the chain says.
   */
  private void requireScriptIntegrity(
      ConwayBlockBody.BlockTransaction blockTx, ScriptPurposePlan.Plan plan) {
    ScriptIntegrityJudgement judgement =
        judgeScriptIntegrity(blockTx, utxo, pparams, effectiveMajor(), plan, protocolMajor);
    if (!judgement.judged()) {
      return;
    }
    scriptIntegrityJudged++;
    Optional<ConwayApplyTxErr.ScriptIntegrityHashMismatch> mismatch = judgement.mismatch();
    if (mismatch.isEmpty()) {
      return;
    }
    String message = scriptIntegrityMessage(mismatch.get()) + " in tx " + id(blockTx.tx());
    if (scriptIntegrityEnforce) {
      lastEnforcedCause = SCRIPT_INTEGRITY_CAUSE; // WS64 forensics — see the field javadoc
      throw new ValidationException(message, mismatch.get());
    }
    scriptIntegrityDivergences++;
    scriptIntegrityDetails.add(message);
    LOG.log(
        System.Logger.Level.WARNING,
        "[ledger] ⚠ script_data_hash divergence: " + message + " (monitor-only, L-SDH)");
  }

  /**
   * One block transaction's L-SDH outcome: {@code judged} is false when the rule cannot compare
   * (see {@link #judgeScriptIntegrity}); otherwise {@code mismatch} is empty for a match.
   */
  public record ScriptIntegrityJudgement(
      boolean judged, Optional<ConwayApplyTxErr.ScriptIntegrityHashMismatch> mismatch) {
    static final ScriptIntegrityJudgement NOT_JUDGED =
        new ScriptIntegrityJudgement(false, Optional.empty());
  }

  /**
   * The block path's L-SDH judgement of {@code blockTx} against {@code utxo} (the view entering the
   * transaction), {@code pparams}' cost models and {@code protocolMajor}, which selects the
   * empty-redeemer default. {@link #requireScriptIntegrity} counts and enforces this result; it is
   * public so an offline replay can measure exactly what the block path computes.
   *
   * <p>Not judged: no readable body or witness set, or a transaction that runs Plutus while no cost
   * models are known ("bean does not know the deployed cost models" is not "the network has none").
   */
  public static ScriptIntegrityJudgement judgeScriptIntegrity(
      ConwayBlockBody.BlockTransaction blockTx,
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      int eraMajor,
      ScriptPurposePlan.Plan plan) {
    return judgeScriptIntegrity(blockTx, utxo, pparams, eraMajor, plan, 0);
  }

  /**
   * {@link #judgeScriptIntegrity(ConwayBlockBody.BlockTransaction, Map, ProtocolParams, int,
   * ScriptPurposePlan.Plan)} naming the enacted protocol major, which selects the wire form of a
   * mismatch ({@code ScriptIntegrityHashMismatch}, Sum 18, from major 11; CN104).
   */
  public static ScriptIntegrityJudgement judgeScriptIntegrity(
      ConwayBlockBody.BlockTransaction blockTx,
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams pparams,
      int eraMajor,
      ScriptPurposePlan.Plan plan,
      int enactedMajor) {
    WitnessSet ws = blockTx.witnessSet();
    Set<WitnessSet.PlutusScript.Language> languages =
        ws.redeemers().isEmpty()
            ? Set.of()
            : Phase2Validator.plutusLanguagesUsed(blockTx.tx(), ws, utxo, plan);
    byte[] bodyBytes = blockTx.bodyBytes();
    byte[] witnessBytes = blockTx.witnessBytes();
    CostModels costModels = pparams == null ? null : pparams.costModels();
    // scriptIntegrityMismatch returns empty both for a match and for "cannot judge". Only a
    // readable body and witness set, with cost models when Plutus runs, is a real comparison.
    if (bodyBytes == null
        || witnessBytes == null
        || !isKeyedMap(bodyBytes)
        || !isKeyedMap(witnessBytes)
        || (!languages.isEmpty() && (costModels == null || costModels.isEmpty()))) {
      return ScriptIntegrityJudgement.NOT_JUDGED;
    }
    return new ScriptIntegrityJudgement(
        true,
        scriptIntegrityMismatch(
            bodyBytes, witnessBytes, languages, costModels, eraMajor, enactedMajor));
  }

  /**
   * L-SDH — UTXOW's {@code script_data_hash} binding (upstream {@code checkScriptIntegrityHash},
   * cardano-ledger {@code a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/
   * Utxow.hs:278-298}, reached from Babbage {@code Utxow.hs:401-403} for Conway and from Dijkstra
   * {@code Utxow.hs:305-306}):
   *
   * <pre>{@code
   * failureUnless (supplied == hashScriptIntegrity <$> mkScriptIntegrity pp tx langs) ...
   * }</pre>
   *
   * Both sides are {@code StrictMaybe}: a declared hash with nothing to bind fails, and so does a
   * missing hash when there is something to bind.
   *
   * <p>Returns empty when the hashes agree, and also when the rule cannot be judged: no readable
   * body or witness set (unit-test placeholders only), or a transaction that runs Plutus while bean
   * holds no cost models at all. "bean does not know the deployed cost models" is not "the network
   * has none", and judging the second from the first would refuse every Plutus transaction.
   *
   * @param languages {@link Phase2Validator#plutusLanguagesUsed}
   * @param eraMajor the judging era's major: it selects the empty-redeemer default (upstream builds
   *     {@code emptyRedeemers} with {@code mkMemoizedEra @era}, so Conway is the map form {@code
   *     0xA0} at every protocol version, pre-Conway the list form {@code 0x80}). Pass the
   *     decoder/era major ({@link #effectiveMajor()} on a validator), not the enacted major.
   */
  public static Optional<ConwayApplyTxErr.ScriptIntegrityHashMismatch> scriptIntegrityMismatch(
      byte[] bodyBytes,
      byte[] rawWitnessSet,
      Set<WitnessSet.PlutusScript.Language> languages,
      CostModels costModels,
      int eraMajor) {
    return scriptIntegrityMismatch(bodyBytes, rawWitnessSet, languages, costModels, eraMajor, 0);
  }

  /**
   * {@link #scriptIntegrityMismatch(byte[], byte[], Set, CostModels, int)} naming the enacted
   * protocol major: from major 11 the reference selects {@code ScriptIntegrityHashMismatch} (UTXOW
   * Sum 18, carrying the computed integrity's {@code originalBytes}) over {@code
   * PPViewHashesDontMatch} (Sum 13) (Alonzo {@code Utxow.hs:294-298}; CN104). Never the verdict.
   */
  public static Optional<ConwayApplyTxErr.ScriptIntegrityHashMismatch> scriptIntegrityMismatch(
      byte[] bodyBytes,
      byte[] rawWitnessSet,
      Set<WitnessSet.PlutusScript.Language> languages,
      CostModels costModels,
      int eraMajor,
      int enactedMajor) {
    if (bodyBytes == null
        || rawWitnessSet == null
        || !isKeyedMap(bodyBytes)
        || !isKeyedMap(rawWitnessSet)) {
      return Optional.empty();
    }
    boolean noCostModels = costModels == null || costModels.isEmpty();
    if (!languages.isEmpty() && noCostModels) {
      return Optional.empty();
    }
    byte[] declared = ConwayTx.scriptDataHash(bodyBytes);
    Optional<byte[]> computed =
        ScriptIntegrity.scriptDataHash(
            rawWitnessSet, languages, costModels == null ? CostModels.EMPTY : costModels, eraMajor);
    boolean match =
        declared == null
            ? computed.isEmpty()
            : computed.isPresent() && Arrays.equals(declared, computed.get());
    if (match) {
      return Optional.empty();
    }
    if (enactedMajor >= SCRIPT_INTEGRITY_SUM18_MAJOR) {
      byte[] original =
          ScriptIntegrity.scriptDataPreimage(
                  rawWitnessSet,
                  languages,
                  costModels == null ? CostModels.EMPTY : costModels,
                  eraMajor)
              .orElse(null);
      return Optional.of(
          new ConwayApplyTxErr.ScriptIntegrityHashMismatch(
              declared, computed.orElse(null), true, original));
    }
    return Optional.of(
        new ConwayApplyTxErr.ScriptIntegrityHashMismatch(declared, computed.orElse(null)));
  }

  /**
   * {@code pvMajor >= 11}: {@code checkScriptIntegrityHash} selects Sum 18 (Alonzo Utxow.hs:294).
   */
  private static final int SCRIPT_INTEGRITY_SUM18_MAJOR = 11;

  /** The human-readable reason for a {@code script_data_hash} mismatch. */
  public static String scriptIntegrityMessage(ConwayApplyTxErr.ScriptIntegrityHashMismatch m) {
    return "script_data_hash mismatch: declared "
        + (m.provided() == null ? "none" : HEX.formatHex(m.provided()))
        + ", computed "
        + (m.computed() == null ? "none" : HEX.formatHex(m.computed()));
  }

  /**
   * Whether {@code cbor} begins with a CBOR map header — the shape of a {@code transaction_body}.
   */
  private static boolean isKeyedMap(byte[] cbor) {
    return cbor.length > 0 && (cbor[0] & 0xE0) == 0xA0;
  }

  /**
   * System property enabling phase-1 enforcement of per-slot derived {@link ForecastHorizon} bounds
   * during block application when no explicit horizon has been set on the validator or {@link
   * SlotTime}. When {@code false} (the default), past-horizon bounds on the auto-derived horizon
   * are counted in {@link #pastHorizonMonitoredCount()} and logged at {@code WARNING} without
   * rejecting the block.
   */
  public static final String PAST_HORIZON_BLOCK_ENFORCE_PROP =
      "cardano.bean.pastHorizon.blockEnforce";

  /**
   * The single reader of {@link #PAST_HORIZON_BLOCK_ENFORCE_PROP} (P7): the past-horizon
   * validity-interval rule enforces only under an explicit {@code =true}; callers must not
   * duplicate the {@link Boolean#getBoolean} read.
   */
  public static boolean pastHorizonBlockEnforceEnabled() {
    return Boolean.getBoolean(PAST_HORIZON_BLOCK_ENFORCE_PROP);
  }

  private static final java.util.concurrent.atomic.AtomicLong PAST_HORIZON_MONITORED_COUNT =
      new java.util.concurrent.atomic.AtomicLong();

  /** Count of block transactions whose validity interval exceeded the auto-derived horizon. */
  public static long pastHorizonMonitoredCount() {
    return PAST_HORIZON_MONITORED_COUNT.get();
  }

  /** Reset {@link #pastHorizonMonitoredCount()} for deterministic test assertions. */
  public static void resetPastHorizonMonitoredCountForTest() {
    PAST_HORIZON_MONITORED_COUNT.set(0L);
  }

  /**
   * Record and log a count-mode past-horizon validity interval observed during block validation
   * when {@link #PAST_HORIZON_BLOCK_ENFORCE_PROP} is not set.
   */
  public static void recordPastHorizonMonitored(String txIdHex, String detail) {
    PAST_HORIZON_MONITORED_COUNT.incrementAndGet();
    LOG.log(
        System.Logger.Level.WARNING,
        "[ledger] ⚠ past-horizon validity interval in tx "
            + txIdHex
            + ": "
            + detail
            + " (monitor-only; set -D"
            + PAST_HORIZON_BLOCK_ENFORCE_PROP
            + "=true to enforce)");
  }

  /**
   * Wire an explicit {@link ForecastHorizon} for phase-2 validity-interval slot→POSIX translation
   * ({@code TimeTranslationPastHorizon}). When set and {@link #slotTime} is non-null, overrides any
   * horizon already carried by {@code slotTime}.
   */
  public void setForecastHorizon(ForecastHorizon forecastHorizon) {
    this.forecastHorizon = forecastHorizon;
  }

  /** The explicit {@link ForecastHorizon} wired on this validator, or {@code null} if none. */
  public ForecastHorizon forecastHorizon() {
    return forecastHorizon;
  }

  private SlotTime effectiveSlotTime() {
    return effectiveSlotTime(OptionalLong.empty(), false);
  }

  private SlotTime effectiveSlotTime(OptionalLong slot, boolean autoDeriveHorizon) {
    if (slotTime == null) {
      return null;
    }
    if (forecastHorizon != null) {
      return slotTime.withHorizon(forecastHorizon);
    }
    if (autoDeriveHorizon && slot != null && slot.isPresent()) {
      return slotTime.forValidationAtSlot(slot.getAsLong(), true);
    }
    return slotTime;
  }

  /**
   * M5: Evaluate phase-2 Plutus scripts (validRange in POSIX when {@code slotTime} is wired).
   *
   * <p><b>BEAN-AR-20260818-41 — CLOSED.</b> The protocol major is now {@link #protocolMajor}, wired
   * from the ENACTED version in the served pparams array (index 12, maintained by {@code
   * Enact.applyHardFork}) via {@code BlockValidator.setEnactedProtocolMajor}. It falls back to the
   * compiled-in constant only where no served pparams exist, so unwired paths are unchanged.
   *
   * <p>The note below is kept because its reasoning is what makes the chosen source the right one —
   * in particular why the block header's version is NOT it.
   *
   * <p><b>Superseded framing: the protocol major here used to be a CONSTANT.</b> Script costing
   * depends on it — at PV10 a V3 script must be costed under cost-model variant C, at PV11 under E
   * — so a wrong value mis-costs scripts and false-rejects budget-marginal ones at admission.
   *
   * <p>Neither available source is the right one:
   *
   * <ul>
   *   <li>{@link ProtocolParams} does not carry a protocol version at all, so the ledger state bean
   *       validates against simply does not know it.
   *   <li>The block header's {@code protocolMajor} is the <em>signalled</em> version, not the
   *       enacted one. Producers stamp the next version to vote a hard fork in while the network
   *       still runs the lower enacted rules — bean's own CONS-10 note in {@code HeaderMonitor}
   *       records this, and records that treating the signalled value as authoritative was already
   *       a false positive once, on Preview signalling PV12 over enacted PV11. Reading it here
   *       would mis-cost every script for the whole signalling window, which is exactly when it
   *       matters.
   * </ul>
   *
   * <p>The enacted version lives in the governance-enacted protocol parameters, which this
   * projection does not carry — the same missing prerequisite as BEAN-AR-20260818-04 and -25. Until
   * it does, a constant that is correct on the deployed networks beats a plumbed value that is
   * wrong during hard-fork signalling.
   */
  private Phase2Validator.Result evaluatePhase2(
      Transaction tx, WitnessSet witnessSet, ScriptPurposePlan.Plan plan, OptionalLong slot) {
    monitorPhase2Horizon(tx, witnessSet, slot);
    return evaluatePhase2Work(tx, witnessSet, plan, slot);
  }

  private Phase2Validator.Result evaluatePhase2Work(
      Transaction tx, WitnessSet witnesses, ScriptPurposePlan.Plan plan, OptionalLong slot) {
    phase2Evaluations++;
    return Phase2Validator.evaluateScripts(
        tx,
        witnesses,
        pparams,
        utxo,
        phase2SlotTime(slot),
        protocolMajor,
        // WB-11 (Astra R2): the enforcing block path missed the floor — the 9-argument overload
        // passes protocolMajor as BOTH majors, so V1/V2 contexts built as Babbage on a
        // Conway-born major-8 chain (refused V1 ref-inputs, inclusive upper bound), disagreeing
        // with the mempool and the monitor. Pass the judging era explicitly, as they do.
        effectiveMajor(),
        plan,
        textMeasureMode());
  }

  private SlotTime phase2SlotTime(OptionalLong slot) {
    return effectiveSlotTime(
        slot,
        forecastHorizon != null
            || (slotTime != null && slotTime.horizon() != null)
            || pastHorizonBlockEnforceEnabled());
  }

  private CostModel.TextMeasureMode textMeasureMode() {
    return blockEnforced.contains(MonitoredRule.PLUTUS_TEXT_MEMORY)
        ? CostModel.TextMeasureMode.ENFORCE
        : CostModel.TextMeasureMode.COUNT;
  }

  private void monitorPhase2Horizon(Transaction tx, WitnessSet witnessSet, OptionalLong slot) {
    boolean explicitHorizon =
        forecastHorizon != null || (slotTime != null && slotTime.horizon() != null);
    if (!explicitHorizon
        && !pastHorizonBlockEnforceEnabled()
        && slotTime != null
        && slot.isPresent()
        && !witnessSet.redeemers().isEmpty()) {
      try {
        ScriptContextBuilder.guardValidityIntervalHorizon(
            tx.validityInterval(), slotTime.forValidationAtSlot(slot.getAsLong(), true));
      } catch (ScriptContextBuilder.ContextError e) {
        recordPastHorizonMonitored(id(tx), e.getMessage());
      }
    }
  }

  /**
   * Opaque completed-work token. Only prevalidatePhase2 can create one, after evaluation returns.
   * Identity binds immutable transaction/witness/parameter objects; input contents bind
   * independently materialized UTxO entries. No global cache and no success token for absent inputs
   * or exceptions.
   */
  public static final class PrevalidatedPhase2 {
    private final Transaction tx;
    private final WitnessSet witnesses;
    private final ProtocolParams params;
    private final int major;
    private final OptionalLong slot;
    private final SlotTime clock;
    private final ForecastHorizon horizon;
    private final SlotTime effectiveClock;
    private final boolean enforcePlan;
    private final boolean autoHorizon;
    private final CostModel.TextMeasureMode textMode;
    private final Set<Credential> guards;
    private final Map<Transaction.Input, List<Object>> inputs;
    private final ScriptPurposePlan.Plan plan;
    private final Phase2Validator.Result result;

    private PrevalidatedPhase2(
        LedgerValidator v,
        Transaction tx,
        WitnessSet witnesses,
        OptionalLong slot,
        Map<Transaction.Input, List<Object>> inputs,
        ScriptPurposePlan.Plan plan,
        Phase2Validator.Result result) {
      this.tx = tx;
      this.witnesses = witnesses;
      this.params = v.pparams;
      this.major = v.protocolMajor;
      this.slot = slot;
      this.clock = v.slotTime;
      this.horizon = v.forecastHorizon;
      this.effectiveClock = v.phase2SlotTime(slot);
      this.enforcePlan = v.scriptPlanEnforce;
      this.autoHorizon = pastHorizonBlockEnforceEnabled();
      this.textMode = v.textMeasureMode();
      this.guards = Set.copyOf(v.guards);
      this.inputs = Map.copyOf(inputs);
      this.plan = plan;
      this.result = copyResult(result);
    }

    public ScriptPurposePlan.Plan plan() {
      return plan;
    }

    public Phase2Validator.Result result() {
      return copyResult(result);
    }

    private static Phase2Validator.Result copyResult(Phase2Validator.Result r) {
      return new Phase2Validator.Result(
          r.valid(),
          r.planValid(),
          List.copyOf(r.errors()),
          r.budgetUsed(),
          (java.util.BitSet) r.failedRedeemers().clone(),
          r.textMeasureDisagreements());
    }
  }

  /** Evaluate only Conway Phase-2 against a pinned per-transaction input map. */
  public PrevalidatedPhase2 prevalidatePhase2(
      Transaction tx, WitnessSet witnesses, OptionalLong slot) {
    if (getClass() != LedgerValidator.class
        || !orderedGuards.isEmpty()
        || !plutusV4WitnessScripts.isEmpty()
        || Phase2Validator.hasPlutusV4ReferenceScript(tx, utxo)) return null;
    Map<Transaction.Input, List<Object>> inputs = new HashMap<>();
    for (Transaction.Input input : tx.readInputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) return null;
      inputs.put(input, phase2InputContents(entry));
    }
    // Count-only planning belongs to the sequential validator's telemetry, not worker threads.
    ScriptPurposePlan.Plan plan = scriptPlanEnforce ? followScriptPlan(tx, witnesses) : null;
    Phase2Validator.Result result = evaluatePhase2Work(tx, witnesses, plan, slot);
    return new PrevalidatedPhase2(this, tx, witnesses, slot, inputs, plan, result);
  }

  boolean matches(PrevalidatedPhase2 p, Transaction tx, WitnessSet witnesses, OptionalLong slot) {
    if (getClass() != LedgerValidator.class
        || p.tx != tx
        || p.witnesses != witnesses
        || p.params != pparams
        || p.major != protocolMajor
        || !p.slot.equals(slot)
        || !java.util.Objects.equals(p.horizon, forecastHorizon)
        || !java.util.Objects.equals(p.clock, slotTime)
        || !java.util.Objects.equals(p.effectiveClock, phase2SlotTime(slot))
        || p.enforcePlan != scriptPlanEnforce
        || p.autoHorizon != pastHorizonBlockEnforceEnabled()
        || p.textMode != textMeasureMode()
        || !p.guards.equals(guards)
        || !orderedGuards.isEmpty()
        || !plutusV4WitnessScripts.isEmpty()) {
      return false;
    }
    if (!p.inputs.keySet().equals(new HashSet<>(tx.readInputs()))) return false;
    for (var input : p.inputs.entrySet()) {
      UtxoEntry actual = utxo.get(input.getKey());
      if (actual == null || !input.getValue().equals(phase2InputContents(actual))) return false;
    }
    return true;
  }

  /**
   * Adopt a mempool-verified Phase-2 verdict for a peer block's transaction, or null when any
   * fail-closed check differs (the caller then runs full {@link Phase2Validator} evaluation).
   *
   * <p>This is the block-side half of {@link Phase2ReuseCache}: the mempool publishes the verdict
   * it computed at admission, and this method re-verifies the full fail-closed contract (exact
   * body/witness bytes, exact resolved input contents, exact parameters/major, compatible
   * slot-to-POSIX horizon, same plan enforcement/text mode/guards/generation, never for {@code
   * is_valid == false} or Dijkstra hierarchies) before wrapping the cached {@link
   * Phase2Validator.Result} in a token that is indistinguishable from a freshly evaluated one —
   * the downstream {@link #matches} path and {@link #applyBlockTransaction} treat it identically.
   *
   * <p>The script-purpose plan is built exactly as {@link #prevalidatePhase2} builds it (and
   * throws identically when the transaction's collection refuses), so an adopted token and a
   * fresh token agree on plan and verdict in every case.
   */
  public PrevalidatedPhase2 adoptMempoolPhase2(
      Phase2ReuseCache cache, ConwayBlockBody.BlockTransaction blockTx, OptionalLong slot) {
    if (cache == null
        || getClass() != LedgerValidator.class
        || !orderedGuards.isEmpty()
        || !plutusV4WitnessScripts.isEmpty()
        || blockTx == null
        || !blockTx.decoded()
        || !blockTx.valid()
        || blockTx.bodyBytes() == null
        || blockTx.witnessBytes() == null) {
      return null;
    }
    Transaction tx = blockTx.tx();
    WitnessSet witnesses = blockTx.witnessSet();
    if (tx == null || witnesses == null || witnesses.redeemers().isEmpty()) {
      return null;
    }
    if (TxLevelProjection.active().isHierarchy(blockTx.bodyBytes())) {
      return null;
    }
    if (Phase2Validator.hasPlutusV4ReferenceScript(tx, utxo)) {
      return null; // the era's phase 2 judges it (#setEraPhase2), never a Conway verdict
    }
    Map<Transaction.Input, List<Object>> inputs = new HashMap<>();
    for (Transaction.Input input : tx.readInputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        return null;
      }
      inputs.put(input, phase2InputContents(entry));
    }
    Phase2ReuseCache.Snapshot snapshot =
        Phase2ReuseCache.snapshotFor(
            tx,
            witnesses,
            blockTx.witnessBytes(),
            blockTx.valid(),
            utxo,
            pparams,
            protocolMajor,
            phase2SlotTime(slot),
            scriptPlanEnforce,
            textMeasureMode(),
            guards,
            LeiosPrototype.active(),
            false,
            false);
    if (snapshot == null) {
      return null;
    }
    Phase2Validator.Result cached = cache.lookup(snapshot);
    if (cached == null) {
      return null;
    }
    // Same plan construction as prevalidatePhase2 (a refusing collection throws here exactly as
    // the fresh path throws there — an adopted token never papers over a plan failure).
    ScriptPurposePlan.Plan plan = scriptPlanEnforce ? followScriptPlan(tx, witnesses) : null;
    return new PrevalidatedPhase2(this, tx, witnesses, slot, inputs, plan, cached);
  }

  // Use content values, never record equality on byte[] or UTxO object identity. Hex is an exact
  // lossless snapshot (not a hash); null and empty remain distinct. The list is private/immutable.
  //
  // Package-visible (not private) so the mempool Phase-2 reuse cache snapshots the same field
  // selection: any field added here is automatically covered there, via value-safe normalization.
  static List<Object> phase2InputContents(UtxoEntry e) {
    WitnessSet.PlutusScript script = e.referenceScript();
    WitnessSet.NativeScriptWitness nativeScript = e.referenceNativeScript();
    Transaction.Output.OutputDatum datum = e.datum();
    return java.util.Collections.unmodifiableList(
        Arrays.asList(
            e.coin(),
            e.paymentCredential(),
            e.stakingCredential(),
            e.assets(),
            script == null ? null : script.language(),
            script == null ? null : snapshotBytes(script.cbor()),
            nativeScript == null ? null : nativeScript.script(),
            nativeScript == null ? null : snapshotBytes(nativeScript.scriptHash()),
            nativeScript == null ? null : snapshotBytes(nativeScript.rawScript()),
            snapshotBytes(e.referenceScriptHash()),
            datum != null,
            datum == null ? null : snapshotBytes(datum.hash()),
            datum == null ? null : snapshotBytes(datum.inline()),
            e.refScriptSize(),
            phase2PaymentAddress(e.paymentAddress())));
  }

  private static Object phase2PaymentAddress(Addresses.PaymentAddress address) {
    if (address instanceof Addresses.PaymentAddress.Bootstrap b) {
      return List.of(
          snapshotBytes(b.root()),
          snapshotBytes(b.attributesCbor()),
          b.addressType(),
          b.networkId());
    }
    return address;
  }

  private static String snapshotBytes(byte[] bytes) {
    return bytes == null ? null : HEX.formatHex(bytes);
  }

  /**
   * NDC-1, {@link MonitoredRule#PLUTUS_TEXT_MEMORY}: record what the semantics variant's {@code
   * Text} measure (characters under A-C, below protocol major 11) would have changed in {@code
   * phase2}, which was costed with the legacy measure (count mode). A chain-valid transaction the
   * variant measure would have failed is a harmful divergence: the rule would reject a transaction
   * the chain accepted, so it is counted per rule and logged, and must be zero before the rule may
   * be enforced. A chain-invalid ({@code is_valid = false}) one is the benign direction, a repair:
   * the variant measure agrees with the chain where the legacy one did not; it is logged only.
   * Nothing here changes the transition. When the rule is enforced the measure is already in {@code
   * phase2}'s verdict and the count is zero.
   */
  private void noteTextMeasure(
      Transaction tx, ConwayBlockBody.BlockTransaction blockTx, Phase2Validator.Result phase2) {
    if (blockTx.witnessSet().hasPlutus() && protocolMajor < CostModelFromFlat.VAN_ROSSEM_PV) {
      noteJudged(MonitoredRule.PLUTUS_TEXT_MEMORY); // a Plutus tx costed under variants A-C
    }
    if (phase2.textMeasureDisagreements() == 0) {
      return;
    }
    if (!blockTx.valid()) {
      LOG.log(
          System.Logger.Level.INFO,
          "[phase2] text-measure repair "
              + id(tx)
              + " (is_valid=false; the character measure fails it)");
      return;
    }
    String detail =
        "tx "
            + id(tx)
            + ": the character-count Text measure exhausts "
            + phase2.textMeasureDisagreements()
            + " redeemer budget(s) the legacy bytes/4 measure stayed within, though the chain"
            + " accepted the scripts";
    monitoredDivergences.merge(MonitoredRule.PLUTUS_TEXT_MEMORY, 1L, Long::sum);
    monitoredDetails
        .computeIfAbsent(MonitoredRule.PLUTUS_TEXT_MEMORY, ignored -> new ArrayList<>())
        .add(detail);
    LOG.log(
        System.Logger.Level.WARNING,
        "[ledger] ⚠ "
            + MonitoredRule.PLUTUS_TEXT_MEMORY
            + " divergence: "
            + detail
            + " (monitor-only; -D"
            + MonitoredRule.PLUTUS_TEXT_MEMORY.property()
            + "=true enforces)");
  }

  /**
   * Public for tests: the phase-2 {@code ScriptContext} this validator builds for a redeemer,
   * threading {@code this.slotTime} (so a test can assert validRange is in POSIX, not raw slots —
   * the wiring this validator must preserve).
   */
  public byte[] phase2ContextForTest(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      WitnessSet ws) {
    return ScriptContextBuilder.buildContext(lang, redeemer, tx, ws, utxo, effectiveSlotTime());
  }

  /**
   * The collateral rule family — cardano-ledger {@code Babbage.Rules.Utxo.validateTotalCollateral}
   * (rev {@code 9edd1c66}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:226-242}), Parts 3-7 of {@code
   * feesOK}:
   *
   * <pre>
   * validateTotalCollateral pp txBody utxoCollateral =
   *   sequenceA_
   *     [ -- Part 3: (∀(a,_,_) ∈ range (collateral txb ◁ utxo), a ∈ Addrvkey)
   *       fromAlonzoValidation $ Alonzo.validateScriptsNotPaidUTxO utxoCollateral
   *     , -- Part 4: isAdaOnly balance
   *       fromAlonzoValidation $ validateCollateralContainsNonADA txBody utxoCollateral
   *     , -- Part 5: balance ≥ ⌈txfee txb ∗ (collateralPercent pp) / 100⌉
   *       fromAlonzoValidation $ Alonzo.validateInsufficientCollateral pp txBody bal
   *     , -- Part 6: (txcoll tx ≠ ◇) ⇒ balance = txcoll tx
   *       first (fmap injectFailure) $ validateCollateralEqBalance bal (txBody ^. totalCollateralTxBodyL)
   *     , -- Part 7: collInputs tx ≠ ∅
   *       fromAlonzoValidation $ failureIf (null utxoCollateral) (Alonzo.NoCollateralInputs @era)
   *     ]
   * </pre>
   *
   * <p>Side-effect-free: it only validates, so it can run before {@code spendAndProduce} / {@link
   * #applyInvalid} mutate the UTxO.
   *
   * <p><b>BEAN-AR2-02.</b> This used to live inline in {@link #applyInvalid} — i.e. it bound only
   * on the chain-<em>invalid</em> branch of a followed block. Upstream runs it inside {@code
   * feesOK} (Utxo.hs:194-196) for <em>every</em> transaction with non-empty redeemers, {@code
   * is_valid} irrelevant, so the mempool and the chain-valid block branch enforce it too. A crafted
   * redeemers-bearing {@code is_valid=true} transaction with no / script-locked / short collateral
   * was admitted, diffused and packed by bean while every stock node's mempool rejected it.
   *
   * <p><b>Missing collateral inputs.</b> Upstream restricts the UTxO to the declared collateral
   * ({@code utxoCollateral = Map.restrictKeys utxo collateral}) and then catches the unresolvable
   * ones in the immediately following {@code validateBadInputsUTxO utxo allInputs}, where {@code
   * allInputs = spendInputs ∪ collInputs ∪ refInputs} (Utxo.hs:373-375). Both failures are raised
   * for the same transaction, so the accept/reject verdict is identical to reporting the
   * BadInputsUTxO here.
   *
   * <p><b>Part 5 charges the DECLARED fee</b>, not the min-fee: {@code txfee = txBody ^.
   * feeTxBodyL} (Alonzo Utxo.hs:343-350). {@code feesOK} Part 1 already guarantees {@code minFee ≤
   * txfee} ({@link #requireMinFee}), so this is the stricter of the two and cannot false-reject a
   * transaction the network accepts.
   *
   * <p><b>Part 6 is gated on PRESENCE, not on a non-zero value</b> (L2). Upstream skips the
   * equality only for {@code SNothing}; an explicit {@code SJust 0} must still equal the collected
   * balance. {@link Transaction.Collateral#totalPresent()} carries that bit straight from the
   * decoder (body key 17 seen or not), so the two are distinguishable here and the check below
   * tests {@code totalPresent()} rather than {@code total() != 0}. Regression: {@code
   * Regression_l2_explicit_zero_total_collateral}.
   *
   * <p><b>Public for the Dijkstra hierarchy driver (N18)</b>, which runs each level's rules itself
   * and never reaches {@link #applyTransaction}. The redeemers gate is the caller's: this method
   * judges the collateral of {@code tx} whenever it is called.
   */
  public void requireCollateralRules(Transaction tx) {
    Transaction.Collateral collateral = tx.collateral();
    // Babbage (CIP-40) relaxed the Alonzo per-input ada-only rule: collateral inputs MAY carry
    // multi-assets, as long as the collateral BALANCE (Σ inputs − collateral return) is ada-only —
    // the collateral return takes the assets back. Upstream
    // Babbage.Rules.Utxo.validateCollateralContainsNonADA: isAdaOnly (collateralBalance <-> return
    // value). Checking individual inputs (or the return) for ada-only false-rejects real on-chain
    // txs (Regression_babbage_collateral_balance_ada_only). Accumulate the net multi-asset balance
    // here and require it empty below.
    BigInteger collateralIn = BigInteger.ZERO;
    Map<AssetId, BigInteger> collateralBalance = new HashMap<>();
    List<Transaction.Input> missing = new ArrayList<>();
    List<ConwayApplyTxErr.CollateralEntry> scriptLocked = new ArrayList<>();
    int resolved = 0;
    for (Transaction.Input input : collateral.inputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        missing.add(input);
        continue;
      }
      resolved++;
      // Part 3 (Alonzo validateScriptsNotPaidUTxO / vKeyLocked, Alonzo Utxo.hs:252-266): a
      // collateral input must be vkey-locked. `isKeyHashAddr` is True for a bootstrap (Byron)
      // address and for a KeyHashObj payment credential, False for a script — and bean's UtxoEntry
      // carries a null payment credential exactly for Byron/bootstrap outputs.
      if (entry.paymentCredential() != null && entry.paymentCredential().isScript()) {
        scriptLocked.add(
            new ConwayApplyTxErr.CollateralEntry(
                input,
                // UtxoEntry does not retain the raw output address (see its javadoc), so the
                // reject's TxOut address is empty; the load-bearing part of ScriptsNotPaidUTxO is
                // the input reference.
                new ConwayApplyTxErr.OutputTooBig.Output(
                    new byte[0], entry.coin(), entry.assets())));
      }
      collateralIn = ExactCoinArithmetic.add(collateralIn, entry.coin(), "collateral input coin");
      entry.assets().addInto(collateralBalance, +1); // Σ collateral inputs
    }
    if (resolved == 0) {
      // Part 7: ConwayUtxoPredFailure.NoCollateralInputs (UTXO Sum 19, no args) — #102. Upstream
      // tests `null utxoCollateral`, the UTxO-RESTRICTED map, so "declared none" and "declared only
      // unresolvable ones" are the same failure.
      throw new ValidationException(
          "tx with redeemers has no collateral inputs in the UTxO: " + id(tx),
          new ConwayApplyTxErr.NoCollateralInputs());
    }
    if (!missing.isEmpty()) {
      // validateBadInputsUTxO over allInputs (Utxo.hs:373-375): collateral inputs join the spend
      // and reference inputs in one BadInputsUTxO set; surface the structured form (#102).
      throw new ValidationException(
          "collateral input not found in UTxO: "
              + (missing.size() == 1 ? missing.get(0).toString() : missing.toString()),
          new ConwayApplyTxErr.BadInputsUtxo(missing));
    }
    if (!scriptLocked.isEmpty()) {
      // ScriptsNotPaidUTxO (UTXO Sum 13): the script-locked collateral inputs (#102).
      throw new ValidationException(
          "script-locked collateral input(s) in tx " + id(tx),
          new ConwayApplyTxErr.ScriptsNotPaidUtxo(scriptLocked));
    }
    BigInteger returned = BigInteger.ZERO;
    if (collateral.returnOutput() != null) {
      returned =
          ExactCoinArithmetic.coin(
              collateral.returnOutput().value().coin(), "collateral return coin");
      collateral.returnOutput().value().multiAsset().addInto(collateralBalance, -1); // − return
    }
    Map<AssetId, BigInteger> nonAda = new HashMap<>();
    for (Map.Entry<AssetId, BigInteger> e : collateralBalance.entrySet()) {
      if (e.getValue().signum() != 0) {
        nonAda.put(e.getKey(), e.getValue());
      }
    }
    if (!nonAda.isEmpty()) {
      // ConwayUtxoPredFailure.CollateralContainsNonADA (UTXO Sum 15) carries the offending Value —
      // the non-ada collateral balance (coin part irrelevant here, it is the asset residue) (#102).
      Map.Entry<AssetId, BigInteger> any = nonAda.entrySet().iterator().next();
      throw new ValidationException(
          "collateral balance is not ada-only (net "
              + any.getValue()
              + " of "
              + any.getKey()
              + ") in tx "
              + id(tx),
          new ConwayApplyTxErr.NonAdaCollateral(0, new MultiAsset(nonAda)));
    }
    // NDC-5 (f): the collected balance is a SIGNED DeltaCoin upstream (collateral return above the
    // inputs is a negative balance, not a decoding error). It is rejected below by Part 5 as a
    // structured InsufficientCollateral; before, a guard threw a text reason with no structure.
    BigInteger collected = collateralIn.subtract(returned);
    // L2: gate on PRESENCE, not on the value being nonzero. Babbage Rules/Utxo.hs skips this
    // equality only for SNothing; an explicit SJust 0 must still equal the collected balance, and
    // a positive collected balance can satisfy the minimum-collateral percentage while the
    // declared total is zero — so the percentage check below does not cover this case.
    // The declared total is a Coin read unsigned (Word64): a value of 2^63 or more is held as
    // negative raw bits and must neither throw nor wrap, so it is compared as a BigInteger inside
    // this gate -- it can only differ from the collected balance, upstream's
    // IncorrectTotalCollateralField (Babbage/Rules/Utxo.hs:251, :310-315).
    if (collateral.totalPresent() && !collateralIn.equals(returned.add(u64(collateral.total())))) {
      // ConwayUtxoPredFailure.IncorrectTotalCollateralField (UTXO Sum 20): the computed collateral
      // balance (Σ inputs − return) does not match the body's declared total-collateral (#102).
      throw new ValidationException(
          "collateral not balanced (inputs "
              + collateralIn
              + " != return "
              + returned
              + " + total "
              + Long.toUnsignedString(collateral.total())
              + ") in tx "
              + id(tx),
          collected.bitLength() <= 63
              ? new ConwayApplyTxErr.IncorrectTotalCollateral(
                  collected.longValueExact(), collateral.total())
              : null);
    }
    // Part 5: collateral must cover fee * collateralPercentage% (Alonzo
    // validateInsufficientCollateral). Compared without division: collected * 100 >= fee * pct,
    // on the SIGNED balance, so a negative balance fails for every percentage (pct 0 included:
    // `bal * 100 >= 0` is false for bal < 0). No pparams = percentage 0.
    if (pparams != null && pparams.collateralPercentage() < 0) {
      throw new ValidationException("negative collateral percentage in tx " + id(tx));
    }
    long percentage = pparams == null ? 0 : pparams.collateralPercentage();
    // The declared fee is only read as a Coin when a percentage is charged (as before); pct 0
    // requires nothing but a non-negative balance.
    BigInteger requiredProduct =
        percentage > 0
            ? ExactCoinArithmetic.multiply(u64(tx.fee()), percentage, "collateral percentage")
            : BigInteger.ZERO;
    if (collected.signum() < 0
        || (percentage > 0
            && collected.multiply(BigInteger.valueOf(100)).compareTo(requiredProduct) < 0)) {
      // ConwayUtxoPredFailure.InsufficientCollateral (UTXO Sum 12): DeltaCoin balanceComputed
      // (the collateral collected) then Coin required (fee * collateralPercentage / 100, rounded
      // up — upstream rationalToCoinViaCeiling) (#102).
      BigInteger required =
          requiredProduct.add(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100));
      throw new ValidationException(
          "insufficient collateral: "
              + collected
              + " * 100 < fee "
              + Long.toUnsignedString(tx.fee())
              + " * "
              + percentage
              + "% in tx "
              + id(tx),
          // `collected` is a DeltaCoin — SIGNED on the wire (writeInt), so 63 bits is its true
          // bound; `required` is a Coin — unsigned uint64, so it takes the full 64 (T20/F10).
          collected.bitLength() <= 63 && required.bitLength() <= 64
              ? new ConwayApplyTxErr.InsufficientCollateral(
                  collected.longValueExact(), required.longValue())
              : null);
    }
  }

  /**
   * Apply a phase-2-failed (invalid) transaction. The script validation failed, so the regular
   * inputs/outputs are <em>not</em> applied; instead the collateral inputs are consumed and the
   * collateral return (if any) is produced at {@code TxIx = number of regular outputs} (Babbage
   * {@code collOuts}).
   *
   * <p>The rule family itself is {@link #requireCollateralRules}, run here <b>unconditionally</b>
   * rather than under upstream's {@code unless (null redeemers)} gate. That is verdict-equivalent,
   * not a divergence (BEAN-AR2-21 <b>refuted</b>): an {@code is_valid=false} transaction with empty
   * redeemers is rejected upstream anyway, one rule further down. At cardano-ledger 9edd1c66,
   * {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:201-222}:
   *
   * <pre>
   * babbageEvalScriptsTxInvalid stAnnTx = do
   *   …
   *   Alonzo.when2Phase $ whenFailureFree $
   *     forM_ scriptsWithContextEither $ \scriptsWithContext ->
   *       case evalPlutusScripts scriptsWithContext of
   *         Passes _ -> failBecause $ injectFailure $
   *           Alonzo.ValidationTagMismatch (tx ^. isValidTxL) Alonzo.PassedUnexpectedly
   * </pre>
   *
   * and with no Plutus script to run the case scrutinee is {@code Passes []}: {@code
   * evalPlutusScriptsWithLogs [] = mempty} ({@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:186}) with {@code instance Monoid
   * ScriptResult where mempty = Passes mempty} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:186-187}). A failing Plutus
   * script needs a redeemer, so a legitimately {@code is_valid=false} transaction always has
   * non-empty redeemers and upstream's gate is always satisfied for it; no ledger-valid block can
   * contain the redeemer-less case at all, and bean's unconditional enforcement therefore cannot
   * false-reject a followed block.
   */
  private void applyInvalid(ConwayBlockBody.BlockTransaction blockTx) {
    Transaction tx = blockTx.tx();
    Transaction.Collateral collateral = tx.collateral();
    requireCollateralRules(tx);
    witnesses.requireWitnesses(
        tx, blockTx.witnessSet(), collateral.inputs()); // collateral keys must sign
    // ISVALID-GAPS item 3: the rest of UTXOW, and UTXO's value conservation, also bind here, as
    // upstream runs UTXOW outside the is_valid split (cardano-ledger a8202cd7f3
    // Conway/Rules/Ledger.hs:444-455). ENFORCED by default since WS65 (2026-10-01, owner decision;
    // MonitoredRule.DEFAULT_ENFORCED); -Dcardano.bean.invalidTxRules.blockEnforce=false is the
    // kill-switch back to count-only. RV2 (2026-11-17) re-confirmed enforce as the owner default.
    blockMonitored(MonitoredRule.INVALID_TX_RULES, () -> requireInvalidTxUtxoRules(blockTx));
    for (Transaction.Input input : collateral.inputs()) {
      spend(input);
    }
    if (collateral.returnOutput() != null) {
      produce(
          new Transaction.Input(tx.txId(), tx.outputs().size()),
          entryOf(collateral.returnOutput()));
    }
  }

  /**
   * The size-dependent admission checks that bare {@link #applyTransaction} omits — the maximum tx
   * size and the minimum fee — for the mempool, which must not admit a transaction the network will
   * reject. {@code size} is the block-transaction size the min-fee rule is charged against (the
   * 3-element {@code [body, wits, is_valid]} form; see {@link
   * ConwayBlockBody.BlockTransaction#size()}). A no-op without protocol parameters.
   * Side-effect-free: it only validates, so call it <em>before</em> {@code applyTransaction}
   * mutates the UTxO.
   */
  public void requireFeeAndSize(Transaction tx, long size) {
    requireMaxTxSize(size);
    requireMinFee(tx, size, List.of());
  }

  /**
   * As above, pricing the transaction's declared execution units into the minimum fee (L-FEE).
   * <b>This is the overload an admission path must use.</b> The two-argument form above prices no
   * script term, so on a redeemer-bearing transaction it charges the minimum of a non-script
   * transaction of the same size — which the network does not accept.
   */
  public void requireFeeAndSize(Transaction tx, WitnessSet witnessSet, long size) {
    requireFeeAndSize(tx, witnessSet == null ? List.of() : witnessSet.redeemers(), size);
  }

  /**
   * As above, pricing {@code redeemers}. At W42 a hierarchy passes the top's redeemers plus every
   * sub-transaction's ({@code getTotalExUnits}). A null list prices no script term.
   */
  public void requireFeeAndSize(Transaction tx, List<WitnessSet.Redeemer> redeemers, long size) {
    requireMaxTxSize(size);
    requireMinFee(
        tx, size, redeemers == null ? List.of() : redeemers, totalReferenceScriptsSize(tx));
  }

  /**
   * R5-S1-005: {@link #requireFeeAndSize(Transaction, long)} over an already-measured
   * reference-script total, so a caller that already walked the reference inputs (the block path,
   * the mempool) does not walk them again inside the min-fee rule.
   */
  public void requireFeeAndSize(Transaction tx, long size, long refScriptsBytes) {
    requireMaxTxSize(size);
    requireMinFee(tx, size, List.of(), refScriptsBytes);
  }

  /**
   * R5-S1-005: {@link #requireFeeAndSize(Transaction, WitnessSet, long)} over an already-measured
   * reference-script total.
   */
  public void requireFeeAndSize(
      Transaction tx, WitnessSet witnessSet, long size, long refScriptsBytes) {
    requireFeeAndSize(
        tx, witnessSet == null ? List.of() : witnessSet.redeemers(), size, refScriptsBytes);
  }

  /**
   * R5-S1-005: {@link #requireFeeAndSize(Transaction, List, long)} over an already-measured
   * reference-script total.
   */
  public void requireFeeAndSize(
      Transaction tx, List<WitnessSet.Redeemer> redeemers, long size, long refScriptsBytes) {
    requireMaxTxSize(size);
    requireMinFee(tx, size, redeemers == null ? List.of() : redeemers, refScriptsBytes);
  }

  /**
   * Public validity-interval check for the mempool admission path (TX-4): {@code slot} must lie
   * within the transaction's {@code [invalid_before, invalid_hereafter)}. cardano-node's mempool
   * runs this against the current slot, so bean must too — otherwise it admits and diffuses expired
   * (or not-yet-valid) transactions the network rejects, which then sit in the mempool. A negative
   * {@code slot} means "unknown" and is a no-op. Side-effect-free: call before {@code
   * applyTransaction} mutates the UTxO.
   */
  public void requireValidityInterval(Transaction tx, long slot) {
    if (slot < 0) {
      return;
    }
    requireValidityInterval(tx, OptionalLong.of(slot));
  }

  private void requireMinFee(Transaction tx, long size, List<WitnessSet.Redeemer> redeemers) {
    requireMinFee(tx, size, redeemers, totalReferenceScriptsSize(tx));
  }

  /**
   * R5-S1-005: {@link #requireMinFee(Transaction, long, List)} over an already-measured
   * reference-script total, so a caller that already walked the reference inputs does not walk them
   * again.
   */
  void requireMinFee(
      Transaction tx, long size, List<WitnessSet.Redeemer> redeemers, long refScriptsBytes) {
    if (pparams == null) {
      return;
    }
    // ADR-08/ADR-18 exact arithmetic: a negative modeled min-fee scalar cannot be an on-chain
    // protocol parameter (both are uints on the wire), and `pparams.minFee` computes in `long`, so
    // one would silently produce a negative minimum every transaction clears. Reject it, exactly as
    // the sibling `collateralPercentage < 0` guard in requireCollateralRules does. Until the
    // BEAN-AR2-02 rework this was caught only incidentally, by the ExactCoinArithmetic.linear call
    // the collateral ratio used to make (Regression_adr08_adr18_exact_arithmetic
    // .invalidCollateralRejectsNegativeModeledProtocolScalars); that call now charges the DECLARED
    // fee, per upstream, so the guard belongs here — at the site that actually models min-fee.
    if (pparams.minFeeA() < 0 || pparams.minFeeB() < 0) {
      throw new ValidationException(
          "negative modeled min-fee scalar (minFeeA "
              + pparams.minFeeA()
              + ", minFeeB "
              + pparams.minFeeB()
              + ") for tx "
              + id(tx));
    }
    // L-FEE: totExUnits — the sum of the declared execution units over the transaction's
    // redeemers — is the base for txscriptfee. Accumulated as BigInteger so no redeemer population
    // can overflow the aggregate before it is priced, and left at zero when no witness set is
    // supplied (a caller with no redeemers to price).
    long memSum = 0L;
    long stepsSum = 0L;
    BigInteger totalMem = null;
    BigInteger totalSteps = null;
    if (redeemers != null) {
      for (WitnessSet.Redeemer redeemer : redeemers) {
        long m = redeemer.exUnitsMem();
        if (totalMem == null && m >= 0L && Long.MAX_VALUE - memSum >= m) {
          memSum += m;
        } else {
          if (totalMem == null) {
            totalMem = BigInteger.valueOf(memSum);
          }
          totalMem = totalMem.add(BigInteger.valueOf(m));
        }
        long st = redeemer.exUnitsSteps();
        if (totalSteps == null && st >= 0L && Long.MAX_VALUE - stepsSum >= st) {
          stepsSum += st;
        } else {
          if (totalSteps == null) {
            totalSteps = BigInteger.valueOf(stepsSum);
          }
          totalSteps = totalSteps.add(BigInteger.valueOf(st));
        }
      }
    }
    BigInteger exUnitsMem =
        totalMem != null ? totalMem : memSum == 0L ? BigInteger.ZERO : BigInteger.valueOf(memSum);
    BigInteger exUnitsSteps =
        totalSteps != null
            ? totalSteps
            : stepsSum == 0L ? BigInteger.ZERO : BigInteger.valueOf(stepsSum);
    // Fast path: with no reference scripts the tier term is exactly zero (floor(0 * price)), so
    // the minimum is A*size+B+scriptFee — all accumulated in long with exact (throwing)
    // arithmetic. Anything unrepresentable, or a fee below the long minimum, falls through to the
    // exact BigInteger path, which alone can throw. A null cost-per-byte takes the exact path,
    // which prices it at zero (HC28).
    if (refScriptsBytes == 0 && size >= 0 && pparams.minFeeRefScriptCostPerByte() != null) {
      long feeA = pparams.minFeeA();
      long feeB = pparams.minFeeB();
      if (feeA >= 0 && feeB >= 0 && tx.fee() >= 0) {
        try {
          long sizeFee = feeA == 0 ? feeB : Math.addExact(Math.multiplyExact(size, feeA), feeB);
          long total =
              Math.addExact(
                  sizeFee,
                  ProtocolParams.txScriptFeeLong(
                      exUnitsMem, exUnitsSteps, pparams.priceMem(), pparams.priceSteps()));
          if (tx.fee() >= total) {
            return;
          }
        } catch (ArithmeticException unrepresentable) {
          // Fall through to the exact path below.
        }
      }
    }
    // L-EXU: the comparison is made in the unbounded domain upstream's `Coin` (an `Integer`) uses.
    // Every term of the minimum is attacker-influenced and none is bounded by a rule that runs
    // earlier, so the `long` sum could both throw an uncaught ArithmeticException (the single-peer
    // follow wedge) and wrap NEGATIVE, in which case every transaction cleared the minimum. See
    // ProtocolParams.minFeeExact.
    BigInteger minFee = pparams.minFeeExact(size, refScriptsBytes, exUnitsMem, exUnitsSteps);
    if (u64(tx.fee()).compareTo(minFee) < 0) {
      // #42(B): carry the structured FeeTooSmallUTxO(minFee, theFee) so the N2C reject is a real
      // HardForkApplyTxErr the client can decode (the ledger order is expected-min then supplied).
      // The wire form is a uint coin, so a minimum that does not fit is reported saturated; the
      // text carries the exact value, and the verdict itself never depended on the narrowing.
      long reportedMinFee = minFee.min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact();
      throw new ValidationException(
          "fee " + tx.fee() + " below min-fee " + minFee + " for tx " + id(tx),
          new ConwayApplyTxErr.FeeTooSmall(reportedMinFee, tx.fee()));
    }
  }

  /**
   * RUL-03: Conway's cap on the total reference-script size a single transaction may pull in.
   *
   * <p>Upstream this is {@code ppMaxRefScriptSizePerTxG}, which <em>looks</em> like a protocol
   * parameter but is {@code L.to . const $ 200 * 1024} — a hardcoded 204 800 that governance cannot
   * change (catalogue FEE-37). Modelling it as a real pparam would be wrong for Conway.
   */
  public static final long MAX_REF_SCRIPT_SIZE_PER_TX = 200L * 1024L; // 204_800

  /**
   * RUL-03 ({@code ConwayTxRefScriptsSizeTooBig}) — CONSENSUS-CRITICAL. A transaction whose
   * resolved reference scripts exceed {@link #MAX_REF_SCRIPT_SIZE_PER_TX} is rejected by the
   * network; bean previously admitted, diffused and packed it, because {@link
   * #totalReferenceScriptsSize} fed only the min-fee surcharge and nothing ever compared it to a
   * bound ({@code grep -rn "204800\|204_800"} over every {@code src/main} returned nothing).
   *
   * <p>The comparison is {@code <=}, so a transaction measuring <em>exactly</em> 204 800 is
   * accepted — the rule decides acceptance at one byte, which is why the boundary is pinned by a
   * regression rather than left to inspection.
   *
   * <p>Two traps the measurement deliberately does not fall into, both from the catalogue:
   *
   * <ul>
   *   <li><b>No deduplication by script hash.</b> {@code txNonDistinctRefScriptsSize} dedupes by
   *       {@link Transaction.Input}, not by script. The same 100 kB script sitting on two UTxO
   *       entries counts 200 kB. The natural Java {@code Set<ScriptHash>} under-counts and would
   *       admit a transaction the network rejects (FEE-38).
   *   <li><b>{@code originalBytes}, not the re-serialised script.</b> {@link
   *       UtxoEntry#refScriptSize} already carries the original size, which differs for a script
   *       decoded from a non-canonical encoding.
   * </ul>
   *
   * <p>{@link #totalReferenceScriptsSize} already had both properties right, so this is a missing
   * comparison rather than missing machinery.
   *
   * <p>RUL-81: the bound is {@link #refScriptSizeCap()} — Conway's constant unless the parameter
   * set carries Dijkstra's governed {@code maxRefScriptSizePerTx}.
   */
  public void requireRefScriptSizeCap(Transaction tx) {
    requireRefScriptSizeCap(tx, totalReferenceScriptsSize(tx));
  }

  /**
   * R5-S1-005: {@link #requireRefScriptSizeCap(Transaction)} over an already-measured
   * reference-script total, so a caller that already walked the reference inputs does not walk them
   * again.
   */
  public void requireRefScriptSizeCap(Transaction tx, long refScriptsBytes) {
    requireRefScriptsWithinCap(refScriptsBytes, tx);
  }

  /** The Conway bootstrap phase ({@code hardforkConwayBootstrapPhase}: major == 9). */
  private static final int CONWAY_BOOTSTRAP_MAJOR = 9;

  /** The first Dijkstra protocol major ({@code Era.DIJKSTRA}). */
  private static final int DIJKSTRA_FIRST_MAJOR = 12;

  /**
   * {@code hardforkConwayDisallowDuplicatedVRFKeys} (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/Era.hs:262}: {@code pvMajor pv > natVersion @10}) — the first major at or above which
   * {@link #requirePoolVrfKeyNotDuplicated} binds.
   */
  private static final int VRF_DUPLICATE_DISALLOWED_MAJOR = 11;

  /** Use the treasury rule's block policy when an era delegate reuses admission rules. */
  public void setTreasuryBlockPath(boolean blockPath) {
    treasuryBlockPath = blockPath;
  }

  /** Current-treasury re-check for incremental revalidation and the pre-sign forge subset. */
  void recheckTreasuryValue(Transaction tx) {
    if (treasuryBlockPath) {
      blockMonitored(
          MonitoredRule.TREASURY_VALUE, () -> requireTreasuryValue(tx, OptionalLong.empty()));
    } else {
      requireTreasuryValue(tx, OptionalLong.empty());
    }
  }

  /** DRep-delegation re-check for incremental revalidation and the pre-sign forge subset. */
  void recheckWithdrawalsDelegated(Transaction tx) {
    requireWithdrawalsDelegated(tx);
  }

  /** Replay only the DRep-delegation overlay. Does not touch certificate state. */
  void replayDRepDelegationEffects(Transaction tx) {
    recordDRepDelegationEffects(tx);
  }

  /**
   * ISVALID-GAPS item 2: {@code ConwayWdrlNotDelegatedToDRep}. cardano-ledger {@code a8202cd7f3},
   * {@code Conway/Rules/Ledger.hs:390-398} and {@code :489-504}:
   *
   * <pre>{@code
   * unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)) $
   *   runTest $ validateWithdrawalsDelegated accounts tx     -- accounts BEFORE CERTS
   * ...
   * wdrlsKeyHashes = [kh | (ra, _) <- Map.toList wdrls, Just kh <- [credKeyHash $ ra ^. ...]]
   * isNotDRepDelegated kh = isNothing $ do
   *   accountState <- lookupAccountState (KeyHashObj kh) accounts
   *   accountState ^. dRepDelegationAccountStateL
   * }</pre>
   *
   * on the Phase2Valid arm only. So every KEY-hash withdrawal account must exist and carry a DRep
   * delegation; script accounts are exempt. It binds from protocol version 10 (9 is the bootstrap
   * phase) and is gone in Dijkstra ({@code Dijkstra/Rules/Ledger.hs:534}: "WdrlNotDelegatedToDRep
   * has been removed in Dijkstra"). It reads the accounts before this transaction's own
   * certificates, so delegating and withdrawing in one transaction fails, as upstream.
   *
   * <p>Not judged when no {@link DRepDelegationView} is wired.
   */
  private void requireWithdrawalsDelegated(Transaction tx) {
    // Upstream runs this at every Conway major but the bootstrap 9
    // (hardforkConwayBootstrapPhase is pvMajor == 9): on a Conway-born chain at major 8 the
    // rule binds, so the pre-Conway skip must read the judging era, not the enacted major.
    if (drepDelegations == null
        || effectiveMajor() < CONWAY_BOOTSTRAP_MAJOR
        || protocolMajor == CONWAY_BOOTSTRAP_MAJOR
        || protocolMajor >= DIJKSTRA_FIRST_MAJOR
        || tx.withdrawalEntries().isEmpty()) {
      return;
    }
    Set<Credential> judged = new HashSet<>();
    List<byte[]> notDelegated = new ArrayList<>();
    for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
      Credential staker = Addresses.rewardAccountCredential(w.rewardAccount());
      if (staker == null || staker.isScript() || !judged.add(staker)) {
        continue; // credKeyHash is Nothing for a script; a malformed account has no key hash
      }
      Boolean effect = drepDelegationEffects.get(staker);
      boolean delegated =
          effect != null
              ? effect
              : drepDelegatorIndex != null && drepDelegatorIndex.cleared(staker)
                  ? false
                  : drepDelegations.isDRepDelegated(staker);
      if (!delegated) {
        notDelegated.add(staker.hash());
      }
    }
    noteJudged(MonitoredRule.WITHDRAWALS_DELEGATED);
    if (!notDelegated.isEmpty()) {
      // WS64 item 1: name the offending credential(s) (the "declared" side) instead of only a
      // count — a count alone cannot be cross-checked against the chain/Koios.
      List<String> notDelegatedHex = new ArrayList<>(notDelegated.size());
      for (byte[] hash : notDelegated) {
        notDelegatedHex.add(HEX.formatHex(hash));
      }
      throw new ValidationException(
          notDelegated.size()
              + " withdrawal account(s) with a key-hash credential not delegated to a DRep"
              + " (ConwayWdrlNotDelegatedToDRep) in tx "
              + id(tx)
              + ": "
              + notDelegatedHex,
          new ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep(notDelegated));
    }
  }

  /**
   * NDC-11: judge the withdrawal drain rule after a delegation refusal and collect its structured
   * failure alongside the primary one. The drain check is a pure read of the transaction and the
   * account facts the delegation rule already read, so judging it changes no state. When the drain
   * rule passes, the primary refusal stands alone.
   */
  private ValidationException withDrainSecondary(
      ValidationException primary, Transaction tx, WitnessSet witnessSet) {
    try {
      requireWithdrawals(tx, withdrawalRuleFor(tx, witnessSet));
    } catch (ValidationException drainFailure) {
      return primary.withAdditionalStructuredErrors(drainFailure.allStructuredErrors());
    }
    return primary;
  }

  /**
   * ISVALID-GAPS item 1: {@code ConwayTreasuryValueMismatch}. cardano-ledger {@code a8202cd7f3},
   * {@code Conway/Rules/Ledger.hs:458-470}:
   *
   * <pre>{@code
   * validateTreasuryValue txBody actualTreasuryValue =
   *   case txBody ^. currentTreasuryValueTxBodyL of
   *     SNothing -> pure ()
   *     SJust submittedTreasuryValue ->
   *       failureUnless (submittedTreasuryValue == actualTreasuryValue) $
   *         ConwayTreasuryValueMismatch (Mismatch submitted actual)
   * }</pre>
   *
   * run on the Phase2Valid arm only ({@code :379}; Dijkstra {@code :421}) against {@code
   * chainAccountState ^. casTreasuryL}. That treasury changes only at an epoch boundary: donations
   * wait in {@code utxosDonation} until the EPOCH rule moves them.
   *
   * <p>When the treasury is not known — no {@link TreasuryView} wired, no slot-to-epoch map for a
   * block's slot, or a view that does not hold the treasury of the epoch asked for — the
   * declaration cannot be compared. G3: an admission validator ({@link #enforceRegistrationRules}:
   * the mempool and the forge re-check) refuses it, so a declaration nobody compared is neither
   * admitted nor forged; the mempool re-judges a later submission once the treasury is known. Chain
   * data is left unjudged there: bean's ledger state crosses a boundary only while it applies the
   * first block of the new epoch, so while that block is validated without a boundary view the
   * state still holds the old epoch's treasury, and a gap in bean's own record must not refuse a
   * block the network accepted.
   *
   * @param slot the block's slot, or empty at admission (then the current treasury is used)
   */
  private void requireTreasuryValue(Transaction tx, OptionalLong slot) {
    if (!tx.currentTreasuryValuePresent()) {
      return; // SNothing
    }
    if (treasury == null) {
      requireTreasuryKnownForAdmission(tx);
      return; // no treasury wired
    }
    // The declared value is the raw bits of a Word64 (2^63 or more reads negative): equality with
    // the actual treasury (always far below 2^63) is a bit comparison, and it is printed unsigned.
    long declared = tx.currentTreasuryValue();
    long epoch = -1;
    if (slot.isPresent()) {
      if (epochOfSlot == null) {
        requireTreasuryKnownForAdmission(tx);
        return; // the block's epoch is unknown, so its treasury is too
      }
      epoch = epochOfSlot.applyAsLong(slot.getAsLong());
    }
    OptionalLong actual = treasury.treasuryInEpoch(epoch);
    if (actual.isEmpty()) {
      requireTreasuryKnownForAdmission(tx);
      return; // the view does not hold that epoch's treasury
    }
    noteJudged(MonitoredRule.TREASURY_VALUE);
    if (actual.getAsLong() != declared) {
      throw new ValidationException(
          "current_treasury_value "
              + Long.toUnsignedString(declared)
              + " != the ledger treasury "
              + actual.getAsLong()
              + " (ConwayTreasuryValueMismatch) in tx "
              + id(tx),
          new ConwayApplyTxErr.TreasuryValueMismatch(actual.getAsLong(), declared));
    }
  }

  /**
   * G3: an admission validator does not admit a {@code current_treasury_value} it could not compare
   * ({@code ConwayTreasuryValueMismatch} unjudged). Inert on chain data; see {@link
   * #requireTreasuryValue}.
   */
  private void requireTreasuryKnownForAdmission(Transaction tx) {
    if (registrationRules) {
      throw new ValidationException(
          "treasury unknown: ConwayTreasuryValueMismatch cannot be checked for"
              + " current_treasury_value "
              + Long.toUnsignedString(tx.currentTreasuryValue())
              + " in tx "
              + id(tx)
              + " (G3, fail-closed admission)");
    }
  }

  /**
   * D-POP: the tag-19 rule ({@link LeiosKeyRegistrationRule}), with this validator's own verifier
   * or else the process-wide installed one.
   *
   * <p>The registration half ({@code StakePoolNotRegisteredOnKeyPOOL}) runs on the ADMISSION path
   * only, and only when a {@link CertState} is wired: admission judges against the parent state. On
   * the block path this validator's cert state is optional and pass-local, and judging registration
   * against an absent or partial one would reject canonical blocks — there only the proof is
   * judged. Gate B, which requires live certificate state, runs both.
   */
  private void requireLeiosKeyRegistrations(Transaction tx, boolean admission) {
    if (tx.certificates().certs().isEmpty()) {
      return;
    }
    LeiosKeyRegistrationRule.require(
        tx,
        admission && certState != null ? certState::isPoolRegistered : null,
        leiosPopVerifier != null ? leiosPopVerifier : LeiosKeyRegistrationRule.installed());
  }

  /**
   * RUL-81: the per-transaction reference-script cap in force — the parameter set's governed {@code
   * maxRefScriptSizePerTx} when its served array carries one (Dijkstra), else Conway's {@link
   * #MAX_REF_SCRIPT_SIZE_PER_TX}. See {@link ProtocolParams#refScriptSizeCapPerTx()}.
   */
  private long refScriptSizeCap() {
    return pparams == null ? MAX_REF_SCRIPT_SIZE_PER_TX : pparams.refScriptSizeCapPerTx();
  }

  /**
   * {@code txNonDistinctRefScriptsSize} of {@code tx} against this validator's UTxO — the measure
   * the reference-script cap and the min-fee surcharge are both taken over. Public so the Dijkstra
   * hierarchy driver can sum it across levels ({@code batchNonDistinctRefScriptsSize}, RUL-81),
   * each level measured by the validator that holds that level's resolved inputs.
   */
  public long referenceScriptsSize(Transaction tx) {
    return totalReferenceScriptsSize(tx);
  }

  /**
   * Compare an already-measured reference-script total against the cap in force ({@code <=}
   * accepts), reporting {@code RefScriptsSizeTooBig(measured, cap)} against {@code tx}. The
   * Dijkstra hierarchy driver calls this with the whole batch's total (RUL-81); every other path
   * reaches it through {@link #requireRefScriptSizeCap} with one transaction's.
   */
  public void requireRefScriptsWithinCap(long measured, Transaction tx) {
    long cap = refScriptSizeCap();
    if (measured > cap) {
      throw new ValidationException(
          "reference scripts total "
              + measured
              + " bytes, above the "
              + cap
              + "-byte per-transaction cap, for tx "
              + id(tx),
          new ConwayApplyTxErr.RefScriptsSizeTooBig(measured, cap));
    }
  }

  /** The reference-script size of the UTxO entry at {@code in}; an unresolved input is 0. */
  private long refScriptSizeOf(Transaction.Input in) {
    UtxoEntry e = utxo.get(in);
    return e == null ? 0 : e.refScriptSize();
  }

  /**
   * TX-3: the total {@code originalBytes} size of the reference scripts on the resolved outputs of
   * this tx's spending inputs ∪ reference inputs — the base for the Conway reference-script min-fee
   * surcharge (cardano-ledger {@code txNonDistinctRefScriptsSize}). Each {@link Transaction.Input}
   * in the union is counted once; an input not in the UTxO (a missing reference input — a separate
   * validation concern) contributes nothing. Previously always 0 because {@link UtxoEntry} carried
   * no reference-script size, so bean under-charged a script-referencing tx the node rejects.
   */
  private long totalReferenceScriptsSize(Transaction tx) {
    return nonDistinctRefScriptsSize(tx, this::refScriptSizeOf);
  }

  /**
   * {@code txNonDistinctRefScriptsSize} (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/UTxO.hs:166-170}): the reference scripts on {@code referenceInputs ∪ inputs}, resolved
   * through {@code lookup}, each input counted once and each script as often as it appears.
   */
  private static long nonDistinctRefScriptsSize(
      Transaction tx, java.util.function.ToLongFunction<Transaction.Input> sizeOf) {
    long total = 0;
    Set<Transaction.Input> counted = new HashSet<>();
    for (List<Transaction.Input> group : List.of(tx.inputs(), tx.referenceInputs())) {
      for (Transaction.Input in : group) {
        if (counted.add(in)) {
          total += sizeOf.applyAsLong(in);
        }
      }
    }
    return total;
  }

  /**
   * ISVALID-GAPS item 4: Conway's cap on the reference scripts one block resolves. Upstream's
   * {@code ppMaxRefScriptSizePerBlockG} is {@code L.to . const $ 1024 * 1024} ({@code
   * Conway/PParams.hs:983}): a constant, not a governed parameter.
   */
  public static final long MAX_REF_SCRIPT_SIZE_PER_BLOCK = 1024L * 1024L;

  /**
   * ISVALID-GAPS item 4: {@code BodyRefScriptsSizeTooBig}, the block-level reference-script cap.
   * Call it once per block, <b>before</b> any of the block's transactions is applied: upstream's
   * {@code conwayBbodyTransition} runs before LEDGERS, against the block's parent UTxO, which is
   * what this validator holds at that point. Monitor-only ({@link
   * MonitoredRule#REF_SCRIPT_BLOCK_CAP}).
   *
   * <p>Dijkstra reuses the check with the governed {@code maxRefScriptSizePerBlock} (update key 34;
   * {@code Dijkstra/Rules/Bbody.hs:372}, the same at the w38 ledger pin {@code d93c6546}), read
   * from {@link ProtocolParams#refScriptSizeCapPerBlock()} as the forge budget reads it ({@link
   * #refScriptSizeCapPerBlock(int, ProtocolParams)}). The count is over the ranking block's own
   * transactions ({@code txSeqBlockBodyL}): sub-transactions and endorser-block transactions are
   * not in it. With no parameters there is no Dijkstra cap to judge against, so the block is not
   * judged, the posture this validator takes for every parameter-dependent rule. A transaction
   * neither decoder reads cannot be measured and adds nothing; a Dijkstra raw-parts transaction the
   * level projection claims is measured at its top level (see {@link #checkBlockRefScriptSize(List,
   * TxLevelProjection)}).
   */
  public void checkBlockRefScriptSize(List<ConwayBlockBody.BlockTransaction> txs) {
    checkBlockRefScriptSize(txs, TxLevelProjection.active());
  }

  /**
   * As {@link #checkBlockRefScriptSize(List)}, projecting a Dijkstra block's raw-parts transactions
   * through {@code levels}: a transaction the Conway decoder refused ({@code !decoded()}) but that
   * era's decoder reads still resolves its top-level inputs and reference inputs, and still grows
   * the block UTxO with its top-level outputs (valid) or collateral return (invalid) — exactly as
   * {@code Bbody.hs:371-384} threads the top-level {@code txouts} / {@code collOuts}.
   */
  public void checkBlockRefScriptSize(
      List<ConwayBlockBody.BlockTransaction> txs, TxLevelProjection levels) {
    // WB-11: the gate is era-aware — upstream runs the check on every Conway block, whatever the
    // enacted major is. The Dijkstra flag and the tally counting below stay on the enacted major
    // (a Dijkstra birth needs the Dijkstra ledger, so floor 12 never meets a Conway state).
    if (effectiveMajor() < CONWAY_BOOTSTRAP_MAJOR) {
      return;
    }
    boolean dijkstra = protocolMajor >= DIJKSTRA_FIRST_MAJOR;
    if (dijkstra && pparams == null) {
      return;
    }
    long cap = dijkstra ? pparams.refScriptSizeCapPerBlock() : MAX_REF_SCRIPT_SIZE_PER_BLOCK;
    long total = totalRefScriptSizeInBlock(protocolMajor, txs, utxo::get, levels);
    noteJudged(MonitoredRule.REF_SCRIPT_BLOCK_CAP);
    blockMonitored(
        MonitoredRule.REF_SCRIPT_BLOCK_CAP,
        () -> {
          if (total > cap) {
            throw new ValidationException(
                "the block's transactions resolve "
                    + total
                    + " bytes of reference scripts, above the "
                    + cap
                    + "-byte per-block cap (BodyRefScriptsSizeTooBig)");
          }
        });
  }

  /**
   * {@code totalRefScriptSizeInBlock} (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Bbody.hs:366-379}). Every transaction counts, chain-invalid ones included. Up to
   * protocol version 10 each is measured against the parent UTxO alone, so an output created
   * earlier in the block resolves to nothing. From 11 the UTxO grows as the block goes: a valid
   * transaction adds its outputs, an invalid one its collateral return, and nothing is removed
   * ({@code Map.union}, left-biased, so the parent's entry wins).
   */
  static long totalRefScriptSizeInBlock(
      int protocolMajor,
      List<ConwayBlockBody.BlockTransaction> txs,
      java.util.function.Function<Transaction.Input, UtxoEntry> parent) {
    return totalRefScriptSizeInBlock(protocolMajor, txs, parent, TxLevelProjection.active());
  }

  /**
   * As {@link #checkBlockRefScriptSize(List, TxLevelProjection)}, the shared sum: decoded
   * transactions tally as before; a raw-parts transaction ({@code !decoded()}) the projection
   * {@link TxLevelProjection#claimsRawParts claims} is tallied at its top level ({@code
   * Bbody.hs:371-384} sums over the block's top-level transaction sequence), so its reference
   * scripts count and its outputs (valid) or collateral return (invalid) resolve for the
   * transactions after it. A raw-parts transaction the projection does not claim, or whose levels
   * do not project, still adds nothing.
   */
  static long totalRefScriptSizeInBlock(
      int protocolMajor,
      List<ConwayBlockBody.BlockTransaction> txs,
      java.util.function.Function<Transaction.Input, UtxoEntry> parent,
      TxLevelProjection levels) {
    BlockRefScriptTally tally = new BlockRefScriptTally(protocolMajor, parent);
    TxLevelProjection projection = levels != null ? levels : TxLevelProjection.active();
    for (ConwayBlockBody.BlockTransaction bt : txs) {
      if (bt.decoded()) {
        tally.add(bt.tx(), bt.valid());
      } else if (bt.bodyBytes() != null
          && projection.claimsRawParts(bt.bodyBytes(), bt.witnessBytes())) {
        List<TxLevelProjection.TxLevel> projected;
        try {
          projected = projection.levelsOf(bt.bodyBytes());
        } catch (RuntimeException malformed) {
          // A body the projection will not fold cannot be measured — counted as nothing, exactly
          // as an undecodable transaction is.
          continue;
        }
        if (!projected.isEmpty()) {
          tally.add(projected.get(projected.size() - 1).conway(), bt.valid());
        }
      }
    }
    return tally.total();
  }

  /**
   * FORGE-REFSCRIPT-BUDGET: the per-block reference-script cap a block forged at {@code
   * protocolMajor} under {@code pparams} must respect. Before Conway (major below 9) there is no
   * such rule, so the cap is {@link Long#MAX_VALUE}. From Conway it is {@link
   * ProtocolParams#refScriptSizeCapPerBlock()}: Conway's constant 1 MiB, or Dijkstra's governed
   * {@code maxRefScriptSizePerBlock} when the parameter set carries one. Dijkstra's BBODY reuses
   * Conway's {@code validateBodyRefScriptsSizeTooBig} with that parameter ({@code
   * Dijkstra/Rules/Bbody.hs:372}).
   */
  public static long refScriptSizeCapPerBlock(int protocolMajor, ProtocolParams pparams) {
    if (protocolMajor < CONWAY_BOOTSTRAP_MAJOR) {
      return Long.MAX_VALUE;
    }
    return pparams == null ? MAX_REF_SCRIPT_SIZE_PER_BLOCK : pparams.refScriptSizeCapPerBlock();
  }

  /**
   * The running {@link #totalRefScriptSizeInBlock} over a block's transactions in order, so the
   * forge can stop packing before the cap and the block rule can sum a whole body with the same
   * code. Up to protocol version 10 every transaction is measured against the parent UTxO alone;
   * from 11 {@link #add} also makes the transaction's outputs (valid) or collateral return
   * (invalid) resolvable for the transactions after it, the parent's entry winning.
   */
  public static final class BlockRefScriptTally {
    private final boolean accumulate;
    private final java.util.function.Function<Transaction.Input, UtxoEntry> parent;
    // Only the reference-script size of each in-block output is ever read back, so the overlay
    // keeps that, not a whole UtxoEntry built by entryOf (address decode, credentials, datum).
    private final Map<Transaction.Input, Long> added = new HashMap<>();
    private long total;

    public BlockRefScriptTally(
        int protocolMajor, java.util.function.Function<Transaction.Input, UtxoEntry> parent) {
      this.accumulate = protocolMajor > 10;
      this.parent = java.util.Objects.requireNonNull(parent, "parent");
    }

    private long resolveSize(Transaction.Input in) {
      UtxoEntry e = parent.apply(in);
      if (e != null) {
        return e.refScriptSize();
      }
      Long a = accumulate ? added.get(in) : null;
      return a == null ? 0 : a;
    }

    /** What {@code tx} would add to the total if it came next; changes nothing. */
    public long sizeOf(Transaction tx) {
      return nonDistinctRefScriptsSize(tx, this::resolveSize);
    }

    /**
     * A transaction id as a hash key: {@link Transaction#txId()} is a byte array, which has
     * identity equality.
     */
    public record TxIdKey(byte[] bytes) {
      public TxIdKey {
        bytes = bytes.clone();
      }

      @Override
      public boolean equals(Object o) {
        return o instanceof TxIdKey k && java.util.Arrays.equals(bytes, k.bytes);
      }

      @Override
      public int hashCode() {
        return java.util.Arrays.hashCode(bytes);
      }
    }

    /**
     * As {@link #sizeOf(Transaction)}, through a memo of the sizes that do not depend on this
     * tally's state: a transaction whose every input and reference input resolved through the
     * <em>parent</em> lookup with a non-null entry measures the same in any tally over the same
     * parent, since {@code resolve} consults the parent first and the in-block map only on a miss.
     * Such a size is looked up in, and recorded into, {@code parentOnlyMemo}; any other size is
     * computed fresh and never recorded. The memo must be used with one parent lookup only.
     */
    public long sizeOf(Transaction tx, Map<TxIdKey, Long> parentOnlyMemo) {
      TxIdKey key = new TxIdKey(tx.txId());
      Long hit = parentOnlyMemo.get(key);
      if (hit != null) {
        return hit;
      }
      boolean[] parentOnly = {true};
      long size =
          nonDistinctRefScriptsSize(
              tx,
              in -> {
                UtxoEntry e = parent.apply(in);
                if (e != null) {
                  return e.refScriptSize();
                }
                parentOnly[0] = false;
                Long a = accumulate ? added.get(in) : null;
                return a == null ? 0 : a;
              });
      if (parentOnly[0]) {
        parentOnlyMemo.put(key, size);
      }
      return size;
    }

    /**
     * As {@link #sizeOf(Transaction, Map)}, additionally reading and recording the transaction's
     * {@link TxForgeFacts} parent-only reference-script fact. A fact measured on {@code
     * baseIdentity} (this tally's parent, compared by identity) at {@code generation} answers
     * without a single lookup; a size computed here that resolved every distinct input through the
     * parent is recorded under the same pair. A size that touched an unresolved input is neither
     * read from nor written to the facts, so "unavailable" is never cached as 0. {@code generation}
     * must have been read before this walk began (see {@link Mempool#forgeFactsGeneration()}).
     */
    public long sizeOf(
        Transaction tx,
        Map<TxIdKey, Long> parentOnlyMemo,
        TxForgeFacts facts,
        Object baseIdentity,
        long generation) {
      long cached = facts.parentOnlyRefScriptSize(baseIdentity, generation);
      if (cached >= 0) {
        return cached;
      }
      TxIdKey key = new TxIdKey(tx.txId());
      Long hit = parentOnlyMemo.get(key);
      if (hit != null) {
        facts.rememberParentOnlyRefScriptSize(baseIdentity, generation, hit);
        return hit;
      }
      boolean[] parentOnly = {true};
      long size =
          nonDistinctRefScriptsSize(
              tx,
              in -> {
                UtxoEntry e = parent.apply(in);
                if (e != null) {
                  return e.refScriptSize();
                }
                parentOnly[0] = false;
                Long a = accumulate ? added.get(in) : null;
                return a == null ? 0 : a;
              });
      if (parentOnly[0]) {
        parentOnlyMemo.put(key, size);
        facts.rememberParentOnlyRefScriptSize(baseIdentity, generation, size);
      }
      return size;
    }

    /** Append {@code tx} (with its {@code is_valid} flag) to the block; returns the new total. */
    public long add(Transaction tx, boolean valid) {
      return add(tx, valid, sizeOf(tx));
    }

    /**
     * Append {@code tx} with the {@code size} the caller just got from {@link #sizeOf} (or the
     * memoised overload) against this same tally state, with no {@code add} in between; returns the
     * new total.
     */
    public long add(Transaction tx, boolean valid, long size) {
      total += size;
      if (accumulate) {
        if (valid) {
          for (int i = 0; i < tx.outputs().size(); i++) {
            added.putIfAbsent(
                new Transaction.Input(tx.txId(), i), (long) tx.outputs().get(i).refScriptSize());
          }
        } else if (tx.collateral().returnOutput() != null) {
          added.putIfAbsent(
              new Transaction.Input(tx.txId(), tx.outputs().size()),
              (long) tx.collateral().returnOutput().refScriptSize());
        }
      }
      return total;
    }

    /** The reference-script bytes of every transaction added so far. */
    public long total() {
      return total;
    }
  }

  /**
   * Each output must hold at least the minimum coin for its serialized size: {@code coin >= (160 +
   * serializedSize) * coinsPerUTxOByte}. Skipped without protocol parameters (the bare test path).
   *
   * <p><b>The collateral return is one of those outputs.</b> Upstream tests {@code
   * allSizedOutputsTxBodyF}, the body's outputs followed by its collateral return (cardano-ledger
   * {@code a8202cd7f3}, {@code Babbage/Rules/Utxo.hs:399-400}; {@code
   * allSizedOutputsBabbageTxBodyF}, {@code Babbage/TxBody.hs:241-249}), whether or not the
   * transaction has redeemers and on both sides of the is_valid split. The return is priced by its
   * own transmitted bytes, as the outputs are: body key 16 is a {@code Sized (TxOut era)} ({@code
   * Conway/TxBody.hs:128, 234}).
   *
   * <p><b>The wire size is the right size here</b> — unlike {@link #requireValueSize} below, which
   * really does have to re-encode. BEAN-AR2-03 claimed the opposite (that the node charges a
   * canonical re-serialization, making bean's minimum too large); it is refuted at cardano-ledger
   * 9edd1c66. Upstream charges {@code babbageMinUTxOValue pp sizedTxOut = Coin $ (constantOverhead
   * + sizedSize sizedTxOut) * cpb} ({@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:665-689}, wired in via {@code
   * validateOutputTooSmallUTxO}'s {@code getMinCoinSizedTxOut}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:303-311}), and for a transaction
   * that arrived on the wire that {@code sizedSize} is the <em>transmitted byte span</em>:
   *
   * <pre>
   * decodeSized decoder = do
   *   Annotated v (ByteSpan start end) &lt;- annotatedDecoder decoder
   *   pure $! Sized v $! end - start
   * </pre>
   *
   * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Sized.hs}), which is the
   * {@code DecCBOR (Sized a)} instance the Conway TxBody's {@code outputs} field uses ({@code
   * bodyFields 1 = field (\x tx -> tx {ctbrOutputs = x}) From} over {@code StrictSeq (Sized (TxOut
   * era))}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:127, 191}). The
   * re-serializing {@code mkSized} is used only by the {@code outputsTxBodyL} <em>setter</em>, i.e.
   * when Haskell code builds or edits a body — and {@code Sized.hs} says so explicitly: "CBOR
   * serialization is not canonical, therefore it is *NOT* a requirement that this property holds:
   * {@code sizedSize (mkSized a) === sizedSize (unsafeDeserialize (serialize a) :: a)}". So {@link
   * Transaction.Output#serializedSize()} — {@code raw.length} of the output's own wire item, see
   * {@code ConwayOutputCodec.decodeSizedOutput} — is exactly what the node charges. Re-encoding
   * here would <em>introduce</em> the reject-valid window, not close one.
   */
  void requireMinUtxo(Transaction tx) {
    if (pparams == null || pparams.coinsPerUtxoByte() == 0) {
      return;
    }
    for (Transaction.Output output : tx.outputs()) {
      requireMinUtxo(tx, output, "output");
    }
    if (tx.collateral().returnOutput() != null) {
      requireMinUtxo(tx, tx.collateral().returnOutput(), "collateral return");
    }
  }

  /**
   * One member of {@code allSizedOutputs} against its minimum coin (see above). Both sides are
   * unsigned {@code Word64} compared exactly: the price is one even with bit 63 set, the product is
   * one even past {@code Long.MAX_VALUE}, and an output coin with bit 63 set outranks a small
   * minimum. The structured minimum narrows only when it fits 64 bits ({@code -1} past that, the
   * raw bits no coin can carry).
   */
  private void requireMinUtxo(Transaction tx, Transaction.Output output, String what) {
    // Primitive fast path: when (160 + size) * price fits a signed long, the unsigned coin
    // comparison needs no BigInteger arithmetic. Only an early pass — a failure still falls
    // through to the exact path below so the reported minimum is unchanged.
    long price = pparams.coinsPerUtxoByte();
    long size = output.serializedSize();
    if (price >= 0 && size >= 0 && size <= Long.MAX_VALUE - 160L) {
      long sizedBytes = 160L + size;
      if (price <= Long.MAX_VALUE / sizedBytes) {
        long minCoin = sizedBytes * price;
        if (Long.compareUnsigned(output.value().coin(), minCoin) >= 0) {
          return;
        }
      }
    }
    BigInteger minCoinExact = pparams.minUtxoExact(output.serializedSize());
    BigInteger outCoinExact = ProtocolParams.unsignedWord64(output.value().coin());
    if (outCoinExact.compareTo(minCoinExact) < 0) {
      // BabbageOutputTooSmallUTxO (UTXO Sum 21): the offending output + its minimum required
      // value (#102).
      long minCoinReported = minCoinExact.bitLength() <= 64 ? minCoinExact.longValue() : -1L;
      throw new ValidationException(
          what + " below min-UTxO (" + outCoinExact + " < " + minCoinExact + ") in tx " + id(tx),
          new ConwayApplyTxErr.BabbageOutputTooSmall(
              List.of(
                  new ConwayApplyTxErr.BabbageOutputTooSmall.Entry(
                      structuredOutput(output), minCoinReported))));
    }
  }

  /**
   * TX-8: no output's <em>value</em> may serialize to more than {@code maxValueSize} bytes
   * (cardano-ledger {@code Alonzo.validateOutputTooBigUTxO}: {@code BSL.length (serialize v) >
   * maxValSize} fails). A no-op without the parameter (0).
   *
   * <p>Node measures the <em>canonically re-serialized</em> value. We use the value's recorded wire
   * size ({@code valueSize}) only as a fast lower bound: a non-canonical encoding is never
   * <em>shorter</em> than canonical, so {@code valueSize <= maxValueSize} guarantees the canonical
   * size is too, and no re-encode is needed (the common path). Only when the wire form exceeds the
   * limit do we re-encode the value with {@link MaryValueEncoder} (byte-identical to the reference)
   * and compare the exact canonical size — so a value that is within the limit canonically but was
   * padded over it on the wire is correctly <em>accepted</em>, matching node. This closes the prior
   * over-reject gap.
   *
   * <p><b>The collateral return is one of those outputs</b>, as for {@link #requireMinUtxo}: from
   * Babbage on the rule is run over {@code fmap sizedValue allSizedOutputs}, the body's outputs
   * followed by its collateral return ({@code a8202cd7f3}, {@code Babbage/Rules/Utxo.hs:399-404};
   * {@code Babbage/TxBody.hs:241-249}; the test, {@code Alonzo/Rules/Utxo.hs:425-444}), whether or
   * not the transaction has redeemers and on both sides of the is_valid split.
   */
  void requireValueSize(Transaction tx) {
    if (pparams == null || (!pparams.maxValSizePresent() && pparams.maxValSize() <= 0)) {
      return;
    }
    for (Transaction.Output output : tx.outputs()) {
      requireValueSize(tx, output, "output");
    }
    if (tx.collateral().returnOutput() != null) {
      requireValueSize(tx, tx.collateral().returnOutput(), "collateral return");
    }
  }

  /** One member of {@code allSizedOutputs} against {@code maxValSize} (see above). */
  private void requireValueSize(Transaction tx, Transaction.Output output, String what) {
    // Fast path: wire size >= canonical size, so within-limit on the wire => within-limit
    // canonically.
    if (output.valueSize() <= pparams.maxValSize()) {
      return;
    }
    // Boundary: the wire form is over the limit; measure the exact canonical size node would use.
    int canonical = MaryValueEncoder.encodedSize(output.value());
    if (canonical > pparams.maxValSize()) {
      // OutputTooBigUTxO (UTXO Sum 11): the offending output (#102).
      throw new ValidationException(
          what
              + " value "
              + canonical
              + " bytes (canonical) exceeds maxValueSize "
              + pparams.maxValSize()
              + " (OutputTooBigUTxO) in tx "
              + id(tx),
          // CN88: (serialised value size, pp maxValueSize, TxOut) (Alonzo/Rules/Utxo.hs:442-443).
          new ConwayApplyTxErr.OutputTooBig(
              List.of(
                  new ConwayApplyTxErr.OutputTooBig.Output(
                      output.addressReadOnly(),
                      output.value().coin(),
                      output.value().multiAsset(),
                      canonical,
                      pparams.maxValSize()))));
    }
  }

  /**
   * TX-8: the number of collateral inputs may not exceed {@code maxCollateralInputs}
   * (cardano-ledger {@code TooManyCollateralInputs}). A no-op without the parameter or when the tx
   * pledges no collateral.
   */
  void requireCollateralInputs(Transaction tx) {
    if (pparams == null || pparams.maxCollateralInputs() <= 0) {
      return;
    }
    int n = tx.collateral().inputs().size();
    if (n > pparams.maxCollateralInputs()) {
      // TooManyCollateralInputs (UTXO Sum 18): Mismatch Word16 → [maximum, counted] (#102).
      throw new ValidationException(
          "too many collateral inputs ("
              + n
              + " > "
              + pparams.maxCollateralInputs()
              + ", TooManyCollateralInputs) in tx "
              + id(tx),
          new ConwayApplyTxErr.TooManyCollateralInputs(pparams.maxCollateralInputs(), n));
    }
  }

  /**
   * TX-8: the transaction's total declared execution units (summed over its redeemers) may not
   * exceed {@code maxTxExUnits} in either dimension (cardano-ledger {@code ExUnitsTooBigUTxO}). A
   * no-op without the parameter or for a tx with no redeemers (the common, non-Plutus case).
   *
   * <p>Public for the mempool admission path (LED-1 / C2 / POOL-02): the mempool must enforce this
   * cheap cap <em>before</em> it runs phase-2 evaluation, because phase-2 evaluates each redeemer
   * within its <em>attacker-declared</em> {@code ExBudget}, unclamped — so a tx declaring {@code
   * exUnitsSteps=2^63} with a non-terminating script would spin in the CEK. The block path already
   * orders {@link #requireExUnits} before {@code evaluatePhase2} (see {@link
   * #applyBlockTransaction}); this method lets the mempool mirror that ordering. Side-effect-free
   * (it only validates), like the sibling public {@link #requireFeeAndSize}/{@link
   * #requireValidityInterval} admission checks.
   *
   * <p>A21: {@code maxTxExUnits} is a pair of 64-bit unsigned words (an {@code ExUnits} of {@code
   * Natural}s within {@code maxBound @Word64}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:120-130} at {@code a8202cd7f3},
   * {@code :115-125} at {@code cardano-ledger-conway-1.22.1.0}); one at or above {@code 2^63} is a
   * negative {@code long} here and is compared unsigned, as the ledger compares {@code totExUnits}
   * with it point-wise as {@code Natural}s ({@code Alonzo/Rules/Utxo.hs:472-479}, {@code
   * ExUnits.hs:152-153}; {@code Utxo.hs:475-481}, {@code ExUnits.hs:146-147}). The redeemers'
   * units, each below {@code 2^63} ({@code ExUnits.hs:208-228}; {@code :192-205}), are summed as
   * unsigned words; a sum past {@code 2^64 - 1} passes every limit and is reported as {@code 2^64 -
   * 1}. A limit of zero still means none here.
   */
  public void requireExUnits(Transaction tx, WitnessSet witnessSet) {
    requireExUnits(tx, witnessSet == null ? List.of() : witnessSet.redeemers());
  }

  /**
   * {@link #requireExUnits(Transaction, WitnessSet)} over an explicit redeemer list. At W42 a
   * hierarchy passes the top's redeemers plus every sub-transaction's. An empty list is the
   * non-Plutus case and is not a failure.
   */
  public void requireExUnits(Transaction tx, List<WitnessSet.Redeemer> redeemers) {
    if (redeemers == null || redeemers.isEmpty()) {
      return;
    }
    long mem = 0;
    long steps = 0;
    boolean memBeyondWord = false;
    boolean stepsBeyondWord = false;
    for (WitnessSet.Redeemer rd : redeemers) {
      if (rd.exUnitsMem() < 0 || rd.exUnitsSteps() < 0) {
        throw new ValidationException(
            "tx execution units must be non-negative ("
                + rd.exUnitsMem()
                + " mem, "
                + rd.exUnitsSteps()
                + " steps) in tx "
                + id(tx));
      }
      long nextMem = mem + rd.exUnitsMem();
      long nextSteps = steps + rd.exUnitsSteps();
      memBeyondWord |= Long.compareUnsigned(nextMem, mem) < 0;
      stepsBeyondWord |= Long.compareUnsigned(nextSteps, steps) < 0;
      mem = nextMem;
      steps = nextSteps;
    }
    long maxMem = pparams == null ? 0L : pparams.maxTxExUnitsMem();
    long maxSteps = pparams == null ? 0L : pparams.maxTxExUnitsSteps();
    // LED36-1: a governed maxTxExUnits binds even when it is 0 (upstream ExUnitsTooBigUTxO
    // enforces 0 limits); only a defaulted (presence-unset) cap skips the dimension.
    boolean memEnforced = maxMem != 0 || (pparams != null && pparams.maxTxExUnitsPresent());
    boolean stepsEnforced = maxSteps != 0 || (pparams != null && pparams.maxTxExUnitsPresent());
    boolean memOver = memEnforced && (memBeyondWord || Long.compareUnsigned(mem, maxMem) > 0);
    boolean stepsOver =
        stepsEnforced && (stepsBeyondWord || Long.compareUnsigned(steps, maxSteps) > 0);
    if (memOver || stepsOver) {
      long providedMem = memBeyondWord ? -1L : mem;
      long providedSteps = stepsBeyondWord ? -1L : steps;
      // ExUnitsTooBigUTxO (UTXO Sum 14): Mismatch ExUnits → provided (mem,steps) vs max (#102).
      throw new ValidationException(
          "tx execution units ("
              + Long.toUnsignedString(providedMem)
              + " mem, "
              + Long.toUnsignedString(providedSteps)
              + " steps) exceed maxTxExUnits ("
              + Long.toUnsignedString(maxMem)
              + " mem, "
              + Long.toUnsignedString(maxSteps)
              + " steps, ExUnitsTooBigUTxO) in tx "
              + id(tx),
          new ConwayApplyTxErr.ExecutionUnitsTooLarge(
              providedMem, providedSteps, maxMem, maxSteps));
    }
    if (memBeyondWord || stepsBeyondWord) {
      throw new ValidationException(
          "tx execution units exceed a 64-bit unsigned word in tx " + id(tx));
    }
  }

  /**
   * The transaction body's declared {@code network_id} (tx_body key 15), when present, must equal
   * the expected network — cardano-ledger's {@code validateWrongNetworkInTxBody}, distinct from the
   * per-output address-network check above. Skipped when no network is configured.
   */
  /**
   * B1: package-visible so the mempool's invalid arm ({@link Mempool}) judges the same body
   * network rule as the valid arm's {@code applyTransaction} without duplicating it. No behaviour
   * change: same package, same callers.
   */
  void requireBodyNetworkId(Transaction tx) {
    if (networkId < 0 || tx.networkId() < 0) {
      return;
    }
    if (tx.networkId() != networkId) {
      // ConwayUtxoPredFailure.WrongNetworkInTxBody (UTXO Sum 16; Dijkstra Sum 15): the Mismatch
      // of the expected and the supplied network id (NDC-5 g).
      throw new ValidationException(
          "tx body on wrong network (" + tx.networkId() + " != " + networkId + ") in tx " + id(tx),
          new ConwayApplyTxErr.WrongNetworkInTxBody(networkId, tx.networkId()));
    }
  }

  /**
   * Every output address — and every withdrawal reward account (TX-6, {@code
   * WrongNetworkWithdrawal}) — must be on the expected network (when a network is configured). A
   * reward account's network is the low nibble of its header byte (0 testnet, 1 mainnet).
   *
   * <p>Q7: an output address's network is {@link Addresses#networkId}, upstream's {@code
   * getNetwork}, which reads a Byron (bootstrap) address's network from its attributes. So a Byron
   * output, or a Byron collateral return, of another network is {@code WrongNetwork} like a Shelley
   * one ({@code validateWrongNetwork}, cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:481-492}, over {@code
   * allSizedOutputsTxBodyF} at {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/
   * Utxo.hs:399-412}).
   */
  private void requireNetwork(Transaction tx) {
    if (networkId < 0) {
      return;
    }
    for (Transaction.Output output : tx.outputs()) {
      int net = Addresses.networkId(output.addressReadOnly());
      if (net >= 0 && net != networkId) {
        // ConwayUtxoPredFailure.WrongNetwork (UTXO Sum 7): [expectedNetwork, NonEmptySet Addr] —
        // the offending output's raw address; the network field is the expected one (#102).
        throw new ValidationException(
            "output on wrong network (" + net + " != " + networkId + ") in tx " + id(tx),
            new ConwayApplyTxErr.WrongNetwork(networkId, List.of(output.addressReadOnly())));
      }
    }
    List<byte[]> wrongWithdrawals = new ArrayList<>();
    for (Transaction.Withdrawal withdrawal : tx.withdrawalEntries()) {
      byte[] account = withdrawal.rewardAccountReadOnly();
      if (account.length > 0 && (account[0] & 0x0F) != networkId) {
        wrongWithdrawals.add(withdrawal.rewardAccount());
      }
    }
    if (!wrongWithdrawals.isEmpty()) {
      byte[] first = wrongWithdrawals.get(0);
      // ConwayUtxoPredFailure.WrongNetworkWithdrawal (UTXO Sum 8): the expected network and the
      // NonEmptySet of EVERY withdrawal account on another network
      // (validateWrongNetworkWithdrawal).
      // Dijkstra has no such constructor (its UTXO sum lacks tag 8), so there the reason stays
      // text-only rather than invent a wire form.
      throw new ValidationException(
          "withdrawal reward account on wrong network ("
              + (first[0] & 0x0F)
              + " != "
              + networkId
              + ") in tx "
              + id(tx),
          protocolMajor < DIJKSTRA_FIRST_MAJOR
              ? new ConwayApplyTxErr.WrongNetworkWithdrawal(
                  networkId, sortedAccountSet(wrongWithdrawals))
              : null);
    }
    if (tx.collateral().returnOutput() != null) {
      int net = Addresses.networkId(tx.collateral().returnOutput().address());
      if (net >= 0 && net != networkId) {
        throw new ValidationException(
            "collateral return output on wrong network ("
                + net
                + " != "
                + networkId
                + ") in tx "
                + id(tx),
            new ConwayApplyTxErr.WrongNetwork(
                networkId, List.of(tx.collateral().returnOutput().address())));
      }
    }
  }

  /**
   * The accounts as a {@code Set AccountAddress} orders them: network, then credential with a
   * script credential before a key credential (derived {@code Ord} of {@code AccountAddress} /
   * {@code Credential}), then the credential hash. Bytes that are not a well-formed reward account
   * sort last, by content, so the order stays total.
   */
  private static List<byte[]> sortedAccountSet(List<byte[]> accounts) {
    List<byte[]> sorted = new ArrayList<>(accounts);
    sorted.sort(LedgerValidator::compareAccounts);
    return sorted;
  }

  private static int compareAccounts(byte[] x, byte[] y) {
    int byWellFormed = Integer.compare(accountClass(x) / 2, accountClass(y) / 2);
    if (byWellFormed != 0) {
      return byWellFormed;
    }
    if (accountClass(x) / 2 == 1) {
      return Arrays.compareUnsigned(x, y);
    }
    int byNetwork = Integer.compare(x[0] & 0x0F, y[0] & 0x0F);
    if (byNetwork != 0) {
      return byNetwork;
    }
    int byCredentialKind = Integer.compare(accountClass(x), accountClass(y));
    return byCredentialKind != 0
        ? byCredentialKind
        : Arrays.compareUnsigned(x, 1, x.length, y, 1, y.length);
  }

  /** 0 for a script-credential account, 1 for a key-credential one, 2 for anything else. */
  private static int accountClass(byte[] account) {
    if (!Addresses.isAccountAddress(account)) {
      return 2;
    }
    return Addresses.rewardAccountCredential(account).isScript() ? 0 : 1;
  }

  /**
   * W-2 / L-NET-POINTER: every created output address (and the collateral return) must decode as
   * upstream's {@code fromCborBothAddr} decodes it in this era ({@link
   * Addresses#outputAddressViolation}, selected by {@link #protocolMajor}). Upstream refuses such a
   * transaction at deserialisation, so the admission paths reject it.
   *
   * <p>On the {@code blockPath} the upstream verdict is split against bean's older shape check
   * ({@link Addresses#decodePaymentAddress}). An address both refuse is rejected, as before. An
   * address only the upstream decode refuses (unused header bits, trailing bytes from PV7, an
   * over-wide pointer field from PV9) is counted and logged as {@link MonitoredRule#OUTPUT_ADDRESS}
   * until a follow soak shows it never fires on a canonical block (#156). An address only the old
   * check refused (a pre-Babbage address with trailing bytes, which upstream accepts below PV7) is
   * accepted. When no enacted major is wired, {@link #protocolMajor} is the compiled-in default
   * (PV11), so an unwired replay of pre-Babbage history keeps the old verdicts plus the counter.
   *
   * <p>F4: a decoded Conway or Dijkstra output never reaches this split with trailing bytes or an
   * over-wide pointer any more: the output decoder refuses both, as upstream's version-9 decode
   * does ({@code ConwayOutputCodec#requireDecodableAddress}). A Babbage block decoded by its era
   * arm reads its outputs at version 7 too, so its trailing bytes fail at decode ({@code
   * cardano.bean.ledger.babbageOutputsAtV7}, on by default). On a decoded block the monitored
   * remainder is a Babbage output read without its era (an era-neutral reader); a transaction built
   * in memory is still judged here in full.
   *
   * <p>Q8: every caller of this rule owes UTXO's bound on the attributes of a Byron address as
   * well, so it is judged from here ({@link #requireBootstrapAttributeSizes}), on either path and
   * with or without an expected network.
   */
  /**
   * B1: package-visible so the mempool's invalid arm ({@link Mempool}) judges the same output
   * address rules as the valid arm's {@code applyTransaction} without duplicating them. No
   * behaviour change: same package, same callers.
   */
  void requireOutputAddresses(Transaction tx, boolean blockPath) {
    requireBootstrapAttributeSizes(tx);
    if (networkId < 0) {
      return;
    }
    if (blockPath && (!tx.outputs().isEmpty() || tx.collateral().returnOutput() != null)) {
      noteJudged(MonitoredRule.OUTPUT_ADDRESS);
    }
    for (Transaction.Output output : tx.outputs()) {
      requireOutputAddress(tx, output.addressReadOnly(), "output address", blockPath);
    }
    if (tx.collateral().returnOutput() != null) {
      requireOutputAddress(
          tx, tx.collateral().returnOutput().address(), "collateral return address", blockPath);
    }
  }

  /** {@code bootstrapAddressAttrsSize addr > 64}: the most a Byron output address may carry. */
  static final int MAX_BOOTSTRAP_ATTRIBUTES_SIZE = 64;

  /**
   * Q8: {@code OutputBootAddrAttrsTooBig} (UTXO Sum 10). No created output, and no collateral
   * return, may pay to a Byron (bootstrap) address whose attributes measure more than 64 bytes
   * ({@link Addresses#bootstrapAttributesSize}).
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code validateOutputBootAddrAttrsTooBig} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:551-564}), which every era from
   * Shelley runs; Babbage, Conway and Dijkstra give it the outputs and the collateral return
   * ({@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:399-407}, {@code
   * allSizedOutputsTxBodyF}; {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/
   * Utxo.hs:434}). It is a UTXO rule, so it binds before the {@code is_valid} split and has no
   * version gate. The relays' {@code cardano-ledger-conway-1.22.1.0} has the same rule ({@code
   * Shelley/Rules/Utxo.hs:548-561}, {@code Babbage/Rules/Utxo.hs:406-414}).
   *
   * <p>Upstream reports every such output in one failure, so this does too.
   */
  private void requireBootstrapAttributeSizes(Transaction tx) {
    List<ConwayApplyTxErr.OutputTooBig.Output> tooBig = new ArrayList<>();
    for (Transaction.Output output : tx.outputs()) {
      if (Addresses.bootstrapAttributesSize(output.addressReadOnly())
          > MAX_BOOTSTRAP_ATTRIBUTES_SIZE) {
        tooBig.add(structuredOutput(output));
      }
    }
    Transaction.Output returned = tx.collateral().returnOutput();
    if (returned != null
        && Addresses.bootstrapAttributesSize(returned.address()) > MAX_BOOTSTRAP_ATTRIBUTES_SIZE) {
      tooBig.add(structuredOutput(returned));
    }
    if (!tooBig.isEmpty()) {
      throw new ValidationException(
          tooBig.size()
              + " output(s) pay to a Byron address whose attributes exceed "
              + MAX_BOOTSTRAP_ATTRIBUTES_SIZE
              + " bytes (OutputBootAddrAttrsTooBig) in tx "
              + id(tx),
          new ConwayApplyTxErr.BootstrapAddrAttrsTooBig(tooBig));
    }
  }

  private void requireOutputAddress(
      Transaction tx, byte[] address, String what, boolean blockPath) {
    // Pointer addresses parse rigorously from Conway (bounded 32-bit slot): on a Conway-born
    // chain at major 8 the judging era decides, not the enacted major.
    String violation = Addresses.outputAddressViolation(address, effectiveMajor());
    if (violation == null) {
      return;
    }
    Runnable reject =
        () -> {
          throw new ValidationException(
              "malformed " + what + " in tx " + id(tx) + ": " + violation);
        };
    if (blockPath
        && !(Addresses.decodePaymentAddress(address)
            instanceof Addresses.PaymentAddress.Malformed)) {
      blockMonitored(MonitoredRule.OUTPUT_ADDRESS, reject);
    } else {
      reject.run();
    }
  }

  /**
   * GOV (stateless subset of the Conway GOV rule): for each governance proposal the tx submits,
   *
   * <ul>
   *   <li>the deposit-return reward account must be an account address, which upstream's decoder
   *       requires before any rule runs, see {@link #requireProposalReturnAccounts};
   *   <li>a {@code HardForkInitiation} must propose the successor of the version it follows ({@code
   *       ProposalCantFollow}) — judged when the enacted version and hard-fork root are known, see
   *       {@link #requireHardForkSuccessor};
   *   <li>a {@code ParameterChange} must not set {@code govActionLifetime} to 0, nor {@code nOpt}
   *       to 0 from protocol major 11 ({@code MalformedProposal}), see {@link
   *       GovStateChecks#malformedParameterChange};
   *   <li>the deposit must equal the {@code govActionDeposit} parameter (cardano-ledger {@code
   *       ProposalDepositIncorrect}) — checked when the parameter is known (full validation);
   *   <li>the deposit-return reward account must be on the expected network ({@code
   *       ProposalProcedureNetworkIdMismatch}), its network being the header's low nibble;
   *   <li>the deposit-return reward account's stake credential must be registered after applying
   *       this transaction's certificates ({@code ProposalReturnAccountDoesNotExist}), except in
   *       the Conway bootstrap phase, protocol major 9 (X39; {@code Conway/Rules/Gov.hs:504});
   *   <li>a treasury-withdrawals action's withdrawals must sum to a positive coin ({@code
   *       ZeroTreasuryWithdrawals}) and each target must be on the expected network ({@code
   *       TreasuryWithdrawalsNetworkIdMismatch}).
   * </ul>
   *
   * Four more rules judge against the enacted or accumulated state and run through {@code gate}:
   *
   * <ul>
   *   <li>a treasury withdrawal's target accounts must be registered after this transaction's
   *       certificates ({@code TreasuryWithdrawalReturnAccountsDoNotExist}, {@link
   *       MonitoredRule#GOV_TREASURY_ACCOUNTS}), at the same bootstrap guard as the return account;
   *   <li>a {@code ParameterChange} or {@code TreasuryWithdrawals} must carry the enacted
   *       constitution's guardrails script ({@code InvalidGuardrailsScriptHash}, {@link
   *       MonitoredRule#GOV_GUARDRAILS}), judged when {@link EnactedGovView} is supplied;
   *   <li>a proposal's parent must be its lineage's enacted root or a tabled action of that lineage
   *       ({@code InvalidPrevGovActionId}, {@link MonitoredRule#GOV_PREV_ACTION}).
   * </ul>
   *
   * Admission passes {@link #armedGate}; the block path counts them ({@link #blockMonitored}). The
   * remaining GOV checks stay separate — vote semantics ({@link #requireDisallowedVoters}, {@link
   * #requireVotesNotExpired}) and voter existence ({@link #requireVotersRegistered}, {@link
   * #requirePoolVotersExist}). A no-op for a tx with no proposals.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:497-570} runs, per proposal,
   * the return account, the treasury accounts, the deposit, the return network, then for a treasury
   * withdrawal the target network, the guardrails and the zero sum (for a parameter change the
   * guardrails), and last the parent. This method keeps its own earlier positions for the deposit
   * and the return account (the NDC-5 order work owns them) and inserts the new rules at their
   * upstream positions relative to their neighbours.
   */
  /**
   * GOV A10 ({@code MalformedProposal}): every proposal's parameter change, if any, is well formed
   * (non-empty update, no guarded field set to zero). A pure read of the transaction and the
   * enacted major — no state — so the mempool runs it ahead of phase-2 evaluation for a Plutus
   * transaction (NDC-12): a transaction that is both malformed and phase-2-invalid is malformed
   * first, as the stock node reports (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Ledger.hs} runs CERTS :411 and GOV :426 before UTXOW :445, whose UTXOS runs the
   * scripts). A pure reorder: the same reads run, only the first reported failure moves.
   */
  public void requireWellFormedProposals(Transaction tx) {
    for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
      Optional<String> malformed =
          GovStateChecks.malformedParameterChange(proposal.action(), protocolMajor);
      if (malformed.isPresent()) {
        // ConwayGovPredFailure.MalformedProposal (GOV Sum 1) carries the whole GovAction (CN82):
        // for a parameter change its previous id, update and guardrail hash.
        Governance.GovAction.ParameterChange change =
            (Governance.GovAction.ParameterChange) proposal.action();
        throw new ValidationException(
            "parameter change sets "
                + malformed.get()
                + " at protocol major "
                + protocolMajor
                + " (MalformedProposal) in tx "
                + id(tx),
            new ConwayApplyTxErr.MalformedProposal(
                change.prevActionId().map(g -> new Transaction.Input(g.txId(), g.index())),
                change.protocolParamUpdate(),
                change.guardrailScriptHash()));
      }
    }
  }

  private void requireGovernanceProposals(Transaction tx, GovGate gate) {
    if (tx.governanceProposals().isEmpty()) {
      return;
    }
    requireProposalReturnAccounts(tx); // C11: what the decoder refuses, ahead of every rule
    // X39: GOV tests the return account `unless (hardforkConwayBootstrapPhase ...)`, i.e. not at
    // major 9 (cardano-ledger a8202cd7f3 Conway/Rules/Gov.hs:504-508; relays :515-519).
    boolean returnAccountsJudged = protocolMajor != CONWAY_BOOTSTRAP_MAJOR;
    CertState afterCertificates = certStateAfterCertificates(tx);
    if (returnAccountsJudged && certStateRequired && afterCertificates == null) {
      throw new ValidationException(
          "certificate state unavailable: ProposalReturnAccountDoesNotExist cannot be checked in tx"
              + " "
              + id(tx));
    }
    // Q10: ProposalCantFollow, for every proposal before any other proposal test.
    // conwayGovTransition tests it first and reports every failure of a transaction; this method
    // reports one, and the follower treats ProposalDepositIncorrect as monitor-only while the
    // served govActionDeposit can be stale (BlockValidator.check), so a deposit report raised
    // first, for this proposal or an earlier one, would hide a version that cannot follow.
    // RV3: processProposal tests checkBootstrapProposal first (Gov.hs:483-484), then
    // ProposalCantFollow (:488-499). The two never fail on the same proposal (a hard fork is a
    // bootstrap action), so testing them proposal by proposal reports the first failure upstream
    // reports among them.
    for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
      requireBootstrapProposal(tx, proposal);
      requireHardForkSuccessor(tx, proposal);
    }
    // A10: MalformedProposal, the test conwayGovTransition runs next (Gov.hs:501-502). For every
    // proposal ahead of the deposit test, for the reason given above: a deposit report must not
    // hide it.
    requireWellFormedProposals(tx);
    List<Governance.ProposalProcedure> proposals = tx.governanceProposals();
    // PERF-DS-R5-01: one cursor for the whole proposal loop, so the prev-action fold advances
    // through 0..index at most once per transaction instead of refolding every prefix.
    // NDC-11: on the enforced arm an invalid proposal does not add itself to the prospective
    // graph, but subsequent proposals still validate against that unchanged graph instead of
    // short-circuiting to UNJUDGED (Gov.hs:564 `proposals <$ failBecause`).
    boolean continuePastFailure =
        (gate == armedGate && registrationRules) || isRuleEnforced(MonitoredRule.GOV_PREV_ACTION);
    GovTxRules.PrevActionCursor prevCursor = new GovTxRules.PrevActionCursor(continuePastFailure);
    // R5-S1-002: the committee-term check reads the whole proposal list, so run it once per
    // transaction rather than once per update-committee proposal.
    boolean[] committeeTermChecked = new boolean[] {false};
    // NDC-11 (00148, 00150): the first refusal stays the primary; every further enforced failure
    // of this transaction is collected alongside it.
    ValidationException firstFailure = null;
    List<ConwayApplyTxErr> extras = new ArrayList<>();
    for (int proposalIndex = 0; proposalIndex < proposals.size(); proposalIndex++) {
      try {
        requireOneGovernanceProposal(
            tx,
            proposals.get(proposalIndex),
            proposalIndex,
            gate,
            returnAccountsJudged,
            afterCertificates,
            prevCursor,
            committeeTermChecked);
      } catch (ValidationException proposalFailure) {
        prevCursor.markFailed(proposalIndex);
        if (firstFailure == null) {
          firstFailure = proposalFailure;
        } else {
          extras.addAll(proposalFailure.allStructuredErrors());
        }
      }
    }
    if (firstFailure != null) {
      throw extras.isEmpty() ? firstFailure : firstFailure.withAdditionalStructuredErrors(extras);
    }
  }

  /**
   * NDC-11: fold one proposal-read failure into the running collection — the first stays the
   * primary, every further structured failure joins the extras.
   */
  private static ValidationException collectProposalFailure(
      ValidationException firstFailure,
      List<ConwayApplyTxErr> extras,
      ValidationException failure) {
    if (firstFailure == null) {
      return failure;
    }
    extras.addAll(failure.allStructuredErrors());
    return firstFailure;
  }

  /**
   * NDC-11 (00148, 00150): judge one governance proposal. The enforced read-only checks — the
   * return account, the treasury accounts, the guardrails hash and the prev-action chain — run
   * without aborting on the first failure: the first refusal is thrown with every further
   * structured failure collected alongside it. Any other throw (deposit, network, zero sum,
   * conflicting committee, malformed, hard-fork successor) aborts the proposal immediately, as
   * before, and the outer loop collects it per proposal.
   */
  private void requireOneGovernanceProposal(
      Transaction tx,
      Governance.ProposalProcedure proposal,
      int proposalIndex,
      GovGate gate,
      boolean returnAccountsJudged,
      CertState afterCertificates,
      GovTxRules.PrevActionCursor prevCursor,
      boolean[] committeeTermChecked) {
    ValidationException firstFailure = null;
    List<ConwayApplyTxErr> extras = new ArrayList<>();
    // NDC-11: every per-proposal refusal folds into the running collection in program order, so
    // the first failure stays the primary and no later check masks it.
    byte[] account = proposal.rewardAccount();
    // CN84: processProposal (Gov.hs:503-519) tests the return account (Sum 16) and the treasury
    // accounts (Sum 17) BEFORE the deposit (Sum 4, :523-532) and the network id (Sum 2, :534-537),
    // so a proposal wrong in both reports the unregistered return account first.
    // NDC-11 (00148, 00150): the enforced read-only checks run without aborting the
    // proposal on the first failure; the first refusal stays the primary.
    try {
      if (returnAccountsJudged
          && !GovStateChecks.unregisteredReturnAccounts(List.of(proposal), afterCertificates)
              .isEmpty()) {
        // ConwayGovPredFailure.ProposalReturnAccountDoesNotExist (GOV Sum 16): the
        // AccountAddress of the first proposal whose return account is not registered (NDC-5 g).
        throw new ValidationException(
            "proposal return account stake credential is not registered "
                + "(ProposalReturnAccountDoesNotExist) in tx "
                + id(tx),
            new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(account));
      }
    } catch (ValidationException returnAccountFailure) {
      firstFailure = collectProposalFailure(firstFailure, extras, returnAccountFailure);
    }
    if (returnAccountsJudged
        && proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals targets) {
      // NDC-4: GOV Sum 17, on the state CERTS left, at the return account's bootstrap guard.
      try {
        gate.judge(
            MonitoredRule.GOV_TREASURY_ACCOUNTS,
            () -> requireTreasuryAccounts(tx, targets, afterCertificates));
      } catch (ValidationException treasuryAccountsFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, treasuryAccountsFailure);
      }
    }
    try {
      if (pparams != null
          && (pparams.govActionDeposit() > 0 || pparams.drepAndProposalDepositsPresent())
          && proposal.deposit() != pparams.govActionDeposit()) {
        // ConwayGovPredFailure.ProposalDepositIncorrect (GOV Sum 4): Mismatch Coin →
        // [provided, required] (#102).
        throw new ValidationException(
            "proposal deposit "
                + proposal.deposit()
                + " != govActionDeposit "
                + pparams.govActionDeposit()
                + " (ProposalDepositIncorrect) in tx "
                + id(tx),
            new ConwayApplyTxErr.GovernanceProposalDepositMismatch(
                proposal.deposit(), pparams.govActionDeposit()));
      }
    } catch (ValidationException depositFailure) {
      firstFailure = collectProposalFailure(firstFailure, extras, depositFailure);
    }
    try {
      if (networkId >= 0 && account.length > 0 && (account[0] & 0x0F) != networkId) {
        // ConwayGovPredFailure.ProposalProcedureNetworkIdMismatch (GOV Sum 2): the offending
        // reward account + the expected network (#102).
        throw new ValidationException(
            "proposal reward account on wrong network ("
                + (account[0] & 0x0F)
                + " != "
                + networkId
                + ", ProposalProcedureNetworkIdMismatch) in tx "
                + id(tx),
            new ConwayApplyTxErr.ProposalNetworkMismatch(account, networkId));
      }
    } catch (ValidationException networkFailure) {
      firstFailure = collectProposalFailure(firstFailure, extras, networkFailure);
    }
    if (proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals withdrawals) {
      // TreasuryWithdrawalsNetworkIdMismatch: every withdrawal target must be on this network.
      // Upstream tests it before the guardrails and the zero sum (Gov.hs:539-549).
      try {
        if (networkId >= 0) {
          for (byte[] target : withdrawals.rewardAccounts()) {
            if (target.length > 0 && (target[0] & 0x0F) != networkId) {
              // ConwayGovPredFailure.TreasuryWithdrawalsNetworkIdMismatch (GOV Sum 3): the
              // offending
              // reward account(s) + the expected network (#102).
              throw new ValidationException(
                  "treasury withdrawal account on wrong network ("
                      + (target[0] & 0x0F)
                      + " != "
                      + networkId
                      + ", TreasuryWithdrawalsNetworkIdMismatch) in tx "
                      + id(tx),
                  new ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch(
                      List.of(target), networkId));
            }
          }
        }
      } catch (ValidationException treasuryNetworkFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, treasuryNetworkFailure);
      }
      // GOV23-1: TreasuryWithdrawalReturnAccountsDoNotExist — every beneficiary account the
      // action pays must be registered after this transaction's certificates (the post-bootstrap
      // form of ProposalReturnAccountDoesNotExist). After the two checks above so transactions
      // without CertState, or failing those checks first, report exactly as before. Immediate
      // throw at admission (armed or not); on the block path the same verdict is counted via
      // GOV_TREASURY_ACCOUNTS (the gate.judge call above) instead.
      try {
        if (returnAccountsJudged
            && gate == armedGate
            && !registrationRules
            && !GovStateChecks.unregisteredTreasuryWithdrawalAccounts(
                    List.of(proposal), afterCertificates)
                .isEmpty()) {
          throw new ValidationException(
              "treasury withdrawal target account stake credential is not registered "
                  + "(TreasuryWithdrawalReturnAccountsDoNotExist) in tx "
                  + id(tx));
        }
      } catch (ValidationException treasuryBeneficiaryFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, treasuryBeneficiaryFailure);
      }
      try {
        gate.judge(MonitoredRule.GOV_GUARDRAILS, () -> requireGuardrails(tx, proposal));
      } catch (ValidationException guardrailsFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, guardrailsFailure);
      }
      // ZeroTreasuryWithdrawals: the withdrawals must sum to a positive coin (an empty or
      // all-zero map is rejected — cardano-ledger `F.fold wdrls /= mempty`). The total is an
      // exact unsigned magnitude (A-HIGH-13): a `long` sum of two uint64 coins ≥ 2^63 wraps to 0
      // and false-rejects a block the network accepts.
      try {
        if (withdrawals.totalWithdrawal().signum() <= 0) {
          // ConwayGovPredFailure.ZeroTreasuryWithdrawals (GOV Sum 15 [15, govAction], CN33)
          // (#102).
          throw new ValidationException(
              "treasury withdrawal sums to zero (ZeroTreasuryWithdrawals) in tx " + id(tx),
              new ConwayApplyTxErr.ZeroTreasuryWithdrawals(
                  withdrawals.rewardAccounts(), withdrawals.guardrailScriptHash()));
        }
      } catch (ValidationException zeroSumFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, zeroSumFailure);
      }
    } else if (proposal.action() instanceof Governance.GovAction.UpdateCommittee updateCommittee) {
      // ConflictingCommitteeUpdate: no cold credential may be both removed and added
      // (cardano-ledger Gov.hs:551-553: Set.intersection (Map.keysSet membersToAdd)
      // membersToRemove).
      try {
        Set<Credential> toRemove = new HashSet<>(updateCommittee.removed());
        List<Credential> conflicting =
            updateCommittee.added().stream()
                .map(Governance.CommitteeMember::coldCredential)
                .filter(toRemove::contains)
                .distinct()
                .sorted(Credential.LEDGER_ORDER)
                .toList();
        if (!conflicting.isEmpty()) {
          List<ConwayApplyTxErr.Cred> members =
              conflicting.stream().map(LedgerValidator::wireCredential).toList();
          throw new ValidationException(
              "update_committee adds and removes the same cold credential "
                  + "(ConflictingCommitteeUpdate) in tx "
                  + id(tx),
              new ConwayApplyTxErr.ConflictingCommitteeUpdate(members));
        }
      } catch (ValidationException conflictingCommitteeFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, conflictingCommitteeFailure);
      }
      // GOV23-2: every added member must expire strictly after the current epoch
      // (ExpirationEpochTooSmall), judged at the recorded validation slot.
      try {
        if (!committeeTermChecked[0]) {
          committeeTermChecked[0] = true;
          requireCommitteeTermEpoch(tx, validationSlot);
        }
      } catch (ValidationException committeeTermFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, committeeTermFailure);
      }
    } else if (proposal.action() instanceof Governance.GovAction.ParameterChange) {
      try {
        gate.judge(MonitoredRule.GOV_GUARDRAILS, () -> requireGuardrails(tx, proposal));
      } catch (ValidationException guardrailsFailure) {
        firstFailure = collectProposalFailure(firstFailure, extras, guardrailsFailure);
      }
    }
    // NDC-3: proposalsAddAction, the last test of a proposal (Gov.hs:564-566).
    try {
      final int index = proposalIndex;
      // G1 follow-up (every purpose, as H1 for a hard fork): an admission validator treats the
      // governance state it holds as the tabled set (as G2 does for votes), and refuses a proposal
      // whose parent the rule cannot place, for want of the state or the enacted roots, rather than
      // admit and forge what upstream may refuse with InvalidPrevGovActionId. Chain data unchanged.
      final boolean admission = gate == armedGate && registrationRules;
      gate.judge(
          MonitoredRule.GOV_PREV_ACTION,
          () -> {
            GovTxRules.Verdict verdict =
                GovTxRules.prevActionChains(
                    tx, index, govState, enactedGovView, govStateRequired || admission, prevCursor);
            if (!admission
                && verdict.refusal() != null
                && (parentNotTabled(tx, index, proposal)
                    || noParentBesideAnOwnTallyRoot(proposal))) {
              // Block path (GOV_PREV_ACTION is enforced by default): "the parent is neither the
              // root nor tabled" rests on bean's tabled set being complete, which chain data must
              // not depend on (a restored or pruned record would refuse a block the network
              // accepted). Counted and logged, never refused; so is "no parent beside a root" when
              // only bean's own RATIFY tally vouches for that root (R1, EnactedGovView
              // .ownTallyRoots). No parent beside an exact root, or a parent tabled under another
              // lineage (refused with or without roots), is refused.
              recordMonitoredDivergence(MonitoredRule.GOV_PREV_ACTION, verdict.refusal());
              return;
            }
            if (admission
                && !verdict.judged()
                && RatifyRules.purposeOf(proposal.action()).isPresent()
                && !chainsOnTheKnownHardForkRoot(proposal)) {
              throw new ValidationException(
                  (govState == null ? "governance state" : "enacted governance roots")
                      + " unknown: InvalidPrevGovActionId cannot be checked for the "
                      + proposal.action().getClass().getSimpleName()
                      + " proposal "
                      + index
                      + " in tx "
                      + id(tx)
                      + " (fail-closed admission)");
            }
            settle(MonitoredRule.GOV_PREV_ACTION, verdict);
          });
    } catch (ValidationException prevActionFailure) {
      firstFailure = collectProposalFailure(firstFailure, extras, prevActionFailure);
    }
    if (firstFailure != null) {
      throw extras.isEmpty() ? firstFailure : firstFailure.withAdditionalStructuredErrors(extras);
    }
  }

  /**
   * GOV {@code TreasuryWithdrawalReturnAccountsDoNotExist} (Sum 17) for one treasury-withdrawal
   * proposal, judged on the certificate state this transaction's certificates leave (see {@link
   * GovStateChecks#unregisteredTreasuryAccounts}). Not judged without a certificate state: an armed
   * validator has already failed closed on it, for the return account, ahead of this.
   */
  private void requireTreasuryAccounts(
      Transaction tx,
      Governance.GovAction.TreasuryWithdrawals withdrawals,
      CertState afterCertificates) {
    if (afterCertificates == null) {
      return;
    }
    noteJudged(MonitoredRule.GOV_TREASURY_ACCOUNTS);
    List<byte[]> missing =
        GovStateChecks.unregisteredTreasuryAccounts(withdrawals, afterCertificates);
    if (!missing.isEmpty()) {
      throw new ValidationException(
          missing.size()
              + " treasury withdrawal account(s) not registered"
              + " (TreasuryWithdrawalReturnAccountsDoNotExist) in tx "
              + id(tx),
          new ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist(missing));
    }
  }

  /**
   * GOV {@code InvalidGuardrailsScriptHash} (Sum 11) for one proposal (see {@link
   * GovStateChecks#guardrailMismatch}). Not judged without an {@link EnactedGovView}: the
   * constitution is never guessed.
   */
  private void requireGuardrails(Transaction tx, Governance.ProposalProcedure proposal) {
    EnactedGovView view = enactedGovView;
    if (view == null || view.guardrailScriptHash() == null) {
      return;
    }
    noteJudged(MonitoredRule.GOV_GUARDRAILS);
    Optional<ConwayApplyTxErr.InvalidGuardrailsScriptHash> mismatch =
        GovStateChecks.guardrailMismatch(proposal.action(), view.guardrailScriptHash());
    if (mismatch.isPresent()) {
      throw new ValidationException(
          "proposal guardrails script hash differs from the constitution's"
              + " (InvalidGuardrailsScriptHash) in tx "
              + id(tx),
          mismatch.get());
    }
  }

  /**
   * C11: the deposit-return account of every proposal the transaction tables must be an account
   * address, exactly 29 bytes with header {@code e0}, {@code e1}, {@code f0} or {@code f1} ({@link
   * Addresses#isAccountAddress}).
   *
   * <p>Upstream has no rule for this because it cannot hold anything else: {@code pProcReturnAddr}
   * is an {@code AccountAddress} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:535-540}) and its decoder
   * fails on any other bytes ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:913-916, :930-932, :938-955}), so the
   * transaction does not decode, whatever its {@code is_valid} flag. The relays' {@code
   * cardano-ledger-conway-1.22.1.0} decodes it the same way ({@code Procedures.hs:487-492}, {@code
   * Address.hs:906-909, :923-925, :931-948}).
   *
   * <p>bean keeps the account as the bytes it read, and every later step skipped the ones that name
   * no credential: the registration rule had nothing to look up, value conservation still priced
   * the deposit, and the fold tracks a refund only for an account {@link
   * Addresses#rewardAccountCredential} can read. Such a deposit left the UTxO and reached no
   * account and no pot. Judged without an expected network too: the shape is the decoder's.
   */
  /**
   * R5-S1-018: {@code public static} so the Dijkstra hierarchy path can judge a level's return
   * accounts without building a throwaway validator and projection — the check reads only the
   * transaction.
   */
  public static void requireProposalReturnAccounts(Transaction tx) {
    for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
      byte[] account = proposal.rewardAccount();
      if (!Addresses.isAccountAddress(account)) {
        throw new ValidationException(
            "proposal return account is not an account address (29 bytes, header e0, e1, f0 or"
                + " f1): "
                + (account == null ? "none" : account.length + " bytes " + HEX.formatHex(account))
                + " in tx "
                + id(tx));
      }
    }
  }

  /**
   * GOV {@code ProposalCantFollow} (Q10): a {@code HardForkInitiation} must propose the version
   * that follows the one it builds on. Upstream ({@code conwayGovTransition}, cardano-ledger {@code
   * a8202cd7f3}, {@code Conway/Rules/Gov.hs:488-499}; {@code cardano-ledger-conway-1.22.1.0},
   * {@code :499-510}) asks {@code preceedingHardFork} ({@code :673-695}; {@code :685-707}) which
   * version that is, and refuses unless {@code pvCanFollow} ({@code Shelley/PParams.hs:301-309};
   * {@code :298-306}) holds:
   *
   * <ul>
   *   <li>the <b>enacted</b> version, when the proposal's previous action is the enacted hard-fork
   *       root (both may be absent), or when the proposed major is more than one above the enacted
   *       major, whatever the previous action is;
   *   <li>otherwise the version of the {@code HardForkInitiation} the previous action names, when
   *       one is tabled;
   *   <li>otherwise none: the proposal is not judged by this rule ({@code InvalidPrevGovActionId}
   *       is another test). H1: that test needs the governance state and the enacted roots ({@link
   *       EnactedGovView}); an admission validator that lacks either refuses the proposal here
   *       instead of admitting it unjudged.
   * </ul>
   *
   * <p><b>Which state "tabled" reads.</b> The two revisions differ: the pin looks the previous
   * action up in the fold's accumulator (the state plus this transaction's earlier proposals,
   * {@code Gov.hs:491}), the relays' revision in the state before the transaction ({@code
   * Gov.hs:502}). They disagree only on a proposal chained on one the same transaction tables. This
   * validator reads the state before the transaction (owner ruling, 2026-10-13: accept what either
   * revision accepts), so it refuses only what both refuse: {@link #govState} is folded after a
   * transaction is judged ({@link #recordGovernanceEffects}).
   *
   * <p><b>Without a usable base</b> — none supplied, or one whose major is not {@link
   * #protocolMajor} (the version and the rules are then of two instants, and a version one hard
   * fork behind would refuse the proposal that follows the hard fork) — the enacted version is
   * unknown. G1: two consequences, both strict where they can be.
   *
   * <ul>
   *   <li>A proposal chained on a tabled {@code HardForkInitiation} that does not follow that
   *       parent is refused on every path. Upstream refuses it whatever the enacted version is:
   *       with this predicate against the parent, or against the enacted version when the parent is
   *       the enacted root (the enacted version is then the parent's) or the major is beyond the
   *       next, or with {@code InvalidPrevGovActionId} when the parent is no longer tabled. The one
   *       assumption (F3): the enacted hard-fork root's version is the ledger's protocol version.
   *       That holds on every chain whose hard forks are governance actions (mainnet, preview,
   *       preprod). A configuration-triggered hard fork ({@code Test*HardForkAtEpoch}) moves the
   *       version without moving the root; a false refusal then also needs bean's state to still
   *       table the enacted root, which RATIFY's prune removes.
   *   <li>Anything else cannot be judged. A validator armed for the admission rules ({@link
   *       #enforceRegistrationRules}: the mempool and the forge re-check, never chain data) refuses
   *       it, so an unjudged {@code HardForkInitiation} is neither admitted nor forged. It stays
   *       out until a base of the right instant is known (the held set is re-judged then). Chain
   *       data is not refused on a gap in bean's own record: there the proposal is left unjudged.
   * </ul>
   *
   * <p><b>A base marked {@link HardForkBase#boundaryPending}</b> keeps the two comparisons and
   * leaves out the major bound. A proposal that names this state's root, or a parent tabled in it,
   * and does not follow that version, upstream refuses whatever the unseen boundary enacted: with
   * this predicate when the root or the parent is still what it was or the parent is the action the
   * boundary enacted (the enacted version is then the parent's), with {@code
   * InvalidPrevGovActionId} when the boundary replaced the root or removed the parent. The major
   * bound does not hold across it: after a boundary that enacted the next major, a major two above
   * the old one is the next.
   */
  private void requireHardForkSuccessor(Transaction tx, Governance.ProposalProcedure proposal) {
    if (!(proposal.action() instanceof Governance.GovAction.HardForkInitiation hardFork)) {
      return;
    }
    HardForkBase base = hardForkBase;
    boolean baseKnown = base != null && base.enacted().major() == protocolMajor;
    Governance.ProtocolVersion proposed = hardFork.protocolVersion();
    Optional<Governance.GovActionId> previous = hardFork.prevActionId();
    Governance.ProtocolVersion tabledParent =
        previous
            .flatMap(this::tabledBefore)
            .filter(Governance.GovAction.HardForkInitiation.class::isInstance)
            .map(parent -> ((Governance.GovAction.HardForkInitiation) parent).protocolVersion())
            .orElse(null);
    Governance.ProtocolVersion followed;
    if (!baseKnown) {
      // G1: the enacted version is unknown. A non-successor of a tabled parent is refused whatever
      // it is (see above); anything else is unjudged, which an admission validator refuses.
      if (tabledParent == null || pvCanFollow(tabledParent, proposed)) {
        if (registrationRules) {
          throw new ValidationException(
              "enacted protocol version unknown: ProposalCantFollow cannot be checked for the"
                  + " hard-fork initiation proposing "
                  + Long.toUnsignedString(proposed.major())
                  + "."
                  + proposed.exactMinor()
                  + " in tx "
                  + id(tx)
                  + " (G1, fail-closed admission)");
        }
        return;
      }
      followed = tabledParent;
    } else if (previous.equals(base.root())
        || (!base.boundaryPending() && majorBeyondNext(base.enacted(), proposed))) {
      followed = base.enacted();
    } else {
      followed = tabledParent;
      if (followed == null && registrationRules && !prevActionJudged(tx, proposal, previous)) {
        // H1: the parent is neither the enacted root nor a tabled action, so this rule names no
        // version and upstream refuses the proposal as InvalidPrevGovActionId (Gov.hs:564-566 at
        // a8202cd7f3) — a test that cannot run here without the enacted roots or the governance
        // state (GovTxRules.prevActionChains answers UNJUDGED). An admission validator refuses it
        // rather than admit and forge it.
        throw new ValidationException(
            "enacted governance roots unknown: InvalidPrevGovActionId cannot be checked for the"
                + " hard-fork initiation proposing "
                + Long.toUnsignedString(proposed.major())
                + "."
                + proposed.exactMinor()
                + " in tx "
                + id(tx)
                + " (G1/H1, fail-closed admission)");
      }
    }
    if (followed == null || pvCanFollow(followed, proposed)) {
      return;
    }
    // ConwayGovPredFailure.ProposalCantFollow (GOV Sum 10): the previous action as proposed, then
    // Mismatch {supplied = the proposed version, expected = the version it had to follow}.
    throw new ValidationException(
        "hard-fork initiation proposes protocol version "
            + Long.toUnsignedString(proposed.major())
            + "."
            + proposed.exactMinor()
            + ", which cannot follow "
            + Long.toUnsignedString(followed.major())
            + "."
            + followed.exactMinor()
            + " (ProposalCantFollow) in tx "
            + id(tx),
        new ConwayApplyTxErr.ProposalCantFollow(
            previous.map(p -> new Transaction.Input(p.txId(), p.index())).orElse(null),
            proposed.major(),
            proposed.exactMinor(),
            followed.major(),
            followed.exactMinor()));
  }

  /**
   * R1: {@code proposal} has no parent, and its purpose's root is one only bean's own RATIFY tally
   * vouches for ({@link EnactedGovView#ownTallyRoots}): the "no parent beside an enacted root"
   * refusal would rest on that tally.
   */
  private boolean noParentBesideAnOwnTallyRoot(Governance.ProposalProcedure proposal) {
    EnactedGovView view = enactedGovView;
    if (view == null || proposal.action().prevActionId().isPresent()) {
      return false;
    }
    return RatifyRules.purposeOf(proposal.action())
        .map(view.ownTallyRoots()::contains)
        .orElse(false);
  }

  /**
   * The parent of {@code proposals[index]} is named, and is neither tabled in the governance state
   * nor proposed earlier in the same transaction: a "dangling" parent, whose refusal rests on the
   * tabled set's completeness.
   */
  private boolean parentNotTabled(
      Transaction tx, int index, Governance.ProposalProcedure proposal) {
    Optional<Governance.GovActionId> prev = proposal.action().prevActionId();
    if (prev.isEmpty()) {
      return false;
    }
    Governance.GovActionId id = prev.get();
    boolean ownEarlier =
        Arrays.equals(id.txId(), tx.txId()) && id.index() >= 0 && id.index() < index;
    return !ownEarlier && (govState == null || govState.proposal(id).isEmpty());
  }

  /**
   * Whether {@code proposal} is a {@code HardForkInitiation} whose parent is the enacted hard-fork
   * root of a usable {@link HardForkBase}: that base places it (upstream {@code mPrev ==
   * grHardForkL}) without the {@link EnactedGovView}, the hard-fork lineage's root being exactly
   * the base's.
   */
  private boolean chainsOnTheKnownHardForkRoot(Governance.ProposalProcedure proposal) {
    HardForkBase base = hardForkBase;
    return proposal.action() instanceof Governance.GovAction.HardForkInitiation hardFork
        && base != null
        && !base.boundaryPending()
        && base.enacted().major() == protocolMajor
        && hardFork.prevActionId().equals(base.root());
  }

  /**
   * H1: whether {@code GovTxRules.prevActionChains} can judge the parent of {@code proposal}
   * (upstream {@code InvalidPrevGovActionId}) on this validator: it needs the governance state,
   * and, for a parent that is not one of this transaction's earlier proposals, the enacted roots.
   */
  private boolean prevActionJudged(
      Transaction tx,
      Governance.ProposalProcedure proposal,
      Optional<Governance.GovActionId> previous) {
    if (govState == null) {
      return false;
    }
    if (enactedGovView != null) {
      return true;
    }
    int index = tx.governanceProposals().indexOf(proposal);
    return previous.isPresent()
        && Arrays.equals(previous.get().txId(), tx.txId())
        && previous.get().index() >= 0
        && previous.get().index() < index;
  }

  /**
   * The action tabled under {@code id} in the state before the transaction being judged: the parent
   * or pass-local governance state when one is pinned, else the resolver this validator was built
   * with (which answers "unknown" unless a caller supplied one).
   */
  private Optional<Governance.GovAction> tabledBefore(Governance.GovActionId id) {
    return govState == null
        ? govActionResolver.apply(id)
        : govState.proposal(id).map(Governance.ProposalProcedure::action);
  }

  /**
   * Upstream {@code pvCanFollow} ({@code Shelley/PParams.hs:301-309} at {@code a8202cd7f3}; {@code
   * :298-306} at {@code cardano-ledger-conway-1.22.1.0}): {@code proposed} is the next major with
   * minor 0, or the same major with the next minor. Both fields are unsigned.
   *
   * <p>The next minor is counted as each revision counts it and accepted if either does: the
   * relays' minor is a {@code Natural} ({@code BaseTypes.hs:209}), the pin's a {@code Word32}
   * ({@code BaseTypes.hs:212}) whose {@code + 1} wraps, so after minor {@code 2^32 - 1} the pin's
   * successor is 0 and the relays' is {@code 2^32}. The next major has no upper bound here:
   * upstream's {@code succVersion} stops at the highest version its build knows ({@code
   * MaxVersion}, 13 in both), which is a property of the build and not of the chain, and upstream's
   * own comment at {@code Gov.hs:687-688} holds that the enacted major is always below it.
   */
  private static boolean pvCanFollow(
      Governance.ProtocolVersion followed, Governance.ProtocolVersion proposed) {
    if (followed.major() != -1L
        && proposed.major() == followed.major() + 1
        && proposed.exactMinor().signum() == 0) {
      return true;
    }
    if (proposed.major() != followed.major()) {
      return false;
    }
    boolean nextNatural =
        proposed.exactMinor().equals(followed.exactMinor().add(java.math.BigInteger.ONE));
    boolean nextWord32 =
        followed.exactMinor().equals(java.math.BigInteger.valueOf(0xFFFF_FFFFL))
            && proposed.exactMinor().signum() == 0;
    return nextNatural || nextWord32;
  }

  /**
   * Upstream's {@code Just (pvMajor newProtVer) > succVersion (pvMajor current)} in {@code
   * preceedingHardFork}: the proposed major is more than one above the enacted one. Such a proposal
   * is compared with the enacted version, which it can never follow.
   */
  private static boolean majorBeyondNext(
      Governance.ProtocolVersion enacted, Governance.ProtocolVersion proposed) {
    return enacted.major() != -1L
        && Long.compareUnsigned(proposed.major(), enacted.major() + 1) > 0;
  }

  /**
   * GOV {@code DisallowedVoters}: a voter may vote only on a gov action its role is permitted to
   * vote on (cardano-ledger {@code checkVotersAreValid} / {@code voting*ThresholdInternal}). The
   * role×action matrix is a function of the action alone, so this judges every vote whose action
   * resolves. A vote on an unresolved action never reaches it on an admission validator or with the
   * state required: {@link #requireVoteActionsAndBootstrap} refuses it first ({@code
   * GovActionsDoNotExist}, or the state is unavailable; G2). Only chain data judged without a
   * required governance state leaves it unjudged, so an incomplete record never refuses a followed
   * block. A no-op when the tx casts no votes.
   *
   * <p>This is the last test of the vote group. {@code GovActionsDoNotExist} and {@code
   * DisallowedVotesDuringBootstrap} come before it, and {@code VotingOnExpiredGovAction} between
   * (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:605-608}): see {@link
   * #requireVoteActionsAndBootstrap} and {@link #requireVotesNotExpired}.
   */
  private void requireDisallowedVoters(Transaction tx) {
    for (Map.Entry<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> entry :
        tx.governance().votes().entrySet()) {
      Governance.Voter voter = entry.getKey();
      for (Governance.GovActionId actionId : entry.getValue().keySet()) {
        Optional<Governance.GovAction> action = votedAction(tx, actionId);
        if (action.isPresent() && !voterMayVoteOn(voter.role(), action.get())) {
          // ConwayGovPredFailure.DisallowedVoters (GOV Sum 5): NonEmpty (Voter, GovActionId). The
          // Governance.Role ordinal is exactly the wire Voter tag (0 CC-key … 4 pool) (#102).
          ConwayApplyTxErr.Voter wireVoter =
              new ConwayApplyTxErr.Voter(voter.role().ordinal(), voter.hash());
          throw new ValidationException(
              "voter "
                  + voter.role()
                  + " not allowed to vote on "
                  + action.get().getClass().getSimpleName()
                  + " (DisallowedVoters) in tx "
                  + id(tx),
              new ConwayApplyTxErr.DisallowedVoters(
                  List.of(
                      new ConwayApplyTxErr.VoterVote(
                          wireVoter, new Transaction.Input(actionId.txId(), actionId.index())))));
        }
      }
    }
  }

  /**
   * The first two tests of the vote group, in the order {@code conwayGovTransition} runs them
   * (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:605-607}; the same lines in
   * {@code cardano-ledger-conway-1.22.1.0}): {@code GovActionsDoNotExist} when the governance state
   * is required or the validator is an admission validator (G2: one without any governance state
   * refuses the vote as unjudgeable; chain data without a required state defers), then {@code
   * DisallowedVotesDuringBootstrap} while {@link #protocolMajor} is the bootstrap major. They run
   * before {@code VotingOnExpiredGovAction} ({@link #requireVotesNotExpired}), which runs before
   * the role matrix ({@link #requireDisallowedVoters}), so a transaction with several of these
   * defects is named as the stock node names it. The verdict of a transaction is the same in any
   * order.
   */
  private void requireVoteActionsAndBootstrap(Transaction tx) {
    for (Map.Entry<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> entry :
        tx.governance().votes().entrySet()) {
      Governance.Voter voter = entry.getKey();
      for (Governance.GovActionId actionId : entry.getValue().keySet()) {
        Optional<Governance.GovAction> action = votedAction(tx, actionId);
        if (action.isEmpty() && !govStateRequired && registrationRules && govState == null) {
          // G2: an admission validator (the mempool, the forge re-check) without the governance
          // state cannot tell an unknown action from one it does not hold, so it cannot judge
          // GovActionsDoNotExist, DisallowedVotesDuringBootstrap or DisallowedVoters. It refuses
          // the vote rather than admit (and forge) one every stock node may refuse.
          throw new ValidationException(
              "governance state unavailable: GovActionsDoNotExist / DisallowedVoters cannot be"
                  + " checked for the vote on "
                  + HEX.formatHex(actionId.txId())
                  + "#"
                  + actionId.index()
                  + " in tx "
                  + id(tx)
                  + " (G2, fail-closed admission)");
        }
        if (action.isEmpty() && (govStateRequired || registrationRules)) {
          // GOV GovActionsDoNotExist: the action is neither in the governance state the vote is
          // judged against nor proposed by this transaction (Gov.hs:604-605 at a8202cd7f3). An
          // admission validator judges it against the state it holds (G2); chain data only when
          // the state is required, so an incomplete record never refuses a followed block.
          throw new ValidationException(
              "governance action does not exist (GovActionsDoNotExist) in tx " + id(tx),
              new ConwayApplyTxErr.GovActionsDoNotExist(
                  List.of(new Transaction.Input(actionId.txId(), actionId.index()))));
        }
        if (action.isPresent()
            && protocolMajor == CONWAY_BOOTSTRAP_MAJOR
            && !voterMayVoteDuringBootstrap(voter.role(), action.get())) {
          // ConwayGovPredFailure.DisallowedVotesDuringBootstrap (GOV Sum 13). No structured form
          // is modelled for it yet, so the reject carries the text reason.
          throw new ValidationException(
              "voter "
                  + voter.role()
                  + " not allowed to vote on "
                  + action.get().getClass().getSimpleName()
                  + " during the bootstrap phase (DisallowedVotesDuringBootstrap) in tx "
                  + id(tx));
        }
      }
    }
  }

  /**
   * The action a vote in {@code tx} targets, as upstream resolves it: against the parent (or
   * pass-local) governance state <em>plus the proposals {@code tx} itself tables</em>. L-GOV2:
   * cardano-ledger folds a transaction's proposals before judging its votes ({@code curGovActionIds
   * = proposalsActionsMap proposals}, {@code Conway/Rules/Gov.hs:569-592}), so a transaction may
   * vote on the action it proposes. Resolving against the parent state alone false-rejected that
   * chain-valid transaction with {@code GovActionsDoNotExist} once {@link #requireGovState} was
   * armed. A proposal's id is {@code (txId, index)}.
   */
  private Optional<Governance.GovAction> votedAction(
      Transaction tx, Governance.GovActionId actionId) {
    List<Governance.ProposalProcedure> own = tx.governanceProposals();
    if (actionId.index() >= 0
        && actionId.index() < own.size()
        && Arrays.equals(actionId.txId(), tx.txId())) {
      return Optional.of(own.get(actionId.index()).action());
    }
    return govState == null
        ? govActionResolver.apply(actionId)
        : govState.proposal(actionId).map(Governance.ProposalProcedure::action);
  }

  /**
   * The GOV role×action voting matrix — the cases cardano-ledger marks {@code NoVotingAllowed}
   * ({@code a8202cd7f3}, {@code Conway/Governance/Internal.hs}): the constitutional committee may
   * not vote on NoConfidence/UpdateCommittee ({@code votingCommitteeThresholdInternal}, {@code
   * :452-454}), and stake pools may not vote on NewConstitution/TreasuryWithdrawals, nor on a
   * ParameterChange whose update touches no {@code SecurityGroup} parameter ({@code
   * votingStakePoolThresholdInternal} and its {@code paramChangeThreshold}, {@code :387-406}).
   * DReps may vote on every action ({@code votingDRepThresholdInternal}, {@code :521-532}).
   *
   * <p>The groups of an update are {@link PParamGroups#modifiedGroups}, the classification
   * ratification already uses for the same action ({@link RatifyThresholds#spoThreshold}), so a
   * vote is refused exactly when ratification would not count it.
   */
  private static boolean voterMayVoteOn(Governance.Role role, Governance.GovAction action) {
    return switch (role) {
      case CC_HOT_KEY, CC_HOT_SCRIPT ->
          !(action instanceof Governance.GovAction.NoConfidence
              || action instanceof Governance.GovAction.UpdateCommittee);
      case POOL_KEY ->
          switch (action) {
            case Governance.GovAction.NewConstitution ignored -> false;
            case Governance.GovAction.TreasuryWithdrawals ignored -> false;
            case Governance.GovAction.ParameterChange change ->
                PParamGroups.modifiedGroups(change.protocolParamUpdate()).touchesSecurity();
            default -> true;
          };
      case DREP_KEY, DREP_SCRIPT -> true;
    };
  }

  /**
   * GOV {@code checkBootstrapVotes} (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Gov.hs:378-391}): while {@code hardforkConwayBootstrapPhase} holds (protocol major
   * 9, {@code Conway/Era.hs:257-258}) a DRep may vote on an InfoAction only, and a committee member
   * or a stake pool only on a bootstrap action — ParameterChange, HardForkInitiation, InfoAction
   * ({@code isBootstrapAction}, {@code Gov.hs:633-639}).
   */
  private static boolean voterMayVoteDuringBootstrap(
      Governance.Role role, Governance.GovAction action) {
    return switch (role) {
      case DREP_KEY, DREP_SCRIPT -> action instanceof Governance.GovAction.InfoAction;
      case CC_HOT_KEY, CC_HOT_SCRIPT, POOL_KEY -> isBootstrapAction(action);
    };
  }

  /**
   * {@code isBootstrapAction} (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Gov.hs:633-
   * 639}): {@code ParameterChange} (any update), {@code HardForkInitiation} and {@code InfoAction}.
   */
  private static boolean isBootstrapAction(Governance.GovAction action) {
    return action instanceof Governance.GovAction.ParameterChange
        || action instanceof Governance.GovAction.HardForkInitiation
        || action instanceof Governance.GovAction.InfoAction;
  }

  /**
   * RV3: GOV {@code checkBootstrapProposal} for every proposal of {@code tx}, in order (see {@link
   * #requireBootstrapProposal}). Public for the mempool's early phase-1 GOV read (NDC-12), which
   * runs ahead of the scripts as {@link #requireWellFormedProposals} does.
   */
  public void requireBootstrapProposals(Transaction tx) {
    for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
      requireBootstrapProposal(tx, proposal);
    }
  }

  /**
   * RV3: GOV {@code checkBootstrapProposal} (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Gov.hs:435-443}): while {@code hardforkConwayBootstrapPhase} holds (protocol major
   * 9, {@code Conway/Era.hs:257-258}) a proposal whose action is not a bootstrap action ({@link
   * #isBootstrapAction}) fails with {@code DisallowedProposalDuringBootstrap} (GOV Sum 12). It is
   * the first test {@code processProposal} runs ({@code Gov.hs:483-484}), unconditional on every
   * path that runs GOV, gated on the protocol major exactly as the vote half ({@link
   * #requireVoteActionsAndBootstrap}) is.
   */
  private void requireBootstrapProposal(Transaction tx, Governance.ProposalProcedure proposal) {
    if (protocolMajor == CONWAY_BOOTSTRAP_MAJOR && !isBootstrapAction(proposal.action())) {
      String reason =
          proposal.action().getClass().getSimpleName()
              + " may not be proposed during the bootstrap phase"
              + " (DisallowedProposalDuringBootstrap) in tx "
              + id(tx);
      byte[] encoded;
      try {
        // RV3 review N3-1: the envelope carries the procedure, as upstream's does.
        encoded = ConwayEncoders.proposalProcedure(proposal);
      } catch (RuntimeException notEncodable) {
        // A typed procedure that cannot give upstream's bytes (no anchor: only a hand-built one)
        // is refused with the text reason alone, never with an envelope a client cannot decode.
        throw new ValidationException(reason);
      }
      throw new ValidationException(
          reason, new ConwayApplyTxErr.DisallowedProposalDuringBootstrap(encoded));
    }
  }

  /** The transaction's serialized size must not exceed the {@code maxTxSize} parameter. */
  void requireMaxTxSize(long size) {
    if (pparams == null || (!pparams.maxTxSizePresent() && pparams.maxTxSize() <= 0)) {
      return;
    }
    if (size > pparams.maxTxSize()) {
      // ConwayUtxoPredFailure.MaxTxSizeUTxO (UTXO Sum 3): Mismatch → [measured, max] (#102).
      throw new ValidationException(
          "tx size " + size + " exceeds maxTxSize " + pparams.maxTxSize(),
          new ConwayApplyTxErr.MaxTxSize(size, pparams.maxTxSize()));
    }
  }

  /**
   * The expiry half of {@link #requireValidityInterval(Transaction, long)}: whether {@code at} is
   * at or past {@code interval}'s {@code invalid_hereafter}. The bound is exclusive ({@code slot <
   * invalid_hereafter} is valid) and compared unsigned (PLT2-1). The mempool's prompt expiry
   * eviction calls this so it removes exactly what the revalidate's interval check drops; the
   * caller skips a negative {@code at} (no tip known), as the public check does.
   */
  static boolean expiredAt(Transaction.ValidityInterval interval, long at) {
    return interval.hasExpiredAt(at);
  }

  /**
   * The containing block's slot must lie within the transaction's validity interval: {@code
   * invalid_before <= slot < invalid_hereafter}. Skipped when no slot context is supplied (bare
   * unit-test path).
   */
  private void requireValidityInterval(Transaction tx, OptionalLong slot) {
    recordValidationSlot(slot);
    if (slot.isEmpty()) {
      return;
    }
    long at = slot.getAsLong();
    Transaction.ValidityInterval interval = tx.validityInterval();
    // PLT2-1: SlotNo is an unsigned Word64 — invalid_hereafter (and, defensively,
    // invalid_before) in [2^63, 2^64-1] arrives as a negative long. Signed comparisons
    // would read every representable slot as expired against such a bound; unsigned
    // comparison keeps the tx inside its interval exactly as upstream computes it.
    if (!interval.hasStartedAt(at)) {
      // OutsideValidityIntervalUTxO (UTXO Sum 2): the tx's ValidityInterval + the current slot
      // (#102).
      throw new ValidationException(
          "tx not yet valid (slot "
              + at
              + " < invalid_before "
              + interval.start().getAsLong()
              + ") in tx "
              + id(tx),
          new ConwayApplyTxErr.OutsideValidityInterval(interval.start(), interval.end(), at));
    }
    if (expiredAt(interval, at)) {
      throw new ValidationException(
          "tx expired (slot "
              + at
              + " >= invalid_hereafter "
              + interval.end().getAsLong()
              + ") in tx "
              + id(tx),
          new ConwayApplyTxErr.OutsideValidityInterval(interval.start(), interval.end(), at));
    }
  }

  /**
   * Validate (inputs, witnesses, conservation, min-UTxO, network) and apply a bare transaction.
   *
   * <p><b>Rule order (NDC-5 / O1).</b> The groups run in cardano-ledger's {@code LEDGER} → {@code
   * UTXOW} → {@code UTXO} order ({@code Conway/Rules/Ledger.hs}: reference-script cap :381,
   * withdrawals-delegated :396, CERTS :411, GOV :426, then UTXOW :445 unconditionally; both {@code
   * a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0}), so the <em>first reported</em> failure
   * of a transaction with several defects is the one the stock node reports. Every rule here is a
   * read that runs before {@link #spendAndProduce}, so the order moves only which predicate is
   * named first, never whether the transaction is admitted.
   */
  public void applyTransaction(Transaction tx, WitnessSet witnessSet) {
    applyTransaction(tx, witnessSet, totalReferenceScriptsSize(tx));
  }

  /**
   * R5-S1-005: {@link #applyTransaction(Transaction, WitnessSet)} over an already-measured
   * reference-script total, so a caller that already walked the reference inputs (the mempool) does
   * not walk them again. A negative total is measured here, so a caller without one stays exact.
   */
  public void applyTransaction(Transaction tx, WitnessSet witnessSet, long refScriptsBytes) {
    long measured = refScriptsBytes < 0 ? totalReferenceScriptsSize(tx) : refScriptsBytes;
    // WS74-B: the AdmissionCostProbe markers below are default-off measurement hooks (no-ops).
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.INPUTS);
    // INPUTS: bean's precondition (it resolves the UTxO view every later rule reads), then the
    // two LEDGER tests that precede CERTS.
    requireInputs(tx);
    requireRefScriptSizeCap(
        tx, measured); // RUL-03 — LEDGER validateRefScriptSize, binds at admission too
    // #204: the drain rule binds at admission too — a withdrawal that does not empty its account is
    // rejected by the node, so bean must not admit (and then diffuse or forge) one.
    // NDC-11 (00125): when the delegation rule refuses, the drain rule is still judged
    // (read-only, against the same accounts) and collected alongside the primary refusal.
    try {
      requireWithdrawalsDelegated(tx); // ISVALID-GAPS item 2: enforced at admission
    } catch (ValidationException primary) {
      throw withDrainSecondary(primary, tx, witnessSet);
    }
    // CERTS
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PHASE1_RULES);
    requireWithdrawals(tx, withdrawalRuleFor(tx, witnessSet));
    // Ahead of conservation: it is what makes conservation's declared deposit/refund inputs
    // trustworthy (BEAN-AR-20260818-04).
    requireCertificateDeposits(tx);
    requireStakeRegistrations(tx); // DELEG membership at the tip; armed validators only
    // NDC-4 DELEG Sum 6 before Sum 5: Deleg.hs:231-233 checks a StakeVote's pool before its DRep.
    requireDelegateePoolsRegistered(tx); // armed validators only
    // GOVCERT membership and the DELEG delegatee DRep at the tip; armed validators only
    requireDRepRegistrations(tx);
    // NDC-4 POOL Sum 0, ahead of the epoch bound (Pool.hs:308 precedes :309); armed validators only
    requirePoolRetirementsRegistered(tx);
    // WS47 / W42-7-R1: under W42 the occurrence count replaces the duplication refusal (the same
    // dispatch the O1(d)-reordered group below uses); the check is pure, so judging it in both
    // groups reports the same verdict twice.
    requirePoolVrfKey(tx);
    requirePoolRewardAccountNetwork(tx); // POOL Sum 4 WrongNetworkPOOL
    requirePoolMetadataHash(tx); // POOL Sum 5 PoolMedataHashTooBig
    requirePoolMinCostArmed(tx); // NDC-4 POOL Sum 3 StakePoolCostTooLowPOOL; armed validators only
    requireLeiosKeyRegistrations(tx, true); // D-POP: CERT tag-19 rule (both halves)
    // GOV
    // NDC-B4: GOV Sum 18 precedes the proposal fold (Gov.hs:478-481 against :568-570)
    requireElectedCommitteeVoters(tx); // GOV Sum 18 (pv > 10), before the proposals
    requireGovernanceProposals(tx, armedGate); // GOV: proposal deposit + reward-account network
    requireVotersRegistered(tx); // GOV: a DRep/committee voter exists; armed validators only
    requirePoolVotersExist(tx, armedGate); // GOV: a stake-pool voter exists; armed validators only
    requireNotUnelectedBeforeEleven(tx); // MEMPOOL rule (pv <= 10), after the structured ones
    requireVoteActionsAndBootstrap(tx); // GOV: action exists, bootstrap-phase voters
    requireVotesNotExpired(tx, armedGate, OptionalLong.empty()); // GOV: not an expired action
    requireDisallowedVoters(tx); // GOV: voter role allowed for the voted action type
    // UTXOW, in upstream's order (L5, Babbage Utxow.hs:364-387): failing native scripts, TX-10
    // (extraneous then missing), the plan's datum/redeemer tests, then the signatures.
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.WITNESSES);
    witnesses.requireNativeScripts(tx, witnessSet, tx.inputs());
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PHASE1_RULES);
    witnesses.requireScriptWitnesses(tx, witnessSet, tx.inputs()); // TX-10
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.SCRIPT_PLAN);
    ScriptPurposePlan.enforce(
        tx,
        witnessSet,
        utxo,
        scriptPlanEnforce,
        protocolMajor,
        Set.of(),
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        null,
        effectiveMajor(),
        nativeScriptMemo);
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.WITNESSES);
    witnesses.requireVkeyWitnesses(tx, witnessSet);
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PHASE1_RULES);
    // R5-S1-003: the drain/deposit/registration/VRF/cost/network/metadata/key rules above ran
    // before the witnesses and are pure reads of the transaction and the pinned views, so the
    // post-witness re-check is removed — the first verdict stands.
    // NDC-2: UTXOW Sum 16 / 17, enforced at admission. After the missing / extraneous script test:
    // babbageMissingScripts runs at Dijkstra Utxow.hs:277 and validateScriptsWellFormed at :301
    // (pin d93c6546), so a tx that is both reports ExtraneousScriptWitnessesUTXOW first.
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.WELL_FORMED);
    requireScriptsWellFormed(tx, witnessSet);
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.PHASE1_RULES);
    // UTXO
    requireValueConservation(tx);
    // TX-MINUTXO: the min-UTxO rule binds on the mempool admission path too, not only on the block
    // path — the node rejects a below-min output (OutputTooSmallUTxO) at admission, so bean must
    // not
    // admit (and then diffuse) such a tx. A no-op without protocol parameters (relaxed/test path).
    requireMinUtxo(tx);
    // TX-8: the maxValueSize / maxCollateralInputs / maxTxExUnits limits also bind at admission.
    requireValueSize(tx);
    requireCollateralInputs(tx);
    requireExUnits(tx, witnessSet);
    // ISVALID-GAPS item 1: strict at admission; an era delegate can select the block policy.
    // This path has no slot, so it compares with the current treasury.
    recheckTreasuryValue(tx);
    // BEAN-AR2-02: feesOK Part 2 binds at admission too — the node's mempool refuses a
    // redeemers-bearing tx whose collateral is absent, script-locked, non-ada, short of the
    // percentage, or mismatched against the declared total, so bean must not admit (and then
    // diffuse and pack) one. Before this, admission ran the count cap alone. Ordered after the
    // ExUnits cap for the same reason as the block path.
    if (!witnessSet.redeemers().isEmpty()) {
      requireCollateralRules(tx);
    } else {
      // L-COLW: the redeemer-less hole in the collateral-existence check — see the block path.
      requireCollateralInputsResolve(tx);
    }
    // Network checks bind in the mempool too, not only on the block path — the node rejects a
    // wrong-network output / withdrawal / body-network at admission (TX-6).
    //
    // The calls above and below — minUtxo, valueSize, collateralInputs, exUnits, network,
    // outputAddresses, bodyNetworkId — ARE the AdmissionRules set. They stay spelled out here
    // rather than routed through requireOutputRules/requireTransactionCaps so the groups above
    // keep their upstream order (it is observable in reject reasons, even though the rules
    // commute for the verdict). Adding one here means adding it to the seam as well, or the
    // Dijkstra per-level path silently stops enforcing it.
    requireNetwork(tx);
    requireOutputAddresses(tx, false);
    requireBodyNetworkId(tx);
    AdmissionCostProbe.enter(AdmissionCostProbe.Phase.APPLY);
    spendAndProduce(tx);
    // #204: the tx is now accepted, so a pass judging later transactions must see its drains and
    // registrations — otherwise two held txs both "drain" the same account and the block is
    // invalid.
    recordAccountEffects(tx);
    recordCertificateEffects(tx);
    recordDRepRegistrationEffects(tx);
    recordGovernanceEffects(tx);
  }

  /**
   * Run only the per-transaction UTXO + UTXOW rules — inputs-exist ({@code BadInputsUTxO}), every
   * vkey witness valid over the tx id, every key-locked input / required signer witnessed, every
   * native script satisfied, and the TX-10 missing/extraneous script-witness checks —
   * <b>without</b> value conservation, the size/min-UTxO/network admission rules, or any UTxO
   * mutation. The transaction is left unapplied (no spend/produce).
   *
   * <p>This is the seam a <em>hierarchical</em> caller needs: the Dijkstra era nests {@code
   * sub_transaction}s under a parent, and value conservation is the <em>aggregate</em> of the
   * parent and all its sub-transactions (a sub-tx carries no fee), while the inputs-exist and
   * witnessing rules are <em>per level</em> (cardano-ledger {@code Dijkstra/UTxO.hs}). The Dijkstra
   * validator runs this per level and then computes the aggregate balance itself. It does not
   * change the single-level Conway path ({@link #applyTransaction}), which still bundles
   * conservation + apply.
   *
   * <p><b>It also runs the declared-coin rule of the level's certificates</b> ({@link
   * #requireCertificateDeposits}; E3, N9), which is neither UTXO nor UTXOW. The aggregate balance
   * the hierarchical caller computes counts what each level's certificates <em>declare</em>: a
   * deposit as produced, a refund as consumed. Upstream counts the protocol's deposit and the
   * recorded one instead (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:78-137}), and DELEG and GOVCERT are what
   * make the declared coin equal to it ({@code Conway/Rules/Deleg.hs:205-214, :245-259}, {@code
   * Conway/Rules/GovCert.hs:210-218, :234-242}). {@link #applyTransaction} runs that rule ahead of
   * its own conservation for the same reason; a caller that conserves by itself reaches neither, so
   * the rule rides the one seam every level of a hierarchy goes through. Without it a level could
   * register for one lovelace, or declare any refund and pay it out.
   */
  public void requireInputsAndWitnesses(Transaction tx, WitnessSet witnessSet) {
    requireInputs(tx);
    // L5: UTXOW in upstream's order — failing native scripts, TX-10, the plan, the signatures.
    witnesses.requireNativeScripts(tx, witnessSet, tx.inputs());
    if (!witnesses.judgesHierarchyLevel()) {
      // A19: a hierarchy level leaves both to requireHierarchyScriptWitnesses
      // (setHierarchyScripts).
      witnesses.requireScriptWitnesses(tx, witnessSet, tx.inputs()); // TX-10
    }
    ScriptPurposePlan.enforce(
        tx,
        witnessSet,
        utxo,
        scriptPlanEnforce,
        protocolMajor,
        hierarchySupplementalDatumHashes,
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        hierarchyScripts,
        effectiveMajor(),
        nativeScriptMemo);
    witnesses.requireVkeyWitnesses(tx, witnessSet);
    // NDC-2: SubUtxow runs validateScriptsWellFormedTxOuts at every level (Dijkstra
    // Rules/SubUtxow.hs:262-263), the top level the Babbage test (Utxow.hs:301, pin d93c6546).
    // After the missing / extraneous script test (Utxow.hs:277), so a tx that is both reports
    // ExtraneousScriptWitnessesUTXOW first. The top transaction of a hierarchy defers it
    // (setScriptWellFormedDeferred): its extraneous test is the aggregate over every level, which
    // the caller runs after the sub-transactions, and UTXOW's well-formedness follows that.
    if (!scriptWellFormedDeferred) {
      requireScriptsWellFormed(tx, witnessSet);
    }
    // What makes the caller's aggregate conservation trustworthy (E3, N9): see the javadoc.
    requireCertificateDeposits(tx);
  }

  public boolean contains(Transaction.Input input) {
    return utxo.containsKey(input);
  }

  /**
   * PLT-2: the read-only phase-1 checks the mempool runs BEFORE any phase-2 CEK evaluation: UTxO
   * input presence ({@code BadInputsUTxO}/{@code InputSetEmptyUTxO}), output and withdrawal
   * network, and the UTXOW witness rule (required-witness presence, signature validity against the
   * preverified cache, native-script satisfaction). Pure reads over the transaction and this
   * validator's UTxO view — no overlay mutation — so running these here and again inside {@link
   * #applyTransaction} changes no verdict, only its cost order.
   */
  public void requirePrePhase2Checks(Transaction tx, WitnessSet witnessSet) {
    requireInputs(tx);
    requireNetwork(tx);
    // L5: the UTXOW tests in upstream's order (Babbage Utxow.hs:364-387), the plan included, so
    // the refusal this pre-check reports first is the one applyTransaction would.
    witnesses.requireNativeScripts(tx, witnessSet, tx.inputs());
    witnesses.requireScriptWitnesses(tx, witnessSet, tx.inputs()); // TX-10
    ScriptPurposePlan.enforce(
        tx,
        witnessSet,
        utxo,
        scriptPlanEnforce,
        protocolMajor,
        Set.of(),
        guards,
        orderedGuards,
        plutusV4WitnessScripts,
        null,
        effectiveMajor(),
        nativeScriptMemo);
    witnesses.requireVkeyWitnesses(tx, witnessSet);
  }

  public int utxoSize() {
    return utxo.size();
  }

  private void requireInputs(Transaction tx) {
    // TX-13: the node rejects a transaction with no inputs (InputSetEmptyUTxO) — every valid tx
    // spends at least one input (if only to pay the fee), so bean must too.
    if (tx.inputs().isEmpty()) {
      // ConwayUtxoPredFailure.InputSetEmptyUTxO (UTXO Sum 4, no args) (#102).
      throw new ValidationException(
          "transaction has no inputs (InputSetEmptyUTxO) in tx " + id(tx),
          new ConwayApplyTxErr.InputSetEmpty());
    }
    requireNotAllInputsSpent(tx); // the MEMPOOL rule's duplicate guard (armed validators only)
    // TX / UTXO BadInputsUTxO: collect *all* inputs missing from the UTxO (the ledger reports them
    // as a Set, not just the first), so the LocalTxSubmission reject can carry the full structured
    // ConwayApplyTxErr.BadInputsUtxo (#42(B)) — not only a text reason.
    List<Transaction.Input> missing = new ArrayList<>();
    for (Transaction.Input input : tx.readInputs()) {
      if (!utxo.containsKey(input)) {
        missing.add(input);
      }
    }
    if (!missing.isEmpty()) {
      String detail = missing.size() == 1 ? missing.get(0).toString() : missing.toString();
      throw new ValidationException(
          "input not found in UTxO: " + detail, new ConwayApplyTxErr.BadInputsUtxo(missing));
    }
  }

  /**
   * CN78: the MEMPOOL rule's duplicate guard (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Mempool.hs:116-123}): {@code notAllSpent = any (`Map.member` utxo) inputs}, and
   * {@code notAllSpent ?! ConwayMempoolFailure "All inputs are spent. Transaction has probably
   * already been included"}, after which {@code whenFailureFreeDefault} skips LEDGER. So a
   * transaction none of whose spend inputs is in the UTxO (typically a resubmission of one a block
   * has confirmed) is refused by the mempool with that text, not with {@code BadInputsUTxO}; one
   * with at least one live input still reaches LEDGER and reports the missing ones as {@code
   * BadInputsUTxO}. Admission policy only, like {@link #requireNotUnelectedBeforeEleven}: armed
   * validators judge it, a followed block never does (LEDGER has no such test). Not judged for a
   * transaction with no inputs ({@code InputSetEmptyUTxO} keeps that report) or from the Dijkstra
   * major, whose mempool rule has its own constructor ({@code AllInputsAreSpent}).
   */
  private void requireNotAllInputsSpent(Transaction tx) {
    if (!registrationRules || protocolMajor >= DIJKSTRA_FIRST_MAJOR || tx.inputs().isEmpty()) {
      return;
    }
    for (Transaction.Input input : tx.inputs()) {
      if (utxo.containsKey(input)) {
        return;
      }
    }
    throw new ValidationException(
        ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT + " in tx " + id(tx),
        new ConwayApplyTxErr.MempoolFailure(ConwayApplyTxErr.MempoolFailure.ALL_INPUTS_SPENT));
  }

  /**
   * L-COLW — the collateral third of upstream's {@code allInputs} scan.
   *
   * <p>{@code validateBadInputsUTxO utxo allInputs} with {@code allInputs = spendInputs ∪
   * collInputs ∪ refInputs} runs for <b>every</b> transaction ({@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:373-375}); catalogue FEE-51 spells
   * out the consequence: "a collateral input naming a non-existent {@code TxIn} fails with {@code
   * BadInputsUTxO} whether or not there are redeemers". bean's {@link #requireInputs} scans {@link
   * Transaction#readInputs()} = {@code inputs ∪ referenceInputs} only, and the collateral third was
   * reached solely through {@link #requireCollateralRules}, which upstream (and bean) gate on
   * non-empty redeemers. A redeemer-less transaction pledging an unresolvable collateral input
   * therefore escaped the check entirely.
   *
   * <p><b>Why it is a separate method rather than a widening of {@link #requireInputs}.</b>
   * Precedence. {@link #requireCollateralRules} already reports the collateral third — as {@code
   * NoCollateralInputs} when nothing resolves (upstream's Part 7 over the restricted map) and as
   * {@code BadInputsUTxO} when only some do — and upstream reaches {@code feesOK} before {@code
   * validateBadInputsUTxO}. Widening {@link #requireInputs}, which bean runs earlier than upstream
   * runs its scan, would preempt that and change the reported failure for a redeemers-bearing
   * transaction. This method is called only on the arms where {@link #requireCollateralRules} does
   * not run, so it is purely additive: it closes the hole and moves no existing verdict.
   *
   * <p>Public for the Dijkstra hierarchy path ({@code DijkstraLedgerValidator}), which reuses this
   * validator per level but never reaches the arms above: it calls this directly when neither the
   * top transaction nor any sub-transaction carries redeemers (PLT3-6).
   */
  public void requireCollateralInputsResolve(Transaction tx) {
    List<Transaction.Input> missing = new ArrayList<>();
    for (Transaction.Input input : tx.collateral().inputs()) {
      if (!utxo.containsKey(input)) {
        missing.add(input);
      }
    }
    if (!missing.isEmpty()) {
      throw new ValidationException(
          "collateral input not found in UTxO: "
              + (missing.size() == 1 ? missing.get(0).toString() : missing.toString()),
          new ConwayApplyTxErr.BadInputsUtxo(missing));
    }
  }

  /**
   * The withdrawal rule (#204) — upstream {@code testIncompleteAndMissingWithdrawals} / {@code
   * validateWithdrawals}. Every withdrawal must name a <b>registered</b> reward account, and the
   * amount it declares must satisfy the generation's amount test.
   *
   * <p>Classification follows upstream exactly:
   *
   * <ul>
   *   <li>the account is not registered (its credential is absent, or the account address is not a
   *       well-formed reward account) → {@code WithdrawalsMissingAccounts};
   *   <li>{@link WithdrawalRule#EXACT_DRAIN}: the declared coin differs from the account's live
   *       balance → {@code IncompleteWithdrawals} carrying {@code Mismatch(supplied, expected)};
   *   <li>{@link WithdrawalRule#ZERO_OR_EXACT_DRAIN} (CIP-0159 legacy mode, from W51A): a zero coin
   *       passes against any balance, any other coin must equal the balance or it is the same
   *       {@code IncompleteWithdrawals};
   *   <li>{@link WithdrawalRule#UP_TO_BALANCE}: the declared coin EXCEEDS the live balance → {@code
   *       ExceededBalancesInWithdrawals}, same {@code Mismatch} order;
   *   <li>otherwise the withdrawal is accepted — including a 0-lovelace withdrawal from a
   *       registered account whose balance is 0, since <em>registration</em>, not a non-zero
   *       balance, is the membership test.
   * </ul>
   *
   * <p><b>Which amount test.</b> Exact drain is the Conway rule and stays so ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:398} at cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0}). Dijkstra {@code prototype-2026w36} moved its own
   * check into the new ENTITIES rule and split it by {@code plutusLegacyMode} ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:288, :329-354}): a legacy
   * (Plutus V1–V3) transaction keeps exact drain, everything else is judged {@code declared <=
   * balance}. {@code prototype-2026w35} predates that commit and has no mode at all. {@link
   * #withdrawalRuleFor} is the one place that decision is made; see {@link
   * WitnessValidator#plutusLegacyMode} for the predicate and why both of its halves matter.
   *
   * <p>Failures are reported in one pass so a multi-withdrawal transaction names every offender,
   * matching upstream's non-empty maps.
   *
   * <p><b>Fails closed.</b> A transaction carrying any withdrawal while no {@link
   * RewardAccountView} is wired is rejected rather than admitted unchecked: an unenforceable rule
   * must never degrade into a silently-skipped one, which is the defect class this rule exists to
   * close. Transactions without withdrawals are unaffected and never consult the view.
   *
   * <p>Ordering: upstream runs this <em>before</em> DELEGS and UTXOW, so the balances compared
   * against are the pre-transaction ones — this transaction's own certificates have not been
   * applied. Calling it ahead of {@link #requireValueConservation} preserves that.
   *
   * <p>The #204 withdrawal drain rule for ONE transaction, against the accounts this validator was
   * pinned to.
   *
   * <p>Public for the Dijkstra hierarchical path (BEAN-AR-20260818-28), which validates each level
   * itself and never reaches {@link #applyTransaction}, so it has to invoke this rule explicitly.
   * Fails closed with no reward-account view wired, so exposing it cannot be used to skip the rule
   * — the worst a missing view does is refuse withdrawal-bearing transactions.
   */
  public void requireWithdrawalsDrainAccounts(Transaction tx) {
    requireWithdrawals(tx, WithdrawalRule.EXACT_DRAIN);
  }

  /**
   * As {@link #requireWithdrawalsDrainAccounts(Transaction)}, under an explicit amount test —
   * {@link #withdrawalRuleFor} computes the right one for a caller that holds the witness set.
   */
  public void requireWithdrawals(Transaction tx, WithdrawalRule rule) {
    List<Transaction.Withdrawal> withdrawals = tx.withdrawalEntries();
    if (withdrawals.isEmpty()) {
      return; // nothing to check — the overwhelmingly common case, and never needs the view
    }
    if (pinnedAccounts != null) {
      // Inside a pass: judge against the pass's single instant, never a fresh mid-pass resolution.
      requireWithdrawals(tx, pinnedAccounts, rule);
      return;
    }
    if (rewardAccounts == null) {
      throw new ValidationException(
          "withdrawal present but no reward-account state is wired, so the drain rule cannot be"
              + " enforced — refusing to validate tx "
              + id(tx)
              + " unchecked");
    }
    // ONE atomic resolution for every account this tx touches: a multi-withdrawal transaction must
    // be judged against a single instant, or a block landing mid-check yields a torn view.
    List<Credential> credentials = new ArrayList<>(withdrawals.size());
    for (Transaction.Withdrawal w : withdrawals) {
      credentials.add(Addresses.rewardAccountCredential(w.rewardAccount()));
    }
    requireWithdrawals(tx, rewardAccounts.lookup(credentials), rule);
  }

  /**
   * As {@link #requireWithdrawalsDrainAccounts(Transaction)}, but judged against {@code accounts}
   * facts the caller already holds — a frozen {@link RewardAccountView.Accounts} snapshot, or a
   * {@link RewardAccountView.Overlay} carrying a pass's accumulated effects.
   *
   * <p>This overload exists so a <b>whole revalidation, block-validation or forge-packing pass</b>
   * can share one base snapshot. Taking a snapshot per transaction is not sufficient at pass scope:
   * a pass could validate transaction A against version N, have a followed block advance the state
   * to N+1 mid-pass, and validate B against N+1 — so the pass's verdicts describe two different
   * ledger states and cannot all hold of the block it is deciding. The caller must therefore take
   * one snapshot and judge every relevant transaction against it; {@link
   * RewardAccountView.Accounts#version()} then identifies the single instant that was.
   *
   * <p>Static because the verdict is a pure function of the transaction and the account facts: it
   * reads no validator state, which is what lets the forge-packing recheck reuse it without
   * standing up a UTxO-bearing validator (#204).
   */
  static void requireWithdrawalsDrainAccounts(
      Transaction tx, RewardAccountView.AccountFacts accounts) {
    requireWithdrawals(tx, accounts, WithdrawalRule.EXACT_DRAIN);
  }

  /**
   * As {@link #requireWithdrawalsDrainAccounts(Transaction, RewardAccountView.AccountFacts)}, under
   * an explicit amount test.
   *
   * <p>Only the amount test differs between the two modes. Membership ({@code
   * WithdrawalsMissingAccounts}), the {@code covers} caller-bug guard, the malformed reward-account
   * branch and the one-pass-all-offenders reporting are IDENTICAL, because upstream routes both
   * branches through the same {@code categorizeWithdrawals} and only swaps the predicate applied to
   * the accounts that survive it ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:329-354} at cardano-ledger
   * {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}). Forking them would be a way to drift.
   *
   * <p>Public because a pass driver that holds only the account facts — the mempool's held-set
   * re-check and the forge's pre-signing re-check — has to apply the mode the transaction was
   * ADMITTED under, which it carries rather than recomputes.
   */
  public static void requireWithdrawals(
      Transaction tx, RewardAccountView.AccountFacts accounts, WithdrawalRule rule) {
    List<Transaction.Withdrawal> withdrawals = tx.withdrawalEntries();
    if (withdrawals.isEmpty()) {
      return;
    }
    List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> missing = new ArrayList<>();
    List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> incomplete = new ArrayList<>();
    List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> exceeded = new ArrayList<>();
    for (Transaction.Withdrawal w : withdrawals) {
      byte[] account = w.rewardAccount();
      Credential credential = Addresses.rewardAccountCredential(account);
      if (credential == null) {
        // Not a well-formed reward account, so there is no credential to resolve — upstream's
        // missing-account case, and never something the snapshot could have covered.
        missing.add(new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(account, w.coin()));
        continue;
      }
      if (!accounts.covers(credential)) {
        // The caller built a pass snapshot that omits an account this transaction withdraws from.
        // Treating "absent" as "unregistered" here would reject a perfectly valid withdrawal and
        // dress the bug up as a rule verdict, so surface it as the caller bug it is.
        throw new IllegalStateException(
            "reward-account snapshot does not cover an account withdrawn from by tx "
                + id(tx)
                + " — the caller's credential union is incomplete");
      }
      if (!accounts.isRegistered(credential)) {
        missing.add(new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(account, w.coin()));
        continue;
      }
      long balance = accounts.balanceOf(credential);
      switch (rule) {
        case EXACT_DRAIN -> {
          if (w.coin() != balance) {
            incomplete.add(
                new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(account, w.coin(), balance));
          }
        }
        case ZERO_OR_EXACT_DRAIN -> {
          // CIP-0159 (#6329): a zero withdrawal from a registered account is a no-op and passes
          // whatever the balance; any other amount must still drain exactly, with the same
          // IncompleteWithdrawals verdict EXACT_DRAIN gives (including declared > balance).
          if (w.coin() != 0L && w.coin() != balance) {
            incomplete.add(
                new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(account, w.coin(), balance));
          }
        }
        case UP_TO_BALANCE -> {
          // declared <= balance, equality and zero included. Compared UNSIGNED (Q1): a coin is a
          // Word64 upstream reads into an unbounded Integer (Coin.hs:108-109, decodeWord64), and
          // bean carries it in a long, so a declared coin in [2^63, 2^64) reads negative. A signed
          // comparison passed every such coin against any balance; conservation then counted its
          // unsigned magnitude as consumed, and the account fold subtracted a negative amount. A
          // balance is never negative, so the unsigned order is the true one for it too.
          if (Long.compareUnsigned(w.coin(), balance) > 0) {
            exceeded.add(
                new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(account, w.coin(), balance));
          }
        }
      }
    }
    if (!missing.isEmpty()) {
      throw new ValidationException(
          "withdrawal from "
              + missing.size()
              + " unregistered reward account(s) (WithdrawalsMissingAccounts) in tx "
              + id(tx),
          new ConwayApplyTxErr.WithdrawalsMissingAccounts(missing));
    }
    if (!incomplete.isEmpty()) {
      ConwayApplyTxErr.IncompleteWithdrawals.Mismatch first = incomplete.get(0);
      throw new ValidationException(
          "withdrawal does not drain its reward account (IncompleteWithdrawals): declared "
              + first.supplied()
              + " but the account holds "
              + first.expected()
              + (incomplete.size() > 1 ? " (+" + (incomplete.size() - 1) + " more)" : "")
              + " in tx "
              + id(tx),
          new ConwayApplyTxErr.IncompleteWithdrawals(incomplete));
    }
    if (!exceeded.isEmpty()) {
      ConwayApplyTxErr.IncompleteWithdrawals.Mismatch first = exceeded.get(0);
      throw new ValidationException(
          "withdrawal exceeds its reward account balance (ExceededBalancesInWithdrawals): declared "
              + first.supplied()
              + " but the account holds "
              + first.expected()
              + (exceeded.size() > 1 ? " (+" + (exceeded.size() - 1) + " more)" : "")
              + " in tx "
              + id(tx),
          new ConwayApplyTxErr.ExceededBalancesInWithdrawals(exceeded));
    }
  }

  /**
   * L-PRET ({@code StakePoolRetirementWrongEpochPOOL}) — a {@code pool_retirement} certificate's
   * declared epoch must satisfy the POOL rule's two-sided bound
   *
   * <pre>{@code cepoch < e && e <= cepoch + eMax}</pre>
   *
   * (cardano-ledger {@code Shelley/Rules/Pool.hs poolDelegationTransition}, which Conway's CERT
   * rule reuses unchanged; {@code eMax} is {@code pp ^. ppEMaxL}, Conway pparams index 7).
   *
   * <p>bean checked neither half. {@code LedgerState.applyStakeCerts} scheduled whatever epoch the
   * certificate named, so {@code (4, poolId, 0)} — legal on the wire, signed only by the pool's own
   * cold key — was accepted, and the next boundary's {@code reapRetiredPools} (which reaps at
   * {@code retiring <= newEpoch}) dropped the pool and cleared every delegation to it. The network
   * rejected that transaction, so on chain the pool stays registered: bean's {@code nesPd} and its
   * σ denominator diverge from the network two epochs later, silently. On the admission side bean
   * packs and forges a transaction every stock node refuses.
   *
   * <p><b>Fail-open, and deliberately.</b> Both inputs must be present before the bound binds: a
   * wired {@link #epochOfSlot}, a positive {@code eMax}, and a known slot. Any of them missing
   * leaves the rule inert. This is the #156 discipline — a tightening whose context is not
   * established must accept, never reject. Within the bound there is no false-reject room: it is
   * upstream's predicate verbatim, over the enacted {@code eMax} and the epoch of the very slot the
   * transaction is judged at, so a certificate the network accepted satisfies it by construction.
   * The residual is a <em>stale</em> {@code eMax} after a governance change — no public network has
   * ever changed it (mainnet/preprod/preview all run 18) and bean refreshes pparams on enactment,
   * but a decrease bean had not yet applied would reject a retirement scheduled beyond the new
   * horizon.
   */
  private void requirePoolRetirementEpoch(Transaction tx, OptionalLong slot) {
    recordValidationSlot(slot);
    if (epochOfSlot == null
        || pparams == null
        || pparams.eMax() <= 0
        || slot.isEmpty()
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    long currentEpoch = epochOfSlot.applyAsLong(slot.getAsLong());
    long eMax = pparams.eMax();
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRetire retire)) {
        continue;
      }
      long declared = retire.epoch();
      if (currentEpoch < declared && declared <= currentEpoch + eMax) {
        continue;
      }
      // HC27: the wire's third field is upstream's ltExpected = limitEpoch = cEpoch + eMax, the
      // LAST epoch the bound admits (Shelley/Rules/Pool.hs:309-321 at a8202cd7f3); Ogmios labels
      // it firstInvalidEpoch but carries the same value.
      throw new ValidationException(
          "pool retirement epoch "
              + declared
              + " outside ("
              + currentEpoch
              + ", "
              + (currentEpoch + eMax)
              + "] (StakePoolRetirementWrongEpochPOOL) in tx "
              + id(tx),
          new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(
              currentEpoch, declared, currentEpoch + eMax));
    }
    // GOV23-2: a held UpdateCommittee whose added members no longer outlive the current epoch is
    // dropped on revalidation too, so the mempool and forge retention shed it (the same call the
    // GOV path makes with the recorded validation slot).
    requireCommitteeTermEpoch(tx, slot);
  }

  /**
   * GOV23-2 ({@code ExpirationEpochTooSmall}): every member an {@code update_committee} action adds
   * must expire strictly after the current epoch. The current epoch is the epoch of {@code slot};
   * with no slot/epoch context wired the check is fail-open (it disables itself rather than
   * rejecting before the chain context lands), and a transaction with no proposals is a no-op.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:555-556}: {@code let invalidMembers =
   * Map.filter (<= currentEpoch) membersToAdd in failOnNonEmptyMap invalidMembers (injectFailure .
   * ExpirationEpochTooSmall)}. The member epoch is an unsigned Word64 ({@link
   * Governance.CommitteeMember}, N13), so the bound is an unsigned comparison.
   */
  private void requireCommitteeTermEpoch(Transaction tx, OptionalLong slot) {
    if (epochOfSlot == null
        || slot == null
        || slot.isEmpty()
        || slot.getAsLong() < 0
        || tx.governanceProposals().isEmpty()) {
      return;
    }
    long currentEpoch = epochOfSlot.applyAsLong(slot.getAsLong());
    for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
      if (!(proposal.action() instanceof Governance.GovAction.UpdateCommittee updateCommittee)) {
        continue;
      }
      // CN83: Gov.hs:555 reports the whole invalid-member map of the action
      // (failOnNonEmptyMap invalidMembers), not just the first member.
      List<ConwayApplyTxErr.ExpirationEpochTooSmall.Member> invalid = new ArrayList<>();
      for (Governance.CommitteeMember member : updateCommittee.added()) {
        if (Long.compareUnsigned(member.epoch(), currentEpoch) <= 0) {
          invalid.add(
              new ConwayApplyTxErr.ExpirationEpochTooSmall.Member(
                  wireCredential(member.coldCredential()), member.epoch()));
        }
      }
      if (!invalid.isEmpty()) {
        Governance.CommitteeMember first =
            updateCommittee.added().stream()
                .filter(m -> Long.compareUnsigned(m.epoch(), currentEpoch) <= 0)
                .findFirst()
                .orElseThrow();
        throw new ValidationException(
            "update_committee member expiration epoch "
                + Long.toUnsignedString(first.epoch())
                + " <= currentEpoch "
                + currentEpoch
                + " (ExpirationEpochTooSmall) in tx "
                + id(tx),
            new ConwayApplyTxErr.ExpirationEpochTooSmall(invalid));
      }
    }
  }

  /**
   * L-PRET on the admission path (TX-4's sibling): {@code slot} is the mempool's effective slot. A
   * negative slot means "unknown" and is a no-op. Side-effect-free, like {@link
   * #requireValidityInterval(Transaction, long)} beside which it runs.
   */
  public void requirePoolRetirementEpoch(Transaction tx, long slot) {
    if (slot < 0) {
      return;
    }
    requirePoolRetirementEpoch(tx, OptionalLong.of(slot));
  }

  /**
   * {@code hardforkAlonzoValidatePoolAccountAddressNetID} (cardano-ledger {@code a8202cd7f3},
   * {@code Shelley/Era.hs:248-251}: {@code pvMajor pv > natVersion @4}) — the last major at which
   * {@link #requirePoolRewardAccountNetwork} does not bind.
   */
  private static final int POOL_REWARD_NETWORK_UNCHECKED_MAJOR = 4;

  /**
   * POOL Sum 4 {@code WrongNetworkPOOL} (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/Rules/Pool.hs:229-242}, shared unchanged by every later era's POOL rule): the reward
   * account of a pool registration must be on the node's network, {@code actualNetID == aaNetworkId
   * sppAccountAddress}. The network of a reward account is its header's low nibble (0 testnet, 1
   * mainnet), as for a withdrawal ({@link #requireNetwork}).
   *
   * <p>Two limits are upstream's own. The rule binds only above protocol major {@link
   * #POOL_REWARD_NETWORK_UNCHECKED_MAJOR}: Shelley, Allegra and Mary did not check it, so a block
   * of those eras may register a pool with another network's reward account. And it is a POOL rule:
   * POOL runs under CERTS, which LEDGER runs only for a phase-2-valid transaction ({@code
   * Conway/Rules/Ledger.hs:377, 411}), so the block path calls it on the chain-valid arm alone —
   * never from {@link #requireNetwork}, which binds on a chain-invalid transaction too.
   *
   * <p>Inert without an expected network, as every network rule here, and for a certificate built
   * without a reward account (a synthetic one).
   */
  private void requirePoolRewardAccountNetwork(Transaction tx) {
    if (networkId < 0
        || protocolMajor <= POOL_REWARD_NETWORK_UNCHECKED_MAJOR
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRegister reg)) {
        continue;
      }
      byte[] account = reg.rewardAccount();
      if (account.length > 0 && (account[0] & 0x0F) != networkId) {
        // ShelleyPoolPredFailure.WrongNetworkPOOL (POOL Sum 4): [expected, supplied, poolId].
        throw new ValidationException(
            "pool reward account on wrong network ("
                + (account[0] & 0x0F)
                + " != "
                + networkId
                + ", WrongNetworkPOOL) in tx "
                + id(tx),
            new ConwayApplyTxErr.WrongNetworkPool(networkId, account[0] & 0x0F, reg.poolId()));
      }
    }
  }

  /**
   * {@code SoftForks.restrictPoolMetadataHash} (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/SoftForks.hs:11-14}: {@code pv > ProtVer (natVersion @4) 0}) — the last major at which
   * {@link #requirePoolMetadataHash} does not bind.
   */
  private static final int POOL_METADATA_HASH_UNBOUNDED_MAJOR = 4;

  /** {@code hashSize ([] @HASH)}: a Blake2b-256 digest, what a pool metadata hash is. */
  private static final int POOL_METADATA_HASH_BYTES = 32;

  /**
   * POOL Sum 5 {@code PoolMedataHashTooBig} (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/Rules/Pool.hs:245-250}, shared unchanged by every later era's POOL rule; the relays'
   * {@code cardano-ledger-conway-1.22.1.0}: {@code :249-254}): the metadata hash of a pool
   * registration is at most {@value #POOL_METADATA_HASH_BYTES} bytes, {@code sizeofByteArray
   * (pmHash pmd) <= hashSize ([] @HASH)}. The decoder cannot refuse a longer one: upstream reads
   * the hash as a byte string of any length, and so does {@code ConwayTx}. The bound is one-sided,
   * so a shorter hash registers, and a registration without metadata has nothing to bound.
   *
   * <p>Two limits are upstream's own, as for {@link #requirePoolRewardAccountNetwork}. The rule
   * binds only above protocol version 4.0: Shelley, Allegra and Mary did not bound the hash, so a
   * block of those eras may register a pool with a longer one. And it is a POOL rule, so the block
   * path calls it on the chain-valid arm alone.
   *
   * <p>The gate reads the major only, the one part of the version this validator is always given. A
   * version 4.x with x above 0, which upstream's gate includes, is judged as 4.0 here: no network
   * ran one (Mary is 4.0, Alonzo 5.0), and the looser reading accepts.
   */
  private void requirePoolMetadataHash(Transaction tx) {
    if (protocolMajor <= POOL_METADATA_HASH_UNBOUNDED_MAJOR
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRegister reg) || reg.metadata() == null) {
        continue;
      }
      int size = reg.metadata().hash().length;
      if (size > POOL_METADATA_HASH_BYTES) {
        // ShelleyPoolPredFailure.PoolMedataHashTooBig (POOL Sum 5): [poolId, size].
        throw new ValidationException(
            "pool metadata hash of "
                + size
                + " bytes exceeds "
                + POOL_METADATA_HASH_BYTES
                + " (PoolMedataHashTooBig) in tx "
                + id(tx),
            new ConwayApplyTxErr.PoolMetadataHashTooBig(reg.poolId(), size));
      }
    }
  }

  /**
   * {@link #requirePoolMinCost} at admission and in the forge re-check: only on an armed validator
   * ({@link #enforceRegistrationRules}). {@link #applyTransaction} and {@link
   * #requireLevelStateRules} are also how chain data is judged (the Dijkstra delegate folds
   * certified closure transactions and judges block hierarchies through them), and a block-path
   * verdict change goes through its {@link MonitoredRule}, not through here.
   */
  private void requirePoolMinCostArmed(Transaction tx) {
    if (registrationRules) {
      requirePoolMinCost(tx);
    }
  }

  /**
   * POOL Sum 3 {@code StakePoolCostTooLowPOOL} (NDC-4): the cost a pool registration declares is at
   * least the protocol minimum, {@code sppCost >= ppMinPoolCost} (cardano-ledger {@code
   * a8202cd7f3}, {@code Shelley/Rules/Pool.hs:252-261}, shared by every later era; the relays'
   * {@code cardano-ledger-conway-1.22.1.0}: {@code :256-265}; Dijkstra pin {@code d93c6546}, {@code
   * Dijkstra/Rules/Pool.hs:131-140}). Upstream runs it after the network and metadata-hash tests
   * and before the VRF test, and gates it on no protocol version: it binds from Shelley on.
   *
   * <p>Both sides are coins, so the comparison is unsigned: a declared cost of {@code 2^63} or more
   * arrives as a negative {@code long} and is a large cost, not a small one. {@link
   * ProtocolParams#minPoolCost()} {@code == 0} is "unset" (a tool/test parameter set, or a
   * pre-Conway array): the rule is then inert, as {@code keyDeposit}/{@code drepDeposit} are. A
   * genuine minimum of zero accepts every cost, so the two readings agree.
   *
   * <p>Pure function of the transaction and the parameters. It holds at admission and in the forge
   * re-check through {@link #requirePoolMinCostArmed} (armed validators only, since {@link
   * #applyTransaction} also folds chain data) and, count-first under {@link
   * MonitoredRule#POOL_MIN_COST}, on the block path.
   */
  private void requirePoolMinCost(Transaction tx) {
    if (pparams == null || tx.certificates().certs().isEmpty()) {
      return;
    }
    long minimum = pparams.minPoolCost();
    if (minimum == ProtocolParams.MIN_POOL_COST_UNSET) {
      return;
    }
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRegister reg)) {
        continue;
      }
      noteJudged(MonitoredRule.POOL_MIN_COST);
      if (Long.compareUnsigned(reg.cost(), minimum) < 0) {
        // ShelleyPoolPredFailure.StakePoolCostTooLowPOOL (POOL Sum 3): Mismatch [supplied,
        // expected].
        throw new ValidationException(
            "pool "
                + HEX.formatHex(reg.poolId())
                + " declares cost "
                + Long.toUnsignedString(reg.cost())
                + ", below the minimum pool cost "
                + Long.toUnsignedString(minimum)
                + " (StakePoolCostTooLowPOOL) in tx "
                + id(tx),
            new ConwayApplyTxErr.StakePoolCostTooLow(reg.cost(), minimum));
      }
    }
  }

  /** One warning per process when a w41 pool registration's proof meets no verifier. */
  private static final java.util.concurrent.atomic.AtomicBoolean WARNED_UNVERIFIED_POOL_BLS_KEY =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * LF4 (rc-2026w41 step 7b): POOL Sum 7 {@code BlsKeyInvalidProofOfPossession} on this validator's
   * generation, with its own verifier or else the process-wide one ({@link
   * LeiosKeyRegistrationRule#installed}). See {@link #requirePoolBlsKeyPossession(LeiosPrototype,
   * Transaction, byte[], LeiosKeyRegistrationRule.PossessionProofVerifier)}.
   *
   * @param rawBody the verbatim {@code transaction_body} of {@code tx}, which carries the key the
   *     decoded certificate does not; {@code null} leaves the rule inert
   */
  public void requirePoolBlsKeyPossession(Transaction tx, byte[] rawBody) {
    requirePoolBlsKeyPossession(
        withdrawalPrototype,
        tx,
        rawBody,
        leiosPopVerifier != null ? leiosPopVerifier : LeiosKeyRegistrationRule.installed(),
        skipOwnFutureKeys(tx, rawBody));
  }

  /**
   * The pool ids whose registration re-stages exactly their own already-staged future BLS key
   * (canonical bytes equal): upstream's {@code checkBlsKeyPoP [futureBlsKey]} ({@code
   * Rules/Pool.hs:305-307}) skips the proof for those, since that key was already judged when it
   * was staged. The skip set is empty when the verifier has no W49 arm (nothing can be compared),
   * when the state was not seeded, or when a key does not decode — verifying again is always the
   * safe direction. A W49-armless verifier still fail-opens the whole check downstream.
   */
  private Set<String> skipOwnFutureKeys(Transaction tx, byte[] rawBody) {
    if (!withdrawalPrototype.atLeast(LeiosPrototype.W49)
        || rawBody == null
        // An unseeded validator (the from-genesis mempool's) has no cert state: nothing staged.
        // Reading it threw for EVERY transaction on a W49 chain (w49devnet run 20261204-210633:
        // the mempool refused all 2048+ relayed txs with this NullPointerException).
        || certState == null
        || certState.poolFutureBlsKeys().isEmpty()) {
      return Set.of();
    }
    LeiosKeyRegistrationRule.PossessionProofVerifier verifier =
        leiosPopVerifier != null ? leiosPopVerifier : LeiosKeyRegistrationRule.installed();
    if (verifier == null) {
      return Set.of();
    }
    Set<String> skip = new HashSet<>();
    for (StakeDelegationCerts.PoolRegistration registration :
        StakeDelegationCerts.fromTxBody(rawBody).poolRegistrations()) {
      String stagedHex = certState.poolFutureBlsKeys().get(HEX.formatHex(registration.poolId()));
      Optional<PoolParameters.BlsKey> slot = registration.params().blsKey(withdrawalPrototype);
      if (stagedHex == null || slot.isEmpty()) {
        continue;
      }
      try {
        byte[] staged = verifier.canonicalBlsPublicKeyW49(HEX.parseHex(stagedHex));
        byte[] offered = verifier.canonicalBlsPublicKeyW49(slot.get().publicKey());
        if (Arrays.equals(staged, offered)) {
          skip.add(HEX.formatHex(registration.poolId()));
        }
      } catch (RuntimeException undecodable) {
        // Either side does not decode: verify again (the safe direction).
      }
    }
    return skip;
  }

  /**
   * LF4 (rc-2026w41 step 7b): POOL Sum 7 {@code BlsKeyInvalidProofOfPossession} (cardano-ledger
   * {@code 505fa722}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs:252-261}): a pool
   * (re-)registration whose {@code pool_params} carry a {@code bls_key} must carry a proof of
   * possession that verifies against that key ({@code verifyPossessionProofDSIGN}); otherwise the
   * transaction fails. POOL runs for SUBPOOL too, so every level of a hierarchy is judged.
   *
   * <p>The rule is new in rc-2026w41. The Leios testnet's {@code d93c6546}, the pin {@code
   * a8202cd7f3} and the relays' {@code cardano-ledger-conway-1.22.1.0} store the key unverified
   * (their POOL is Shelley's, {@code Shelley/Rules/Pool.hs}), so it binds under {@link
   * LeiosPrototype#W42} or later only. The proof is checked under the generation's tag, which
   * {@code LeiosPopDst} selects for the installed verifier ({@code BLS_POP_BLS12381G1_XMD:SHA-256
   * _SSWU_RO_POP_} over the 96-byte key, cardano-base {@code c1e1ed8d} {@code
   * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:267-269, 589-597}). From
   * {@link LeiosPrototype#W49} the slot is {@code [bstr192, bstr96]} (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6290">#6290</a>), the message stays
   * the compressed key under the same tag, and only the signature encoding is uncompressed — the
   * {@code verifiesW49} arm judges it.
   *
   * <p>The decoded {@link Cert.PoolRegister} does not carry the key, so it is read from the
   * certificate bytes ({@link StakeDelegationCerts#fromTxBody}, the reader the folds use). With no
   * verifier the proof is not checked and that is logged once: fail-open, as for the tag-19
   * certificate ({@link LeiosKeyRegistrationRule}). The failure carries no structured form yet:
   * {@link HardForkApplyTxErrCodec#encodePoolFailure} writes tag 7, but bean's reject envelope is
   * still the Conway one, which has no tag 7.
   *
   * <p>{@code generation} selects both the PoP tag arm and the slot SIZE gate (the split reads
   * {@link PoolParameters#blsKey(LeiosPrototype)} under this generation), so the two agree even
   * when the process armed something else — history decodes and unarmed unit tests judge bodies
   * exactly as an armed node would. Everywhere else the slot gate reads the armed process
   * generation ({@link PoolParameters#requireWellFormedLeiosKeyForActiveGeneration}): one process
   * speaks one wire generation.
   */
  public static void requirePoolBlsKeyPossession(
      LeiosPrototype generation,
      Transaction tx,
      byte[] rawBody,
      LeiosKeyRegistrationRule.PossessionProofVerifier verifier) {
    requirePoolBlsKeyPossession(generation, tx, rawBody, verifier, Set.of());
  }

  /**
   * As {@link #requirePoolBlsKeyPossession(LeiosPrototype, Transaction, byte[],
   * LeiosKeyRegistrationRule.PossessionProofVerifier)}, skipping the proof for the pool ids in
   * {@code skipPoolIds} — upstream's {@code checkBlsKeyPoP [futureBlsKey]} ({@code
   * Rules/Pool.hs:305-307}): a re-registration that re-stages its own already-judged future key is
   * not re-judged. The instance path computes the set from its certificate state; direct callers
   * (the Dijkstra validator's Gate B sites) pass none and always verify, which is the safe
   * direction.
   */
  public static void requirePoolBlsKeyPossession(
      LeiosPrototype generation,
      Transaction tx,
      byte[] rawBody,
      LeiosKeyRegistrationRule.PossessionProofVerifier verifier,
      Set<String> skipPoolIds) {
    if (!generation.atLeast(LeiosPrototype.W42)
        || rawBody == null
        || tx.certificates().certs().stream().noneMatch(Cert.PoolRegister.class::isInstance)) {
      return;
    }
    // The slot split below reads generation explicitly (PoolParameters.blsKey(generation)): the
    // size gate must agree with this parameter's PoP arm even when the process armed something
    // else (history decodes, unarmed unit tests).
    // W49 (cardano-ledger #6290/#6226): the slot is [bstr192, bstr96] (split by
    // PoolParameters.blsKey(generation), the same generation as the arm below) and the proof is
    // judged by the W49 arm. A verifier without a W49 arm (a W42-era lambda or test fake) is "no
    // W49 verifier":
    // fail-open with the same one-time warning, never a false reject.
    boolean w49 = generation.atLeast(LeiosPrototype.W49);
    for (StakeDelegationCerts.PoolRegistration registration :
        StakeDelegationCerts.fromTxBody(rawBody).poolRegistrations()) {
      Optional<PoolParameters.BlsKey> key = registration.params().blsKey(generation);
      if (key.isEmpty()) {
        continue;
      }
      if (w49 && skipPoolIds.contains(HEX.formatHex(registration.poolId()))) {
        // checkBlsKeyPoP [futureBlsKey]: re-staging the pool's own already-judged future key.
        continue;
      }
      if (verifier == null) {
        if (WARNED_UNVERIFIED_POOL_BLS_KEY.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "a pool registration's bls_key was admitted WITHOUT verifying its proof of"
                  + " possession: no verifier is wired (BlsKeyInvalidProofOfPossession is not"
                  + " judged). node-app installs one at boot via LeiosKeyRegistrationRule.install");
        }
        return;
      }
      boolean verifies;
      try {
        verifies =
            w49
                ? verifier.verifiesW49(key.get().publicKey(), key.get().possessionProof())
                : verifier.verifies(key.get().publicKey(), key.get().possessionProof());
      } catch (UnsupportedOperationException noW49Arm) {
        if (WARNED_UNVERIFIED_POOL_BLS_KEY.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "a pool registration's W49 bls_key was admitted WITHOUT verifying its proof of"
                  + " possession: the wired verifier has no W49 arm"
                  + " (BlsKeyInvalidProofOfPossession is not judged)");
        }
        return;
      }
      if (!verifies) {
        throw new ValidationException(
            "pool registration "
                + HEX.formatHex(registration.poolId())
                + " carries a bls_key whose proof of possession does not verify"
                + " (BlsKeyInvalidProofOfPossession) in tx "
                + id(tx));
      }
    }
  }

  /**
   * POOL Sum 6 {@code VRFKeyHashAlreadyRegistered} (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/Rules/Pool.hs:264-306}, shared unchanged by every later era's POOL rule): from protocol
   * major {@link #VRF_DUPLICATE_DISALLOWED_MAJOR} ({@code hardforkConwayDisallowDuplicatedVRFKeys},
   * {@code Shelley/Era.hs:262}), a pool registration whose VRF key hash is already registered —
   * live or staged in a pending re-registration, by this pool or any other — is refused, UNLESS the
   * VRF exactly equals the registering pool's own currently ACTIVE (live, not staged) vrf ({@code
   * Pool.hs:280-282}'s {@code sppVrf == stakePoolState ^. spsVrfL || Map.notMember sppVrf
   * psVRFKeyHashes}).
   *
   * <p><b>A pool's own already-STAGED vrf is NOT exempt (WS51 finding H1, corrects the WS47 javadoc
   * this replaces).</b> The guard above compares only against the ACTIVE vrf. By the time a pool's
   * second re-registration to the same not-yet-activated vrf is judged, the first has already
   * inserted it into {@code psVRFKeyHashes} ({@code Pool.hs:283-293}'s {@code
   * updateFutureVRFKeyHash}), so the second collides with its own staged entry and is refused —
   * traced against the primary source, not assumed.
   *
   * <p>Certificates are judged in fold order, each against the effect of every earlier one:
   *
   * <ul>
   *   <li><b>Earlier certs in this tx</b> — {@code activeVrf}/{@code futureVrf} below are local
   *       working copies seeded from {@link #certState} and updated as this loop walks the tx's own
   *       certificates, mirroring upstream's per-certificate POOL fold within one CERTS run.
   *   <li><b>Earlier txs of the same pass</b> — {@link #certState} itself, advanced between
   *       transactions by {@link #recordCertificateEffects}/{@link #replayCertificateEffects}
   *       (WS53): the mempool's held-tx overlay ({@code Mempool#beginAccountsPass}) and the
   *       forge-subset re-check ({@code ForgeRetention#retainForgeable}) both already thread {@link
   *       #certState} through exactly this seam for other rules.
   *   <li><b>Every other pool at the parent tip</b> — {@link #poolVrfKeyHashSource} (WS47),
   *       unrelated to and independent of {@link #certState}'s pass-local, pool-id-scoped view.
   * </ul>
   *
   * <p>Fail-open like every other gate in this class: inert below the threshold, with no
   * certificates, and when {@link #setPoolVrfKeyHashSource} is not wired (a bare unit-test
   * validator, or one built without a live ledger state) — never a false reject.
   *
   * <p>Under W42 {@link #requirePoolVrfKey} dispatches to {@link #requireW42PoolVrfOccurrence}.
   * That rule counts occurrences and refuses a pool re-registering a key another pool also holds
   * ({@code 9df9f98c} {@code Dijkstra/Rules/Pool.hs:265-274}). This method stays the pre-W42 rule.
   */
  private void requirePoolVrfKey(Transaction tx) {
    if (withdrawalPrototype.atLeast(LeiosPrototype.W49)) {
      requireW42PoolVrfOccurrence(tx);
      requirePoolBlsKeyNotDuplicated(tx);
    } else if (withdrawalPrototype.atLeast(LeiosPrototype.W42)) {
      requireW42PoolVrfOccurrence(tx);
    } else {
      requirePoolVrfKeyNotDuplicated(tx);
    }
  }

  /**
   * W49: reject a pool registration whose BLS key is already registered (or staged) by another pool
   * — {@code DijkstraPoolPredFailure.BlsKeyAlreadyRegistered} (POOL tag 8, cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6290</a> {@code
   * Rules/Pool.hs:250-268}). Keyless registrations carry nothing to check.
   *
   * <p>The duplicate test hashes (blake2b-256) the <em>canonical</em> 192-byte key, exactly as
   * upstream's {@code hashBlsKey} hashes the re-serialized key rather than the wire bytes — decoded
   * through the wired verifier ({@link
   * LeiosKeyRegistrationRule.PossessionProofVerifier#canonicalBlsPublicKeyW49}), which throws
   * {@link UnsupportedOperationException} when it has no W49 arm. With no verifier at all, or a
   * W49-armless one, the check is skipped fail-open (logged once): the unknown is not a mismatch,
   * the same discipline as the PoP rule above.
   *
   * <p>Own-key exemptions mirror upstream exactly: a pool re-registering with its own ACTIVE key
   * (same params, e.g. a rotation that changes nothing) or re-staging its own FUTURE key is not a
   * duplicate — upstream's {@code ownBlsKeyHashes = [activeBlsKeyHash, newFutureBlsKeyHash]}. A
   * keyless re-registration stages nothing (upstream's {@code strictMaybe} inserts nothing) and
   * clears the staged future entry, which is the folded form of future params carrying no key.
   */
  private void requirePoolBlsKeyNotDuplicated(Transaction tx) {
    if (poolBlsKeyHashSource == null
        || tx.certificates().certs().stream().noneMatch(Cert.PoolRegister.class::isInstance)) {
      return;
    }
    LeiosKeyRegistrationRule.PossessionProofVerifier verifier =
        leiosPopVerifier != null ? leiosPopVerifier : LeiosKeyRegistrationRule.installed();
    if (verifier == null) {
      if (WARNED_UNVERIFIED_POOL_BLS_KEY.compareAndSet(false, true)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "a pool registration's bls_key was admitted WITHOUT checking duplicates: no"
                + " verifier is wired (BlsKeyAlreadyRegistered is not judged)");
      }
      return;
    }
    // Bare validators run with a null cert state; seed empty maps then (same guard as the VRF
    // rule).
    Map<String, String> activeBls =
        certState == null ? new HashMap<>() : new HashMap<>(certState.poolBlsKeys());
    Map<String, String> futureBls =
        certState == null ? new HashMap<>() : new HashMap<>(certState.poolFutureBlsKeys());
    // Pools this pass touches: the pass's own disposition of their keys (seeded from the cert
    // state above and updated per registration in order) is authoritative for them. A tip
    // claimant that is itself re-registered in this pass must not veto through the stale tip
    // snapshot: the pool may have freed the key earlier in this same pass (upstream folds
    // per-certificate against the updated maps, never re-reading the tip).
    Set<String> passPools =
        tx.certificates().certs().stream()
            .filter(Cert.PoolRegister.class::isInstance)
            .map(c -> HEX.formatHex(((Cert.PoolRegister) c).poolId()))
            .collect(java.util.stream.Collectors.toSet());
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRegister reg)) {
        continue;
      }
      String poolIdHex = HEX.formatHex(reg.poolId());
      noteJudged(MonitoredRule.POOL_BLS_DUPLICATE);
      // A slot that does not even structure-decode under this generation is not judged here:
      // the PoP rule (tag 7) owns malformed keys, exactly as it owns undecodable ones below.
      Optional<PoolParameters.BlsKey> slot;
      try {
        slot = slotBlsKey(reg, withdrawalPrototype);
      } catch (RuntimeException unstructured) {
        continue;
      }
      if (slot.isEmpty()) {
        futureBls.remove(poolIdHex);
        continue;
      }
      byte[] canonical;
      try {
        canonical = verifier.canonicalBlsPublicKeyW49(slot.get().publicKey());
      } catch (RuntimeException unfingerprintable) {
        // No W49 arm (UnsupportedOperationException), or a key that does not even decode
        // (IllegalArgumentException from the backend): either way the duplicate rule has no
        // fingerprint to judge. Judging the key itself belongs to the PoP rule (tag 7), which
        // refuses undecodable keys; this rule only refuses collisions, so it fails open with
        // the same one-time warning (cf. the tracker's hashMatches, which likewise does not
        // claim what it cannot decode).
        if (WARNED_UNVERIFIED_POOL_BLS_KEY.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "a pool registration's bls_key was admitted WITHOUT checking duplicates: the"
                  + " verifier has no W49 arm, or the key does not decode"
                  + " (BlsKeyAlreadyRegistered is not judged)");
        }
        return;
      }
      String hashHex = HEX.formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(canonical));
      String ownActive = activeBls.get(poolIdHex);
      String ownFuture = futureBls.get(poolIdHex);
      boolean own =
          (ownActive != null && hashMatchesHex(ownActive, hashHex, verifier))
              || (ownFuture != null && hashMatchesHex(ownFuture, hashHex, verifier));
      if (!own) {
        boolean claimedInPass =
            containsHashHex(activeBls, hashHex, verifier, poolIdHex)
                || containsHashHex(futureBls, hashHex, verifier, poolIdHex);
        // A tip claimant this pass re-registers is judged by the pass maps alone (see
        // passPools above): its tip entry is stale the moment the pass touches it.
        Optional<String> otherAtTip =
            poolBlsKeyHashSource.owner(hashHex, poolIdHex).filter(o -> !passPools.contains(o));
        if (claimedInPass || otherAtTip.isPresent()) {
          String owner =
              otherAtTip.orElseGet(
                  () -> otherBlsClaimant(activeBls, futureBls, hashHex, verifier, poolIdHex));
          // Upstream carries the re-serialized proof in the error, never the wire bytes. A
          // proof that does not canonicalise falls back to the wire form: the proof bytes are
          // diagnostic, and the key fingerprint above already decided the verdict.
          byte[] proof;
          try {
            proof = verifier.canonicalBlsProofW49(slot.get().possessionProof());
          } catch (RuntimeException undecodableProof) {
            proof = slot.get().possessionProof();
          }
          throw new ValidationException(
              "pool "
                  + poolIdHex
                  + " BLS key "
                  + HEX.formatHex(canonical)
                  + " is already registered to pool "
                  + owner
                  + " (BlsKeyAlreadyRegistered) in tx "
                  + id(tx),
              new ConwayApplyTxErr.BlsKeyAlreadyRegistered(reg.poolId(), canonical, proof));
        }
      }
      // A pool the ledger already knows — registered before this pass, or claimed earlier in
      // it — stages a changed key as future; a brand-new pool claims it as active immediately
      // (upstream Pool.hs:283-293: new pools write the active slot, re-registrations the
      // future one; the fold's applyPoolRegisterCert judges the same way).
      boolean known =
          (certState != null && certState.poolDeposits().containsKey(poolIdHex))
              || activeBls.containsKey(poolIdHex)
              || futureBls.containsKey(poolIdHex);
      if (!known) {
        activeBls.put(poolIdHex, HEX.formatHex(slot.get().publicKey()));
      } else {
        futureBls.put(poolIdHex, HEX.formatHex(slot.get().publicKey()));
      }
    }
  }

  /**
   * The pool registration's BLS key, split from its {@code leios_key} slot under {@code generation}
   * (the same gate the decode used), or empty when the registration is keyless.
   */
  private static Optional<PoolParameters.BlsKey> slotBlsKey(
      Cert.PoolRegister reg, LeiosPrototype generation) {
    Optional<byte[]> slot = reg.leiosKeySlot();
    if (slot.isEmpty()) {
      return Optional.empty();
    }
    byte[] raw = slot.get();
    PoolParameters.requireWellFormedLeiosKey(generation, raw);
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(raw));
    r.readArrayHeader();
    byte[] publicKey = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    byte[] possessionProof = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return Optional.of(new PoolParameters.BlsKey(publicKey, possessionProof));
  }

  /** Whether the raw stored key {@code storedHex} hashes to {@code hashHex}. */
  private static boolean hashMatchesHex(
      String storedHex, String hashHex, LeiosKeyRegistrationRule.PossessionProofVerifier verifier) {
    try {
      byte[] canonical = verifier.canonicalBlsPublicKeyW49(HEX.parseHex(storedHex));
      return HEX.formatHex(com.zw3rk.bean.crypto.Blake2b.hash256(canonical)).equals(hashHex);
    } catch (RuntimeException undecodable) {
      return false;
    }
  }

  /**
   * Whether any pool other than {@code excludePoolIdHex} in the pass-local map hashes to {@code
   * hashHex}.
   */
  private static boolean containsHashHex(
      Map<String, String> poolKeys,
      String hashHex,
      LeiosKeyRegistrationRule.PossessionProofVerifier verifier,
      String excludePoolIdHex) {
    for (Map.Entry<String, String> e : poolKeys.entrySet()) {
      if (!e.getKey().equals(excludePoolIdHex) && hashMatchesHex(e.getValue(), hashHex, verifier)) {
        return true;
      }
    }
    return false;
  }

  /**
   * First pool id (active map, then future) other than {@code exclude} hashing to {@code hashHex}.
   */
  private static String otherBlsClaimant(
      Map<String, String> active,
      Map<String, String> future,
      String hashHex,
      LeiosKeyRegistrationRule.PossessionProofVerifier verifier,
      String excludePoolIdHex) {
    for (Map<String, String> poolKeys : List.of(active, future)) {
      for (Map.Entry<String, String> e : poolKeys.entrySet()) {
        if (!e.getKey().equals(excludePoolIdHex)
            && hashMatchesHex(e.getValue(), hashHex, verifier)) {
          return e.getKey();
        }
      }
    }
    return "another pool in this transaction";
  }

  private void requirePoolVrfKeyNotDuplicated(Transaction tx) {
    if (poolVrfKeyHashSource == null
        || protocolMajor < VRF_DUPLICATE_DISALLOWED_MAJOR
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    Map<String, String> activeVrf = null;
    Map<String, String> futureVrf = null;
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRegister reg)) {
        continue;
      }
      if (activeVrf == null) {
        activeVrf =
            certState == null ? new HashMap<>() : new HashMap<>(certState.poolVrfKeyHashes());
        futureVrf =
            certState == null ? new HashMap<>() : new HashMap<>(certState.poolFutureVrfKeyHashes());
      }
      noteJudged(MonitoredRule.POOL_VRF_DUPLICATE);
      final Map<String, String> active = activeVrf;
      final Map<String, String> future = futureVrf;
      String poolIdHex = HEX.formatHex(reg.poolId());
      String vrfHex = HEX.formatHex(reg.vrfKeyHash());
      String myActiveVrf = activeVrf.get(poolIdHex);
      boolean exempt = vrfHex.equals(myActiveVrf);
      if (!exempt) {
        boolean claimedInPass = activeVrf.containsValue(vrfHex) || futureVrf.containsValue(vrfHex);
        Optional<String> otherAtTip = poolVrfKeyHashSource.owner(vrfHex, poolIdHex);
        if (claimedInPass || otherAtTip.isPresent()) {
          String owner =
              otherAtTip.orElseGet(() -> otherVrfClaimant(active, future, vrfHex, poolIdHex));
          throw new ValidationException(
              "pool "
                  + poolIdHex
                  + " VRF key hash "
                  + vrfHex
                  + " is already registered to pool "
                  + owner
                  + " (VRFKeyHashAlreadyRegistered) in tx "
                  + id(tx),
              new ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered(
                  reg.poolId(), reg.vrfKeyHash()));
        }
      }
      // Apply, matching upstream's unconditional post-guard update (Pool.hs:266-268/283-293): a
      // brand-new pool id claims vrfHex as its active vrf immediately; an already-known pool id
      // (a re-registration) stages it as its future vrf, superseding whatever it had staged
      // before in this same fold.
      if (myActiveVrf == null) {
        activeVrf.put(poolIdHex, vrfHex);
      } else {
        futureVrf.put(poolIdHex, vrfHex);
      }
    }
  }

  /**
   * W42-7-R1 ({@code 9df9f98c} {@code Dijkstra/Rules/Pool.hs:265-274}). A re-registration whose VRF
   * is this pool's active or future key must occur exactly once. Every other VRF must be absent.
   * One reference is the active key of a registered pool, plus one more when that pool's future key
   * differs ({@code Pool.hs:176-186}). The pass-local maps are the authority for the pools they
   * contain; {@link PoolVrfKeyHashSource#occurrencesExcluding} counts everyone else. A source that
   * only answers {@link PoolVrfKeyHashSource#owner} contributes one outside holder when that holder
   * is not already in the pass-local set.
   */
  private void requireW42PoolVrfOccurrence(Transaction tx) {
    if (poolVrfKeyHashSource == null
        || protocolMajor < VRF_DUPLICATE_DISALLOWED_MAJOR
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    Map<String, String> activeVrf = null;
    Map<String, String> futureVrf = null;
    for (Cert c : tx.certificates().certs()) {
      if (!(c instanceof Cert.PoolRegister reg)) {
        continue;
      }
      if (activeVrf == null) {
        activeVrf =
            certState == null ? new HashMap<>() : new HashMap<>(certState.poolVrfKeyHashes());
        futureVrf =
            certState == null ? new HashMap<>() : new HashMap<>(certState.poolFutureVrfKeyHashes());
      }
      String poolIdHex = HEX.formatHex(reg.poolId());
      String vrfHex = HEX.formatHex(reg.vrfKeyHash());
      String myActiveVrf = activeVrf.get(poolIdHex);
      int occurrences = w42VrfOccurrences(vrfHex, poolIdHex, activeVrf, futureVrf);
      boolean own = vrfHex.equals(myActiveVrf) || vrfHex.equals(futureVrf.get(poolIdHex));
      int expected = own ? 1 : 0;
      if (occurrences != expected) {
        throw new ValidationException(
            "pool "
                + poolIdHex
                + " VRF key hash "
                + vrfHex
                + " occurs "
                + occurrences
                + " times, expected "
                + expected
                + " (VRFKeyHashAlreadyRegistered) in tx "
                + id(tx),
            new ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered(reg.poolId(), reg.vrfKeyHash()));
      }
      // Same post-guard update as requirePoolVrfKeyNotDuplicated: a new pool claims its active
      // key, and a re-registration replaces its future key, releasing the previous future reference
      // for the next certificate in this fold.
      if (myActiveVrf == null) {
        activeVrf.put(poolIdHex, vrfHex);
      } else {
        futureVrf.put(poolIdHex, vrfHex);
      }
    }
  }

  private int w42VrfOccurrences(
      String vrfHex,
      String poolIdHex,
      Map<String, String> activeVrf,
      Map<String, String> futureVrf) {
    Set<String> local = new HashSet<>();
    local.addAll(activeVrf.keySet());
    local.addAll(futureVrf.keySet());
    int outside = poolVrfKeyHashSource.occurrencesExcluding(vrfHex, local);
    if (outside < 0) {
      outside = 0;
      Optional<String> owner = poolVrfKeyHashSource.owner(vrfHex, poolIdHex);
      if (owner.isPresent() && !local.contains(owner.get())) {
        outside = 1;
      }
    }
    return outside + w42LocalOccurrences(vrfHex, activeVrf, futureVrf);
  }

  /**
   * Active references, plus a future reference only when it differs from that pool's active key.
   */
  private static int w42LocalOccurrences(
      String vrfHex, Map<String, String> activeVrf, Map<String, String> futureVrf) {
    int n = 0;
    for (Map.Entry<String, String> e : activeVrf.entrySet()) {
      if (vrfHex.equals(e.getValue())) {
        n++;
      }
    }
    for (Map.Entry<String, String> e : futureVrf.entrySet()) {
      String active = activeVrf.get(e.getKey());
      if (active == null || active.equals(e.getValue())) {
        continue;
      }
      if (vrfHex.equals(e.getValue())) {
        n++;
      }
    }
    return n;
  }

  /**
   * The pool id (other than {@code excludePoolIdHex}) that claims {@code vrfHex} in the pass-local
   * working copies, for the rejection message only (the structured {@link
   * ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered} error does not carry an owner). Falls back
   * to {@code excludePoolIdHex} itself for a self-collision against its own staged vrf (WS51 case
   * 3): the caller already established {@code claimedInPass}, so one of the two maps always has a
   * matching entry.
   */
  private static String otherVrfClaimant(
      Map<String, String> activeVrf,
      Map<String, String> futureVrf,
      String vrfHex,
      String excludePoolIdHex) {
    for (Map.Entry<String, String> e : activeVrf.entrySet()) {
      if (e.getValue().equals(vrfHex) && !e.getKey().equals(excludePoolIdHex)) {
        return e.getKey();
      }
    }
    for (Map.Entry<String, String> e : futureVrf.entrySet()) {
      if (e.getValue().equals(vrfHex) && !e.getKey().equals(excludePoolIdHex)) {
        return e.getKey();
      }
    }
    return excludePoolIdHex;
  }

  /**
   * Conway DELEG's declared-deposit/refund preconditions — the coins a certificate states on the
   * wire must be the coins the ledger will actually move. Without this, {@link
   * #requireValueConservation} credits whatever the transaction <em>declares</em> and a transaction
   * the chain rejects balances exactly in bean, so bean's own mempool verdict admits it and its
   * forge packs it (BEAN-AR-20260818-04).
   *
   * <p>Upstream at bean's pinned cardano-ledger revision {@code
   * 9edd1c664054803348e5f9edfa13529e4e844284} ({@code LeiosSpecPin.LEDGER_COMMIT}), {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs}:
   *
   * <ul>
   *   <li>{@code :199-211} {@code checkDepositAgainstPParams deposit = deposit == ppKeyDeposit ?!
   *       DepositIncorrectDELEG}, applied to {@code ConwayRegCert}'s optional deposit ({@code :234}
   *       {@code forM_ sMayDeposit checkDepositAgainstPParams}) and unconditionally to {@code
   *       ConwayRegDelegCert} ({@code :294}).
   *   <li>{@code :242-259} {@code checkInvalidRefund} compares a declared refund against {@code
   *       accountState ^. depositAccountStateL} — the deposit actually recorded — and fails {@code
   *       RefundIncorrectDELEG}. For a credential registered by an <b>earlier certificate of the
   *       same transaction</b> that recorded amount is {@code ppKeyDeposit} exactly ({@code :239},
   *       {@code :301} {@code registerConwayAccount stakeCred ppKeyDepositCompact}), so that arm is
   *       decidable from the transaction alone. The pre-Shelley-8 gate {@code
   *       hardforkConwayDELEGIncorrectDepositsAndRefunds} chooses the error <i>shape</i> only,
   *       never whether the transaction is rejected.
   * </ul>
   *
   * <p>The produced side of upstream conservation is {@code numKeys <×> ppKeyDeposit} over every
   * registration certificate ({@code eras/shelley/impl/.../TxCert.hs:617-624}), never the declared
   * coin, so enforcing the equality is precisely what makes bean's {@code explicitDeposits} agree
   * with the node's.
   *
   * <p><b>What is deliberately not enforced here.</b> The membership arms ({@code
   * StakeKeyRegisteredDELEG} / {@code StakeKeyNotRegisteredDELEG}) need a <i>complete</i>
   * registered-account population, and production does not supply one: the registered set is
   * provably incomplete after a snapshot bootstrap (it is seeded only from accounts that were
   * delegating — pinned by {@code Regression_156_sigma7_bootstrap_registration_set_incomplete}).
   * Enforcing membership on that state would reject chain-valid transactions, which on the follow
   * path is a chain split; so it stays open, exactly as the pool-registration carve-out above stays
   * open without a {@link CertState}.
   *
   * <p><b>The one membership verdict that needs no population (A3).</b> CERTS applies certificates
   * in order, and a deregistration removes the account ({@code Deleg.hs:243-275}, {@code
   * unregisterConwayAccount}; {@code Shelley/Rules/Deleg.hs:309-321} before Conway). A credential
   * an earlier certificate of the same transaction deregistered, and none registered since, is
   * therefore absent whatever the population holds, and a second deregistration of it fails {@code
   * StakeKeyNotRegisteredDELEG}. The same holds for a DRep ({@code GovCert.hs:234-245}, {@code
   * ConwayDRepNotRegistered}). Judging the second certificate against the record from before the
   * transaction refunded one deposit twice. The node also fails the decode of a Conway body that
   * repeats an <em>equal</em> certificate, its certificates being an {@code OSet} ({@code
   * Conway/TxBody.hs:130, :197-202}); {@code ConwayTx} does not apply that, and this rule does not
   * rest on it: it holds however the two certificates are spelled.
   *
   * <p><b>The cross-transaction refund rule (L-REFUND), in two tiers.</b> Leaving it wholly
   * unchecked was a value-conservation hole, not merely a missing rule — {@link
   * #requireValueConservation} credits {@code certs.explicitRefunds()} verbatim to the consumed
   * side, so a transaction spending one 2 ADA input, declaring {@code (8, cred, 1e15)} and paying
   * out ~1e15 balanced exactly, and bean admitted, diffused, packed and forged it while every stock
   * node rejected the block. The rule now reads:
   *
   * <ul>
   *   <li><b>Recorded deposit known → exact equality.</b> {@link CertState} records what each
   *       registration actually paid ({@code stakeDeposits} / {@code drepDeposits}), seeded on a
   *       snapshot boot from {@code SnapshotLoader.loadAccountDeposits} via {@code
   *       LedgerState.seedStakeDeposits} and folded from every post-snapshot cert. Where the
   *       projection names the amount, this is upstream's {@code checkInvalidRefund} verbatim
   *       ({@code refund == recorded}, {@code RefundIncorrectDELEG} / {@code
   *       ConwayDRepIncorrectRefund}).
   *   <li><b>Recorded deposit unknown → the parameter bound.</b> {@code refund <= ppKeyDeposit}
   *       (tag 8), {@code refund <= ppDRepDeposit} (tag 17), compared as the unsigned 64-bit coins
   *       they are (a refund of 2^63 or more reads negative in a {@code long}; C1). Upstream writes
   *       the recorded deposit as the protocol parameter at registration time ({@code
   *       Deleg.hs:239,:301}) and refunds exactly that, so no chain-valid refund can exceed the
   *       parameter that was in force; the bound is one-sided and inclusive for that reason, and a
   *       refund <i>below</i> the current parameter (the deposit was raised since registration)
   *       still settles.
   * </ul>
   *
   * <p>The fallback tier is load-bearing, not a leftover. An unconditional "no record ⇒ reject"
   * would false-reject real deregistrations wherever the projection is incomplete — a pre-snapshot
   * DRep (the bootstrap seeds stake deposits but not DRep ones), a deprecated tag-0 registration, a
   * point-in-time reconstruction ({@link CertState#DEPOSIT_UNKNOWN}) — which is the #156 wedge
   * class, strictly worse than the bound it would replace. Conversely the exact tier is what closes
   * the bound's residual edge: after a governance <i>decrease</i> an old account refunds more than
   * today's parameter, and the bound alone false-rejects that chain-valid deregistration. Pinned by
   * {@code Regression_l_refund_unbounded_cross_tx_refund}.
   *
   * <p>Gated on a positive {@code keyDeposit} for the same reason the governance-proposal deposit
   * check is ({@link #requireGovernanceProposals}): an unset parameter on a tool/test path is not
   * evidence that the declared coin is wrong.
   */
  void requireCertificateDeposits(Transaction tx) {
    // LED34-1: a governed keyDeposit of 0 is a real parameter, not an unset one. RegStaking,
    // RegDeleg and UnRegStaking are judged whenever keyDeposit > 0, or keyDeposit == 0 with a
    // CertState wired (so c == 0 / the recorded refund is enforced); only the synthetic
    // deposit-unaware shape (keyDeposit == 0 with no CertState) stays unchecked.
    boolean keyDepositEnforced =
        pparams != null
            && (pparams.keyDeposit() > 0 || (pparams.keyDeposit() == 0 && certState != null));
    if (pparams == null
        || (!keyDepositEnforced
            && pparams.drepDeposit() <= 0
            && !pparams.drepAndProposalDepositsPresent())
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    long keyDeposit = pparams.keyDeposit();
    long drepDeposit = pparams.drepDeposit(); // AR4-01
    // ZD34: the DRep deposit is governed when the pparams array carries the field (a served array
    // wider than 30 fields) or it is positive; a governed 0 is then a real value to enforce.
    boolean drepDepositGoverned = drepDeposit > 0 || pparams.drepAndProposalDepositsPresent();
    // DRep credentials this tx registered so far, with the deposit each recorded — mirrors
    // registeredInTx for stake keys (a same-tx unreg refunds the same-tx reg's deposit).
    Map<Credential, Long> drepRegisteredInTx = new HashMap<>();
    // The credentials this transaction has itself registered so far, in certificate order —
    // upstream
    // CERTS applies certificates sequentially, so a later unreg in the same transaction refunds the
    // deposit the earlier reg recorded. Mirrors shelleyTotalRefundsTxCerts' regCreds set (insert on
    // registration, delete on the matching deregistration).
    Set<Credential> registeredInTx = new HashSet<>();
    // The stake credentials and DReps this transaction has deregistered and not registered again,
    // in certificate order. The record from before the transaction no longer describes them: the
    // earlier certificate removed the account and took its deposit (A3).
    Set<Credential> unregisteredInTx = new HashSet<>();
    Set<Credential> drepUnregisteredInTx = new HashSet<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegStaking r -> {
          if (keyDepositEnforced && r.deposit().isPresent()) {
            requireDeclaredDeposit(tx, r.deposit().getAsLong(), keyDeposit);
          }
          registeredInTx.add(r.stake());
          unregisteredInTx.remove(r.stake());
        }
        case Cert.RegDeleg r -> {
          if (keyDepositEnforced) {
            requireDeclaredDeposit(tx, r.deposit(), keyDeposit);
          }
          registeredInTx.add(r.stake());
          unregisteredInTx.remove(r.stake());
        }
        case Cert.UnRegStaking u -> {
          boolean registeredHere = registeredInTx.remove(u.stake());
          if (!unregisteredInTx.add(u.stake())) {
            // An earlier certificate of this transaction deregistered the credential and none
            // registered it since, so its account is gone (Deleg.hs:243-275,
            // unregisterConwayAccount then StakeKeyNotRegisteredDELEG; Shelley/Rules/Deleg.hs
            // :309-321 before Conway). Upstream reports this ahead of any refund mismatch.
            throw new ValidationException(
                "deregistration of "
                    + u.stake()
                    + ", which an earlier certificate of this transaction already deregistered"
                    + " (StakeKeyNotRegisteredDELEG) in tx "
                    + id(tx),
                new ConwayApplyTxErr.StakeKeyNotRegistered(wireCredential(u.stake())));
          }
          // LED34-1: the recorded deposit is always consulted when a refund is declared —
          // even with keyDeposit == 0 — so a recorded deposit is checked against the refund
          // unconditionally; keyDeposit only bounds the no-record fallback (and the same-tx tier).
          if (u.refund().isPresent()) {
            long refund = u.refund().getAsLong();
            if (registeredHere) {
              if (keyDepositEnforced && refund != keyDeposit) {
                // RefundIncorrectDELEG (DELEG Sum 8) from protocol major 11, IncorrectDepositDELEG
                // (Sum 1) below (CN81; Deleg.hs:243-256).
                throw new ValidationException(
                    "deregistration refund "
                        + refund
                        + " != the "
                        + keyDeposit
                        + " this transaction's own registration recorded (RefundIncorrectDELEG) in"
                        + " tx "
                        + id(tx),
                    refundIncorrect(refund, keyDeposit));
              }
            } else {
              // L-REFUND, cross-transaction: the credential was registered by an EARLIER
              // transaction. Consult the record first, fall back to the parameter bound. See the
              // two-tier rule in this method's javadoc — both tiers are load-bearing.
              // LED34-1: the record is consulted unconditionally — even with keyDeposit == 0 —
              // so a recorded deposit is always checked. keyDepositEnforced only bounds the
              // no-record fallback.
              OptionalLong recorded = recordedStakeDeposit(u.stake());
              if (recorded.isPresent()) {
                // Upstream's checkInvalidRefund verbatim (Deleg.hs:242-259): the declared refund
                // must equal `accountState ^. depositAccountStateL`. This is strictly sharper than
                // the bound in BOTH directions — it rejects an under-parameter refund that no
                // account actually deposited, and it ACCEPTS the over-parameter refund a
                // governance decrease leaves behind.
                if (refund != recorded.getAsLong()) {
                  throw new ValidationException(
                      "deregistration refund "
                          + refund
                          + " != the "
                          + recorded.getAsLong()
                          + " this credential's registration recorded (RefundIncorrectDELEG) in tx "
                          + id(tx),
                      refundIncorrect(refund, recorded.getAsLong()));
                }
              } else if (keyDepositEnforced && Long.compareUnsigned(refund, keyDeposit) > 0) {
                // Compared UNSIGNED (C1): a coin is a Word64 (Coin.hs:108-113, decodeWord64) that
                // bean carries in a long, so a refund in [2^63, 2^64) reads negative. A signed
                // comparison passed every such refund, and conservation then counted its unsigned
                // magnitude as consumed.
                //
                // No record: the projection knows of no deposit for this credential (not
                // registered as far as it can see, DEPOSIT_UNKNOWN, or no CertState wired at all).
                // Degrade to the BOUND, never to a rejection — an unconditional reject here is the
                // #156 wedge class. The bound is what removes the mint: without it the declared
                // refund is credited verbatim to requireValueConservation's consumed side, so a tx
                // spending one 2 ADA input, carrying (8, cred, 1e15) and paying out ~1e15 balances
                // exactly and is admitted, diffused, packed and forged — a block every stock node
                // rejects, and a local UTxO holding 1e15 lovelace that was never minted.
                //
                // Upstream records the deposit as ppKeyDeposit at registration time
                // (Deleg.hs:239,:301 `registerConwayAccount stakeCred ppKeyDepositCompact`) and
                // the refund it later pays is exactly that recorded amount — never more. The bound
                // is one-sided on purpose, so the routine direction (the deposit was RAISED since
                // registration, so an old account refunds LESS than today's parameter) is
                // untouched, and inclusive (`>`, not `>=`) because refund == keyDeposit is the
                // ordinary honest deregistration.
                // Regression_l_refund_unbounded_cross_tx_refund.
                throw new ValidationException(
                    "deregistration refund "
                        + Long.toUnsignedString(refund)
                        + " exceeds keyDeposit "
                        + keyDeposit
                        + ", so it cannot be the deposit any registration recorded"
                        + " (RefundIncorrectDELEG) in tx "
                        + id(tx),
                    refundIncorrect(refund, keyDeposit));
              }
            }
          }
        }
        case Cert.RegDRep r -> {
          // AR4-01: reg_drep_cert (tag 16) carries a deposit that upstream requires to equal
          // ppDRepDeposit exactly (Conway GovCert.hs: `deposit == ppDRepDeposit ?!
          // ConwayDRepIncorrectDeposit`). Without this, a tx declaring an over-large DRep deposit
          // (e.g. 2^63+X) while paying X from inputs balances bean's conservation arrays and is
          // admitted/packed — a chain-invalid block every stock node rejects (producer self-orphan)
          // and a mempool accept-divergence. Gated on the deposits being governed (ZD34), like the
          // keyDeposit checks above: an unset param (tool path, idx-28 absent) is not evidence the
          // coin is wrong, but a governed 0 is enforced. Upstream GovCert.hs:214-218 compares
          // unconditionally. No cross-tx state needed — this is a pparam equality.
          if (drepDepositGoverned && r.deposit() != drepDeposit) {
            throw new ValidationException(
                "reg_drep deposit "
                    + r.deposit()
                    + " != ppDRepDeposit "
                    + drepDeposit
                    + " (ConwayDRepIncorrectDeposit) in tx "
                    + id(tx));
          }
          drepRegisteredInTx.put(r.drep(), r.deposit());
          drepUnregisteredInTx.remove(r.drep());
        }
        case Cert.UnRegDRep u -> {
          // AR4-01: unreg_drep_cert (tag 17) refund must equal the deposit the matching
          // registration recorded (GovCert.hs checkRegistrationAndDepositAgainstPaidDeposit).
          Long sameTx = drepRegisteredInTx.remove(u.drep());
          if (!drepUnregisteredInTx.add(u.drep())) {
            // The twin of the stake arm: an earlier unreg_drep_cert of this transaction deleted
            // the DRep and no reg_drep_cert registered it since (GovCert.hs:234-245, `isJust
            // mDRepState ?! ConwayDRepNotRegistered` after the earlier `Map.delete cred`).
            throw new ValidationException(
                "unreg_drep of "
                    + u.drep()
                    + ", which an earlier certificate of this transaction already deregistered"
                    + " (ConwayDRepNotRegistered) in tx "
                    + id(tx),
                new ConwayApplyTxErr.DRepNotRegistered(wireCredential(u.drep())));
          }
          if (sameTx != null) {
            if (u.refund() != sameTx) {
              throw new ValidationException(
                  "unreg_drep refund "
                      + u.refund()
                      + " != the "
                      + sameTx
                      + " this transaction's own reg_drep recorded (ConwayDRepIncorrectRefund) in"
                      + " tx "
                      + id(tx),
                  new ConwayApplyTxErr.DRepIncorrectRefund(u.refund(), sameTx)); // CN87
            }
          } else {
            // L-REFUND, the tag-17 twin of the UnRegStaking arm above. ConwayTx accumulates tags 8
            // and 17 into the SAME explicitRefunds sum, so a cross-transaction unreg_drep mints
            // exactly as freely. Same two tiers, same reasons.
            //
            // The fallback carries more weight here than on the stake arm: the bootstrap snapshot
            // seeds stake deposits (SnapshotLoader.loadAccountDeposits) but NOT DRep ones —
            // SnapshotGovStateLoader skips the drepDeposit field of DRepState — so after a
            // snapshot boot every pre-snapshot DRep lands in this branch with no record and is
            // held by the bound alone.
            OptionalLong recorded =
                certState == null ? OptionalLong.empty() : certState.drepDeposit(u.drep());
            if (recorded.isPresent()) {
              if (u.refund() != recorded.getAsLong()) {
                throw new ValidationException(
                    "unreg_drep refund "
                        + u.refund()
                        + " != the "
                        + recorded.getAsLong()
                        + " this DRep's registration recorded (ConwayDRepIncorrectRefund) in tx "
                        + id(tx),
                    new ConwayApplyTxErr.DRepIncorrectRefund(u.refund(), recorded.getAsLong()));
              }
            } else if (drepDeposit > 0 && Long.compareUnsigned(u.refund(), drepDeposit) > 0) {
              // Upstream records ppDRepDeposit at reg_drep time and refunds precisely that, and
              // bean already enforces reg_drep deposit == ppDRepDeposit against the current
              // parameter (AR4-01). One-sided and inclusive, exactly like the stake bound, and
              // unsigned for the same reason (C1).
              throw new ValidationException(
                  "unreg_drep refund "
                      + Long.toUnsignedString(u.refund())
                      + " exceeds ppDRepDeposit "
                      + drepDeposit
                      + ", so it cannot be the deposit any reg_drep recorded"
                      + " (ConwayDRepIncorrectRefund) in tx "
                      + id(tx),
                  new ConwayApplyTxErr.DRepIncorrectRefund(u.refund(), drepDeposit));
            }
          }
        }
        default -> {
          // Other certificate kinds declare no stake-key deposit or refund.
        }
      }
    }
  }

  /**
   * The deposit the live {@link CertState} projection records for {@code cred}, or empty when there
   * is no projection wired or it cannot name the amount ({@link CertState#DEPOSIT_UNKNOWN}, or a
   * credential it does not hold). Empty means <em>fall back to the parameter bound</em> — never
   * <em>reject</em>. L-REFUND.
   */
  private OptionalLong recordedStakeDeposit(Credential cred) {
    return certState == null ? OptionalLong.empty() : certState.stakeDeposit(cred);
  }

  /**
   * The DELEG half of the {@link RegistrationRule}s at admission, on an armed validator ({@link
   * #enforceRegistrationRules}): resolve the accounts the transaction's stake certificates name, in
   * the pass's pinned overlay or in one fresh batch, and judge it against them.
   *
   * <p>With no reward-account view to read, the rule cannot be evaluated. That fails closed where
   * {@link #requireCertState} made missing parent state do so (every production mempool, which
   * wires both together) and is inert otherwise.
   */
  private void requireStakeRegistrations(Transaction tx) {
    requireStakeRegistrations(tx, false);
  }

  private void requireStakeRegistrations(Transaction tx, boolean block) {
    if ((!block && !registrationRules) || !readsStakeRegistrations(tx)) {
      return;
    }
    RewardAccountView.AccountFacts accounts = pinnedAccounts;
    if (accounts == null && rewardAccounts != null) {
      Set<Credential> named = new LinkedHashSet<>();
      collectStakeCredentials(tx, named);
      accounts = rewardAccounts.lookup(named);
    }
    if (block) {
      // The certificate view advances after every accepted transaction, even without a pinned
      // account pass. A fresh lookup may still describe the pre-block tip: use it for reward
      // balances, but never let its stale membership authorize a second refund.
      Set<Credential> named = new LinkedHashSet<>();
      collectStakeCredentials(tx, named);
      Map<Credential, Long> registered = new HashMap<>();
      Set<Credential> unknownBalances = new HashSet<>();
      for (Credential credential : named) {
        if (accounts != null && !accounts.covers(credential)) {
          throw new ValidationException("reward-account state does not cover " + credential);
        }
        if (certState.stakeDeposits().containsKey(credential)) {
          registered.put(credential, accounts == null ? 0L : accounts.balanceOf(credential));
          if (accounts == null || !accounts.balanceKnown(credential)) {
            unknownBalances.add(credential);
          }
        }
      }
      accounts = new RewardAccountView.Accounts(named, registered, 0L, unknownBalances);
    }
    if (accounts == null) {
      if (certStateRequired) {
        throw new ValidationException(
            "reward-account state unavailable: the stake registration rules cannot be checked in"
                + " tx "
                + id(tx));
      }
      return;
    }
    // S2-1 on the block path judges only the refund-claiming UnRegStaking arm unconditionally
    // (see the block form above); every other arm stays a count-first monitored rule.
    requireStakeRegistrations(tx, accounts, block);
  }

  /**
   * The DELEG half of the {@link RegistrationRule}s: every stake certificate of {@code tx} judged
   * against the registered accounts in {@code accounts} — a frozen snapshot, or a pass overlay
   * carrying what the pass already accepted.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:243-275} (the relays' {@code
   * cardano-ledger-conway-1.22.1.0}: the same lines, the same text):
   *
   * <pre>{@code
   * ConwayRegCert stakeCred sMayDeposit -> do                       -- :236, and RegDeleg :296
   *   Shelley.checkAccountAlreadyRegistered accounts stakeCred      -- :238, :298
   * ConwayUnRegCert stakeCred sMayRefund -> do                      -- :243
   *   let (mAccountState, newAccounts) = unregisterConwayAccount stakeCred accounts
   *       checkStakeKeyHasZeroRewardBalance = do                    -- :263
   *         accountState <- mAccountState
   *         let balanceCompact = accountState ^. balanceAccountStateL
   *         guard (balanceCompact /= mempty)
   *         Just $ fromCompact balanceCompact
   *   failOnJust checkStakeKeyHasZeroRewardBalance
   *     (injectFailure . StakeKeyHasNonZeroAccountBalanceDELEG)     -- :269-271
   *   case mAccountState of
   *     Nothing -> failBecause $ injectFailure (StakeKeyNotRegisteredDELEG stakeCred)
   * }</pre>
   *
   * {@code checkAccountAlreadyRegistered} is {@code not (isAccountRegistered cred accounts) ?!.
   * AccountAlreadyRegistered cred} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:101-109}); the relays' revision
   * spells it {@code checkStakeKeyNotRegistered} and names the failure {@code
   * StakeKeyRegisteredDELEG} ({@code Deleg.hs:215-217}), the same verdict under the same wire tag.
   *
   * <p>{@link #requireValueConservation} cannot stand in for either. It credits {@code keyDeposit}
   * for every tag-1 deregistration and the declared refund for every tag-8 one, where upstream
   * credits a refund only for an account that exists ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:633-660}). And it locks a deposit per
   * registration certificate, while the account keeps one deposit: a second registration of one
   * credential would lose the first.
   *
   * <p><b>The balance a deregistration is judged on</b> is the one this transaction's own
   * withdrawals leave. LEDGER drains the accounts before it runs CERTS ({@code
   * Rules/Ledger.hs:399-410}; up to protocol version 10 the same drain is the base case of CERTS,
   * {@code Rules/Certs.hs:232-250}), so withdrawing the whole balance and deregistering in one
   * transaction is valid, and a deregistration that withdraws nothing from a funded account is not.
   * {@code accounts} carries the balance before this transaction: the snapshot's, less what the
   * pass's earlier transactions withdrew. The declared withdrawals are subtracted here, which is
   * exact under both amount tests of {@link WithdrawalRule} once that rule has passed (a drain
   * declares the whole balance). An account an earlier certificate of this transaction created is
   * empty.
   *
   * <p>The accounts are the ones the withdrawal rule already reads ({@link #requireWithdrawals}):
   * upstream's {@code accounts} map, where a credential is registered exactly when its account
   * exists. CERTS applies certificates in order, so each one is judged against what the earlier
   * ones of the same transaction left; that working state is local to this call.
   *
   * <p>Static for the reason {@link #requireWithdrawals(Transaction,
   * RewardAccountView.AccountFacts, WithdrawalRule)} is: the verdict is a function of the
   * transaction and the account facts, so the mempool's re-check after a block and the forge's
   * before signing run it on the overlay they already hold.
   */
  public static void requireStakeRegistrations(
      Transaction tx, RewardAccountView.AccountFacts accounts) {
    requireStakeRegistrations(tx, accounts, false);
  }

  /**
   * Block-path form of the DELEG registration rule (Audit Wave B2, S2-1): only the
   * refund-claiming {@code UnRegStaking} arm is enforced unconditionally here. A deregistration
   * that claims no refund cannot pay out a deposit nobody holds, so a followed block carrying
   * one is judged the NDC-4 way (count-only through the monitored rules) rather than refused —
   * bean's DRep/stake record has gaps a canonical block must never be refused over. The
   * registration arms ({@code RegStaking}, {@code RegDeleg}) still record their intra-transaction
   * transition so a later certificate of the same transaction is judged against it, but a
   * duplicate never throws here (E10: the followed block is not judged by the duplicate rule);
   * the delegator arm ({@code DelegStaking}) is skipped outright — the count-first {@code
   * DELEG_DELEGATOR_REGISTERED} monitored rule judges it, and judging it here too would both
   * refuse the block and double-count the judgement.
   */
  public static void requireStakeRegistrations(
      Transaction tx, RewardAccountView.AccountFacts accounts, boolean block) {
    Map<Credential, Boolean> registeredInTx = new HashMap<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegStaking r -> {
          if (block) {
            registeredInTx.put(r.stake(), true);
          } else {
            registerAccount(tx, accounts, registeredInTx, r.stake());
          }
        }
        case Cert.RegDeleg r -> {
          if (block) {
            registeredInTx.put(r.stake(), true);
          } else {
            registerAccount(tx, accounts, registeredInTx, r.stake());
          }
        }
        case Cert.DelegStaking d -> {
          if (block) {
            // Judged count-first by the DELEG_DELEGATOR_REGISTERED monitored rule below.
            break;
          }
          // NDC-4 DELEG: StakeKeyNotRegisteredDELEG on the delegating form too (Deleg.hs:284-287,
          // ConwayDelegCert: lookupAccountStateIntern ... Nothing -> StakeKeyNotRegisteredDELEG).
          // A delegation changes no registration, so nothing is recorded.
          Boolean inTx = registeredInTx.get(d.stake());
          if (!(inTx != null ? inTx : registeredAccount(tx, accounts, d.stake()))) {
            throw new ValidationException(
                "delegation from "
                    + d.stake()
                    + ", which is not a registered stake credential (StakeKeyNotRegisteredDELEG)"
                    + " in tx "
                    + id(tx),
                new ConwayApplyTxErr.StakeKeyNotRegistered(wireCredential(d.stake())));
          }
        }
        case Cert.UnRegStaking u -> {
          if (block && u.refund().isPresent() && u.refund().getAsLong() == 0L) {
            // An explicit zero refund claims nothing: nothing to pay out, so the followed
            // block is not refused over it (P4). Still recorded, so a later certificate sees
            // the deregistration. A legacy tag-1 deregistration (empty refund) still refunds
            // today's keyDeposit on the chain-valid arm (shelleyDeregistrationRefunds), so it
            // runs the membership and zero-balance enforcement below like any refund.
            registeredInTx.put(u.stake(), false);
            break;
          }
          Boolean inTx = registeredInTx.put(u.stake(), false);
          if (!(inTx != null ? inTx : registeredAccount(tx, accounts, u.stake()))) {
            throw new ValidationException(
                "deregistration of "
                    + u.stake()
                    + ", which is not a registered stake credential (StakeKeyNotRegisteredDELEG)"
                    + " in tx "
                    + id(tx),
                new ConwayApplyTxErr.StakeKeyNotRegistered(wireCredential(u.stake())));
          }
          long balance = inTx != null ? 0L : balanceAfterWithdrawals(tx, accounts, u.stake());
          if (balance != 0) {
            throw new ValidationException(
                "deregistration of "
                    + u.stake()
                    + ", whose reward account still holds "
                    + Long.toUnsignedString(balance)
                    + " (StakeKeyHasNonZeroAccountBalanceDELEG) in tx "
                    + id(tx),
                new ConwayApplyTxErr.StakeKeyNonZeroBalance(balance));
          }
        }
        default -> {
          // No other certificate is judged against the registered accounts here.
        }
      }
    }
  }

  /**
   * The reward balance of {@code stake}'s account once {@code tx}'s own withdrawals from it are
   * taken out. Unsigned, as a coin is: a withdrawal of the balance or more leaves nothing.
   */
  private static long balanceAfterWithdrawals(
      Transaction tx, RewardAccountView.AccountFacts accounts, Credential stake) {
    long balance = accounts.balanceOf(stake);
    for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
      if (stake.equals(Addresses.rewardAccountCredential(w.rewardAccount()))) {
        balance = Long.compareUnsigned(w.coin(), balance) >= 0 ? 0L : balance - w.coin();
      }
    }
    return balance;
  }

  /** Judge and record one registration certificate of {@code tx} for {@code stake}. */
  private static void registerAccount(
      Transaction tx,
      RewardAccountView.AccountFacts accounts,
      Map<Credential, Boolean> registeredInTx,
      Credential stake) {
    Boolean inTx = registeredInTx.put(stake, true);
    if (inTx != null ? inTx : registeredAccount(tx, accounts, stake)) {
      throw new ValidationException(
          "registration of "
              + stake
              + ", which is already a registered stake credential (StakeKeyRegisteredDELEG) in tx "
              + id(tx),
          new ConwayApplyTxErr.StakeKeyAlreadyRegistered(wireCredential(stake)));
    }
  }

  /**
   * Whether {@code stake} has an account in {@code accounts}. A snapshot that was never asked about
   * it cannot say, and reading that as "not registered" would be a verdict made of a caller's
   * omission. It refuses the transaction rather than throw past the pass: a pass that stops on one
   * transaction judges none of the others.
   */
  private static boolean registeredAccount(
      Transaction tx, RewardAccountView.AccountFacts accounts, Credential stake) {
    if (!accounts.covers(stake)) {
      throw new ValidationException(
          "reward-account snapshot does not cover "
              + stake
              + ", which a stake certificate of tx "
              + id(tx)
              + " is judged against (the pass's credential union is incomplete)");
    }
    return accounts.isRegistered(stake);
  }

  /**
   * The GOVCERT half of the {@link RegistrationRule}s, judged only on an armed validator ({@link
   * #enforceRegistrationRules}) against the pinned {@link CertState.DRepRegistrations}.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:234-242} (the relays' {@code
   * cardano-ledger-conway-1.22.1.0}: {@code :237-245}, the same text):
   *
   * <pre>{@code
   * ConwayRegDRep cred deposit mAnchor -> do                                    -- :210
   *   Map.notMember cred (certState ^. certVStateL . vsDRepsL)
   *     ?! (injectFailure . ConwayDRepAlreadyRegistered) cred                   -- :211-212
   * ConwayUnRegDRep cred refund -> do                                           -- :234
   *   let mDRepState = Map.lookup cred (certState ^. certVStateL . vsDRepsL)
   *   isJust mDRepState ?! (injectFailure . ConwayDRepNotRegistered) cred       -- :241
   * }</pre>
   *
   * (the relays: {@code :213-215} and {@code :237-244}).
   *
   * <p>An {@code UpdateDRep} names no deposit but still names its DRep: it is judged the same way
   * ({@code Conway/Rules/GovCert.hs:255-258}), refused with {@code ConwayDRepNotRegistered} when
   * its DRep is neither registered at the tip nor registered earlier in the transaction.
   *
   * <p>{@link #requireCertificateDeposits} cannot stand in for either. Its refund bound accepts any
   * {@code unreg_drep_cert} whose refund does not exceed {@code ppDRepDeposit}, registered or not,
   * and {@link #requireValueConservation} then credits that refund to the consumed side. And it
   * checks a {@code reg_drep_cert}'s deposit coin only, so a second registration of one DRep locks
   * a second deposit that the DRep's record then forgets.
   *
   * <p>CERTS applies a transaction's certificates in order, so each one is judged against what the
   * earlier ones left: a DRep this transaction registered can be deregistered by it, and one it
   * deregistered is gone for the rest of it. That working state is local. A refused transaction
   * leaves no trace in the pass, and an accepted one is folded in by {@link
   * #recordDRepRegistrationEffects} or by the pass driver.
   */
  private void requireDRepRegistrations(Transaction tx) {
    requireDRepRegistrations(tx, false);
  }

  private void requireDRepRegistrations(Transaction tx, boolean block) {
    if (!block && !registrationRules) {
      return;
    }
    // Blocks read the certificate state advanced after each accepted transaction; admission
    // keeps its separately pinned overlay. Committee monitoring remains a separate block rule.
    CertState.DRepRegistrations drepRegistrations =
        block ? new CertState.DRepRegistrations(certState) : this.drepRegistrations;
    boolean readsDReps = readsDRepRegistrations(tx);
    boolean committeeCerts = !block && hasCommitteeCertificate(tx);
    if (!readsDReps && !committeeCerts) {
      return;
    }
    if (readsDReps && drepRegistrations == null && certStateRequired) {
      throw new ValidationException(
          "certificate state unavailable: the DRep registration rules cannot be checked in tx "
              + id(tx));
    }
    final boolean dreps = readsDReps && drepRegistrations != null;
    ConstitutionalCommitteeState committee =
        committeeCerts ? committeeForAdmission(tx, "the committee certificate rules") : null;
    if (!dreps && committee == null) {
      return;
    }
    // S2-1 on the block path enforces only the refund-claiming UnRegDRep arm unconditionally.
    // A deregistration that claims no refund cannot pay out a deposit nobody holds, so a
    // followed block carrying one is not refused over it (P4). The registration arm still
    // records its intra-transaction transition but never throws here (E10); the update and
    // delegatee arms are skipped outright — the count-first DELEG_DELEGATEE_DREP monitored
    // rule judges delegatees (calling requireDelegateeDRep here too would both refuse the
    // block and double-count the judgement).
    Map<Credential, Boolean> registeredInTx = new HashMap<>();
    Map<Credential, Boolean> resignedInTx = new HashMap<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegDRep r when dreps -> {
          Boolean inTx = registeredInTx.put(r.drep(), true);
          if (!block && (inTx != null ? inTx : drepRegistrations.isRegistered(r.drep()))) {
            throw new ValidationException(
                "reg_drep of "
                    + r.drep()
                    + ", which is already a registered DRep (ConwayDRepAlreadyRegistered) in tx "
                    + id(tx),
                new ConwayApplyTxErr.DRepAlreadyRegistered(wireCredential(r.drep())));
          }
        }
        case Cert.UnRegDRep u when dreps -> {
          if (block && u.refund() <= 0L) {
            registeredInTx.put(u.drep(), false);
            break;
          }
          Boolean inTx = registeredInTx.put(u.drep(), false);
          if (!(inTx != null ? inTx : drepRegistrations.isRegistered(u.drep()))) {
            throw new ValidationException(
                "unreg_drep of "
                    + u.drep()
                    + ", which is not a registered DRep (ConwayDRepNotRegistered) in tx "
                    + id(tx),
                new ConwayApplyTxErr.DRepNotRegistered(wireCredential(u.drep())));
          }
        }
        case Cert.UpdateDRep u when dreps -> {
          if (block) {
            break;
          }
          Boolean inTx = registeredInTx.get(u.drep());
          boolean currentlyRegistered =
              inTx != null ? inTx : drepRegistrations.isRegistered(u.drep());
          if (!currentlyRegistered) {
            throw new ValidationException(
                "update_drep certificate for unregistered DRep: " + u.drep(),
                new ConwayApplyTxErr.DRepNotRegistered(wireCredential(u.drep())));
          }
        }
        // The DELEG arms read drepRegistrations like the two arms above: with no DRep
        // registrations wired (a committee-only pass, NDC integration review) they are skipped.
        // On the block path they are skipped unconditionally — the count-first
        // DELEG_DELEGATEE_DREP monitored rule judges them.
        case Cert.DelegStaking d when dreps -> {
          if (!block) {
            requireDelegateeDRep(
                tx, d.delegatee(), registeredInTx, drepRegistrations::isRegistered);
          }
        }
        case Cert.RegDeleg r when dreps -> {
          if (!block) {
            requireDelegateeDRep(
                tx, r.delegatee(), registeredInTx, drepRegistrations::isRegistered);
          }
        }
        case Cert.AuthHotCommittee a when committee != null ->
            judgeCommitteeCertificate(tx, a.cold(), false, committee, resignedInTx);
        case Cert.ResignColdCommittee r when committee != null ->
            judgeCommitteeCertificate(tx, r.cold(), true, committee, resignedInTx);

        default -> {
          // No other certificate is judged against the DRep registrations or the committee.
        }
      }
    }
  }

  /** Whether {@code tx} carries a committee hot-key authorisation or resignation (tags 14/15). */
  private static boolean hasCommitteeCertificate(Transaction tx) {
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      Cert cert = certs.get(i);
      if (cert instanceof Cert.AuthHotCommittee || cert instanceof Cert.ResignColdCommittee) {
        return true;
      }
    }
    return false;
  }

  /**
   * The committee view this validator judges against, or null when it is not wired (the {@link
   * ConstitutionalCommitteeState#UNKNOWN} posture): nothing may then be claimed about a committee
   * certificate or a committee voter.
   */
  private ConstitutionalCommitteeState wiredCommittee() {
    if (certState == null) {
      return null;
    }
    ConstitutionalCommitteeState committee = certState.committee();
    return committee.known() ? committee : null;
  }

  /** Set once the first committee rule met an unwired committee, so the warning prints once. */
  private static final java.util.concurrent.atomic.AtomicBoolean UNKNOWN_COMMITTEE_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * {@link #wiredCommittee} for an armed (admission) validator. An unwired committee ({@link
   * ConstitutionalCommitteeState#UNKNOWN}: a boot without a RATIFY seed, or a source that has no
   * answer) neither judges nor refuses, even under {@link #requireCertState}: the contract of the
   * seam is that UNKNOWN claims nothing about a committee certificate or a committee voter, so the
   * transaction is accepted as it was before the committee rules existed (NDC-B1). Only a known
   * committee is judged. The first skip is logged at WARNING, once per process, because a node that
   * should have a committee and has none enforces nothing here.
   *
   * <p>Failing closed was wrong for a committee: upstream accepts an elected member's vote and hot
   * key rotation, so refusing every one of them on a node that merely lacks the view refused what
   * the chain accepts at admission, at held-set revalidation, at the forge re-check and at Dijkstra
   * admission.
   */
  private ConstitutionalCommitteeState committeeForAdmission(Transaction tx, String what) {
    ConstitutionalCommitteeState committee = wiredCommittee();
    // NDC-FIX4-LOG: the "not wired" warning fires only for a genuinely UNWIRED committee. A
    // BOUNDARY_PENDING or FALLBACK view is also unjudged (wiredCommittee returns null for both),
    // but it is a transient fuel/retention state, not a missing wiring — warning there would cry
    // wolf on every epoch-boundary backlog.
    boolean unwired =
        certState != null
            && certState.committee().posture() == ConstitutionalCommitteeState.Posture.UNWIRED;
    if (committee == null && unwired && UNKNOWN_COMMITTEE_WARNED.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "committee state is not wired: the committee rules ("
              + what
              + ") are skipped, first in tx "
              + id(tx)
              + "; only a known committee is judged");
    }
    return committee;
  }

  /**
   * GOVCERT {@code checkAndOverwriteCommitteeMemberState} for one committee certificate
   * (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/GovCert.hs:188-207}; the relays' {@code
   * cardano-ledger-conway-1.22.1.0}: {@code :191-210}, the same text, and Dijkstra {@code d93c6546}
   * reuses the Conway transition):
   *
   * <pre>{@code
   * coldCredResigned = Map.lookup coldCred csCommitteeCreds >>= \case
   *   CommitteeMemberResigned {} -> Just coldCred; CommitteeHotCredential {} -> Nothing
   * failOnJust coldCredResigned $ injectFailure . ConwayCommitteeHasPreviouslyResigned
   * isCurrentMember || isPotentialFutureMember ?! (injectFailure . ConwayCommitteeIsUnknown) coldCred
   * }</pre>
   *
   * The resignation test comes first, so a cold credential that is resigned and no longer a member
   * reports {@code CommitteeHasPreviouslyResigned}. CERTS applies the certificates in order: {@code
   * resignedInTx} carries what the earlier ones of this transaction left, a resignation before an
   * authorisation included. A cold credential is a potential future member when a tabled {@code
   * UpdateCommittee} proposal lists it in {@code added}; the proposals are the governance state
   * before this transaction (this transaction's own {@code UpdateCommittee} does not count: GOV
   * runs after CERTS), which is what the pinned {@link #govState} is.
   */
  private void judgeCommitteeCertificate(
      Transaction tx,
      Credential cold,
      boolean resigning,
      ConstitutionalCommitteeState committee,
      Map<Credential, Boolean> resignedInTx) {
    Boolean inTx = resignedInTx.put(cold, resigning);
    if (inTx != null ? inTx : committee.isResigned(cold)) {
      throw new ValidationException(
          (resigning ? "resign_committee_cold" : "auth_committee_hot")
              + " of "
              + cold
              + ", which has already resigned (ConwayCommitteeHasPreviouslyResigned) in tx "
              + id(tx),
          new ConwayApplyTxErr.CommitteeHasPreviouslyResigned(wireCredential(cold)));
    }
    if (!committee.isMember(cold) && !proposesCommitteeMember(tx, cold)) {
      throw new ValidationException(
          (resigning ? "resign_committee_cold" : "auth_committee_hot")
              + " of "
              + cold
              + ", which is neither a committee member nor proposed as one"
              + " (ConwayCommitteeIsUnknown) in tx "
              + id(tx),
          new ConwayApplyTxErr.UnknownCommitteeMember(wireCredential(cold)));
    }
  }

  /**
   * Whether a tabled {@code UpdateCommittee} lists {@code cold} in {@code added}. With no
   * governance state the answer is unknown, never "no": a validator that {@link #requireGovState
   * made missing state fail closed} refuses, any other judges the credential a potential member
   * rather than reject on a gap in bean's own record.
   */
  private boolean proposesCommitteeMember(Transaction tx, Credential cold) {
    if (govState == null) {
      if (govStateRequired) {
        throw new ValidationException(
            "governance state unavailable: ConwayCommitteeIsUnknown cannot be checked in tx "
                + id(tx));
      }
      return true;
    }
    for (Governance.ProposalProcedure proposal : govState.tabledProposals().values()) {
      if (proposal.action() instanceof Governance.GovAction.UpdateCommittee update) {
        for (Governance.CommitteeMember member : update.added()) {
          if (member.coldCredential().equals(cold)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * Block path: the committee half of GOVCERT for the followed block's {@code tx} ({@link
   * MonitoredRule#COMMITTEE_CERTS}). Ungated by {@link #registrationRules} (the block path is never
   * armed); it judges nothing, and counts nothing, while the committee is not wired. Judged against
   * the pre-transaction {@link #certState}, which the chain-valid arm advances after each
   * transaction.
   */
  private void judgeCommitteeCertificates(Transaction tx) {
    if (!hasCommitteeCertificate(tx)) {
      return;
    }
    ConstitutionalCommitteeState committee = wiredCommittee();
    if (committee == null) {
      return;
    }
    noteJudged(MonitoredRule.COMMITTEE_CERTS);
    Map<Credential, Boolean> resignedInTx = new HashMap<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.AuthHotCommittee a ->
            judgeCommitteeCertificate(tx, a.cold(), false, committee, resignedInTx);
        case Cert.ResignColdCommittee r ->
            judgeCommitteeCertificate(tx, r.cold(), true, committee, resignedInTx);
        default -> {
          // No other certificate is a committee certificate.
        }
      }
    }
  }

  /**
   * DELEG Sum 5 {@code DelegateeDRepNotRegisteredDELEG} (NDC-4): the DRep a vote delegation names
   * is registered, judged against {@code registeredInTx} (what this transaction's earlier
   * certificates did) and then {@code registeredAtTip}. cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Deleg.hs:223-229}:
   *
   * <pre>{@code
   * DRepAlwaysAbstain -> pure ()
   * DRepAlwaysNoConfidence -> pure ()
   * DRepCredential targetDRep ->
   *   unless (hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)) $
   *     targetDRep `Map.member` dReps ?! DelegateeDRepNotRegisteredDELEG targetDRep
   * }</pre>
   *
   * (the relays' {@code cardano-ledger-conway-1.22.1.0}: {@code :223-229}, {@code
   * hardforkConwayBootstrapPhase} at {@code Era.hs:175-176}; Dijkstra pin {@code d93c6546} reuses
   * the Conway transition). The bootstrap phase is protocol major 9, where a vote delegation may
   * name any DRep; from 10 on it must be registered.
   */
  private void requireDelegateeDRep(
      Transaction tx,
      Cert.Delegatee delegatee,
      Map<Credential, Boolean> registeredInTx,
      java.util.function.Predicate<Credential> registeredAtTip) {
    if (protocolMajor == CONWAY_BOOTSTRAP_MAJOR) {
      return;
    }
    Credential drep = CertStateSource.delegateeDRep(delegatee);
    if (drep == null) {
      return;
    }
    noteJudged(MonitoredRule.DELEG_DELEGATEE_DREP);
    Boolean inTx = registeredInTx.get(drep);
    if (!(inTx != null ? inTx : registeredAtTip.test(drep))) {
      throw new ValidationException(
          "vote delegation to "
              + drep
              + ", which is not a registered DRep (DelegateeDRepNotRegisteredDELEG) in tx "
              + id(tx),
          new ConwayApplyTxErr.DelegateeDRepNotRegistered(wireCredential(drep)));
    }
  }

  /**
   * Block path, count-first ({@link MonitoredRule#DELEG_DELEGATEE_DREP}): {@link
   * #requireDelegateeDRep} judged against the leg's {@link #certState}, which {@link
   * #recordCertificateEffects} advances through the block. Unjudged without one.
   */
  private void requireDelegateeDRepsRegistered(Transaction tx) {
    if (certState == null
        || protocolMajor == CONWAY_BOOTSTRAP_MAJOR
        || tx.certificates().certs().isEmpty()) {
      return;
    }
    Map<Credential, Boolean> registeredInTx = new HashMap<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegDRep r -> registeredInTx.put(r.drep(), true);
        case Cert.UnRegDRep u -> registeredInTx.put(u.drep(), false);
        case Cert.DelegStaking d ->
            requireDelegateeDRep(tx, d.delegatee(), registeredInTx, certState::isDRepRegistered);
        case Cert.RegDeleg r ->
            requireDelegateeDRep(tx, r.delegatee(), registeredInTx, certState::isDRepRegistered);
        default -> {
          // No other certificate is judged against the registered DReps here.
        }
      }
    }
  }

  /**
   * Block path, count-first ({@link MonitoredRule#DELEG_DELEGATOR_REGISTERED}): DELEG Sum 3 {@code
   * StakeKeyNotRegisteredDELEG} on a delegation certificate whose delegator has no account (the
   * admission twin is the {@code DelegStaking} arm of {@link
   * #requireStakeRegistrations(Transaction, RewardAccountView.AccountFacts)}), judged against the
   * leg's {@link #certState}. Certificates apply in order, so a registration or deregistration
   * earlier in the same transaction counts. Unjudged without a certificate state.
   */
  private void requireDelegatorsRegistered(Transaction tx) {
    if (certState == null || tx.certificates().certs().isEmpty()) {
      return;
    }
    Map<Credential, Boolean> registeredInTx = new HashMap<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegStaking r -> registeredInTx.put(r.stake(), true);
        case Cert.RegDeleg r -> registeredInTx.put(r.stake(), true);
        case Cert.UnRegStaking u -> registeredInTx.put(u.stake(), false);
        case Cert.DelegStaking d -> {
          noteJudged(MonitoredRule.DELEG_DELEGATOR_REGISTERED);
          Boolean inTx = registeredInTx.get(d.stake());
          if (!(inTx != null ? inTx : certState.isStakeRegistered(d.stake()))) {
            throw new ValidationException(
                "delegation from "
                    + d.stake()
                    + ", which is not a registered stake credential (StakeKeyNotRegisteredDELEG)"
                    + " in tx "
                    + id(tx),
                new ConwayApplyTxErr.StakeKeyNotRegistered(wireCredential(d.stake())));
          }
        }
        default -> {
          // No other certificate is judged against the registered accounts here.
        }
      }
    }
  }

  /**
   * DELEG Sum 6 {@code DelegateeStakePoolNotRegisteredDELEG} (NDC-4), at admission and in the forge
   * re-check, on an armed validator ({@link #enforceRegistrationRules}). cardano-ledger {@code
   * a8202cd7f3}, {@code Conway/Rules/Deleg.hs:218-222} ({@code targetPool `Map.member` pools}),
   * applied at {@code :231-233} for {@code DelegStake} and {@code DelegStakeVote}, and called at
   * {@code :283} ({@code ConwayDelegCert}) and {@code :299} ({@code ConwayRegDelegCert}); the
   * relays' {@code cardano-ledger-conway-1.22.1.0} has the same lines. The pools are {@code
   * psStakePools}, so a pool scheduled for retirement is still a valid target until POOLREAP.
   *
   * <p>Certificates apply in order: a pool an earlier {@code PoolRegister} of this transaction
   * registered counts, and an earlier transaction of the pass is already folded into {@link
   * #certState}. With no certificate state the rule cannot be evaluated: that fails closed where
   * {@link #requireCertState} made missing parent state do so, and is inert otherwise.
   */
  private void requireDelegateePoolsRegistered(Transaction tx) {
    if (!registrationRules || !readsDelegateePool(tx)) {
      return;
    }
    judgeDelegateePools(tx, true);
  }

  /**
   * Block path, count-first ({@link MonitoredRule#DELEG_DELEGATEE_POOL}); unjudged without state.
   */
  private void monitorDelegateePools(Transaction tx) {
    if (readsDelegateePool(tx)) {
      judgeDelegateePools(tx, false);
    }
  }

  private static boolean readsDelegateePool(Transaction tx) {
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      Cert cert = certs.get(i);
      if ((cert instanceof Cert.DelegStaking d
              && CertStateSource.delegateePool(d.delegatee()) != null)
          || (cert instanceof Cert.RegDeleg r
              && CertStateSource.delegateePool(r.delegatee()) != null)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The certificate state a pool-membership rule is judged against, or null when this call cannot
   * judge it: no state on the block path ({@code admission} false), and no state at admission on a
   * validator that does not require it. A validator that requires it refuses instead.
   */
  private CertState poolMembershipState(Transaction tx, boolean admission, String what) {
    if (certState != null) {
      return certState;
    }
    if (admission && certStateRequired) {
      throw new ValidationException(
          "certificate state unavailable: the " + what + " cannot be checked in tx " + id(tx));
    }
    return null;
  }

  private void judgeDelegateePools(Transaction tx, boolean admission) {
    CertState state = poolMembershipState(tx, admission, "delegatee pool registration rule");
    if (state == null) {
      return;
    }
    java.util.Set<String> registeredInTx = new java.util.HashSet<>();
    for (Cert c : tx.certificates().certs()) {
      byte[] pool;
      Credential delegator;
      if (c instanceof Cert.PoolRegister p) {
        registeredInTx.add(HEX.formatHex(p.poolId()));
        continue;
      } else if (c instanceof Cert.DelegStaking d) {
        pool = CertStateSource.delegateePool(d.delegatee());
        delegator = d.stake();
      } else if (c instanceof Cert.RegDeleg r) {
        pool = CertStateSource.delegateePool(r.delegatee());
        delegator = r.stake();
      } else {
        continue;
      }
      if (pool == null) {
        continue;
      }
      noteJudged(MonitoredRule.DELEG_DELEGATEE_POOL);
      String poolHex = HEX.formatHex(pool);
      if (!registeredInTx.contains(poolHex) && !state.isPoolRegistered(poolHex)) {
        throw new ValidationException(
            "delegation from "
                + delegator
                + " to pool "
                + poolHex
                + ", which is not a registered stake pool (DelegateeStakePoolNotRegisteredDELEG)"
                + " in tx "
                + id(tx),
            new ConwayApplyTxErr.DelegateeStakePoolNotRegistered(pool));
      }
    }
  }

  /**
   * POOL Sum 0 {@code StakePoolNotRegisteredOnKeyPOOL} (NDC-4), at admission and in the forge
   * re-check, on an armed validator: a {@code PoolRetire} names a registered pool. cardano-ledger
   * {@code a8202cd7f3}, {@code Shelley/Rules/Pool.hs:308} ({@code Map.member sppId psStakePools}),
   * before the retirement-epoch bound at {@code :309-321}; the relays' {@code
   * cardano-ledger-conway-1.22.1.0}: {@code :312}; Dijkstra pin {@code d93c6546}: {@code
   * Dijkstra/Rules/Pool.hs:191}. A pool an earlier {@code PoolRegister} of this transaction
   * registered counts; a second retirement of a retiring pool does too (it leaves {@code
   * psStakePools} only at POOLREAP).
   */
  private void requirePoolRetirementsRegistered(Transaction tx) {
    if (!registrationRules || !readsPoolRetirement(tx)) {
      return;
    }
    judgePoolRetirements(tx, true);
  }

  /**
   * Block path, count-first ({@link MonitoredRule#POOL_RETIRE_REGISTERED}); unjudged without state.
   */
  private void monitorPoolRetirements(Transaction tx) {
    if (readsPoolRetirement(tx)) {
      judgePoolRetirements(tx, false);
    }
  }

  private static boolean readsPoolRetirement(Transaction tx) {
    List<Cert> certs = tx.certificates().certs();
    for (int i = 0; i < certs.size(); i++) {
      if (certs.get(i) instanceof Cert.PoolRetire) {
        return true;
      }
    }
    return false;
  }

  private void judgePoolRetirements(Transaction tx, boolean admission) {
    CertState state = poolMembershipState(tx, admission, "pool retirement registration rule");
    if (state == null) {
      return;
    }
    java.util.Set<String> registeredInTx = new java.util.HashSet<>();
    for (Cert c : tx.certificates().certs()) {
      if (c instanceof Cert.PoolRegister p) {
        registeredInTx.add(HEX.formatHex(p.poolId()));
      } else if (c instanceof Cert.PoolRetire r) {
        noteJudged(MonitoredRule.POOL_RETIRE_REGISTERED);
        String poolHex = HEX.formatHex(r.poolId());
        if (!registeredInTx.contains(poolHex) && !state.isPoolRegistered(poolHex)) {
          throw new ValidationException(
              "retirement of pool "
                  + poolHex
                  + ", which is not a registered stake pool (StakePoolNotRegisteredOnKeyPOOL) in"
                  + " tx "
                  + id(tx),
              new ConwayApplyTxErr.PoolNotRegistered(r.poolId()));
        }
      }
    }
  }

  /**
   * GOV {@code VotersDoNotExist} for DRep voters, the third of the {@link RegistrationRule}s that
   * read the DRep registrations: judged only on an armed validator ({@link
   * #enforceRegistrationRules}) against the pinned {@link CertState.DRepRegistrations}.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:472} and {@code :593-604} (the relays'
   * {@code cardano-ledger-conway-1.22.1.0}: {@code :483} and {@code :605-616}, the same text):
   *
   * <pre>{@code
   * knownDReps = vsDReps certVState
   * internVoter = \case
   *   DRepVoter cred -> DRepVoter <$> internMap cred knownDReps
   *   ...
   * failOnNonEmpty unknownVoters (injectFailure . VotersDoNotExist)
   * }</pre>
   *
   * <p>GOV reads the certificate state CERTS left ({@code Rules/Ledger.hs:410-433}, {@code
   * certStateAfterCERTS}), so this transaction's own DRep certificates count: a DRep it registers
   * may vote in it, and one it deregisters may not.
   *
   * <p>The committee voters are judged against the committee state ({@link CertState#committee()})
   * with this transaction's own tag-14/15 certificates folded in, as GOV reads the state CERTS
   * left: a hot credential is known iff it is one of the non-resigned hot credentials of {@code
   * authorizedHotCommitteeCredentials}, elected or not ({@code Gov.hs:593-604, 474}). The unknown
   * voters of all three kinds (committee, DRep, stake pool) are reported in one failure, in
   * upstream's {@code Set Voter} order (NDC-B9); the pool voters join when the certificate state
   * that knows the pool set is pinned, and {@link #requirePoolVotersExist} keeps the posture for
   * state that is missing.
   */
  private void requireVotersRegistered(Transaction tx) {
    if (!registrationRules || tx.governance().votes().isEmpty()) {
      return;
    }
    Map<Governance.Voter, Credential> drepVoters = new LinkedHashMap<>();
    boolean committeeVoter = false;
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      Credential drep = drepOf(voter);
      if (drep != null) {
        drepVoters.put(voter, drep);
      } else if (hotOf(voter) != null) {
        committeeVoter = true;
      }
    }
    // NDC-B9: upstream reports DRep, stake-pool and committee voters in ONE VotersDoNotExist
    // (Gov.hs:593-604), so the pool voters are folded in here whenever the certificate state that
    // knows them is pinned; requirePoolVotersExist still owns the unavailable-state posture.
    boolean judgePools = hasPoolVoters(tx) && certState != null;
    if (drepVoters.isEmpty() && !committeeVoter && !judgePools) {
      return;
    }
    boolean judgeDReps = !drepVoters.isEmpty();
    if (judgeDReps && drepRegistrations == null) {
      if (certStateRequired) {
        throw new ValidationException(
            "certificate state unavailable: VotersDoNotExist cannot be checked in tx " + id(tx));
      }
      judgeDReps = false;
    }
    ConstitutionalCommitteeState committee =
        committeeVoter ? committeeForAdmission(tx, "VotersDoNotExist") : null;
    if (!judgeDReps && committee == null && !judgePools) {
      return;
    }
    List<Governance.Voter> unknown = new ArrayList<>();
    if (judgeDReps) {
      Map<Credential, Boolean> afterCertificates = new HashMap<>();
      for (Cert c : tx.certificates().certs()) {
        switch (c) {
          case Cert.RegDRep r -> afterCertificates.put(r.drep(), true);
          case Cert.UnRegDRep u -> afterCertificates.put(u.drep(), false);
          default -> {
            // No other certificate changes which DReps are registered.
          }
        }
      }
      for (Map.Entry<Governance.Voter, Credential> voter : drepVoters.entrySet()) {
        Boolean inTx = afterCertificates.get(voter.getValue());
        if (!(inTx != null ? inTx : drepRegistrations.isRegistered(voter.getValue()))) {
          unknown.add(voter.getKey());
        }
      }
    }
    if (committee != null) {
      unknown.addAll(unknownCommitteeVoters(tx, committee));
    }
    if (judgePools) {
      for (ConwayApplyTxErr.Voter pool : GovTxRules.unknownPoolVoters(tx, certState)) {
        unknown.add(new Governance.Voter(Governance.Role.POOL_KEY, pool.hash()));
      }
    }
    if (!unknown.isEmpty()) {
      throw new ValidationException(
          unknown.size()
              + " vote(s) by a voter that does not exist (VotersDoNotExist) in tx "
              + id(tx),
          new ConwayApplyTxErr.VotersDoNotExist(sortedWireVoters(unknown)));
    }
  }

  /**
   * The committee voters of {@code tx} that are not an authorised hot credential once this
   * transaction's own committee certificates are applied (GOV reads {@code certStateAfterCERTS},
   * cardano-ledger {@code a8202cd7f3} {@code Rules/Ledger.hs:410-433}).
   */
  private static List<Governance.Voter> unknownCommitteeVoters(
      Transaction tx, ConstitutionalCommitteeState committee) {
    Set<Credential> known = committee.applyCerts(tx.certificates().certs()).authorizedHot();
    List<Governance.Voter> unknown = new ArrayList<>();
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      Credential hot = hotOf(voter);
      if (hot != null && !known.contains(hot)) {
        unknown.add(voter);
      }
    }
    return unknown;
  }

  /**
   * {@code voters} as the wire {@code Voter}s in the order of upstream's {@code Set Voter}: the
   * constructor first (committee, DRep, stake pool), a script before a key hash within one, then
   * the hash bytes ({@code data Credential = ScriptHashObj | KeyHashObj}, derived {@code Ord}).
   */
  private static List<ConwayApplyTxErr.Voter> sortedWireVoters(List<Governance.Voter> voters) {
    List<Governance.Voter> sorted = new ArrayList<>(voters);
    sorted.sort(
        Comparator.comparingInt((Governance.Voter v) -> voterConstructor(v.role()))
            .thenComparing(v -> !voterIsScript(v.role()))
            .thenComparing((Governance.Voter a, Governance.Voter b) -> a.compareHashUnsigned(b)));
    List<ConwayApplyTxErr.Voter> wire = new ArrayList<>(sorted.size());
    for (Governance.Voter voter : sorted) {
      // The Governance.Role ordinal is the wire Voter tag (0/1 committee, 2/3 DRep, 4 stake pool).
      wire.add(new ConwayApplyTxErr.Voter(voter.role().ordinal(), voter.hash()));
    }
    return wire;
  }

  private static int voterConstructor(Governance.Role role) {
    return switch (role) {
      case CC_HOT_KEY, CC_HOT_SCRIPT -> 0;
      case DREP_KEY, DREP_SCRIPT -> 1;
      case POOL_KEY -> 2;
    };
  }

  private static boolean voterIsScript(Governance.Role role) {
    return role == Governance.Role.CC_HOT_SCRIPT || role == Governance.Role.DREP_SCRIPT;
  }

  /**
   * GOV {@code UnelectedCommitteeVoters} (Sum 18), from protocol major 11. Judged only on an armed
   * validator ({@link #enforceRegistrationRules}).
   *
   * <p>cardano-ledger {@code a8202cd7f3} ({@code cardano-ledger-conway-1.22.1.0}):
   *
   * <pre>{@code
   * when (hardforkConwayDisallowUnelectedCommitteeFromVoting pv) $         -- Gov.hs:478-481 (:489-492)
   *   failOnNonEmpty (unelectedCommitteeVoters committee committeeState votes)
   *                  (injectFailure . UnelectedCommitteeVoters)
   * unelectedCommitteeVoters: hot voters not in authorizedElectedHotCommitteeCredentials
   *   = csCommitteeCreds `Map.intersection` committeeMembers elected          -- Governance.hs:581-592
   * }</pre>
   *
   * The hardfork test is {@code pvMajor > 10} ({@code Era.hs:262-263}, tag {@code :180-181}). GOV
   * judges the state CERTS left, so this transaction's own certificates count. It runs before
   * {@code VotersDoNotExist} ({@link #requireVotersRegistered}), as upstream does.
   *
   * <p><b>Below major 11 nothing is refused here.</b> The same set is refused by the MEMPOOL rule
   * alone, which admission runs ({@link #requireNotUnelectedBeforeEleven}); a block carries such a
   * vote validly, so the followed-block path never judges it.
   */
  private void requireElectedCommitteeVoters(Transaction tx) {
    if (!registrationRules
        || protocolMajor <= 10
        || tx.governance().votes().isEmpty()
        || !hasCommitteeVoter(tx)) {
      return;
    }
    ConstitutionalCommitteeState committee = committeeForAdmission(tx, "UnelectedCommitteeVoters");
    if (committee == null) {
      return;
    }
    List<Credential> unelected =
        unelectedCommitteeVoters(tx, committee.applyCerts(tx.certificates().certs()));
    if (!unelected.isEmpty()) {
      throw unelectedVotersRefusal(tx, unelected);
    }
  }

  /**
   * The MEMPOOL rule's refusal of unelected committee voters below protocol major 11
   * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Mempool.hs:126-140}; the relays' {@code
   * cardano-ledger-conway-1.22.1.0}: {@code :120-134}), a {@code ConwayMempoolFailure} (LEDGER Sum
   * 7, {@link ConwayApplyTxErr.MempoolFailure}):
   *
   * <pre>{@code
   * unless (hardforkConwayDisallowUnelectedCommitteeFromVoting protVer) $
   *   failOnNonEmpty (unelectedCommitteeVoters committee committeeState votes)
   *                  (ConwayMempoolFailure . ("Unelected committee members are not allowed to cast votes: " <>) ...)
   * }</pre>
   *
   * Both upstream revisions run it in {@code applyTx} (MEMPOOL wraps LEDGER: {@code Conway.hs:57},
   * tag {@code :53-55}), so production admission, the held-set revalidation and the forge re-check
   * refuse what every stock node's mempool refuses. It judges the ledger state <em>before</em> this
   * transaction (its own certificates do not count) and is admission policy only: the LEDGER rule a
   * block runs has no such test, so the followed-block path never judges it, and a consumer that
   * judges LEDGER semantics drops it by its structured error ({@link
   * ConwayApplyTxErr.MempoolFailure#isUnelectedVotersPolicy}). Called after {@link
   * #requireVotersRegistered} because that failure is the ledger's and structured; a voter it names
   * is also unelected, so nothing the mempool refuses is admitted.
   */
  private void requireNotUnelectedBeforeEleven(Transaction tx) {
    if (!registrationRules
        || protocolMajor > 10
        || tx.governance().votes().isEmpty()
        || !hasCommitteeVoter(tx)) {
      return;
    }
    ConstitutionalCommitteeState committee =
        committeeForAdmission(tx, "the unelected committee voter policy");
    if (committee == null) {
      return;
    }
    List<Credential> unelected = unelectedCommitteeVoters(tx, committee);
    if (!unelected.isEmpty()) {
      throw new ValidationException(
          ConwayApplyTxErr.MempoolFailure.UNELECTED_VOTERS_PREFIX
              + hsShowCredentials(unelected)
              + " in tx "
              + id(tx),
          new ConwayApplyTxErr.MempoolFailure(
              ConwayApplyTxErr.MempoolFailure.UNELECTED_VOTERS_PREFIX
                  + hsShowCredentials(unelected)));
    }
  }

  /** Haskell {@code show} of a {@code [Credential kr]}, as the mempool text embeds it. */
  private static String hsShowCredentials(List<Credential> credentials) {
    StringBuilder out = new StringBuilder("[");
    for (int i = 0; i < credentials.size(); i++) {
      Credential c = credentials.get(i);
      String hex = java.util.HexFormat.of().formatHex(c.hash());
      out.append(i == 0 ? "" : ",")
          .append(
              c.isScript()
                  ? "ScriptHashObj (ScriptHash \"" + hex + "\")"
                  : "KeyHashObj (KeyHash {unKeyHash = \"" + hex + "\"})");
    }
    return out.append(']').toString();
  }

  private static boolean hasCommitteeVoter(Transaction tx) {
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      if (hotOf(voter) != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * The distinct committee hot credentials of {@code tx}'s votes that are not an authorised hot
   * credential of a member of the enacted committee, in upstream's {@code Set (Credential
   * HotCommitteeRole)} order (a script before a key hash, then the hash bytes).
   */
  private static List<Credential> unelectedCommitteeVoters(
      Transaction tx, ConstitutionalCommitteeState committee) {
    Set<Credential> elected = committee.authorizedElectedHot();
    java.util.TreeSet<Credential> unelected = new java.util.TreeSet<>(CREDENTIAL_ORDER);
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      Credential hot = hotOf(voter);
      if (hot != null && !elected.contains(hot)) {
        unelected.add(hot);
      }
    }
    return new ArrayList<>(unelected);
  }

  /**
   * Haskell {@code Ord (Credential kr)}: {@code ScriptHashObj} before {@code KeyHashObj}, then
   * hash.
   */
  private static final Comparator<Credential> CREDENTIAL_ORDER = Credential.LEDGER_ORDER;

  private ValidationException unelectedVotersRefusal(Transaction tx, List<Credential> unelected) {
    List<ConwayApplyTxErr.Cred> wire = new ArrayList<>(unelected.size());
    for (Credential hot : unelected) {
      wire.add(wireCredential(hot));
    }
    return new ValidationException(
        unelected.size()
            + " vote(s) by a committee hot credential that is not an elected member"
            + " (UnelectedCommitteeVoters) in tx "
            + id(tx),
        new ConwayApplyTxErr.UnelectedCommitteeVoters(wire));
  }

  /**
   * Block path: the committee voters of the followed block's {@code tx} ({@link
   * MonitoredRule#COMMITTEE_VOTERS}): {@code UnelectedCommitteeVoters} first, from protocol major
   * 11 only (below it the check is the mempool's policy, not the ledger's), then the committee half
   * of {@code VotersDoNotExist}, as GOV orders them. Judges, and counts, nothing while the
   * committee is not wired; counts one judgement per transaction with a committee voter.
   */
  private void judgeCommitteeVotersOnBlock(Transaction tx) {
    if (!hasCommitteeVoter(tx)) {
      return;
    }
    ConstitutionalCommitteeState committee = wiredCommittee();
    if (committee == null) {
      return;
    }
    noteJudged(MonitoredRule.COMMITTEE_VOTERS);
    if (protocolMajor > 10) {
      List<Credential> unelected =
          unelectedCommitteeVoters(tx, committee.applyCerts(tx.certificates().certs()));
      if (!unelected.isEmpty()) {
        throw unelectedVotersRefusal(tx, unelected);
      }
    }
    List<Governance.Voter> unknown = unknownCommitteeVoters(tx, committee);
    if (!unknown.isEmpty()) {
      throw new ValidationException(
          unknown.size()
              + " vote(s) by a committee hot credential that is not authorised"
              + " (VotersDoNotExist) in tx "
              + id(tx),
          new ConwayApplyTxErr.VotersDoNotExist(sortedWireVoters(unknown)));
    }
  }

  /**
   * GOV {@code VotersDoNotExist} (Sum 14) for stake-pool voters: a pool that votes must be in the
   * pool set CERTS left (see {@link GovTxRules#unknownPoolVoters}). Judged at admission only on an
   * armed validator ({@link #armedGate}), against the certificate state the pass pinned; an armed
   * validator whose state is missing fails closed when {@link #requireCertState} says so, and
   * otherwise judges nothing. The block path counts the same verdict inside {@link
   * #requireVotersExistOnBlock}.
   */
  private void requirePoolVotersExist(Transaction tx, GovGate gate) {
    gate.judge(
        MonitoredRule.GOV_VOTERS_EXIST,
        () -> {
          if (!hasPoolVoters(tx)) {
            return;
          }
          if (certState == null) {
            if (certStateRequired) {
              throw new ValidationException(
                  "certificate state unavailable: VotersDoNotExist cannot be checked in tx "
                      + id(tx));
            }
            return;
          }
          noteJudged(MonitoredRule.GOV_VOTERS_EXIST);
          List<ConwayApplyTxErr.Voter> unknown = GovTxRules.unknownPoolVoters(tx, certState);
          if (!unknown.isEmpty()) {
            throw new ValidationException(
                unknown.size()
                    + " vote(s) by a stake pool that is not registered (VotersDoNotExist) in tx "
                    + id(tx),
                new ConwayApplyTxErr.VotersDoNotExist(unknown));
          }
        });
  }

  /** Whether {@code tx} has a vote cast by a stake pool. */
  static boolean hasPoolVoters(Transaction tx) {
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      if (voter.role() == Governance.Role.POOL_KEY) {
        return true;
      }
    }
    return false;
  }

  /**
   * Block path: GOV {@code VotersDoNotExist} for the DRep and stake-pool voters of a followed
   * transaction, one list as upstream reports it, against the certificate state before the
   * transaction and this transaction's own certificates (CERTS runs first). Counted as {@link
   * MonitoredRule#GOV_VOTERS_EXIST}: the block path has the cert state, not the pass-pinned DRep
   * registrations the admission rule reads, and a voter missing from bean's record shows here as a
   * divergence long before it may reject. A transaction whose cert state is unknown is not judged.
   */
  private void requireVotersExistOnBlock(Transaction tx) {
    if (tx.governance().votes().isEmpty() || certState == null) {
      return;
    }
    Map<Credential, Boolean> dRepsHere = null;
    List<Governance.Voter> unknown = new ArrayList<>();
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      Credential drep = drepOf(voter);
      if (drep != null) {
        if (dRepsHere == null) {
          dRepsHere = new HashMap<>();
          for (Cert c : tx.certificates().certs()) {
            switch (c) {
              case Cert.RegDRep r -> dRepsHere.put(r.drep(), true);
              case Cert.UnRegDRep u -> dRepsHere.put(u.drep(), false);
              default -> {
                // No other certificate changes which DReps are registered.
              }
            }
          }
        }
        Boolean here = dRepsHere.get(drep);
        if (!(here != null ? here : certState.isDRepRegistered(drep))) {
          unknown.add(voter);
        }
      }
    }
    boolean judgedDReps = !unknown.isEmpty() || hasDRepVoters(tx);
    boolean judgedPools = hasPoolVoters(tx);
    if (judgedDReps || judgedPools) {
      noteJudged(MonitoredRule.GOV_VOTERS_EXIST);
    }
    if (judgedPools) {
      for (ConwayApplyTxErr.Voter pool : GovTxRules.unknownPoolVoters(tx, certState)) {
        unknown.add(new Governance.Voter(Governance.Role.POOL_KEY, pool.hash()));
      }
    }
    if (!unknown.isEmpty()) {
      unknown.sort(GovTxRules::compareVoters);
      List<ConwayApplyTxErr.Voter> wire = new ArrayList<>();
      for (Governance.Voter voter : unknown) {
        wire.add(GovTxRules.wireVoter(voter));
      }
      throw new ValidationException(
          wire.size()
              + " vote(s) by a voter that is not registered (VotersDoNotExist) in tx "
              + id(tx),
          new ConwayApplyTxErr.VotersDoNotExist(wire));
    }
  }

  private static boolean hasDRepVoters(Transaction tx) {
    for (Governance.Voter voter : tx.governance().votes().keySet()) {
      if (drepOf(voter) != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * GOV {@code VotingOnExpiredGovAction} (Sum 9): a vote cast after the voted action's last epoch
   * (see {@link GovTxRules#votesNotExpired}). {@code slot} is the block's slot on the block path;
   * admission passes none and reads the admission slot source. Not judged for an action without
   * recorded expiry, or when the epoch or the governance state is unknown.
   */
  private void requireVotesNotExpired(Transaction tx, GovGate gate, OptionalLong slot) {
    if (tx.governance().votes().isEmpty()) {
      return;
    }
    gate.judge(
        MonitoredRule.GOV_VOTE_EXPIRY,
        () ->
            settle(
                MonitoredRule.GOV_VOTE_EXPIRY,
                GovTxRules.votesNotExpired(tx, govState, judgementEpoch(slot))));
  }

  /**
   * Fold a just-applied transaction's DRep (de)registrations into the pinned pass, so the next
   * transaction is judged against them. A no-op with nothing pinned. See {@link
   * #recordAccountEffects} for why the validator does this and not the pass driver.
   */
  private void recordDRepRegistrationEffects(Transaction tx) {
    if (drepRegistrations != null) {
      drepRegistrations.applyValidated(tx);
    }
  }

  /** {@code cred} as the structured errors carry it: kind 0 for a key hash, 1 for a script. */
  private static ConwayApplyTxErr.Cred wireCredential(Credential cred) {
    return new ConwayApplyTxErr.Cred(cred.isScript() ? 1 : 0, cred.hash());
  }

  private void requireDeclaredDeposit(Transaction tx, long declared, long keyDeposit) {
    if (declared == keyDeposit) {
      return;
    }
    // CN80: hardforkConwayDELEGIncorrectDepositsAndRefunds pv = pvMajor pv > 10 (Conway/Era.hs:
    // 266-267). From major 11: DepositIncorrectDELEG (DELEG Sum 7), Mismatch [provided, expected];
    // below: IncorrectDepositDELEG (Sum 1) carrying the supplied deposit (Deleg.hs:196-208).
    throw new ValidationException(
        "certificate deposit "
            + declared
            + " != keyDeposit "
            + keyDeposit
            + " (DepositIncorrectDELEG) in tx "
            + id(tx),
        protocolMajor > DELEG_MISMATCH_FORMS_AFTER_MAJOR
            ? new ConwayApplyTxErr.DelegDepositMismatch(declared, keyDeposit)
            : new ConwayApplyTxErr.DelegIncorrectDeposit(declared));
  }

  /** {@code hardforkConwayDELEGIncorrectDepositsAndRefunds}: {@code pvMajor > 10}. */
  private static final int DELEG_MISMATCH_FORMS_AFTER_MAJOR = 10;

  /**
   * CN81: the deregistration-refund failure the DELEG rule reports for {@code supplied != expected}
   * (Deleg.hs:243-256): {@code RefundIncorrectDELEG Mismatch} (Sum 8) from protocol major 11,
   * {@code IncorrectDepositDELEG supplied} (Sum 1) below.
   */
  private ConwayApplyTxErr refundIncorrect(long supplied, long expected) {
    return protocolMajor > DELEG_MISMATCH_FORMS_AFTER_MAJOR
        ? new ConwayApplyTxErr.DelegRefundMismatch(supplied, expected)
        : new ConwayApplyTxErr.DelegIncorrectDeposit(supplied);
  }

  /**
   * ISVALID-GAPS item 3: the rules a chain-invalid transaction owes beyond its collateral.
   *
   * <p>Upstream runs UTXOW and UTXO before the is_valid split, which happens in UTXOS
   * (cardano-ledger {@code a8202cd7f3}). {@code Babbage/Rules/Utxo.hs:393} runs {@code
   * validateValueNotConservedUTxO pp utxo certState txBody} unconditionally, and {@code
   * Babbage/Rules/Utxow.hs} judges every witness the transaction needs, not just the collateral's.
   * bean's chain-invalid branch checked the collateral rules and the vkey needs only. It adds:
   *
   * <ul>
   *   <li>native scripts locking the regular (not collateral) inputs, and the TX-10 missing and
   *       extraneous script-witness checks, exactly as the chain-valid branch runs them;
   *   <li>value conservation priced as upstream prices it ({@link
   *       #requirePricedValueConservation}).
   * </ul>
   */
  private void requireInvalidTxUtxoRules(ConwayBlockBody.BlockTransaction blockTx) {
    Transaction tx = blockTx.tx();
    WitnessSet ws = blockTx.witnessSet();
    try {
      witnesses.requireNativeScripts(tx, ws, tx.inputs()); // L5: upstream's UTXOW order
      witnesses.requireScriptWitnesses(tx, ws, tx.inputs()); // TX-10 (extraneous then missing)
      witnesses.requireVkeyWitnesses(tx, ws);
      if (requirePricedValueConservation(tx)) {
        noteJudged(MonitoredRule.INVALID_TX_RULES);
      }
    } catch (ValidationException rejected) {
      noteJudged(MonitoredRule.INVALID_TX_RULES);
      throw rejected;
    }
  }

  /**
   * ISVALID-GAPS item 3: value conservation with every deposit and refund priced as upstream prices
   * it, for a transaction whose certificates were never checked. {@link #requireValueConservation}
   * credits the DECLARED certificate coins, which is equivalent only after CERTS has checked them
   * against the parameters and the state, and CERTS runs on the Phase2Valid arm alone. Upstream's
   * conservation ignores the declared coins (cardano-ledger {@code a8202cd7f3}):
   *
   * <ul>
   *   <li>deposits ({@code Shelley/TxCert.hs shelleyTotalDepositsTxCerts}, {@code Conway/TxCert.hs
   *       conwayDRepDepositsTxCerts}, {@code Conway/TxBody.hs conwayProposalsDeposits}): {@code
   *       ppKeyDeposit} per stake registration (tags 0, 7, 11, 12, 13), {@code ppPoolDeposit} per
   *       distinct pool not yet registered, {@code ppDRepDeposit} per DRep registration, {@code
   *       ppGovActionDeposit} per proposal;
   *   <li>refunds ({@code shelleyTotalRefundsTxCerts}, {@code conwayDRepRefundsTxCerts}): {@code
   *       ppKeyDeposit} for a credential this transaction registered, else the deposit its account
   *       recorded, else nothing; a DRep deregistration's DECLARED refund.
   * </ul>
   *
   * <p>Not judged (returns) when a price it needs is unknown: no parameters, an unset deposit
   * parameter, or no {@link CertState} to say whether a deregistered account or a registered pool
   * exists.
   *
   * <p>A15: an account the state holds as registered without naming its deposit ({@link
   * CertState#DEPOSIT_UNKNOWN}) is judged. Upstream records {@code ppKeyDeposit} at every
   * registration ({@code Conway/Rules/Deleg.hs:242, :304}; {@code Shelley/Rules/Deleg.hs:307-308}),
   * so the account holds one. bean's fold records it too (X38: the {@code keyDeposit} in force at a
   * tag-0 registration), but a state can still lack it (a fold that did not know the parameter, a
   * point-in-time reconstruction). Its refund is then priced at the {@code keyDeposit} parameter,
   * the same reading {@link #shelleyDeregistrationRefunds} takes on the chain-valid arm.
   */
  private boolean requirePricedValueConservation(Transaction tx) {
    // The asset imbalance is found first and reported first; it carries the priced coin sides
    // when they are known (NDC-5 g).
    AssetMismatch assets = assetMismatch(tx);
    CoinAccumulator consumed = new CoinAccumulator();
    CoinAccumulator produced = new CoinAccumulator();
    boolean priced = pricedCoinSides(tx, consumed, produced);
    if (assets != null) {
      throw assetsNotConserved(
          tx,
          assets,
          priced ? consumed.toBigInteger() : null,
          priced ? produced.toBigInteger() : null);
    }
    if (!priced) {
      return false;
    }
    if (!consumed.sameValue(produced)) {
      BigInteger consumedSum = consumed.toBigInteger();
      BigInteger producedSum = produced.toBigInteger();
      throw new ValidationException(
          "value not conserved (consumed "
              + consumedSum
              + " != produced "
              + producedSum
              + ", deposits and refunds priced from the parameters) in tx "
              + id(tx),
          consumedSum.bitLength() <= 64 && producedSum.bitLength() <= 64
              ? new ConwayApplyTxErr.ValueNotConserved(
                  consumedSum.longValue(),
                  MultiAsset.EMPTY,
                  producedSum.longValue(),
                  MultiAsset.EMPTY)
              : null);
    }
    return true;
  }

  /**
   * Accumulate the ADA sides (consumed, produced) of {@link #requirePricedValueConservation} into
   * the given accumulators, returning {@code false} when a price it needs is unknown (see there).
   */
  private boolean pricedCoinSides(
      Transaction tx, CoinAccumulator consumed, CoinAccumulator produced) {
    // S4-R6-C1: deposits are priced whenever they are present — including a governed 0, which
    // prices as 0. Only a defaulted (tool/test, all-zero, or parameter-less) set leaves value
    // conservation unjudged, as before.
    if (pparams == null || !pparams.depositsPresent()) {
      return false;
    }
    long keyDeposit = pparams.keyDeposit();
    long poolDeposit = pparams.poolDeposit();
    long drepDeposit = pparams.drepDeposit();
    consumed.addWithdrawals(tx);
    produced.add(tx.fee());
    produced.add(tx.donation());
    Set<Credential> registeredHere = new HashSet<>();
    Set<String> newPools = new HashSet<>();
    for (Cert c : tx.certificates().certs()) {
      switch (c) {
        case Cert.RegStaking r -> {
          produced.add(keyDeposit);
          registeredHere.add(r.stake());
        }
        case Cert.RegDeleg r -> {
          produced.add(keyDeposit);
          registeredHere.add(r.stake());
        }
        case Cert.UnRegStaking u -> {
          if (registeredHere.remove(u.stake())) {
            consumed.add(keyDeposit); // > 0: its registration was priced above
          } else if (certState == null) {
            return false; // whether the account exists, and what it deposited, is unknown
          } else if (certState.isStakeRegistered(u.stake())) {
            // A15: a registered account whose deposit the state cannot name (a tag-0 registration
            // folded while σ did not know the parameter, X38) deposited the keyDeposit of its day.
            // It is priced at
            // today's, as the chain-valid arm prices it (shelleyDeregistrationRefunds): exact
            // while the parameter has not changed since. Returning unjudged here left the whole
            // comparison out, so the transaction's coins did not have to balance.
            OptionalLong recorded = certState.stakeDeposit(u.stake());
            consumed.add(recorded.isPresent() ? recorded.getAsLong() : keyDeposit);
          }
        }
        case Cert.PoolRegister p -> {
          if (certState == null) {
            return false;
          }
          String poolId = HEX.formatHex(p.poolId());
          if (!certState.isPoolRegistered(poolId) && newPools.add(poolId)) {
            produced.add(poolDeposit);
          }
        }
        case Cert.RegDRep r -> {
          produced.add(drepDeposit);
        }
        case Cert.UnRegDRep u -> consumed.add(u.refund());
        default -> {}
      }
    }
    int proposals = tx.governanceProposals().size();
    if (proposals > 0) {
      produced.addScaled(pparams.govActionDeposit(), proposals);
    }
    for (Transaction.Input input : tx.inputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        throw new ValidationException(
            "input not found in UTxO: " + input,
            new ConwayApplyTxErr.BadInputsUtxo(List.of(input)));
      }
      consumed.add(entry.coin());
    }
    for (Transaction.Output output : tx.outputs()) {
      produced.add(output.value().coin());
    }
    return true;
  }

  /**
   * E9: what the transaction's Shelley deregistrations (certificate tag 1, which carries no refund
   * coin) put on the consumed side.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code shelleyTotalRefundsTxCerts} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:633-660}; Conway reaches it through
   * {@code conwayTotalRefundsTxCerts}, {@code Conway/TxCert.hs:884-893}) walks the certificates in
   * order. A deregistration of a credential this transaction registered refunds {@code
   * ppKeyDeposit} and takes the credential out of that set; any other refunds {@code lookupDeposit
   * cred}, the deposit the account recorded when it registered. The relays' {@code
   * cardano-ledger-conway-1.22.1.0} has the same fold ({@code Shelley/TxCert.hs:629-656}).
   *
   * <p>The account's record is read from the {@link CertState} as it stands before this
   * transaction. Where it names no amount (no state wired, {@link CertState#DEPOSIT_UNKNOWN}, a
   * credential it does not hold), the refund is priced at the parameter, as every tag-1
   * deregistration was before: exact while {@code keyDeposit} has not changed since the
   * registration. A deregistration with a refund coin (tag 8) is not priced here: {@link
   * #requireCertificateDeposits} checks its coin against the same record and {@code
   * explicitRefunds} carries it.
   *
   * <p>A {@link Certificates} summary that counts more tag-1 deregistrations than its list holds (a
   * synthetic summary without the list) has the remainder priced at the parameter.
   */
  private void shelleyDeregistrationRefunds(
      Certificates certs, long keyDeposit, CoinAccumulator into) {
    int listed = 0;
    Set<Credential> registeredHere = new HashSet<>();
    for (Cert c : certs.certs()) {
      switch (c) {
        case Cert.RegStaking r -> registeredHere.add(r.stake());
        case Cert.RegDeleg r -> registeredHere.add(r.stake());
        case Cert.UnRegStaking u -> {
          boolean byThisTransaction = registeredHere.remove(u.stake());
          if (u.refund().isEmpty()) {
            OptionalLong recorded =
                byThisTransaction ? OptionalLong.empty() : recordedStakeDeposit(u.stake());
            into.add(recorded.isPresent() ? recorded.getAsLong() : keyDeposit);
            listed++;
          }
        }
        default -> {
          // No other certificate registers or deregisters a stake credential.
        }
      }
    }
    int unlisted = Math.max(0, certs.keyDeregistrations() - listed);
    into.addScaled(keyDeposit, unlisted);
  }

  /**
   * ADA value conservation: {@code Σ input coin + withdrawals + cert refunds == Σ output coin + fee
   * + cert deposits + donation}.
   *
   * <p>Conway reg/unreg/DRep certificates carry an <em>explicit</em> deposit coin, so they are
   * always accounted. Stake key registration/deregistration move the {@code keyDeposit} protocol
   * parameter (deterministic for a valid tx); they are accounted when PParams are available, else
   * the tx is skipped. Pool registration only charges {@code poolDeposit} on the first registration
   * (a re-registration charges nothing), which depends on the registered-pool set: with a live
   * {@link CertState} wired ({@link #setCertState}, HE-B4) the first-vs-re-registration is known
   * and the deposit accounted; without it a pool-registration tx is excluded (the carve-out).
   */
  void requireValueConservation(Transaction tx) {
    // Native assets are independent of ADA deposits. The mismatch is found first and reported
    // first, as before; it is only carried (with the coin sides) to name the Value upstream does.
    AssetMismatch assets = assetMismatch(tx);
    Certificates certs = tx.certificates();
    if (assets == null
        && certs.poolRegistration()
        && pparams != null
        && certStateRequired
        && certState == null) {
      throw new ValidationException(
          "pool registration present but no certificate state is wired; cannot determine the"
              + " required pool deposit in tx "
              + id(tx));
    }
    CoinAccumulator consumed = new CoinAccumulator();
    CoinAccumulator produced = new CoinAccumulator();
    boolean sided = coinSides(tx, consumed, produced);
    if (assets != null) {
      throw assetsNotConserved(
          tx,
          assets,
          sided ? consumed.toBigInteger() : null,
          sided ? produced.toBigInteger() : null);
    }
    if (!sided) {
      return; // the pool-registration carve-out of coinSides
    }
    if (!consumed.sameValue(produced)) {
      BigInteger consumedSum = consumed.toBigInteger();
      BigInteger producedSum = produced.toBigInteger();
      // ConwayUtxoPredFailure.ValueNotConservedUTxO (UTXO Sum 6): Mismatch Value → [consumed,
      // produced]. The structured form carries the full MaryValue on each side; here we only have
      // the *coin* sums (the asset bundles balance separately, by assetMismatch), so we
      // surface the structured error with coin-only values — correct for the common pure-ada
      // conservation failure (a plain payment), which is the dominant cardano-cli submit case.
      //
      // T20/F10: the cut-off is the UINT64 range, not the signed-long one. Upstream's Coin is an
      // unbounded Integer and `EncCBOR Integer` emits a plain uint for everything below 2^64; bean
      // holds coins as UNSIGNED longs (the u64() convention above) and CborWriter.writeUInt emits
      // the full unsigned argument, so a sum in [2^63, 2^64) encodes and decodes bit-exactly. The
      // earlier `bitLength() < 64` test was one bit too tight and silently degraded that whole
      // half of the range to a text-only reject. Only a sum of 2^64 or more — which upstream would
      // emit as a CBOR bignum, a shape ValueNotConserved's long fields cannot hold — still falls
      // back to the text reason rather than emit a wrong value (#102).
      ConwayApplyTxErr structured =
          consumedSum.bitLength() <= 64 && producedSum.bitLength() <= 64
              ? new ConwayApplyTxErr.ValueNotConserved(
                  consumedSum.longValue(), // exact 64 bits; ≥ 2^63 reads back negative (unsigned)
                  MultiAsset.EMPTY,
                  producedSum.longValue(),
                  MultiAsset.EMPTY)
              : null;
      throw new ValidationException(
          "value not conserved (consumed "
              + consumedSum
              + " != produced "
              + producedSum
              + ") in tx "
              + id(tx),
          structured);
    }
  }

  /**
   * The ADA sides of UTXO's value equation as bean prices them from the transaction's declared
   * certificate coins ({@code [consumed, produced]}), or {@code null} when the pool-registration
   * carve-out below leaves them unknown. Pure: it reads the UTxO view and the cert state and
   * changes neither.
   */
  private boolean coinSides(Transaction tx, CoinAccumulator consumed, CoinAccumulator produced) {
    Certificates certs = tx.certificates();
    if (certs.poolRegistration() && (certState == null || pparams == null)) {
      // CARVE-OUT (pre-CertState): the pool deposit (500 ADA) is charged only on the FIRST
      // registration of a given pool; a re-registration charges nothing. Which case applies depends
      // on the registered-pool set. Without a live CertState we cannot tell, so we skip the ADA
      // equality for pool-registration txs (asset conservation above still holds) rather than
      // wrongly reject a legitimate first-time registration (TX-11). With a CertState wired (HE-B4)
      // we DO account it below.
      return false;
    }
    // Coins are uint64 on the wire (CDDL {@code coin = uint}, the full [0, 2^64-1]) but bean
    // carries
    // them as Java long; cardano-ledger's Coin is an unbounded Integer. Summing in long would wrap
    // mod 2^64, so an adversarial multi-output tx whose output coins total 2^64 + consumed wraps
    // `produced` back to exactly `consumed` — a false balance the node (true-sum Integer) rejects,
    // i.e. accept-what-the-node-rejects. The accumulator keeps the primitive sum while it fits
    // and promotes to the exact unsigned-64 BigInteger past that, so the consumed==produced
    // decision matches the node across the whole range; for valid data every coin < total supply
    // (~2^55) so this is identical to the long sum. Regression_value_conservation_coin_overflow.
    consumed.addWithdrawals(tx);
    consumed.add(certs.explicitRefunds());
    for (Transaction.Input input : tx.inputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        // BEAN-AR2 CONWAY-5 (Low). On the two apply paths requireInputs has already run and every
        // input resolves, but requireParentStateRules — the forge/revalidate re-check seam — calls
        // this directly, and its own javadoc names the case where an input may be gone: "supplied
        // by a mempool predecessor omitted from the packed subset". Dereferencing null there threw
        // a NullPointerException out of a seam whose callers catch ValidationException to drop one
        // transaction, so an unresolvable input aborted the whole pass instead of that transaction.
        // The verdict is unchanged — an input outside the UTxO is BadInputsUTxO either way.
        throw new ValidationException(
            "input not found in UTxO: " + input,
            new ConwayApplyTxErr.BadInputsUtxo(List.of(input)));
      }
      consumed.add(entry.coin());
    }
    produced.add(tx.fee());
    produced.add(tx.donation());
    produced.add(certs.explicitDeposits());
    for (Transaction.Output output : tx.outputs()) {
      produced.add(output.value().coin());
    }
    // GOV: each governance proposal locks its deposit (== govActionDeposit, enforced by
    // requireGovernanceProposals), refunded on enactment/expiry — so it is part of "produced",
    // exactly like a certificate deposit. Without this a real proposal tx (in = out + fee +
    // govActionDeposit) would fail conservation.
    for (Governance.ProposalProcedure proposal : tx.governanceProposals()) {
      produced.add(proposal.deposit());
    }
    // E17: a Dijkstra direct deposit (body key 25) is produced value of the level that declares it
    // — localProducedValue ends with `inject (fold (unDirectDeposits ...))` (cardano-ledger
    // a8202cd7f3 and d93c6546, eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:145) — and is
    // then paid into the account. A transaction carries one only where its generation applies it
    // (Transaction.DirectDeposit); a Conway transaction carries none.
    for (Transaction.DirectDeposit deposit : tx.directDeposits()) {
      produced.add(deposit.coin());
    }
    // HE-B4: account each pool registration's deposit (reached only with a live CertState +
    // pparams,
    // per the carve-out above). A FIRST registration — the pool is not yet in CertState — pays
    // poolDeposit on the produced side; a re-registration of an already-registered pool pays
    // nothing.
    if (certs.poolRegistration()) {
      // LED-10: the pool deposit is charged only on the FIRST registration of a given pool id — not
      // just across blocks (the pre-tx CertState) but also WITHIN this tx. Two pool_registration
      // certs for the same new pool in one tx are a first-registration followed by an in-tx
      // re-registration, so on-chain they cost a SINGLE deposit (cardano-ledger registerPool
      // charges
      // only when the id is absent from the registered-pool set, which the first cert already
      // filled). Tracking the pool ids already registered in this tx keeps the second (and later)
      // same-pool registration from being double-charged — which would be a false
      // ValueNotConservedUTxO rejection of a chain-valid tx. Distinct new pools are still charged
      // one
      // deposit each (the set is keyed on the pool id).
      Set<String> registeredInTx = new HashSet<>();
      for (Cert c : certs.certs()) {
        if (c instanceof Cert.PoolRegister pr) {
          String poolIdHex = HEX.formatHex(pr.poolId());
          // add() is true only the first time this id is seen in the tx; combined with the pre-tx
          // registered check, the deposit is charged at most once per distinct new pool.
          if (!certState.isPoolRegistered(poolIdHex) && registeredInTx.add(poolIdHex)) {
            produced.add(pparams.poolDeposit());
          }
        }
      }
    }
    if (certs.keyRegistrations() != 0 || certs.keyDeregistrations() != 0) {
      // Key deposits depend on pparams; when unavailable, skip deposit adjustments
      // but still enforce the basic ADA conservation check.
      if (pparams != null) {
        produced.addScaled(pparams.keyDeposit(), certs.keyRegistrations());
        shelleyDeregistrationRefunds(certs, pparams.keyDeposit(), consumed);
      }
    }
    return true;
  }

  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  /**
   * Primitive-first unsigned coin accumulator for value conservation: nonnegative coins that fit
   * the running total stay in a primitive {@code long}; a negative (high-bit u64) coin or an
   * overflowing addition promotes the exact sum to {@code BigInteger} once. Valid traffic never
   * leaves the {@code long} path, while the promoted total is bit-identical to the unbounded
   * unsigned sum (see the overflow note on {@link #coinSides}).
   */
  private static final class CoinAccumulator {
    private long sum;
    private BigInteger big;

    /**
     * Add a coin (a signed {@code long} holding an unsigned-64 value, the {@link #u64} reading).
     */
    void add(long coin) {
      if (big != null) {
        big = big.add(u64(coin));
        return;
      }
      if (coin >= 0 && sum <= Long.MAX_VALUE - coin) {
        sum += coin;
        return;
      }
      big = BigInteger.valueOf(sum).add(u64(coin));
    }

    /** Sum individual unsigned withdrawals before any narrowing can discard a carry. */
    void addWithdrawals(Transaction tx) {
      if (tx.withdrawalEntries().isEmpty()) {
        // Legacy constructors can supply only an aggregate, with no per-account entries.
        add(tx.withdrawals());
        return;
      }
      BigInteger withdrawals = BigInteger.ZERO;
      for (Transaction.Withdrawal withdrawal : tx.withdrawalEntries()) {
        withdrawals = withdrawals.add(u64(withdrawal.coin()));
      }
      big = toBigInteger().add(withdrawals);
    }

    /** Add {@code unit * factor} (a deposit times a count), promoting exactly on overflow. */
    void addScaled(long unit, long factor) {
      if (factor == 0) {
        return;
      }
      if (big == null && unit >= 0 && factor > 0) {
        try {
          add(Math.multiplyExact(unit, factor));
          return;
        } catch (ArithmeticException overflow) {
          // Falls through to the BigInteger product below.
        }
      }
      big = toBigInteger().add(u64(unit).multiply(BigInteger.valueOf(factor)));
    }

    /** The exact total. Allocates only for promoted (out-of-long-range) sums. */
    BigInteger toBigInteger() {
      return big != null ? big : BigInteger.valueOf(sum);
    }

    /** Whether both accumulators hold the same exact total. */
    boolean sameValue(CoinAccumulator other) {
      if (big == null && other.big == null) {
        return sum == other.sum;
      }
      return toBigInteger().equals(other.toBigInteger());
    }
  }

  /**
   * A coin/deposit field as its exact <em>unsigned</em> 64-bit magnitude. Coins are uint64 on the
   * wire but held as a signed {@code long}, so a value ≥ 2^63 reads negative; reconstruct the true
   * magnitude (add 2^64 for the top half) so conservation sums match cardano-ledger's unbounded
   * {@code Coin}. Valid coins are far below 2^63, where this is just {@code BigInteger.valueOf}.
   */
  private static BigInteger u64(long coin) {
    return coin >= 0 ? BigInteger.valueOf(coin) : BigInteger.valueOf(coin).add(TWO_POW_64);
  }

  /**
   * The two native-asset bundles of UTXO's value equation when they differ (NDC-5 g): Mary's {@code
   * getConsumedMaryValue} is the inputs' assets plus the positive part of the mint, {@code
   * getProducedMaryValue} the outputs' assets plus the burned (negated negative) part of the mint
   * (cardano-ledger {@code a8202cd7f3}, {@code eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs}
   * :55-85). Zero quantities are not carried.
   */
  private record AssetMismatch(MultiAsset consumed, MultiAsset produced, String firstOffender) {}

  /**
   * Native-asset conservation: for every asset, {@code Σ output quantity − Σ input quantity == mint
   * quantity} (mint may be negative — a burn). Computed as a single net map that must be all-zero;
   * {@code null} when it is. Independent of ADA deposits. The caller throws, so the failure can
   * carry the coin sides it computes.
   */
  private AssetMismatch assetMismatch(Transaction tx) {
    Map<AssetId, BigInteger> net = new HashMap<>();
    for (Transaction.Output output : tx.outputs()) {
      output.value().multiAsset().addInto(net, +1); // produced
    }
    for (Transaction.Input input : tx.inputs()) {
      UtxoEntry entry = utxo.get(input);
      if (entry == null) {
        // BEAN-AR2 CONWAY-5 (Low) — the sibling of the guard in coinSides. Reached
        // through requireParentStateRules, which re-checks conservation with NO requireInputs in
        // front of it; see that guard's comment for why an input can be absent there.
        throw new ValidationException(
            "input not found in UTxO: " + input,
            new ConwayApplyTxErr.BadInputsUtxo(List.of(input)));
      }
      entry.assets().addInto(net, -1); // consumed
    }
    tx.mint().addInto(net, -1); // produced - consumed must equal mint
    String offender = null;
    for (Map.Entry<AssetId, BigInteger> entry : net.entrySet()) {
      if (entry.getValue().signum() != 0) {
        offender =
            "multi-asset not conserved for " + entry.getKey() + " (net " + entry.getValue() + ")";
        break;
      }
    }
    if (offender == null) {
      return null;
    }
    Map<AssetId, BigInteger> consumed = new HashMap<>();
    Map<AssetId, BigInteger> produced = new HashMap<>();
    for (Transaction.Output output : tx.outputs()) {
      output.value().multiAsset().addInto(produced, +1);
    }
    for (Transaction.Input input : tx.inputs()) {
      utxo.get(input).assets().addInto(consumed, +1);
    }
    for (Map.Entry<AssetId, BigInteger> mint : tx.mint().quantities().entrySet()) {
      if (mint.getValue().signum() > 0) {
        consumed.merge(mint.getKey(), mint.getValue(), BigInteger::add);
      } else if (mint.getValue().signum() < 0) {
        produced.merge(mint.getKey(), mint.getValue().negate(), BigInteger::add);
      }
    }
    consumed.values().removeIf(q -> q.signum() == 0);
    produced.values().removeIf(q -> q.signum() == 0);
    return new AssetMismatch(new MultiAsset(consumed), new MultiAsset(produced), offender);
  }

  /**
   * The {@code ValueNotConservedUTxO} (UTXO Sum 6) of a native-asset imbalance: the reason text
   * names the first offending asset, as before; the structured failure carries both whole Values
   * ({@code Mismatch RelEQ (Value era)}, consumed first) when the coin sides are known and fit the
   * wire's unsigned 64 bits, else the text reason alone (the pool-registration carve-out and a sum
   * of 2^64 or more, as for a coin-only imbalance).
   */
  private static ValidationException assetsNotConserved(
      Transaction tx, AssetMismatch assets, BigInteger consumed, BigInteger produced) {
    ConwayApplyTxErr structured =
        consumed != null && consumed.bitLength() <= 64 && produced.bitLength() <= 64
            ? new ConwayApplyTxErr.ValueNotConserved(
                consumed.longValue(), assets.consumed(),
                produced.longValue(), assets.produced())
            : null;
    return new ValidationException(
        assets.firstOffender() + " in tx " + HEX.formatHex(tx.txId()), structured);
  }

  private void spendAndProduce(Transaction tx) {
    for (Transaction.Input input : tx.inputs()) {
      spend(input);
    }
    for (int index = 0; index < tx.outputs().size(); index++) {
      produce(new Transaction.Input(tx.txId(), index), entryOf(tx.outputs().get(index)));
    }
  }

  /** Remove an input from the UTxO, recording it in the current block diff (if recording). */
  private void spend(Transaction.Input input) {
    UtxoEntry prior = utxo.remove(input);
    if (recorder != null) {
      recorder.spend(input, prior);
    }
  }

  /** Add an entry to the UTxO, recording it in the current block diff (if recording). */
  private void produce(Transaction.Input input, UtxoEntry entry) {
    // Every caller produces a newly created output (txId, index) and ignores put's prior value, so
    // a block-validation overlay skips the base miss-scan put would make (the recorder is fed the
    // entry, never a prior).
    if (utxo instanceof OverlayUtxoMap om && om.isBlockValidationMode()) {
      om.putFresh(input, entry);
    } else {
      utxo.put(input, entry);
    }
    if (recorder != null) {
      recorder.produce(input, entry);
    }
  }

  /**
   * Build a UTxO entry from a produced output (coin, payment credential, assets, datum, refscript).
   */
  public static UtxoEntry entryOf(Transaction.Output output) {
    // Carry the phase-2 fields (stake credential, reference script, datum) AND the reference
    // script's originalBytes size (TX-3) onto the produced entry, mirroring the off-heap
    // ConwayTx.decodeTxOutEntry. A reference script deployed by an output that a later transaction
    // resolves must contribute to that transaction's min-fee surcharge — dropping the size here
    // (the former coin/credential/value-only entry) under-charged a tx referencing a script
    // produced after the snapshot.
    byte[] address = output.addressReadOnly();
    Addresses.PaymentAddress paymentAddr = Addresses.decodePaymentAddress(address);
    return new UtxoEntry(
        output.value().coin(),
        switch (paymentAddr) {
          case Addresses.PaymentAddress.Shelley sh -> sh.credential();
          case Addresses.PaymentAddress.Bootstrap ignored -> null;
          default -> Addresses.paymentCredentialOf(address);
        },
        Addresses.stakeCredentialOf(address),
        output.value().multiAsset(),
        output.referenceScript(),
        output.referenceNativeScript(),
        output.referenceScriptHash(),
        output.datum(),
        output.refScriptSize(),
        paymentAddr);
  }

  /** Package-private: {@link WitnessValidator} renders reject messages through the same helper. */
  static String id(Transaction tx) {
    return HEX.formatHex(tx.txId());
  }

  /**
   * The rendering-relevant projection of a transaction output for a structured UTXO reject reason
   * ({@code OutputTooBigUTxO}/{@code BabbageOutputTooSmallUTxO}, #102): its raw address + MaryValue
   * (coin + multi-asset). The (phase-2) datum / reference-script fields are not part of the failure
   * the client renders, so they are dropped.
   */
  private static ConwayApplyTxErr.OutputTooBig.Output structuredOutput(Transaction.Output output) {
    return new ConwayApplyTxErr.OutputTooBig.Output(
        output.addressReadOnly(), output.value().coin(), output.value().multiAsset());
  }

  /**
   * Accumulates the net UTxO change of a block. An input produced earlier in the same block and
   * then spent nets out (removed from {@code produced}, not added to {@code consumed}); a spent
   * input that pre-existed the block is recorded in {@code consumed} with the entry it held, so the
   * diff is reversible.
   */
  private static final class BlockDiff {
    private final Map<Transaction.Input, UtxoEntry> consumed = new HashMap<>();
    private final Map<Transaction.Input, UtxoEntry> produced = new HashMap<>();

    void spend(Transaction.Input input, UtxoEntry prior) {
      if (produced.remove(input) == null && prior != null) {
        consumed.put(input, prior); // a pre-block input: record its prior entry for undo
      }
    }

    void produce(Transaction.Input input, UtxoEntry entry) {
      produced.put(input, entry);
    }

    LedgerDiff toDiff() {
      return new LedgerDiff(consumed, produced);
    }
  }
}
