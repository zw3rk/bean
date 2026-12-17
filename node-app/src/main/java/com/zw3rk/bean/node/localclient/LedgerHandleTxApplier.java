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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxInputPlan;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationCostProbe;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Binds the generic Leios EB applicator's seam — {@link LeiosEbApplicator.TxApplier
 * TxApplier&lt;S&gt;} — to a real {@link LedgerHandle} ({@code S = LedgerHandle}), the Linear Leios
 * D1 task ({@code lode/plan/multi-fork-leios-handoff.md}). One {@code apply(state, txBytes)} step:
 *
 * <ol>
 *   <li><b>decode</b> the closure entry ({@link DijkstraTx#decodeClosureEntry}): under W42 a
 *       4-element {@code block_transaction}, and below W42 the mempool envelope;
 *   <li><b>validate</b> it phase-1 against the handle's UTxO view, as of this applier's {@code
 *       slot} — {@link DijkstraLedgerValidator} resolves each input through a {@link
 *       DijkstraLedgerValidator.UtxoView} adapted from {@link LedgerHandle#lookup} (raw Conway
 *       TxOut bytes → {@link UtxoEntry} via {@link ConwayTx#decodeTxOutEntry}, exactly as {@link
 *       RawUtxoEntryView} does for the off-heap base);
 *   <li>on success, <b>extend</b> the handle with the transaction's forward diff: {@code
 *       state.apply(UtxoBlockDiff.ofValidLevels(DijkstraLedgerValidator.conwayLevels(decoded)),
 *       slot)} — a new O(1)-forkable successor layer at this applier's {@code slot}.
 * </ol>
 *
 * <p><b>Decide and apply run one code path (L-GB).</b> Validation judges the whole transaction,
 * including every {@code sub_transactions} level; the apply therefore folds every level too,
 * through the same {@code UtxoBlockDiff.applyLevels} — each level's outputs filed under
 * <em>that</em> level's own id — that the live UTxO fold uses. Applying the parent alone while
 * validating the hierarchy made a speculative handle disagree with the chain in both directions at
 * once: it accepted a later transaction re-spending an input a sub level had already spent, and
 * rejected a later transaction spending a sub level's output.
 *
 * <p><b>No partial apply (reject ⇒ handle unchanged).</b> Validation runs to completion
 * <em>before</em> the handle is touched; {@link DijkstraLedgerValidator#validate} throws a {@code
 * ValidationException} on the first failure (missing input, bad witness, value not conserved, …),
 * which propagates out of {@link #apply} <em>without</em> ever calling {@link LedgerHandle#apply}.
 * Because a handle is immutable and {@code apply} only ever returns a fresh successor (never
 * mutating the receiver), the caller's {@code state} reference is observably unchanged on rejection
 * — there is no in-place edit to roll back. The view adapter is read-only (it never writes the
 * handle), so resolving inputs for validation cannot advance the state either.
 *
 * <p><b>Slot.</b> The {@code TxApplier} contract carries only {@code (state, txBytes)} — no slot —
 * so every layer this applier stamps uses the {@code slot} it was constructed with. In Leios that
 * is the anchoring RB/EB slot shared by all of an EB's transactions: stacking them at one slot
 * keeps {@link LedgerHandle#foldThrough}/{@link LedgerHandle#truncateTo} (which partition by {@code
 * layer.slot()}) treating the whole EB as one settle/rollback unit, matching the protocol's
 * all-or-nothing certification of an EB. Construct a fresh applier per EB with that EB's slot.
 *
 * <p>That same slot is now also the one the <b>validity interval</b> rule is judged against (L-SLOT
 * — {@code Dijkstra/Rules/Utxo.hs:374} and {@code Rules/SubUtxo.hs:232} both run {@code
 * validateOutsideValidityIntervalUTxO slot txBody}). It used to be used for layer stamping alone,
 * so {@link DijkstraLedgerValidator} never saw a slot and the rule never ran: an expired or
 * not-yet-valid transaction passed. The EB's own (announce) slot is the right instant because it is
 * the one a voter has — an EB is validated and voted on before any certificate exists, so its
 * validity cannot depend on the later certifying RB's slot.
 *
 * <p><b>Pass-confined.</b> A ledger-bearing applier carries certificate/governance overlays across
 * one ordered EB closure. Construct one per EB and do not share it across concurrent forks. The
 * handles it returns remain immutable; a rejection publishes no partial overlay or handle.
 */
public final class LedgerHandleTxApplier implements LeiosEbApplicator.TxApplier<LedgerHandle> {

  private static final System.Logger LOG = System.getLogger(LedgerHandleTxApplier.class.getName());
  private static final java.util.concurrent.atomic.LongAdder PHASE2_REFUSALS =
      new java.util.concurrent.atomic.LongAdder();

  public static long phase2RefusalCount() {
    return PHASE2_REFUSALS.sum();
  }

  private final long slot;
  private final ProtocolParams pparams; // null ⇒ skip fee/size/min-UTxO rules (bare validation)
  private final int networkId;
  private CertState certState;
  private GovState govState;
  private final boolean requireLiveState;
  private final LedgerValidator.HardForkBase hardForkBase;
  private final LedgerValidator.EnactedGovView enactedGovView;

  /**
   * NDC-2: what the count-first {@link MonitoredRule}s counted over the transactions applied so far
   * (summed over every level of every transaction). Per applier, i.e. per EB closure.
   */
  private final java.util.Map<MonitoredRule, long[]> monitored =
      new java.util.EnumMap<>(MonitoredRule.class);

  private final java.util.Map<MonitoredRule, java.util.List<String>> monitoredDetails =
      new java.util.EnumMap<>(MonitoredRule.class);

  /** live reward-account state for the withdrawal drain rule; null => fails closed (#204). */
  private RewardAccountView rewardAccounts;

  /**
   * The network slot→POSIX schedule for the CON7-1 Phase-2 judgement (script validity intervals are
   * POSIX). Never null; wire the live schedule with {@link #setSlotTime} when one is available.
   */
  private SlotTime slotTime = SlotTime.of(0L, 0L);

  /** shared overlay while a {@link #beginAccountsPass} pass is open; null => per-tx (#204). */
  private RewardAccountView.Overlay accountsPass;

  /**
   * Validate against the handle view alone (UTXO inputs-exist, UTXOW witnessing, value
   * conservation) — no fee/size/network rules. Layers are stamped at {@code slot}.
   */
  public LedgerHandleTxApplier(long slot) {
    this(slot, null, -1);
  }

  /** As above, also enforcing the {@code pparams} fee / size / min-UTxO rules. */
  public LedgerHandleTxApplier(long slot, ProtocolParams pparams) {
    this(slot, pparams, -1);
  }

  /**
   * As above, also requiring output / body addresses to be on {@code networkId} (0 testnet, 1
   * mainnet); pass {@code -1} to skip the network checks.
   */
  public LedgerHandleTxApplier(long slot, ProtocolParams pparams, int networkId) {
    this(slot, pparams, networkId, null, null, false);
  }

  /** Full ledger-bearing profile used by the live Leios closure gate. */
  public LedgerHandleTxApplier(
      long slot,
      ProtocolParams pparams,
      int networkId,
      CertState certState,
      GovState govState,
      boolean requireLiveState) {
    this(slot, pparams, networkId, certState, govState, requireLiveState, null, null);
  }

  /** Full profile with governance views qualified for the EB's epoch by the caller. */
  public LedgerHandleTxApplier(
      long slot,
      ProtocolParams pparams,
      int networkId,
      CertState certState,
      GovState govState,
      boolean requireLiveState,
      LedgerValidator.HardForkBase hardForkBase,
      LedgerValidator.EnactedGovView enactedGovView) {
    this.hardForkBase = hardForkBase;
    this.enactedGovView = enactedGovView;
    this.slot = slot;
    this.pparams = pparams;
    this.networkId = networkId;
    this.certState = certState;
    this.govState = govState;
    this.requireLiveState = requireLiveState;
  }

  /**
   * The certificate overlay this applier currently carries — the test seam for the class contract
   * that "a rejection publishes no partial overlay or handle". Package-private: the invariant is
   * only observable by reading the overlay, because no phase-1 rule reads a stake registration
   * back, and widening this to the public API to prove it would be the wrong trade.
   */
  CertState certStateForTest() {
    return certState;
  }

  /** The governance overlay this applier currently carries — see {@link #certStateForTest()}. */
  GovState govStateForTest() {
    return govState;
  }

  /** Wire the live reward-account state the withdrawal drain rule needs (#204). */
  public void setRewardAccounts(RewardAccountView rewardAccounts) {
    this.rewardAccounts = rewardAccounts;
  }

  /** The slot schedule Phase-2 translates intervals with (ZD18: tests read what was wired). */
  public SlotTime slotTime() {
    return slotTime;
  }

  /** Wire the network slot schedule the CON7-1 Phase-2 judgement translates intervals with. */
  public void setSlotTime(SlotTime slotTime) {
    this.slotTime = Objects.requireNonNull(slotTime, "slotTime");
  }

  /**
   * Open a reward-account <b>pass</b> over {@code closure} — one atomic resolution of every account
   * any of these transactions withdraws from, plus an overlay that accumulates their effects as
   * they apply (#204).
   *
   * <p>An EB's closure is a <em>sequence</em>, not a set: {@link #apply} threads a growing {@link
   * LedgerHandle} through it so a chained transaction sees its predecessor's outputs. Reward
   * accounts must be threaded the same way. Without this, each transaction would resolve the live
   * account state afresh, two closure transactions withdrawing the same account would each see the
   * original balance, and both would pass the drain rule — while on-chain the first empties the
   * account and the second is an {@code IncompleteWithdrawals} failure for the whole EB. The
   * snapshot supplies atomicity, the overlay sequencing; both are required.
   *
   * <p>Entries that do not decode as closure transactions contribute nothing to the union: {@link
   * #apply} <em>throws</em> the same decode class on them, and the caller driving the closure
   * ({@code LeiosEbValidatingGate}) catches that and skips the entry, so such an entry never
   * withdraws anything. A no-op when no view is wired: the rule then fails closed per transaction,
   * as always.
   *
   * <p>Pair with {@link #endAccountsPass()} in a {@code finally}.
   */
  public void beginAccountsPass(List<byte[]> closure) {
    if (rewardAccounts == null) {
      accountsPass = null;
      return;
    }
    List<Transaction> projected = new ArrayList<>(closure.size());
    for (byte[] txBytes : closure) {
      try {
        // Every level: from prototype-2026w36 on a sub-transaction withdraws too (E16), and an
        // account the union omits is a caller bug the overlay reports, never a verdict.
        projected.addAll(
            DijkstraLedgerValidator.levelProjections(DijkstraTx.decodeClosureEntry(txBytes)));
      } catch (CborException
          | IllegalStateException
          | IllegalArgumentException
          | IndexOutOfBoundsException undecodable) {
        // Not a closure transaction — the exact set apply() skips, so it withdraws
        // nothing and belongs in no union. Any other throwable propagates, as it does there.
      }
    }
    beginAccountsPassForProjected(projected);
  }

  /**
   * R3-S3-019: open the pass over an already-projected closure — the same union {@link
   * #beginAccountsPass(List)} would build, without re-decoding. The caller must have skipped
   * undecodable entries with the exact set {@link #apply} skips.
   */
  public void beginAccountsPassForProjected(List<Transaction> projected) {
    if (rewardAccounts == null) {
      accountsPass = null;
      return;
    }
    accountsPass = LedgerValidator.openAccountsPass(rewardAccounts, projected);
  }

  private synchronized void recordMonitored(DijkstraLedgerValidator validator) {
    for (MonitoredRule rule : MonitoredRule.values()) {
      long judged = validator.monitoredJudged(rule);
      long divergences = validator.monitoredDivergenceCount(rule);
      if (judged != 0 || divergences != 0) {
        long[] counts = monitored.computeIfAbsent(rule, ignored -> new long[2]);
        counts[0] += judged;
        counts[1] += divergences;
        monitoredDetails
            .computeIfAbsent(rule, ignored -> new java.util.ArrayList<>())
            .addAll(validator.monitoredDivergenceDetails(rule));
      }
    }
  }

  /** Times {@code rule} compared a value over the transactions applied so far. */
  public synchronized long monitoredJudged(MonitoredRule rule) {
    long[] counts = monitored.get(rule);
    return counts == null ? 0 : counts[0];
  }

  /** Divergences of {@code rule} counted (not enforced) over the transactions applied so far. */
  public synchronized long monitoredDivergenceCount(MonitoredRule rule) {
    long[] counts = monitored.get(rule);
    return counts == null ? 0 : counts[1];
  }

  /** The count-mode messages of {@code rule}, each naming its transaction. */
  public synchronized java.util.List<String> monitoredDivergenceDetails(MonitoredRule rule) {
    return java.util.List.copyOf(monitoredDetails.getOrDefault(rule, java.util.List.of()));
  }

  /** Close the pass opened by {@link #beginAccountsPass}, so later work resolves fresh state. */
  public void endAccountsPass() {
    accountsPass = null;
  }

  /**
   * Decode, phase-1-validate against {@code state}, and (only on success) return the extended
   * handle. On a validation failure the {@code ValidationException} propagates and {@code state} is
   * returned to no one — the caller keeps its original, unadvanced reference (no partial apply).
   */
  @Override
  public LedgerHandle apply(LedgerHandle state, byte[] txBytes) {
    return applyDecoded(state, DijkstraTx.decodeClosureEntry(txBytes));
  }

  /**
   * R3-S3-019: {@link #apply} over an already-decoded transaction — the closure fold decodes each
   * entry once and shares it, instead of decoding in the projections pass, the accounts pass, and
   * here.
   */
  public LedgerHandle applyDecoded(LedgerHandle state, DijkstraTx.DecodedTransaction decoded) {
    // (2) Validate first — throws on any phase-1 failure, BEFORE the handle is touched.
    // One view and one level projection for the whole application: the Plutus input check below
    // and the state application at the end resolve and fold the same levels.
    DijkstraLedgerValidator.UtxoView view = viewOf(state);
    List<TxLevelProjection.TxLevel> levels = DijkstraLedgerValidator.conwayLevels(decoded);
    boolean strictPhase2 =
        requireLiveState && decoded.body().prototype().atLeast(LeiosPrototype.W42);
    TxInputPlan.Resolved resolved =
        strictPhase2
            ? new TxInputPlan(levels, decoded.body().conway().collateral()).resolve(view::resolve)
            : null;
    DijkstraLedgerValidator.UtxoView validationView =
        resolved == null
            ? view
            : input -> {
              var known = resolved.entries().get(input);
              return known == null ? view.resolve(input) : known;
            };
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(validationView, pparams, networkId);
    // Stage 3 (PQ prototype): propagate the genesis pqCrypto gate (a no-op when disabled).
    com.zw3rk.bean.node.pq.PqNodeGate.applyTo(validator);
    validator.setCertState(certState);
    validator.setGovState(govState);
    validator.setHardForkBase(hardForkBase);
    validator.setEnactedGovView(enactedGovView);
    if (enactedGovView != null) {
      validator.enforceRegistrationRules();
    }
    // The Dijkstra tag-19 rule needs a BLS proof-of-possession check, and ledger-dijkstra must not
    // depend on crypto-ffi-sodium (LedgerConwayDependencyBoundaryTest). node-app has both, so this
    // is where the cryptographic half of BlsKeyPossessionProofInvalidPOOL is supplied — the same
    // structural/cryptographic split as PoolParameters.encodeLeiosKey vs
    // LeiosOperatorBlsKey.verifiedRegistrationSlot. This is the only production construction site
    // of THIS validator, i.e. Gate B. Mempool admission and block apply run LedgerValidator, which
    // reaches the same rule (LeiosKeyRegistrationRule) through the verifier FullNodeMain installs
    // at boot (D-POP).
    validator.setLeiosPossessionProofVerifier(
        com.zw3rk.bean.node.leios.LeiosPopVerifier.asVerifier());
    if (requireLiveState) {
      validator.requireCertState();
      validator.requireGovState();
    }
    // #204: without live account state the withdrawal drain rule cannot run, and the validator
    // refuses withdrawal-bearing transactions rather than applying one whose withdrawal is short.
    // Inside a pass the shared overlay is pinned instead, so this transaction is judged against the
    // pass's instant plus the effects of the closure transactions already applied.
    RewardAccountView.Overlay stagedAccounts =
        accountsPass == null ? null : new RewardAccountView.Overlay(accountsPass);
    if (stagedAccounts != null) {
      validator.pinAccounts(stagedAccounts);
    } else {
      validator.setRewardAccounts(rewardAccounts);
    }
    // L-SLOT: the validity interval is a UTXO rule at EVERY level — cardano-ledger 1587f21a,
    // Dijkstra/Rules/Utxo.hs:374 (`validateOutsideValidityIntervalUTxO slot txBody`, the first
    // check
    // of dijkstraUtxoTransition) and Dijkstra/Rules/SubUtxo.hs:232 for each sub level, both reading
    // the one `slot` of their environment. The Dijkstra validator had no slot at all, so Gate B
    // admitted expired and not-yet-valid transactions the network rejects. This applier has always
    // had a slot (it stamps every handle layer with it); pass it, so the rule can run.
    //
    // R-GATEBSLOT (settled from upstream, 2026-09-26): for Gate B this slot is the EB's ANNOUNCE
    // slot, and that is the slot the network uses. ouroboros-consensus leios-prototype b56977baa
    // (the rev ouroboros-leios 11be7159 pins for magic-164) judges EB transactions in exactly one
    // place: the announcing producer's mempool, ticked to its forge slot (NodeKernel/Forge.hs
    // partitionMempool at currentSlot = the announce slot). At certification the closure is folded
    // with `ruleApplyTxValidation @"LEDGER" ValidateNone` (Shelley/Ledger/Leios.hs
    // applyLeiosClosure), which runs no validity-interval check, in a mempool env whose slot is
    // getTipSlot of the parent state, and a CertRB's parent is the announcing RB. So no rule is
    // ever judged at the certifying RB's slot.
    // NDC-2: a closure folded here is a certified, followed BLOCK's worth of transactions, not an
    // admission: a bean-only verdict on a new rule must be COUNTED (MonitoredRule, count-first),
    // never decide whether the closure is applied.
    // OWNER DECISION 2026-11-09: at Gate B SCRIPT_WELL_FORMED is ALWAYS counted, never enforced,
    // whatever -Dcardano.bean.scriptWellFormed.blockEnforce says (unset, true or false). Upstream
    // folds a certified closure with `ruleApplyTxValidation @"LEDGER" ValidateNone`
    // (Shelley/Ledger/Leios.hs applyLeiosClosure), so a bean-only verdict must not decide it. The
    // followed-block path keeps the rule's configured posture (enforced by default).
    validator.setWellFormedCountOnly(true);
    validator.setWellFormedAlwaysCounted(true);
    long phase1Started = ValidationCostProbe.startTimer();
    try {
      validator.validate(decoded, slot);
    } finally {
      ValidationCostProbe.endTimer(ValidationCostProbe.Work.PHASE1, phase1Started);
      recordMonitored(validator);
    }

    // CON7-1: phase-1 alone does not judge Plutus — an EB closure entry whose scripts fail
    // collection or evaluation (or whose is_valid flag disagrees with the phase-2 verdict) must
    // not fold. From W42 on (the first generation carrying the prototype-2026w41 rules), a
    // live-state (ledger-bearing) applier therefore also runs Dijkstra Phase-2 over the same
    // inputs phase-1 resolved, with this applier's cost models, protocol major and slot schedule
    // — the same judgement the mempool and block paths apply.
    if (strictPhase2) {
      resolved.requireComplete();
      if (pparams == null && DijkstraPhase2.hasPlutus(decoded, resolved.scriptInputs())) {
        throw phase2Refusal("protocol parameters are unavailable");
      }
      long phase2Started = ValidationCostProbe.startTimer();
      DijkstraPhase2.Result phase2;
      try {
        phase2 = DijkstraPhase2.evaluate(decoded, resolved.scriptInputs(), pparams, slotTime, 12);
      } finally {
        ValidationCostProbe.endTimer(ValidationCostProbe.Work.PHASE2, phase2Started);
      }
      if (!phase2.collected() || phase2.valid() != decoded.valid()) {
        throw phase2Refusal(phase2FailureDetail(phase2, decoded.valid()));
      }
    }

    // (3) Success: extend the handle with this tx's forward diff, level by level, through the
    // UtxoBlockDiff the live fold uses. A W42 entry with is_valid=false moves only the parent's
    // collateral. Below W42 the mempool envelope is valid and spends its inputs.
    //
    // L-GB: this used to be UtxoBlockDiff.ofValidTx over decoded.body()'s id / inputs / raw outputs
    // — the PARENT only — while the validation a few lines above judged the WHOLE hierarchy. On a
    // closure carrying two Dijkstra transactions that is a decide/apply duality with teeth: a sub
    // level's spends stayed unspent on the handle, so a later closure entry re-spending one was
    // ACCEPTED (a double-spend the network rejects), and a sub level's outputs were never created,
    // so a later entry spending one was FALSE-REJECTED. conwayLevels is the same projection
    // DijkstraTxLevels (the armed TxLevelProjection) hands the live fold, so decide and apply now
    // run one code path; a hierarchy that projection refuses (a w35 sub-level withdrawal, or w35
    // sub-level certificates/governance) throws here exactly as the live fold refuses to fold it.
    boolean phase2Valid = decoded.valid();
    var diff = UtxoBlockDiff.ofLevels(levels, phase2Valid);

    // Carry certificate/governance effects through the closure just like UTxO and rewards. The
    // next transaction must validate against earlier accepted entries in the same EB.
    //
    // T15: EVERY level's, sub levels first in wire order and then the parent, each governance
    // action keyed by its own level's id. From prototype-2026w36 on the network carries a sub
    // level's certificate and governance state into the next level and into the parent
    // (cardano-ledger d93c6546 and a8202cd7f3 Rules/Ledger.hs:401-467, SubLedger.hs:261-301;
    // cardano-ledger-conway-1.22.1.0 Rules/Ledger.hs:421-424), and validate() judged each level
    // against exactly that state. Folding the parent alone left the next closure entry judged
    // against a state without the sub levels' registrations, pools and proposals.
    //
    // ORDER MATTERS, and it is the class contract: "a rejection publishes no partial overlay or
    // handle". conwayLevels above refuses a w35 hierarchy whose sub level carries a withdrawal,
    // certificates or governance; validate() refuses the same hierarchy first (#204, X42), and the
    // levels are computed before any overlay advances all the same, so a refusal from either lands
    // while the handle and both overlays are still untouched.
    //
    // L-PARTIAL: the same contract covers the handle and the two overlays against each other. Every
    // successor is computed into a local first and the fields are assigned only once nothing below
    // can throw, so a throw from state.apply or from either overlay fold leaves all three as they
    // were.
    long applyStarted = ValidationCostProbe.startTimer();
    LedgerHandle next;
    try {
      next = state.apply(diff, slot);
    } finally {
      ValidationCostProbe.endTimer(ValidationCostProbe.Work.STATE_APPLY, applyStarted);
    }
    CertState nextCertState = certState;
    GovState nextGovState = govState;
    // is_valid=false folds collateral only. Certificates, withdrawals and governance stay put,
    // matching LedgerStateTracker.foldW42ClosureEntry and GovernanceTracker.
    if (!phase2Valid) {
      return next;
    }
    for (TxLevelProjection.TxLevel level : levels) {
      Transaction projected = level.tx();
      if (nextCertState != null && pparams != null && !projected.certificates().isEmpty()) {
        nextCertState =
            nextCertState.applyCertificates(
                projected.certificates(), pparams.keyDeposit(), pparams.poolDeposit(), 0L);
      }
      if (nextGovState != null && !projected.governance().isEmpty()) {
        nextGovState = nextGovState.applyTx(projected.txId(), projected.governance());
      }
    }
    if (stagedAccounts != null) {
      accountsPass.commitChild(stagedAccounts);
    }
    certState = nextCertState;
    govState = nextGovState;
    return next;
  }

  /**
   * Adapt a {@link LedgerHandle} into the ledger-dijkstra {@link DijkstraLedgerValidator.UtxoView}:
   * a transaction input resolves to its {@link UtxoEntry} iff the handle's 3-state lookup returns a
   * live {@link UtxoLookup.Present} (a spent — tombstoned — or absent input yields {@link
   * java.util.Optional#empty()}). The present value is the raw Conway TxOut bytes, decoded on
   * demand to a {@code UtxoEntry} ({@link ConwayTx#decodeTxOutEntry}) — the same raw-bytes→entry
   * decode the off-heap {@link RawUtxoEntryView} uses. Read-only: it never writes the handle, so
   * validation cannot advance the state.
   */
  static DijkstraLedgerValidator.UtxoView viewOf(LedgerHandle state) {
    Map<Transaction.Input, java.util.Optional<UtxoEntry>> memo = new HashMap<>();
    return input ->
        memo.computeIfAbsent(
            input,
            key -> {
              long lookupStarted = ValidationCostProbe.startTimer();
              java.util.Optional<byte[]> raw;
              try {
                raw = state.get(key.txIdReadOnly(), key.index());
              } finally {
                ValidationCostProbe.endTimer(ValidationCostProbe.Work.RAW_LOOKUP, lookupStarted);
              }
              if (raw.isEmpty()) return java.util.Optional.empty();
              long decodeStarted = ValidationCostProbe.startTimer();
              try {
                return java.util.Optional.of(ConwayTx.decodeTxOutEntry(raw.orElseThrow()));
              } finally {
                ValidationCostProbe.endTimer(ValidationCostProbe.Work.OUTPUT_DECODE, decodeStarted);
              }
            });
  }

  private static ValidationException phase2Refusal(String detail) {
    PHASE2_REFUSALS.increment();
    LOG.log(
        System.Logger.Level.WARNING,
        "EB closure phase-2 refusal: " + detail.replace('\n', ' ').replace('\r', ' '));
    return new ValidationException(
        "EB closure transaction failed Dijkstra Phase-2 validation: " + detail);
  }

  /** Human-readable detail for a failing CON7-1 Phase-2 outcome (collect errors or failed runs). */
  private static String phase2FailureDetail(DijkstraPhase2.Result result, boolean claimedValid) {
    if (!result.collected()) {
      List<String> errors = new ArrayList<>();
      for (DijkstraPhase2.CollectError e : result.collectErrors()) {
        errors.add(e.tag() + "#" + e.index() + ": " + e.detail());
      }
      return "collect errors: " + String.join("; ", errors);
    }
    List<String> failed = new ArrayList<>();
    for (DijkstraPhase2.ScriptRun run : result.runs()) {
      if (!run.passed()) {
        failed.add(run.tag() + "#" + run.index() + " Plutus" + run.language() + ": " + run.error());
      }
    }
    String detail = failed.isEmpty() ? "" : " — " + String.join("; ", failed);
    return "phase-2 "
        + (result.valid() ? "VALID" : "INVALID")
        + " but is_valid="
        + claimedValid
        + detail;
  }
}
