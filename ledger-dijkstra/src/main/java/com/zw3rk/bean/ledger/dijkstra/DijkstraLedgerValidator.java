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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.AdmissionRules;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.NativeScriptMemo;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.ValueConservation;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Phase-1 validator for Dijkstra transactions. The Dijkstra transaction body keys 0-22 are
 * byte-identical to Conway (see {@link DijkstraTx}), so this validator <em>reuses</em>
 * ledger-conway's {@link LedgerValidator} rather than re-implementing the checks. It resolves
 * inputs through a read-only {@link UtxoView} into a throwaway {@code TxIn -> UtxoEntry} map and
 * enforces, byte-for-byte with Conway:
 *
 * <ul>
 *   <li><b>UTXO</b> — inputs-exist (every input is resolved in the view);
 *   <li><b>UTXOW</b> — every present vkey witness verifies over the tx id, every key-locked input /
 *       explicit required-signer is witnessed, and every native script locking a spent input,
 *       minting policy or reward account is satisfied (Plutus / reference scripts defer);
 *   <li><b>value conservation</b> — ADA ({@code Σ in + withdrawals + refunds == Σ out + fee +
 *       deposits + donation}) and native-asset ({@code Σ out − Σ in == mint});
 *   <li>and, when {@link ProtocolParams} / {@code networkId} are supplied, the min-fee, max-size,
 *       min-UTxO, value-size, ex-units, network-id and stateless-governance checks Conway exposes.
 * </ul>
 *
 * <p>Those admission checks hold on <b>both</b> paths: the single-level path gets them from
 * Conway's {@link LedgerValidator#applyTransaction}, and the sub-transaction path runs them per
 * level via {@link #requireLevelAdmissionRules} (min-UTxO / value-size / network at every level;
 * fee-and-size, ex-units and the collateral cap at the top level, which is where the reference puts
 * them). They were previously absent from the sub-transaction path for every level, parent included
 * (A-HIGH-11).
 *
 * <p><b>Side-effect free.</b> The Conway delegate mutates the map it is handed, but that map is a
 * private per-call copy of the resolved entries — the caller's {@link UtxoView} is never touched.
 * The validator therefore only ever <em>decides</em> (it throws {@link ValidationException} on a
 * phase-1 failure and returns normally on success); applying the resulting UTxO change to a real
 * store (the D1 {@code TxApplier<LedgerHandle>} binding) is the next, cross-module increment.
 *
 * <p>A transaction with <b>no sub-transactions</b> takes the full single-level Conway path ({@link
 * LedgerValidator#applyTransaction}) unchanged.
 *
 * <h2>Guards (body key 14) — validated (increment 2)</h2>
 *
 * The Dijkstra {@code guards} are the new witness source that replaces Conway's {@code
 * required_signers}. Each guard credential is folded into the embedded Conway transaction as a
 * witness obligation (see {@link #withGuards}): a <em>key-hash</em> guard becomes a required vkey
 * witness; a <em>script-hash</em> guard becomes a guarding-script need ({@code GuardingPurpose}).
 * The reused UTXOW then enforces both — a present-and-valid signature for the former, a
 * present-and-satisfied native script (Plutus/reference deferred) for the latter. This mirrors
 * cardano-ledger Dijkstra {@code getDijkstraScriptsNeeded = getConwayScriptsNeeded ∪ guarding}.
 *
 * <h2>Sub-transactions (body key 23) — validated WITH aggregation (increment 3)</h2>
 *
 * A parent carrying {@code sub_transactions} is validated with the Dijkstra cross-level
 * <b>aggregation</b> (cardano-ledger {@code Dijkstra/UTxO.hs} + {@code Rules/Utxo.hs}): each level
 * (parent + every sub-transaction) is phase-1-checked <em>per level</em> for UTXO + UTXOW (its
 * inputs exist in the same view, its witnesses sign its own body id, its guards/scripts are
 * satisfied), no input is spent by two levels (the no-double-spend invariant of {@code
 * SubUtxo.hs}), and value conservation is the <b>aggregate</b> {@code consumed == produced} across
 * all levels with the <em>single</em> parent fee (a sub-transaction carries no fee — {@code
 * dijkstraSubTxProducedValue} has no fee term). See {@link #validateWithSubTransactions}.
 *
 * <p><b>Ordering semantics — CONFIRMED at {@link PinnedCddl#COMMIT} (M9.2 P1, plan §5.2).</b> The
 * reference {@code Rules/SubLedgers.hs} applies the sub-transactions as a sequential {@code foldM}
 * (lines 128-135) over a working {@code LedgerState}, so it might <em>seem</em> a later sub-tx
 * could spend an earlier sibling's freshly-produced output (intra-parent output chaining). It
 * <b>cannot</b>: {@code Rules/SubUtxo.hs} {@code dijkstraSubUtxoTransition} checks every spending
 * input (and reference input) against the <em>constant, pre-fold</em> {@code originalUtxo} carried
 * in {@code SubUtxoEnv} — {@code validateBadInputsUTxO originalUtxo (inputs ∪ refInputs)}
 * (SubUtxo.hs <b>:252</b>) — which never contains a sibling's newly-created output, so a chaining
 * attempt is {@code SubBadInputsUTxO}. The additional {@code validateBadInputsUTxO (utxosUtxo
 * utxoState) inputs} (SubUtxo.hs <b>:253</b>) enforces no-double-spend across sub-txs. bean's
 * same-view aggregate therefore matches the reference <b>exactly</b>: resolving every level against
 * the same read-only original view reproduces :252 (a chained input is not found → {@code
 * BadInputsUTxO}), and {@link #requireNoCrossLevelDoubleSpend} reproduces :253. Intra-parent
 * chaining is FORBIDDEN — a sequential working-view fold would be a divergent over-acceptance.
 * Pinned by {@code DijkstraSubLedgerOrderingTest} + {@code Regression_dijkstra_subledger_ordering}.
 *
 * <h2>direct_deposits (key 25) + account_balance_intervals (key 26) — validated (increment 4)</h2>
 *
 * Both keys (at the top level <em>and inside every sub-transaction body</em>) are now decoded and
 * checked for every phase-1 rule bean can enforce — see {@link
 * #validateDirectDepositsAndIntervals}. In short: {@code direct_deposits} gets the reward-account
 * <b>network-id check</b> ({@code WrongNetworkInDirectDeposit}); from {@code prototype-2026w36} on
 * (under {@code W42}) it is also produced value of its level, credited to the target reward
 * accounts after the level's certificates (E17, {@link #appliedDirectDeposits}), and every target
 * must be a registered account ({@code DirectDepositAccountsMissing}, Q22, {@link
 * #requireDirectDepositAccounts}). {@code account_balance_intervals} gets its <b>structural</b>
 * check (well-formed interval, both bounds not nil) and its reward-account <b>network-id check</b>
 * here ({@link #requireIntervalNetwork}), while the state-dependent balance-bound ({@code lower <=
 * resultingBalance < upper}) is enforced by {@link #requireAccountBalanceIntervals} when account
 * state is available (on the phase-2-valid arm for hierarchies). Neither is a false-reject risk:
 * bean accepts exactly what the reference UTXO rule does.
 *
 * <h2>Deferred Dijkstra-only features</h2>
 *
 * The ref-script fee-tier protocol parameters (34 {@code maxRefScriptSizePerBlock}, 35 {@code
 * maxRefScriptSizePerTx}, 36 {@code refScriptCostStride}, 37 {@code refScriptCostMultiplier}) are
 * decoded from a Dijkstra-shaped served array into {@link ProtocolParams} and wired into the {@link
 * LedgerValidator} min-fee tiering ({@code minFeeExact} prices the tiered reference-script
 * surcharge by the set's effective stride and multiplier; the per-tx and per-block size caps bound
 * {@code validateAllRefScriptSize}, RUL-81). At the pinned commit ({@link PinnedCddl#COMMIT}) a
 * Conway-shaped array carries none of them, so the min-fee path treats them as their defaults
 * (pinned by {@code DijkstraRefScriptFeeTierTest}: the default tier adds no surcharge for a tx with
 * no reference scripts, and a tx validated with protocol parameters is accepted). Phase 2 (Plutus
 * evaluation, V4 and guarding scripts included) is not this validator's: under rc-2026w41 the block
 * path runs {@link DijkstraPhase2}. A Dijkstra witness-set novelty the reused Conway decoder cannot
 * type defers the whole transaction (below), except under rc-2026w41 a guarding redeemer or
 * PlutusV4 witness scripts, which are judged.
 *
 * <p>A Dijkstra witness-set novelty the reused Conway decoder cannot type — a {@code guarding}
 * redeemer (redeemer_tag 6) or, from rc-2026w41, the Plutus V4 witness-set key 8 — makes the typed
 * Conway witness decode {@link Optional#empty()}; this validator requires each level's typed
 * witness set to be present (a Conway-typed witness set, optionally carrying a {@code
 * script_require_guard} native arm), so such a transaction is deferred. <b>J4, Plutus V4 step
 * L6:</b> under {@link LeiosPrototype#W42} or later a guarding redeemer and the PlutusV4 witness
 * scripts of key 8 are typed by the W41 decoder ({@link WitnessSet.Redeemer.Tag#GUARD}, {@link
 * DijkstraWitnessSet#plutusV4Scripts}) and the transaction is judged at every level ({@code
 * w41Witnesses}), key 8 counted by the TX-10 script-witness rules; the w35 and w36 generations keep
 * the deferral (no PlutusV4 script runs there, owner's ruling of 2026-10-14). At the w36 CDDL the
 * {@code transaction_witness_set} has no V4 key (keys 0-7, as Conway); a {@code plutus_v4_script}
 * appears only in a reference / aux-data {@code script}. The rc-2026w41 CDDL adds {@code ? 8 :
 * nonempty_set<plutus_v4_script>}. CDDL pinned: {@link PinnedCddl#COMMIT}; for {@link
 * LeiosPrototype#W42}, {@link PinnedCddl#W41_COMMIT}.
 */
public final class DijkstraLedgerValidator {

  /**
   * A read-only resolver from a transaction input to its UTxO entry — the validator's only view of
   * ledger state. Returns {@link Optional#empty()} when the input is not in the UTxO (an unspent or
   * already-spent output). Designed to be backed equally by an in-memory test map and, later, the
   * D1 {@code LedgerHandle} (which resolves raw off-heap {@code TxOut} bytes to a {@link
   * UtxoEntry}).
   */
  @FunctionalInterface
  public interface UtxoView {
    Optional<UtxoEntry> resolve(Transaction.Input input);
  }

  private final UtxoView view;
  private final ProtocolParams pparams; // null => skip the fee/size/min-UTxO checks

  /** Reused on the hex-format path: one stateless formatter, not one per hash. */
  private static final HexFormat HEX = HexFormat.of();

  private final int networkId; // -1 => skip the network-id checks

  /**
   * The Dijkstra era's protocol major: upstream pins the era to exactly 12 (cardano-ledger {@code
   * a8202cd7f3}, {@code Internal/Definition/Era.hs:136-140}). The metadatum size bound (D-AUX;
   * {@code Cardano/Ledger/Metadata.hs:157}) reads it, and since WS76 every Conway delegate judges
   * under it too ({@link #conwayValidator}).
   */
  private static final int DIJKSTRA_PROTOCOL_MAJOR = 12;

  private static final System.Logger LOG =
      System.getLogger(DijkstraLedgerValidator.class.getName());

  /**
   * live reward-account state for the Conway withdrawal drain rule; null => fails closed (#204).
   */
  private RewardAccountView rewardAccounts;

  /** pass-scoped overlay pinned by {@link #pinAccounts}; null => resolve per transaction (#204). */
  private RewardAccountView.Overlay pinnedAccounts;

  private CertState certState;
  private com.zw3rk.bean.crypto.pq.PqConfig pqConfig;
  private GovState govState;
  private boolean certStateRequired;
  private LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource;

  /**
   * null => the inner validators judge {@code BlsKeyAlreadyRegistered} as unknown (not a mismatch).
   */
  private LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource;

  private boolean govStateRequired;
  private java.util.function.LongUnaryOperator epochOfSlot;
  private LedgerValidator.TreasuryView treasury;
  private LedgerValidator.DRepDelegationView drepDelegations;
  private LedgerValidator.DRepDelegatorIndex drepDelegatorIndex;
  private CertState.DRepRegistrations pinnedDRepRegistrations;
  private LedgerValidator.HardForkBase hardForkBase;
  private LedgerValidator.EnactedGovView enactedGovView;
  private long admissionSlot = -1L;
  private boolean enforceRegistrationRules;

  /**
   * NDC-2: see {@link #setWellFormedCountOnly}. Named for what it does, because a second flag in
   * this class (the Leios sub-transaction path, W42) is a different meaning of "block path".
   */
  private boolean wellFormedCountOnly;

  private boolean wellFormedAlwaysCounted;

  /**
   * NDC-2: the Conway delegates of a block-path judge, kept so the evidence they count ({@link
   * MonitoredRule}s that are count-first on a followed block) is not lost with them: each level is
   * judged by a fresh delegate. Empty off the block path (admission validators are long-lived and
   * count nothing).
   */
  private final List<LedgerValidator> monitoredDelegates = new ArrayList<>();

  private boolean scriptIntegrityEnforce;

  /**
   * The forecast horizon the {@code OutsideForecast} rule (cardano-ledger #6350) judges a level's
   * validity end against; {@code null} (the default, every caller that does not wire one) leaves
   * the rule unjudged, exactly as a Conway delegate with no horizon leaves its validity-interval
   * translation unjudged. Forwarded to every per-level Conway delegate ({@link
   * #conwayValidator}) so phase-2 context building reads the same horizon.
   */
  private ForecastHorizon forecastHorizon;

  /** Wire the forecast horizon for {@link #requireOutsideForecast} and the Conway delegates. */
  public void setForecastHorizon(ForecastHorizon horizon) {
    this.forecastHorizon = horizon;
  }

  /** The wired forecast horizon, or {@code null} when the OutsideForecast rule is unjudged. */
  public ForecastHorizon forecastHorizon() {
    return forecastHorizon;
  }

  /**
   * #6350: whether {@code tx}'s validity end is outside the forecast — upstream {@code
   * validateOutsideForecast} ({@code Dijkstra/Rules/Utxo.hs}, {@code Rules/SubUtxo.hs} for a sub
   * level): a level with redeemers (non-native scripts) whose {@code invalid_hereafter} is present
   * but cannot be translated to a wall-clock time because it lies at or past the forecast horizon
   * end. The horizon end itself is outside (the last translatable slot is {@code endSlot - 1});
   * no horizon, no redeemers, or no validity end is never outside.
   */
  static boolean outsideForecast(
      java.util.OptionalLong validityEnd, boolean hasRedeemers, ForecastHorizon horizon) {
    return horizon != null
        && hasRedeemers
        && validityEnd.isPresent()
        && !horizon.isWithinHorizon(validityEnd.getAsLong());
  }

  /**
   * #6350 at one level: refuse with {@link ConwayApplyTxErr.OutsideForecast} when {@link
   * #outsideForecast} holds for {@code tx} judged against {@code witnesses}' redeemers. Runs
   * beside {@code requireValidityInterval} at every level (top and sub), ahead of the fee rule,
   * as {@code dijkstraUtxoTransition}/{@code dijkstraSubUtxoTransition} order it. Phase 2
   * separately refuses the same shape as {@code CollectErrors [BadTranslation
   * (TimeTranslationPastHorizon …)]} when it builds the script context; upstream emits both
   * predicate failures for one transaction, bean throws the first.
   */
  void requireOutsideForecast(Transaction tx, WitnessSet witnesses) {
    if (outsideForecast(
        tx.validityInterval().end(), !witnesses.redeemers().isEmpty(), forecastHorizon)) {
      long end = tx.validityInterval().end().getAsLong();
      throw new ValidationException(
          "tx validity end outside forecast (slot " + end + ") in tx " + HEX.formatHex(tx.txId()),
          new ConwayApplyTxErr.OutsideForecast(end));
    }
  }

  /**
   * W42-6, owner decision D2. Admission and Gate B leave this false, so the invalid-arm checks
   * throw. {@link #monitorInvalidArm()} is the block path: a failure is counted as {@link
   * MonitoredRule#LEIOS_INVALID_ARM} and the transaction is kept, unless {@code
   * -Dcardano.bean.leiosInvalidArm.blockEnforce=true}.
   */
  private boolean monitorInvalidArm;

  private boolean invalidArmEnforced = MonitoredRule.LEIOS_INVALID_ARM.enforcementConfigured();
  private long invalidArmJudged;
  private long invalidArmDivergences;
  private final List<String> invalidArmDetails = new ArrayList<>();

  /**
   * W42-5-R1, owner decision D2. {@link #setBlockPath} is the followed-block path ({@code
   * BlockHierarchyJudge}): the fee and {@code ExUnitsTooBigUTxO} use the top's redeemers, and a W42
   * total that would fail is counted as {@link MonitoredRule#LEIOS_SUBTX_EXUNITS} unless {@code
   * -Dcardano.bean.leiosSubtxExunits.blockEnforce=true}. Admission and the forge leave this false
   * and enforce the total.
   */
  private boolean blockPath;

  private boolean subtxExUnitsEnforced = MonitoredRule.LEIOS_SUBTX_EXUNITS.enforcementConfigured();
  private long subtxExUnitsJudged;
  private long subtxExUnitsDivergences;
  private final List<String> subtxExUnitsDetails = new ArrayList<>();

  /**
   * Injected proof-of-possession verifier for tag-19 certificates; null => the process-wide one.
   */
  private LeiosPossessionProofVerifier leiosPopVerifier;

  /** Validate against {@code view} alone (no fee/size/network rules — the bare test path). */
  public DijkstraLedgerValidator(UtxoView view) {
    this(view, null, -1);
  }

  /** As above, with protocol parameters so the fee / size / min-UTxO rules are enforced. */
  public DijkstraLedgerValidator(UtxoView view, ProtocolParams pparams) {
    this(view, pparams, -1);
  }

  /**
   * As above, also requiring output addresses / body network-id to be on {@code networkId} (0
   * testnet, 1 mainnet); pass {@code -1} to skip the network checks.
   */
  public DijkstraLedgerValidator(UtxoView view, ProtocolParams pparams, int networkId) {
    this.view = view;
    this.pparams = pparams;
    this.networkId = networkId;
  }

  /**
   * Wire the live reward-account state the Conway withdrawal drain rule needs (#204). Optional in
   * the same sense as {@link LedgerValidator#setRewardAccounts}: leaving it unset does not skip the
   * rule, it makes withdrawal-bearing transactions fail closed.
   */
  public void setRewardAccounts(RewardAccountView rewardAccounts) {
    this.rewardAccounts = rewardAccounts;
  }

  /**
   * Pin a shared {@link RewardAccountView.Overlay} for a multi-transaction pass — the Leios EB
   * closure fold, whose transactions are applied in order against a growing UTxO handle and must
   * therefore see each other's reward-account effects too (#204).
   *
   * <p>Each closure transaction needs its own resolved-input map, so this validator is necessarily
   * per transaction; the overlay is what carries the pass. Build it once with {@link
   * LedgerValidator#openAccountsPass} over the whole closure and pin that same instance into every
   * validator in the pass. Takes precedence over {@link #setRewardAccounts}, which resolves a fresh
   * instant per transaction and so cannot sequence.
   *
   * <p>An accepted transaction's effects are folded into the overlay <b>by this validator</b> —
   * Conway's {@code applyTransaction} on the single-level path, {@link #recordAccountEffects} on
   * the hierarchical one — so the pass driver only has to pin. It must not fold them itself, or
   * every drain is counted twice (BEAN-AR-20260819-19).
   */
  public void pinAccounts(RewardAccountView.Overlay pinnedAccounts) {
    this.pinnedAccounts = pinnedAccounts;
  }

  public void setCertState(CertState certState) {
    this.certState = certState;
  }

  /**
   * The network's post-quantum gate (Shelley genesis {@code "pqCrypto"}), forwarded to every
   * per-level Conway delegate this validator builds. {@code null} (the default) leaves the
   * delegates on their classical default — UTXOW exactly as before.
   */
  public void setPqConfig(com.zw3rk.bean.crypto.pq.PqConfig pqConfig) {
    this.pqConfig = pqConfig;
  }

  /**
   * WS47: the live VRF-ownership source, forwarded to every per-level {@link #conwayValidator}
   * built — {@code VRFKeyHashAlreadyRegistered} is a POOL/CERTS rule, unchanged by the sub-level
   * hierarchy, so it is re-checked exactly where {@link LedgerValidator#requireLevelStateRules}
   * runs per level. {@code null} leaves it inert.
   */
  public void setPoolVrfKeyHashSource(LedgerValidator.PoolVrfKeyHashSource source) {
    this.poolVrfKeyHashSource = source;
  }

  /**
   * The live BLS-ownership source: forwarded to the inner per-level conway validators exactly where
   * the VRF source is, since {@code BlsKeyAlreadyRegistered} is judged there ({@link
   * LedgerValidator#requirePoolBlsKeyNotDuplicated}). {@code null} leaves it inert.
   */
  public void setPoolBlsKeyHashSource(LedgerValidator.PoolBlsKeyHashSource source) {
    this.poolBlsKeyHashSource = source;
  }

  /**
   * Verifies a Leios {@code bls_possession_proof} against its {@code bls_pubkey} — cardano-base's
   * {@code verifyPossessionProofDSIGN}. Injected rather than called directly because {@code
   * ledger-conway}/{@code ledger-dijkstra} deliberately do not depend on {@code crypto-ffi-sodium}
   * (the boundary {@code LedgerConwayDependencyBoundaryTest} enforces); node-app, which has both on
   * its classpath, supplies {@code BlsVote::verifyPossessionProof}. Same split as {@code
   * PoolParameters.encodeLeiosKey} (structural) versus {@code
   * LeiosOperatorBlsKey.verifiedRegistrationSlot} (cryptographic).
   *
   * <p>D-POP: a specialisation of the shared {@link
   * LeiosKeyRegistrationRule.PossessionProofVerifier}, kept so existing callers and lambdas keep
   * compiling.
   */
  @FunctionalInterface
  public interface LeiosPossessionProofVerifier
      extends LeiosKeyRegistrationRule.PossessionProofVerifier {}

  /**
   * Wire the proof-of-possession verifier the tag-19 certificate rule needs ({@code
   * BlsKeyPossessionProofInvalidPOOL}). Leaving it unset falls back to the process-wide verifier
   * {@link LeiosKeyRegistrationRule#install} provides; with neither, the cryptographic half of the
   * rule is <b>skipped</b> — deliberately fail-open, and logged the first time it matters.
   *
   * <p>Fail-open is the wrong default for a validity rule, and it is chosen anyway: fail-closed
   * would mean that a single unwired call site turns every valid key registration on chain into a
   * rejected block, i.e. exactly the follow outage the tag-19 work exists to prevent. Under-
   * rejecting costs a transaction-validity divergence on a transaction that is invalid for everyone
   * else — bad, loud in the logs, and recoverable; over-rejecting stops the node. Every production
   * path must wire it; the warning is how an unwired one is found.
   */
  public void setLeiosPossessionProofVerifier(LeiosPossessionProofVerifier verifier) {
    this.leiosPopVerifier = verifier;
  }

  public void requireCertState() {
    this.certStateRequired = true;
  }

  public void setGovState(GovState govState) {
    this.govState = govState;
  }

  public void requireGovState() {
    this.govStateRequired = true;
  }

  public void setEpochOfSlot(java.util.function.LongUnaryOperator epochOfSlot) {
    this.epochOfSlot = epochOfSlot;
  }

  public void setTreasury(LedgerValidator.TreasuryView treasury) {
    this.treasury = treasury;
  }

  public void setDRepDelegations(LedgerValidator.DRepDelegationView drepDelegations) {
    this.drepDelegations = drepDelegations;
  }

  public void setDRepDelegatorIndex(LedgerValidator.DRepDelegatorIndex drepDelegatorIndex) {
    this.drepDelegatorIndex = drepDelegatorIndex;
  }

  public void pinDRepRegistrations(CertState.DRepRegistrations pinnedDRepRegistrations) {
    this.pinnedDRepRegistrations = pinnedDRepRegistrations;
  }

  public void setHardForkBase(LedgerValidator.HardForkBase hardForkBase) {
    this.hardForkBase = hardForkBase;
  }

  /**
   * NDC-3/NDC-4: the enacted roots and guardrails the GOV prev-action and guardrails rules judge
   * against (see {@link LedgerValidator.EnactedGovView}); null leaves them judging less.
   */
  public void setEnactedGovView(LedgerValidator.EnactedGovView enactedGovView) {
    this.enactedGovView = enactedGovView;
  }

  /**
   * NDC-3: the slot an admission-path GOV rule is judged at ({@code VotingOnExpiredGovAction} needs
   * its epoch). Negative leaves it unknown, and the rule unjudged.
   */
  public void setAdmissionSlot(long admissionSlot) {
    this.admissionSlot = admissionSlot;
  }

  public void enforceRegistrationRules() {
    this.enforceRegistrationRules = true;
  }

  /**
   * NDC-2: this validator judges a followed BLOCK (the Dijkstra hierarchy judge), not a transaction
   * on its way into the mempool. Script well-formedness ({@code MonitoredRule.SCRIPT_WELL_FORMED})
   * then follows that rule's block-path posture; admission (the default) enforces it. The name
   * predates 44aaf87ec, which graduated the posture to enforced by default: the rule is counted
   * only under its kill-switch {@code -Dcardano.bean.scriptWellFormed.blockEnforce=false}.
   */
  public void setWellFormedCountOnly(boolean wellFormedCountOnly) {
    this.wellFormedCountOnly = wellFormedCountOnly;
  }

  /**
   * Leios Gate B (a certified, followed EB closure): count {@code MonitoredRule.SCRIPT_WELL_FORMED}
   * and never enforce it, whatever {@code -Dcardano.bean.scriptWellFormed.blockEnforce} says. OWNER
   * DECISION 2026-11-09. Upstream folds a certified closure with {@code
   * ruleApplyTxValidation @"LEDGER" ValidateNone} (Shelley/Ledger/Leios.hs {@code
   * applyLeiosClosure}), so a bean-only verdict must never decide whether a certified closure
   * applies. Each Conway delegate built afterwards gets {@code setBlockEnforce(SCRIPT_WELL_FORMED,
   * false)}; the count-only route is kept (it is what {@link #setWellFormedCountOnly} selects). The
   * followed-block path and the hierarchy judge do not set this and keep the rule's configured
   * posture.
   */
  public void setWellFormedAlwaysCounted(boolean wellFormedAlwaysCounted) {
    this.wellFormedAlwaysCounted = wellFormedAlwaysCounted;
  }

  /** Times {@code rule} compared a value, summed over the delegates of this block-path judge. */
  public long monitoredJudged(MonitoredRule rule) {
    long sum = 0;
    for (LedgerValidator delegate : monitoredDelegates) {
      sum += delegate.monitoredJudged(rule);
    }
    return sum;
  }

  /** Divergences of {@code rule} counted instead of rejected, summed over the delegates. */
  public long monitoredDivergenceCount(MonitoredRule rule) {
    long sum = 0;
    for (LedgerValidator delegate : monitoredDelegates) {
      sum += delegate.monitoredDivergenceCount(rule);
    }
    return sum;
  }

  /** The count-mode messages of {@code rule}, over the delegates in the order they were built. */
  public List<String> monitoredDivergenceDetails(MonitoredRule rule) {
    List<String> out = new ArrayList<>();
    for (LedgerValidator delegate : monitoredDelegates) {
      out.addAll(delegate.monitoredDivergenceDetails(rule));
    }
    return out;
  }

  public void setScriptIntegrityEnforce(boolean enforce) {
    this.scriptIntegrityEnforce = enforce;
  }

  /**
   * Count {@link MonitoredRule#LEIOS_INVALID_ARM} instead of refusing. The block path ({@code
   * BlockHierarchyJudge}) is the only production caller. Admission and Gate B leave it unset and
   * the invalid-arm checks throw.
   */
  public void monitorInvalidArm() {
    this.monitorInvalidArm = true;
  }

  /**
   * Override the block-path posture for this validator. {@code true} refuses an invalid-arm
   * failure; {@code false} counts it. The process default is {@link
   * MonitoredRule#LEIOS_INVALID_ARM}'s property, which is off.
   */
  public void setInvalidArmEnforce(boolean enforce) {
    this.invalidArmEnforced = enforce;
  }

  /**
   * Judge a followed block. The fee and {@code ExUnitsTooBigUTxO} then use the top transaction's
   * own redeemers. {@code BlockHierarchyJudge} is the production caller. Admission and Gate B leave
   * it unset, so they still price {@code getTotalExUnits}.
   */
  public void setBlockPath(boolean blockPath) {
    this.blockPath = blockPath;
  }

  /**
   * Override {@link MonitoredRule#LEIOS_SUBTX_EXUNITS} for this validator. {@code true} refuses a
   * followed block whose W42 total would fail the fee or the ex-units cap. {@code false} counts
   * that failure. The process default is the rule's property, which is off. Admission ignores this
   * flag.
   */
  public void setSubtxExUnitsEnforce(boolean enforce) {
    this.subtxExUnitsEnforced = enforce;
  }

  /**
   * W42 totals counted on the block path while {@link #setBlockPath} is set and enforcement is off.
   */
  public long subtxExUnitsDivergences() {
    return subtxExUnitsDivergences;
  }

  /**
   * Invalid-arm failures counted while {@link #monitorInvalidArm()} is set and enforcement is off.
   */
  public long invalidArmDivergences() {
    return invalidArmDivergences;
  }

  /**
   * Fold what the delegates counted into {@code sink} (the leg's validator, whose counters {@code
   * BlockValidator} reads) and forget them, so a second call never counts twice: the count-first
   * {@code MonitoredRule}s from the per-level delegates plus this transaction's {@code
   * LEIOS_SUBTX_EXUNITS} and {@code LEIOS_INVALID_ARM} counts. {@code BlockHierarchyJudge} calls
   * this once per transaction, in a {@code finally}. {@code BlockValidator} absorbs the leg once.
   */
  public void foldMonitoredInto(LedgerValidator sink) {
    if (sink == null) {
      return;
    }
    for (MonitoredRule rule : MonitoredRule.values()) {
      sink.foldMonitored(
          rule,
          monitoredJudged(rule),
          monitoredDivergenceCount(rule),
          monitoredDivergenceDetails(rule));
    }
    monitoredDelegates.clear();
    sink.foldMonitored(
        MonitoredRule.LEIOS_INVALID_ARM,
        invalidArmJudged,
        invalidArmDivergences,
        invalidArmDetails);
    sink.foldMonitored(
        MonitoredRule.LEIOS_SUBTX_EXUNITS,
        subtxExUnitsJudged,
        subtxExUnitsDivergences,
        subtxExUnitsDetails);
    invalidArmJudged = 0;
    invalidArmDivergences = 0;
    invalidArmDetails.clear();
    subtxExUnitsJudged = 0;
    subtxExUnitsDivergences = 0;
    subtxExUnitsDetails.clear();
  }

  /**
   * Run one W42 invalid-arm check. A {@link ValidationException} is kept only when this validator
   * is monitoring and enforcement is off; every other caller, and an enforced block path, sees the
   * throw.
   */
  private void judgeInvalidArm(Runnable check) {
    if (!monitorInvalidArm || invalidArmEnforced) {
      check.run();
      return;
    }
    invalidArmJudged++;
    try {
      check.run();
    } catch (ValidationException violation) {
      invalidArmDivergences++;
      invalidArmDetails.add(violation.getMessage());
      LOG.log(
          System.Logger.Level.WARNING,
          "[ledger] ⚠ "
              + MonitoredRule.LEIOS_INVALID_ARM
              + " divergence: "
              + violation.getMessage()
              + " (monitor-only; -D"
              + MonitoredRule.LEIOS_INVALID_ARM.property()
              + "=true enforces)");
    }
  }

  /**
   * W42-5-R1. On the block path a W42 total that fails the fee or {@code ExUnitsTooBigUTxO} is
   * counted, unless the rule is enforced, in which case that total's own refusal is thrown. A
   * maximum-size failure is not this rule. Below W42 there is no separate total.
   */
  private void judgeSubTransactionExUnits(
      LedgerValidator parentValidator,
      Transaction parentConway,
      List<WitnessSet.Redeemer> totalExUnits,
      long size) {
    if (totalExUnits == null) {
      return;
    }
    subtxExUnitsJudged++;
    ValidationException violation =
        subTransactionExUnitsViolation(parentValidator, parentConway, totalExUnits, size);
    if (violation == null) {
      return;
    }
    if (subtxExUnitsEnforced) {
      throw violation;
    }
    subtxExUnitsDivergences++;
    subtxExUnitsDetails.add(violation.getMessage());
    LOG.log(
        System.Logger.Level.WARNING,
        "[ledger] ⚠ "
            + MonitoredRule.LEIOS_SUBTX_EXUNITS
            + " divergence: "
            + violation.getMessage()
            + " (monitor-only; -D"
            + MonitoredRule.LEIOS_SUBTX_EXUNITS.property()
            + "=true enforces)");
  }

  /** The fee failure, else the ex-units failure, of pricing {@code totalExUnits}. */
  private static ValidationException subTransactionExUnitsViolation(
      LedgerValidator parentValidator,
      Transaction parentConway,
      List<WitnessSet.Redeemer> totalExUnits,
      long size) {
    try {
      parentValidator.requireFeeAndSize(parentConway, totalExUnits, size);
    } catch (ValidationException fee) {
      if (fee.structuredError().orElse(null) instanceof ConwayApplyTxErr.FeeTooSmall) {
        return fee;
      }
    }
    try {
      parentValidator.requireExUnits(parentConway, totalExUnits);
    } catch (ValidationException units) {
      return units;
    }
    return null;
  }

  /**
   * A Conway delegate for one level, armed with the generation the DECODED BODY was read under.
   *
   * <p>Threading {@code prototype} rather than reading {@code LeiosPrototype.active()} here is the
   * gate: the withdrawal semantics then follow the transaction's own bytes, per transaction, so a
   * w35 or Conway transaction can never be judged by the w36 rule even in a process armed for w36.
   * It mirrors how the decoders themselves gate ({@code DijkstraTx} body keys 24/27, {@code
   * AccountBalanceIntervals.decode}).
   */
  private LedgerValidator conwayValidator(
      Map<Transaction.Input, UtxoEntry> resolved, LeiosPrototype prototype) {
    return conwayValidator(
        resolved, prototype, new LevelState(certState, govState, pinnedDRepRegistrations));
  }

  /**
   * {@link #conwayValidator(Map, LeiosPrototype)} judging one level of a hierarchy against {@code
   * state}: the certificate and governance state the earlier levels leave (T15, {@link
   * #levelStates}).
   */
  private LedgerValidator conwayValidator(
      Map<Transaction.Input, UtxoEntry> resolved, LeiosPrototype prototype, LevelState state) {
    GovState levelGov = state.gov();
    LedgerValidator validator =
        new LedgerValidator(
            resolved,
            pparams,
            networkId,
            id ->
                levelGov == null
                    ? Optional.empty()
                    : levelGov.proposal(id).map(Governance.ProposalProcedure::action));
    if (pinnedAccounts != null) {
      validator.pinAccounts(pinnedAccounts);
    } else {
      validator.setRewardAccounts(rewardAccounts);
    }
    validator.setCertState(state.certs());
    if (pqConfig != null) {
      validator.setPqConfig(pqConfig);
    }
    if (certStateRequired) {
      validator.requireCertState();
    }
    validator.setGovState(levelGov);
    if (govStateRequired) {
      validator.requireGovState();
    }
    validator.setPoolVrfKeyHashSource(poolVrfKeyHashSource); // WS47
    validator.setPoolBlsKeyHashSource(poolBlsKeyHashSource);
    validator.setEpochOfSlot(epochOfSlot);
    validator.setTreasury(treasury);
    validator.setTreasuryBlockPath(blockPath);
    validator.setDRepDelegations(drepDelegations);
    validator.setDRepDelegatorIndex(drepDelegatorIndex);
    validator.pinDRepRegistrations(state.dreps());
    validator.setHardForkBase(hardForkBase);
    validator.setEnactedGovView(enactedGovView);
    if (admissionSlot >= 0) {
      long slot = admissionSlot;
      validator.setAdmissionSlotSource(() -> slot);
    }
    if (enforceRegistrationRules) {
      validator.enforceRegistrationRules();
    }
    validator.setWithdrawalPrototype(prototype);
    validator.setWellFormedGeneration(prototype); // NDC-A12: DijkstraPhase2 evaluates with it
    validator.setForecastHorizon(forecastHorizon); // #6350: one horizon for every level
    // NDC-2: count-first on a followed block
    validator.setScriptWellFormedMonitored(wellFormedCountOnly);
    if (wellFormedAlwaysCounted) {
      // Gate B: counted, never enforced (owner decision 2026-11-09; upstream ValidateNone).
      validator.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, false);
    }
    // WS76 (F4): the Dijkstra era is exactly protocol 12 (Era.hs: ProtVerLow = ProtVerHigh = 12).
    // Unset, the delegate judged under the compiled-in 11 — a Conway major for a Dijkstra closure.
    validator.setProtocolMajor(DIJKSTRA_PROTOCOL_MAJOR);
    if (wellFormedCountOnly || blockPath) {
      monitoredDelegates.add(validator);
    }
    return validator;
  }

  /** The protocol major the Conway delegate of {@code prototype} judges under (WS76 F4). */
  int delegateProtocolMajor(LeiosPrototype prototype) {
    return conwayValidator(Map.of(), prototype).protocolMajor();
  }

  /**
   * The plutus release generation the delegate of {@code prototype} judges well-formedness under.
   */
  LeiosPrototype delegateWellFormedGeneration(LeiosPrototype prototype) {
    return conwayValidator(Map.of(), prototype).wellFormedGeneration();
  }

  /**
   * The certificate and governance state one level of a transaction is judged against. Either half
   * is {@code null} when this validator has none wired.
   */
  private record LevelState(CertState certs, GovState gov, CertState.DRepRegistrations dreps) {}

  /**
   * The state each level of a hierarchy is judged against (T15): entry {@code i} for sub level
   * {@code i}, and the last entry, after every sub level, for the parent. The first is the wired
   * state; each next one adds the certificates and the governance of one more sub level, in wire
   * order.
   *
   * <p>cardano-ledger {@code d93c6546} (the Leios testnet) runs the sub levels as a sequential
   * SUBLEDGERS fold ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedgers.hs:138-140}) in which each
   * SUBLEDGER applies its certificates — SUBCERTS, one SUBCERT per certificate in order, each a
   * DELEG, POOL or GOVCERT ({@code Rules/SubCerts.hs:141-143}, {@code Rules/SubCert.hs:186-204}) —
   * and then its proposals and votes (SUBGOV) to the state the previous one left ({@code
   * Rules/SubLedger.hs:261-301}). The parent's ENTITIES (its CERTS) and GOV start from that state:
   * {@code certStateAfterSubLedgers} and the proposals of {@code utxoStateAfterSubLedgers} ({@code
   * Rules/Ledger.hs:401-467}). The pin {@code a8202cd7f3} has the same lines. {@code
   * cardano-ledger-conway-1.22.1.0} runs the parent's Conway LEDGER on the state after SUBLEDGERS
   * ({@code Rules/Ledger.hs:421-424}), whose sub levels run SUBCERTS and SUBGOV in turn ({@code
   * Rules/SubLedger.hs:266-306}). Under {@code prototype-2026w35} every entry is the wired state:
   * that ledger ({@code f3104f00}) judges the parent against the state before the transaction
   * ({@code Rules/Ledger.hs:390}, {@code :414}), and bean refuses a w35 sub level that carries
   * certificates or governance ({@link #requireNoUnadjudicatedSubLevelEffects}).
   *
   * <p>The folds are the ones the rest of bean uses for one transaction: {@link
   * CertState#applyCertificates} as {@code LedgerValidator} and {@code LedgerHandleTxApplier} fold
   * an accepted transaction (and, like them, only with protocol parameters), and {@link
   * GovState#applyTx} keyed by the level's own id ({@code Rules/SubLedger.hs:277-283}: the {@code
   * GovEnv} of a sub level carries its own {@code txIdTxBody}).
   */
  private List<LevelState> levelStates(
      Transaction parentConway, List<Transaction> subConways, LeiosPrototype prototype) {
    List<LevelState> states = new ArrayList<>(subConways.size() + 1);
    CertState certs = certState;
    GovState gov = govState;
    CertState drepSeed = drepSeedForHierarchy(parentConway, subConways);
    CertState.DRepRegistrations runningDreps =
        drepSeed == null ? null : new CertState.DRepRegistrations(drepSeed);
    states.add(new LevelState(certs, gov, runningDreps == null ? null : runningDreps.copy()));
    for (int i = 0; i < subConways.size(); i++) {
      Transaction sub = subConways.get(i);
      if (!prototype.atLeast(LeiosPrototype.W42)) {
        states.add(new LevelState(certs, gov, runningDreps == null ? null : runningDreps.copy()));
        continue;
      }
      if (certs != null && pparams != null && !sub.certificates().isEmpty()) {
        certs =
            certs.applyCertificates(
                sub.certificates(), pparams.keyDeposit(), pparams.poolDeposit(), 0L);
      }
      if (gov != null && !sub.governance().isEmpty()) {
        gov = gov.applyTx(sub.txId(), sub.governance());
      }
      if (runningDreps != null) {
        runningDreps.applyValidated(sub);
      }
      states.add(new LevelState(certs, gov, runningDreps == null ? null : runningDreps.copy()));
    }
    return List.copyOf(states);
  }

  private CertState drepSeedForHierarchy(Transaction parentConway, List<Transaction> subConways) {
    if (pinnedDRepRegistrations == null) {
      return null;
    }
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> drepDeposits = new HashMap<>();
    for (com.zw3rk.bean.ledger.conway.Credential drep :
        LedgerValidator.drepCredentials(allLevels(parentConway, subConways))) {
      if (pinnedDRepRegistrations.isRegistered(drep)) {
        drepDeposits.put(drep, CertState.DEPOSIT_UNKNOWN);
      }
    }
    return new CertState(Map.of(), Map.of(), Map.of(), drepDeposits, Map.of());
  }

  private void requireState(Transaction tx) {
    requireState(tx, govState);
  }

  /** {@link #requireState(Transaction)} with the votes resolved in {@code levelGov} (T15). */
  private void requireState(Transaction tx, GovState levelGov) {
    if (certStateRequired
        && certState == null
        && (tx.certificates().poolRegistration() || !tx.governanceProposals().isEmpty())) {
      throw new ValidationException(
          "certificate-dependent transaction present but no certificate state is wired");
    }
    if (govStateRequired) {
      for (Map<Governance.GovActionId, Governance.Vote> votes : tx.governance().votes().values()) {
        for (Governance.GovActionId id : votes.keySet()) {
          if (levelGov == null || levelGov.proposal(id).isEmpty()) {
            throw new ValidationException("governance action does not exist");
          }
        }
      }
    }
  }

  /**
   * The Conway projection of {@code decoded} — the embedded transaction with its Dijkstra guards
   * folded in as witness obligations, exactly as {@link #validate} judges it.
   *
   * <p>Exposed so a pass driver can build its reward-account credential union ({@link
   * LedgerValidator#openAccountsPass}) over a closure it holds only as bytes, without duplicating
   * the guard-folding projection and risking a union that disagrees with what validation reads.
   */
  public static Transaction conwayProjection(DijkstraTx.DecodedTransaction decoded) {
    return withGuards(decoded.body());
  }

  /**
   * The Conway projection of every level of {@code decoded}: its sub-transactions in wire order,
   * then the top transaction ({@link #conwayProjection}). A pass driver builds its credential union
   * ({@link LedgerValidator#openAccountsPass}) over these, because from {@code prototype-2026w36}
   * on a sub level withdraws too (E16). Unlike {@link #conwayLevels} it refuses nothing: a union
   * that names an account too many costs a lookup, while the verdict stays with {@link #validate}.
   */
  public static List<Transaction> levelProjections(DijkstraTx.DecodedTransaction decoded) {
    List<SubTransaction> subs = decoded.body().subTransactionsDecoded().orElse(List.of());
    List<Transaction> levels = new ArrayList<>(subs.size() + 1);
    for (SubTransaction sub : subs) {
      levels.add(withGuards(sub.body()));
    }
    levels.add(withGuards(decoded.body()));
    return List.copyOf(levels);
  }

  /**
   * The <b>fold-ordered levels</b> of {@code decoded} — the D-series apply counterpart of {@link
   * #conwayProjection}, and the {@code ledger-dijkstra} half of the {@link TxLevelProjection} seam.
   * Sub levels first, in wire order, then the parent; a transaction with no {@code
   * sub_transactions} projects to exactly one level, itself.
   *
   * <p><b>Each level carries its own id.</b> {@link #withGuards} already rebuilds the Conway
   * transaction with {@code body.txId()} — Blake2b-256 over that body's own original bytes —
   * because the vkey witnesses of a level sign that id. Applied to {@code sub.body()} it therefore
   * yields exactly the id cardano-ledger keys a sub level's outputs under ({@code
   * Rules/SubUtxo.hs:268} → {@code Shelley/Rules/Utxo.hs:621} → {@code State/UTxO.hs:158} → {@code
   * Core.hs:656}: {@code txouts} hashes the level's own annotated body, never the parent's).
   * Sub-level {@code GovActionId}s key under the same id ({@code Rules/SubLedger.hs:270}), which
   * falls out for free because {@code LedgerState.applyTransaction} keys them off {@code
   * tx.txId()}.
   *
   * <p><b>Only the parent is fee-bearing</b> ({@code Shelley/Rules/Utxo.hs:602}, {@code
   * updateUTxOStateNoFees}); a {@code sub_transaction_body} cannot carry key 2 at all, so this is
   * stated rather than inferred from a zero.
   *
   * <p><b>A sub-level withdrawal is folded from {@code prototype-2026w36} on, and refused before
   * it.</b> The Leios testnet's ledger ({@code d93c6546}) takes it from the account in SUBENTITIES
   * ({@code Rules/SubEntities.hs:264}, {@code applyWithdrawals}) before the next level runs, so the
   * level carries it and a fold site's per-level {@code LedgerState.applyTransaction} takes it in
   * the same order (E16). The w35 ledger ({@code f3104f00}) admits it when delegated to a DRep
   * ({@code Rules/SubLedger.hs:257}) and never takes it from the account, so a w35 hierarchy that
   * carries one is refused exactly as {@code requireNoUncheckedWithdrawals} refuses it on the
   * decide side ({@code #204}, {@code Regression_204_subtx_withdrawal_fails_closed}). The refusal
   * reaches a fold site as the same counted, quarantining drop an undecodable body already takes —
   * loud, never a silent partial apply.
   *
   * <p><b>Sub-level certificates (key 4) and governance (keys 19/20) are folded from {@code
   * prototype-2026w36} on, and refused before it</b> (T15). The Leios testnet's ledger ({@code
   * d93c6546}), the pin {@code a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0} all carry a
   * sub level's certificate and governance state into the next level and into the parent: each
   * SUBLEDGER runs SUBCERTS (DELEG/POOL/GOVCERT, {@code Rules/SubCert.hs:186-204}) and SUBGOV on
   * the state the previous one left ({@code Rules/SubLedgers.hs:138-140}, {@code
   * Rules/SubLedger.hs:261-301}), and ENTITIES and GOV of the parent start from {@code
   * certStateAfterSubLedgers} and the proposals after SUBLEDGERS ({@code Rules/Ledger.hs:401-467};
   * the relays: {@code Rules/Ledger.hs:421-424}, {@code Rules/SubLedger.hs:266-306}). So the level
   * carries them and a fold site applies them level by level, in this order. The w35 ledger ({@code
   * f3104f00}) discards a valid parent's sub-level certificate state ({@code Rules/Ledger.hs:390},
   * {@code :414}, {@code :455}), which bean does not fold, so a w35 hierarchy that carries one is
   * refused here as {@link #requireNoUnadjudicatedSubLevelEffects} describes, and by {@link
   * #validate} too (X42). A <em>parent</em>-level certificate or governance action folds in every
   * generation.
   */
  /**
   * The per-level witness-check pairs for {@code decoded}, in fold order (sub levels in wire
   * order, then the parent) — the exact {@code (transaction, witness set)} pairs {@link
   * #validate(DijkstraTx.DecodedTransaction, long)} verifies vkey witnesses against, built from
   * the same level projections and the same typed witness sets.
   *
   * <p>This is the vote-time parallel pre-verify's input: witness verification is pure (a
   * signature over the level's own id), so verifying these pairs ahead of the sequential fold —
   * via {@link Witnessing#preverifyBatch} — and handing the memo to the fold via {@link
   * Witnessing#withPreverified} skips only redundant Ed25519 crypto. The fold's own checks still
   * run per transaction, in order, so the first failure reported is exactly the sequential run's.
   *
   * <p>A transaction carrying a witness-set novelty the typed decoder defers throws here, exactly
   * as validation would; a pre-verify caller must treat that as "no pre-verify for this
   * transaction" and let the sequential fold report it.
   */
  public static List<Witnessing.TxWitnesses> vkeyWitnessPairs(
      DijkstraTx.DecodedTransaction decoded) {
    List<SubTransaction> subs = decoded.body().subTransactionsDecoded().orElse(List.of());
    List<TxLevelProjection.TxLevel> levels =
        conwayLevels(decoded.rawBody(), decoded.body(), subs);
    List<Witnessing.TxWitnesses> out = new ArrayList<>(levels.size());
    for (int i = 0; i < subs.size(); i++) {
      out.add(
          new Witnessing.TxWitnesses(
              levels.get(i).tx(), requireTypedSubWitnessSet(subs.get(i))));
    }
    out.add(
        new Witnessing.TxWitnesses(
            levels.get(levels.size() - 1).tx(), requireTypedWitnessSet(decoded)));
    return List.copyOf(out);
  }

  public static List<TxLevelProjection.TxLevel> conwayLevels(
      DijkstraTx.DecodedTransaction decoded) {
    return conwayLevels(
        decoded.rawBody(),
        decoded.body(),
        decoded.body().subTransactionsDecoded().orElse(List.of()));
  }

  /**
   * {@link #conwayLevels(DijkstraTx.DecodedTransaction)} over an already-decoded sub-transaction
   * list: admission hands the list {@link DijkstraTxLevels} decoded back instead of re-reading (and
   * re-decoding) it off the body.
   */
  public static List<TxLevelProjection.TxLevel> conwayLevels(
      DijkstraTx.DecodedTransaction decoded, List<SubTransaction> subs) {
    return conwayLevels(decoded.rawBody(), decoded.body(), subs);
  }

  /**
   * {@link #conwayLevels(DijkstraTx.DecodedTransaction)} over a body the caller holds only as bytes
   * plus its decode — the shape {@link DijkstraTxLevels} needs, since a fold site is handed a
   * transaction <em>body</em>, not a whole transaction. {@code rawParentBody} must be the very
   * bytes {@code parent} was decoded from: it is what the parent level's id is the hash of, and
   * what its raw outputs are read back from.
   */
  static List<TxLevelProjection.TxLevel> conwayLevels(
      byte[] rawParentBody, DijkstraTransaction parent) {
    return conwayLevels(rawParentBody, parent, parent.subTransactionsDecoded().orElse(List.of()));
  }

  /**
   * {@link #conwayLevels(byte[], DijkstraTransaction)} over an already-decoded sub-transaction
   * list.
   */
  static List<TxLevelProjection.TxLevel> conwayLevels(
      byte[] rawParentBody, DijkstraTransaction parent, List<SubTransaction> subs) {
    List<TxLevelProjection.TxLevel> levels = new ArrayList<>(subs.size() + 1);
    for (SubTransaction sub : subs) {
      Transaction subConway = withGuards(sub.body());
      if (!parent.prototype().atLeast(LeiosPrototype.W42)) {
        // E16: from w36 on a sub level's withdrawal is folded, and taken from its account.
        requireNoUncheckedWithdrawals(subConway, "sub-transaction");
        // T15: from w36 on a sub level's certificates and governance are folded too.
        requireNoUnadjudicatedSubLevelEffects(sub.rawBody());
      }
      levels.add(
          new TxLevelProjection.TxLevel(
              sub.body().txId(),
              sub.rawBody(),
              subConway,
              ConwayTx.rawOutputs(sub.rawBody()),
              false));
    }
    levels.add(
        new TxLevelProjection.TxLevel(
            parent.txId(),
            rawParentBody,
            withGuards(parent),
            ConwayTx.rawOutputs(rawParentBody),
            true));
    return List.copyOf(levels);
  }

  /**
   * {@link #validate(DijkstraTx.DecodedTransaction, long)} with <b>no slot context</b> — the bare
   * unit-test path, which cannot run the validity-interval rule because it has no "now".
   *
   * <p>Every production caller has a slot and must pass it; there is exactly one production
   * construction site of this validator ({@code node-app}'s {@code LedgerHandleTxApplier}), and it
   * has carried a slot since it was written. This overload stays for the ~40 fixture callers that
   * judge a transaction with no notion of time.
   */
  public void validate(DijkstraTx.DecodedTransaction decoded) {
    validate(decoded, SLOT_UNKNOWN);
  }

  /**
   * A negative slot means "no slot context" for {@link LedgerValidator#requireValidityInterval},
   * which is then a no-op. Production never passes it.
   */
  private static final long SLOT_UNKNOWN = -1L;

  /**
   * Validate a decoded Dijkstra transaction's Conway-shaped phase-1 rules against the view, as of
   * {@code slot}. Throws {@link ValidationException} on the first failure (UTXO / UTXOW /
   * conservation / fee / network / governance) and returns normally when the transaction is phase-1
   * valid. Rejects a transaction carrying a deferred Dijkstra-only feature (assert-absent — see the
   * class Javadoc).
   *
   * <p><b>{@code slot} is the ledger environment's slot</b> — the instant the validity-interval
   * rule is judged against, at <em>every</em> level of the transaction. cardano-ledger {@code
   * 1587f21a} runs {@code Allegra.validateOutsideValidityIntervalUTxO slot txBody} as the first
   * check of both {@code Dijkstra/Rules/Utxo.hs} {@code dijkstraUtxoTransition} (:374) and {@code
   * Dijkstra/Rules/SubUtxo.hs} {@code dijkstraSubUtxoTransition} (:232), each reading the one slot
   * of its environment ({@code UtxoEnv slot …} / {@code SubUtxoEnv slot …}); the same is true at
   * the older {@code 9edd1c66} pin (SubUtxo.hs:238), so this is not generation-dependent and is not
   * gated on {@link com.zw3rk.bean.ledger.conway.LeiosPrototype}. A negative {@code slot} means
   * "unknown" and makes the rule a no-op — see {@link #validate(DijkstraTx.DecodedTransaction)}.
   */
  public void validate(DijkstraTx.DecodedTransaction decoded, long slot) {
    validate(decoded, slot, decoded.valid());
  }

  /**
   * {@link #validate(DijkstraTx.DecodedTransaction, long)} for a transaction the chain marks {@code
   * phase2Valid} (a block transaction's {@code is_valid}).
   *
   * <p>LF4 (rc-2026w41 step 7b): cardano-ledger {@code 505fa722} judges both value-conservation
   * checks of UTXO, the aggregate and the legacy-mode one, only for a phase-2-valid transaction
   * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:369-387}: {@code when (tx
   * ^. isPhase2ValidTxL == Phase2Valid)}). The w36 line ({@code d93c6546}, {@code :360-378}), the
   * pin ({@code a8202cd7f3}, {@code :402-423}) and the relays ({@code
   * cardano-ledger-conway-1.22.1.0}, {@code :280-285}) judge them on both arms. So under {@link
   * LeiosPrototype#W42} or later a chain-invalid hierarchy is not held to conservation, and every
   * earlier generation is judged as before. The flag gates only the hierarchy's conservation: a
   * single-level chain-invalid transaction is judged on {@link LedgerValidator}'s block path, whose
   * invalid arm consumes the collateral alone.
   */
  public void validate(DijkstraTx.DecodedTransaction decoded, long slot, boolean phase2Valid) {
    validate(decoded, slot, phase2Valid, null);
  }

  /**
   * As {@link #validate(DijkstraTx.DecodedTransaction, long, boolean)}, over an already-decoded
   * sub-transaction list: admission hands the list {@link DijkstraTxAdmission} decoded back (via
   * the shared {@code WitnessCache}) instead of re-reading — and re-decoding — it off the body in
   * phase 1. A {@code null} list falls back to decoding from the body, exactly as before. Every
   * existing signature stays compatible.
   */
  public void validate(
      DijkstraTx.DecodedTransaction decoded,
      long slot,
      boolean phase2Valid,
      List<SubTransaction> subs) {
    DijkstraTransaction body = decoded.body();
    // One memo per body for the pass: every Dijkstra-only decode below shares it instead of
    // re-decoding its raw CBOR per rule.
    DecodedLevelFields fields = new DecodedLevelFields(body);
    validateDirectDepositsAndIntervals(fields, phase2Valid);
    WitnessSet witnessSet = requireTypedWitnessSet(decoded);
    // D-AUX: UTXOW's auxiliary_data_hash binding. Dijkstra's own UTXOW reaches Shelley's rule
    // verbatim — `runTestOnSignal $ Shelley.validateMetadata pp stAnnTx`
    // (cardano-ledger a8202cd7f3,
    // eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:297)
    // — so the binding is part of every Dijkstra transaction's phase-1, not only the mempool's.
    // The metadatum size bound (Metadata.hs `checkSizes = dv > natVersion @2`) is version-gated,
    // but Dijkstra's protocol major is far above 2, so it binds unconditionally in this era.
    //
    // Ordered AFTER the deferral gates (assert-absent novelties, requireTypedWitnessSet) on
    // purpose: a deferral is "bean cannot judge this shape at all" and must keep precedence over a
    // rule verdict, so a novel transaction still reports the novelty rather than a rule failure.
    LedgerValidator.requireAuxiliaryData(
        decoded.rawBody(), decoded.rawAuxiliaryData(), DIJKSTRA_PROTOCOL_MAJOR);
    // P17: the top-level body's own required_top_level_guards (key 24, admitted at this level under
    // prototype-2026w36). UTXOW judges that map on the top transaction whether or not it carries
    // sub-transactions (Utxow.hs:317 at a8202cd7f3). The datum rule needs the provided-scripts
    // map, which is computed per branch below (single-level here, hierarchy-wide in
    // validateWithSubTransactions), so the top-level body is judged there — and each
    // sub-transaction body's map in the sub loop.

    // Fold the Dijkstra guards (body key 14) into the embedded Conway transaction as witness
    // obligations, then reuse Conway's UTXOW unchanged. The Conway txId on the embedded transaction
    // is over a Dijkstra-stripped re-projection of the body and is NOT the real id (DijkstraTx), so
    // we also restore the authoritative Dijkstra txId here — the vkey witnesses sign over THAT id.
    Transaction conway = fields.guarded().conway();

    // No sub-transactions: the aggregate is just this single transaction, so reuse the full Conway
    // single-level path unchanged (conservation + min-UTxO + network + governance + apply). This
    // keeps every existing Conway-shaped-Dijkstra behaviour (and the increment-2 guards path)
    // exact.
    if (body.subTransactions().isEmpty()) {
      // P7: the top transaction's own key 24 (prototype-2026w36) names guards it must carry too.
      requireRequiredTopLevelGuardsAreGuards(fields, List.of());
      Map<Transaction.Input, UtxoEntry> resolved = resolveInputs(conway);
      // The V4 scripts of the one witness set, parsed once and reused by every rule below.
      List<WitnessSet.PlutusScript> v4Scripts =
          DijkstraWitnessSet.plutusV4Scripts(decoded.rawWitnessSet(), body.prototype());
      // Both script maps below are only read when a rule needs them: the integrity rule needs the
      // Plutus map only when it runs (enforced with parameters), and the guard-datum rule needs
      // either map only when key 24 is present. Otherwise both walks are skipped.
      boolean hasTopLevelGuards =
          fields.requiredTopLevelGuards().map(g -> !g.entries().isEmpty()).orElse(false);
      boolean needScriptMaps = (scriptIntegrityEnforce && pparams != null) || hasTopLevelGuards;
      Map<String, WitnessSet.PlutusScript.Language> providedPlutusScripts =
          needScriptMaps
              ? dijkstraProvidedPlutusScripts(
                  body.prototype(),
                  conway,
                  witnessSet,
                  v4Scripts,
                  resolved,
                  List.of(),
                  List.of(),
                  List.of(),
                  resolved)
              : Map.of();
      requireLevelScriptIntegrity(
          conway, decoded.rawBody(), decoded.rawWitnessSet(), resolved, providedPlutusScripts);
      // PLT5-8: the single-level hierarchy provides exactly its own scripts.
      if (hasTopLevelGuards) {
        validateRequiredTopLevelGuardDatums(
            fields,
            true,
            LedgerValidator.providedNativeScripts(conway, witnessSet, resolved).keySet(),
            providedPlutusScripts.keySet());
      }
      if (!phase2Valid) {
        // Z-DJINVALID: in cardano-ledger (Dijkstra/Rules/Ledger.hs:400-467), ENTITIES (withdrawals,
        // CERTS, direct deposits), GOV, and account/cert/gov state folds are gated on `tx ^.
        // isPhase2ValidTxL == Phase2Valid`. Only UTXOW (which transitions through UTXO and UTXOS)
        // runs unconditionally. Under W42, validateAllRefScriptSize and the treasury check also
        // run on this arm (W42-6, Ledger.hs:315-330 at :397); below W42 they stay gated.
        LedgerValidator conwayValidator = conwayValidator(resolved, body.prototype());
        conwayValidator.setNativeScriptMemo(new NativeScriptMemo());
        conwayValidator.setPhase2Valid(false); // owners of a pool need not sign (Utxow.hs:527)
        List<com.zw3rk.bean.ledger.conway.Credential> orderedGuards =
            fields.guarded().orderedGuards();
        conwayValidator.setGuards(fields.guarded().guardSet()); // T14
        conwayValidator.setPlutusV4WitnessScripts(v4Scripts);
        // PLT-3: the plan stays enforced on guarded levels; it now covers GUARD needs.
        conwayValidator.setOrderedGuards(orderedGuards);
        conwayValidator.requireValidityInterval(conway, slot);
        requireOutsideForecast(conway, witnessSet); // #6350
        // One reference-script walk for this arm, reused by the fee rule and the cap judgment.
        long refScriptsBytes = conwayValidator.referenceScriptsSize(conway);
        conwayValidator.requireFeeAndSize(
            conway, witnessSet, canonicalStandaloneSize(decoded), refScriptsBytes);
        conwayValidator.requireInputsAndWitnesses(
            withoutCertificateDepositChecks(conway), witnessSet);
        requireLevelAdmissionRules(
            conwayValidator,
            conway,
            witnessSet,
            true,
            certState,
            slot,
            false,
            body.prototype(),
            null);
        if (witnessSet.redeemers().isEmpty()) {
          // PLT3-6: upstream dijkstraUtxoTransition runs validateBadInputsUTxO over allInputs
          // (spend ∪ collateral ∪ reference) unconditionally (Utxo.hs:354-360), but
          // requireCollateralRules is gated on redeemers. With none, resolve collateral inputs
          // directly so a nonexistent collateral input fails with BadInputsUTxO (L-COLW).
          conwayValidator.requireCollateralInputsResolve(conway);
        }
        if (body.prototype().atLeast(LeiosPrototype.W42)) {
          // The caps above measure the stripped transaction, which is DJINVALID-1 below W42.
          // W42 still judges the real inputs (txNonDistinctRefScriptsSize). A single level has
          // no batch sum; the hierarchy path adds that check once, over every level.
          judgeInvalidArm(
              () -> conwayValidator.requireRefScriptsWithinCap(refScriptsBytes, conway));
        }
        if (!body.prototype().atLeast(LeiosPrototype.W42)) {
          requireAggregateConservation(conway, List.of(), Set.of(), false, resolved);
        }
        return;
      }
      requireState(conway);
      requireLeiosKeyRegistrations(conway);
      requirePoolBlsKeyPossession(body.prototype(), conway, decoded.rawBody()); // LF4: POOL tag 7
      LedgerValidator conwayValidator = conwayValidator(resolved, body.prototype());
      conwayValidator.setNativeScriptMemo(new NativeScriptMemo());
      List<com.zw3rk.bean.ledger.conway.Credential> orderedGuards =
          fields.guarded().orderedGuards();
      conwayValidator.setGuards(fields.guarded().guardSet()); // T14
      // J4: the PlutusV4 witness scripts of key 8 (rc-2026w41; none before), for TX-10.
      conwayValidator.setPlutusV4WitnessScripts(v4Scripts);
      // PLT-3: the plan stays enforced on guarded levels; it now covers GUARD needs.
      conwayValidator.setOrderedGuards(orderedGuards);
      // NDC-5 O1 (00055-00057): LEDGER's validateAllRefScriptSize (Dijkstra Ledger.hs:423,
      // Phase2Valid
      // arm only, which is this arm) precedes every UTXO rule, so an over-cap transaction is
      // reported as RefScriptsSizeTooBig and not as the fee shortfall it also causes.
      // applyTransaction below repeats it (one walk over the reference inputs). The Phase2Invalid
      // arm above is deliberately left alone: upstream runs no cap there. Measured once here and
      // reused by the cap, fee and apply rules below (one walk over the reference inputs).
      long refScriptsBytes = conwayValidator.referenceScriptsSize(conway);
      conwayValidator.requireRefScriptSizeCap(conway, refScriptsBytes);
      // UTXO Sum 2 — inInterval (SlotOf Γ) (ValidIntervalOf tx). Ahead of the fee rule, as
      // dijkstraUtxoTransition runs it (Utxo.hs:374, before validateFeeTooSmallUTxO at :396).
      // applyTransaction below never runs it: its only caller with a slot is the BLOCK path
      // (applyBlockTransaction), which Dijkstra does not use.
      conwayValidator.requireValidityInterval(conway, slot);
      requireOutsideForecast(conway, witnessSet); // #6350
      // L-FEE-DJ: the three-argument form, so declared execution units are priced (txscriptfee).
      // Upstream prices totExUnits of this transaction's own redeemers (getConwayMinFeeTx).
      conwayValidator.requireFeeAndSize(
          conway, witnessSet, canonicalStandaloneSize(decoded), refScriptsBytes);
      conwayValidator.requirePoolRetirementEpoch(conway, slot);
      // #204: Dijkstra reuses Conway's rule set verbatim, including the withdrawal drain rule, so
      // it
      // needs the same live account state. Absent, the validator fails closed on a withdrawal-
      // bearing transaction rather than admitting one whose withdrawal may be short. Inside a pass
      // the pinned overlay wins: it carries the pass's single instant PLUS the drains and
      // registrations of the closure transactions already applied, which a fresh per-transaction
      // resolution cannot (two closure transactions would each see the original balance and both
      // look like complete drains).
      //
      // Q20, Q22: ahead of applyTransaction, which folds an accepted transaction into the pass
      // overlay.
      requireNoPointerInCollateralReturn(conway);
      requireDirectDepositAccounts(conway, List.of());
      // PLT5-9: the single level's own key 26/27 against its pre-effect accounts.
      requireAccountBalanceIntervals(fields, List.of(), conway, List.of());
      conwayValidator.applyTransaction(conway, witnessSet, refScriptsBytes);
      return;
    }

    validateWithSubTransactions(decoded, conway, witnessSet, slot, phase2Valid, subs);
  }

  /**
   * The size the min-fee and {@code maxTxSize} rules are charged against — the ledger's {@code
   * toCBORForSizeComputation} (Alonzo {@code Tx.hs}):
   *
   * <pre>{@code encodeListLen 3 <> encCBOR body <> encCBOR wits
   *                         <> encodeNullStrictMaybe encCBOR auxData}</pre>
   *
   * a <b>fixed 3-element</b> {@code [body, wits, aux/null]}, reconstructed byte-exactly from the
   * preserved component bytes. This is the <em>same</em> convention (and the same construction) as
   * bean-Conway's {@code ConwayBlockBody.BlockTransaction#size()}, whose javadoc states it: the
   * size base <b>excludes</b> the deprecated {@code is_valid} and <b>always</b> carries the
   * auxiliary slot (CBOR {@code null} when there is none).
   *
   * <p>So a transaction submitted in the 4-element mempool form ({@code [body, wits, true, aux]})
   * is charged one byte <em>less</em> than its own wire length, and both arities of the same
   * transaction are charged identically — which is the reference behaviour, not a discount:
   * upstream computes the size from {@code toCBORForSizeComputation} precisely so the deprecated
   * flag cannot move the fee. (A Dijkstra block-form transaction is the 3-element shape, so for it
   * the base is the wire length.) Pinned by {@code
   * DijkstraStrictDecodeTest#bothMempoolArityFormsAreChargedTheSameSizeBase}.
   */
  private static long canonicalStandaloneSize(DijkstraTx.DecodedTransaction decoded) {
    // A fixed 3-element [body, wits, aux/null]: the 1-byte array head, the verbatim component
    // bytes, and a 1-byte null when there is no auxiliary data — no writer or copy is needed.
    byte[] aux = decoded.rawAuxiliaryData();
    return 1L
        + decoded.rawBody().length
        + decoded.rawWitnessSet().length
        + (aux == null ? 1L : aux.length);
  }

  /**
   * #204: refuse a withdrawal on the sub-transaction path, where the drain rule cannot yet be
   * evaluated. See the call site for why this is a refusal rather than a silent skip. Since E16 it
   * runs for {@code prototype-2026w35} only: from w36 on {@link #requireHierarchyWithdrawals}
   * judges a sub level's withdrawal as the Leios testnet's ledger does.
   *
   * <p><b>BEAN-AR-20260818-28 — where to start when implementing this.</b> The semantics are NOT
   * unspecified upstream, which is worth recording because the refusal reads as if they were. At
   * bean's pinned cardano-ledger rev {@code 9edd1c66} the Dijkstra era carries a full
   * sub-transaction rule family — {@code Rules/SubLedger.hs}, {@code SubLedgers.hs}, {@code
   * SubUtxo.hs}, {@code SubUtxow.hs}, {@code SubCerts.hs}, {@code SubDeleg.hs}, {@code
   * SubGovCert.hs} — and {@code Rules/Ledger.hs} defines the drain failures directly ({@code
   * DijkstraIncompleteWithdrawals}, {@code DijkstraWithdrawalsMissingAccounts}) alongside {@code
   * DijkstraSubLedgersFailure}. The parent/sub ordering this refusal is missing is exactly what
   * {@code SUBLEDGERS} sequences.
   *
   * <p>It stays a refusal because porting that family is a feature, not a patch, and the failure
   * directions are asymmetric: refusing costs a network-valid EB a body-only fold (bounded
   * liveness, MONITOR by default), while an ordering implemented from a guess would ADMIT
   * withdrawals unchecked — precisely the defect class #204 exists to close. Narrowing it the way
   * BEAN-AR-20260818-29 narrowed the pool-registration carve-out is not available either: a
   * sub-transaction's certificates can deregister the very account a parent withdrawal drains, so
   * even the parent-only case is undecidable without the ordering.
   *
   * <p><b>Marker — a second rule becomes live the day this refusal lifts.</b> cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:265-294} (invoked :400), adds
   * {@code validateBatchWithdrawals}: the total withdrawn from an account across the parent AND
   * every sub-transaction must not exceed that account's ORIGINAL balance ({@code
   * WithdrawalsExceedAccountBalance}, unregistered treated as 0). For a sub-free transaction it is
   * implied by either ENTITIES branch, and while sub-level withdrawals are refused it can never
   * bind — so it is deliberately not implemented here. It is a genuinely independent rule once
   * sub-level withdrawals are admitted, and the {@code prototype-2026w36} relaxation of the
   * per-level amount test makes it the only thing bounding the aggregate.
   */
  private static void requireNoUncheckedWithdrawals(Transaction tx, String level) {
    if (!tx.withdrawalEntries().isEmpty()) {
      throw new ValidationException(
          "withdrawal on a Dijkstra "
              + level
              + " with sub-transactions: the drain rule's parent/sub ordering is not implemented,"
              + " so this cannot be validated and is refused rather than admitted unchecked"
              + " (#204)");
    }
  }

  /** {@code certificates} — the sub-level body key this projection refuses. */
  private static final int SUB_BODY_KEY_CERTIFICATES = 4;

  /** {@code voting_procedures} — the sub-level body key this projection refuses. */
  private static final int SUB_BODY_KEY_VOTING_PROCEDURES = 19;

  /** {@code proposal_procedures} — the sub-level body key this projection refuses. */
  private static final int SUB_BODY_KEY_PROPOSAL_PROCEDURES = 20;

  /**
   * <b>Refuse a {@code prototype-2026w35} sub level that carries certificates (key 4) or governance
   * (keys 19/20)</b> — the same fail-closed move {@link #requireNoUncheckedWithdrawals} makes for a
   * w35 sub-level withdrawal: {@link #conwayLevels} throws, the fold site counts the hierarchy into
   * the σ census and quarantines forging, and nothing is applied in part. {@link #validate} makes
   * the same refusal before it folds the transaction into a pass overlay (X42), so the two agree.
   *
   * <p><b>Why w35 only.</b> The ledger the w35 generation ran ({@code f3104f00}) threads the sub
   * levels' certificate state through SUBLEDGERS but discards it on a valid parent: {@code
   * Rules/Ledger.hs:390} reads the ORIGINAL {@code certState}, {@code :414} seeds the parent's
   * CERTS from it and {@code :455} returns {@code certStateAfterCERTS}. bean does not fold that
   * discard. From {@code prototype-2026w36} on — the Leios testnet's ledger {@code d93c6546}, the
   * pin {@code a8202cd7f3} and {@code cardano-ledger-conway-1.22.1.0} alike — the sub levels' state
   * is APPLIED: ENTITIES and GOV of the parent start from {@code certStateAfterSubLedgers} ({@code
   * Rules/Ledger.hs:401-467} at both {@code d93c6546} and the pin; the relays run the parent's
   * Conway LEDGER on the state after SUBLEDGERS, {@code Rules/Ledger.hs:421-424}), and bean folds
   * it level by level (T15: {@link #validateWithSubTransactions}, {@code LedgerHandleTxApplier},
   * and the fold sites behind {@link TxLevelProjection}).
   *
   * <p><b>Presence, not content.</b> The keys are read straight off the sub body's top-level map,
   * exactly as {@code DijkstraTx.decodeBody} enforces the sub level's fee/collateral asymmetry "by
   * PRESENCE". An empty {@code certificates} set is still a refusal. A body this scan cannot walk
   * throws too, which is the same refusal by a different route.
   */
  private static void requireNoUnadjudicatedSubLevelEffects(byte[] rawSubBody) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawSubBody));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    long i = 0;
    while (indefinite ? !r.tryReadBreak() : i < n) {
      i++;
      long key = r.readUInt();
      if (key == SUB_BODY_KEY_CERTIFICATES
          || key == SUB_BODY_KEY_VOTING_PROCEDURES
          || key == SUB_BODY_KEY_PROPOSAL_PROCEDURES) {
        throw new ValidationException(
            "certificates/governance (body key "
                + key
                + ") on a prototype-2026w35 Dijkstra sub-transaction: that generation discards a"
                + " valid parent's sub-level certificate state, which bean does not fold, so the"
                + " hierarchy is refused rather than folded wrongly (#204)");
      }
      r.skipValue();
    }
  }

  /**
   * Validate a parent transaction carrying {@code sub_transactions} (body key 23) with the Dijkstra
   * cross-level <b>aggregation</b> (cardano-ledger {@code Dijkstra/UTxO.hs}):
   *
   * <ul>
   *   <li><b>per-level UTXO + UTXOW</b> — the parent and <em>each</em> sub-transaction is itself
   *       phase-1-checked (its inputs exist in the same UTxO view, every vkey witness valid over
   *       <em>that level's own</em> body id, every key-locked input / guard witnessed, every native
   *       script satisfied). Reused verbatim from Conway via {@link
   *       LedgerValidator#requireInputsAndWitnesses} — the witnessing rule is per level ({@code
   *       getDijkstraScriptsNeeded} unions per body), with each level's native scripts evaluated
   *       from the scripts the whole hierarchy provides, and the missing/extraneous-script equality
   *       judged once over every level (A19, {@link
   *       LedgerValidator#requireHierarchyScriptWitnesses});
   *   <li><b>aggregate value conservation</b> — {@code consumed == produced} where consumed sums
   *       every level's resolved inputs + withdrawals + refunds ({@code getConsumedDijkstraValue =
   *       txBodyConsumedValue ⊕ Σ sub_tx consumed}) and produced sums every level's outputs +
   *       deposits + donation + governance deposits <em>plus the single parent fee</em> ({@code
   *       dijkstraProducedValue = conwayProducedValue ⊕ Σ dijkstraSubTxProducedValue}, the latter
   *       fee-free). Native-asset conservation is the aggregate {@code Σ out − Σ in == Σ mint}.
   * </ul>
   *
   * <p>A sub-transaction's witnesses sign its own {@code sub_transaction_body} id, so each level is
   * validated against its own id (its guards are folded the same way as the parent's). The view is
   * read-only throughout — this validator only decides; applying the aggregate UTxO change is the
   * cross-module D-series increment.
   */
  private void validateWithSubTransactions(
      DijkstraTx.DecodedTransaction decoded,
      Transaction parentConway,
      WitnessSet parentWits,
      long slot,
      boolean phase2Valid,
      List<SubTransaction> subsOrNull) {
    DijkstraTransaction parent = decoded.body();
    // Admission already decoded this list and seeded it into the shared WitnessCache: reuse it
    // instead of re-decoding the sub hierarchy in phase 1.
    List<SubTransaction> subs =
        subsOrNull != null ? subsOrNull : parent.subTransactionsDecoded().orElseThrow();
    // One memo per level for the pass: every Dijkstra-only decode below shares it instead of
    // re-decoding its raw CBOR per rule.
    DecodedLevelFields parentFields = new DecodedLevelFields(parent);
    List<DecodedLevelFields> subFields = new ArrayList<>(subs.size());
    for (SubTransaction sub : subs) {
      subFields.add(new DecodedLevelFields(sub.body()));
    }

    // #204: this hierarchical path runs requireInputsAndWitnesses PER LEVEL and aggregates
    // conservation itself — it never reaches Conway's applyTransaction, and so never reaches the
    // withdrawal drain rule on its own. It therefore has to invoke that rule explicitly, which is
    // what the parent line below does.
    //
    // BEAN-AR-20260818-28: this used to refuse BOTH levels, on the grounds that the upstream
    // ordering for nested withdrawals was "not something bean has pinned down yet". It is pinned
    // now, and the PARENT's withdrawal is checked rather than refused. cardano-ledger
    // 9edd1c664054803348e5f9edfa13529e4e844284,
    // eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs `dijkstraLedgerTransition`:
    // sub-transactions run FIRST, via a sequential SUBLEDGERS fold (:374-387), but the parent's
    // drain rule is evaluated against
    //
    //     let LedgerState _ certState = ledgerState     -- :390, the ORIGINAL pre-SUBLEDGERS state
    //         accounts = certState ^. certDStateL . accountsL                            -- :403
    //     Shelley.testIncompleteAndMissingWithdrawals accounts withdrawals               -- :408
    //
    // i.e. the accounts as of the START of the hierarchy, NOT certStateAfterSubLedgers. So the
    // parent needs no overlay of its own SUB-transactions' effects — the pre-hierarchy instant this
    // validator is pinned to IS the upstream input.
    //
    // BEAN-AR-20260819-19 (the residual of the above): that is the INTRA-transaction question only.
    // ACROSS transactions the parent's drain very much is sequenced — upstream carries it into the
    // state the next transaction meets:
    //
    //     & certDStateL . accountsL %~ drainAccounts withdrawals   -- :417, feeds CERTS
    //     pure $ LedgerState utxoStateFinal certStateAfterCERTS    -- :455, the LEDGER result
    //
    // so this path must fold the parent's effects into the pinned pass overlay once every rule has
    // passed, exactly as the single-level path does inside Conway's applyTransaction. See the
    // recordAccountEffects call at the end of this method; without it two closure transactions each
    // drain the same account and both pass, and an ENFORCE fold accepts a chain-invalid EB.
    //
    // Sub-transaction withdrawals need the sequenced state, because each SUBLEDGER sees the state
    // left by the preceding one: requireHierarchyWithdrawals (w36 on) threads it level by level.
    //
    // The parent's MODE is computed over an ASYMMETRIC pair of sets, and getting either half wrong
    // is a consensus defect in one direction or the other:
    //
    //   scriptsNeeded  is PER BODY — getDijkstraScriptsNeeded does not recurse into
    //     sub-transactions (Dijkstra/UTxO.hs:187-197 at 1587f21a7d1306dc590c2749a5c66232ef66aad0),
    //     so the needed set is the parent's own (its spends, mint, WITHDRAWAL accounts, certs,
    //     votes, proposals).
    //   scriptsProvided is RECURSIVE — getDijkstraScriptsProvided for a TopTx unions
    //     getBabbageScriptsProvided over the top transaction AND every sub-transaction
    //     (UTxO.hs:166-185; Dijkstra.hs:128-130 says so outright), each contributing its witness
    //     scripts and the reference scripts on its referenceInputs ∪ inputs.
    //
    // So a V1-V3 script the PARENT needs but that is supplied only at SUB level still makes the top
    // transaction legacy. Judging the parent on a parent-only provided set is a legacy-mode FALSE
    // NEGATIVE: bean would apply declared <= balance to a transaction the network judges by exact
    // drain, and then fold, vote for and possibly forge it — silently. Failing closed to exact
    // drain whenever sub-transactions exist is not the answer either; that falsely rejects the
    // network-valid non-legacy hierarchy partial withdrawal. The provided set is therefore actually
    // computed over the hierarchy, against the parent's needed set.
    //
    // E16: from prototype-2026w36 on a sub-transaction may withdraw too, and the levels are judged
    // in order against one account state — requireHierarchyWithdrawals. prototype-2026w35 (ledger
    // f3104f00) admits a sub-level withdrawal when delegated to a DRep (Rules/SubLedger.hs:257) and
    // never takes it from the account, so under w35 a sub-level withdrawal stays refused.
    // Per-level UTXO + UTXOW for the parent (without single-tx conservation — that is aggregated).
    // Reference inputs are resolved too (the witness deferral reads them); collateral is absent in
    // Dijkstra sub-tx hierarchies but the parent may carry it, so resolve it as Conway does.
    // Resolved once here, ahead of the withdrawal rules, so requireHierarchyWithdrawals reuses
    // these projections instead of re-running withGuards, resolveInputs and providedScriptsOf.
    Map<Transaction.Input, UtxoEntry> parentResolved = resolveInputs(parentConway);
    // T15: each level is judged against the certificate and governance state the earlier levels
    // leave, sub levels in wire order and then the parent (levelStates). The last entry is the
    // parent's: SUBLEDGERS runs first (cardano-ledger d93c6546 Rules/Ledger.hs:401-467).
    List<Transaction> subLevels = new ArrayList<>(subs.size());
    for (DecodedLevelFields sub : subFields) {
      subLevels.add(sub.guarded().conway());
    }
    // A19: the scripts the whole hierarchy provides, which every level's native scripts are
    // evaluated from, and the inputs of every level, which the one missing/extraneous-script test
    // below resolves. Each sub-transaction's witness set is typed here, ahead of the per-level
    // rules: a deferred novelty keeps its precedence over a rule verdict.
    List<WitnessSet> subWitnessSets = new ArrayList<>(subs.size());
    List<Map<Transaction.Input, UtxoEntry>> subResolvedList = new ArrayList<>(subs.size());
    Map<Transaction.Input, UtxoEntry> hierarchyResolved = new HashMap<>(parentResolved);
    Map<String, NativeScript> hierarchyScripts =
        new HashMap<>(
            LedgerValidator.providedNativeScripts(parentConway, parentWits, parentResolved));
    // One native-script memo for the whole hierarchy: a script shared by the parent and its
    // sub-transactions (320 sub-txs locking on one large script, say) is evaluated once per
    // projected context across every level, in both the witness rule and the script-purpose
    // plan, instead of once per level per need. See NativeScriptMemo (ledger-conway).
    NativeScriptMemo hierarchyNativeScriptMemo = new NativeScriptMemo();
    for (int i = 0; i < subs.size(); i++) {
      SubTransaction sub = subs.get(i);
      WitnessSet subWits = requireTypedSubWitnessSet(sub);
      Transaction subConway = subLevels.get(i);
      Map<Transaction.Input, UtxoEntry> subResolved = resolveInputs(subConway);
      subResolvedList.add(subResolved);
      hierarchyResolved.putAll(subResolved);
      LedgerValidator.providedNativeScripts(subConway, subWits, subResolved)
          .forEach(hierarchyScripts::putIfAbsent);
      subWitnessSets.add(subWits);
    }
    // R5-S1-019: each sub-transaction's share of the recursive provided set, resolved once here
    // and reused by the withdrawal, legacy-mode and conservation rules below — never re-resolved
    // or re-projected per rule.
    List<LedgerValidator.ProvidedScripts> subProvided =
        providedScriptsOf(subLevels, subWitnessSets, subResolvedList);
    if (phase2Valid) {
      if (parent.prototype().atLeast(LeiosPrototype.W42)) {
        requireHierarchyWithdrawals(
            parentConway, parentWits, subLevels, parentResolved, subProvided, parent.prototype());
      } else {
        // The pre-W42 withdrawal rule short-circuits to EXACT_DRAIN before consulting the
        // provided set, so the shared list reads the same verdict the per-branch projection
        // did; the validator is built from the same resolved inputs the per-level path uses.
        LedgerValidator parentDrainValidator = conwayValidator(parentResolved, parent.prototype());
        parentDrainValidator.requireWithdrawals(
            parentConway,
            parentDrainValidator.withdrawalRuleFor(parentConway, parentWits, subProvided));
        for (int j = 0; j < subFields.size(); j++) {
          requireNoUncheckedWithdrawals(subFields.get(j).guarded().conway(), "sub-transaction");
        }
      }
    }

    List<LevelState> levelStates = levelStates(parentConway, subLevels, parent.prototype());
    LevelState parentState = levelStates.get(subs.size());
    if (phase2Valid) {
      requireState(parentConway, parentState.gov());
    }
    // The V4 scripts of every witness set, parsed once and reused by every rule below.
    List<WitnessSet.PlutusScript> parentV4 =
        DijkstraWitnessSet.plutusV4Scripts(decoded.rawWitnessSet(), parent.prototype());
    List<List<WitnessSet.PlutusScript>> subV4 = new ArrayList<>(subs.size());
    for (SubTransaction sub : subs) {
      subV4.add(DijkstraWitnessSet.plutusV4Scripts(sub.rawWitnessSet(), parent.prototype()));
    }
    Map<String, WitnessSet.PlutusScript.Language> providedPlutusScripts =
        dijkstraProvidedPlutusScripts(
            parent.prototype(),
            parentConway,
            parentWits,
            parentV4,
            parentResolved,
            subLevels,
            subWitnessSets,
            subV4,
            hierarchyResolved);
    requireLevelScriptIntegrity(
        parentConway,
        decoded.rawBody(),
        decoded.rawWitnessSet(),
        parentResolved,
        providedPlutusScripts);
    // PLT5-8: the parent's own key 24 against the hierarchy-wide provided sets.
    validateRequiredTopLevelGuardDatums(
        parentFields, true, hierarchyScripts.keySet(), providedPlutusScripts.keySet());
    LedgerValidator parentValidator =
        conwayValidator(parentResolved, parent.prototype(), parentState);
    List<com.zw3rk.bean.ledger.conway.Credential> orderedGuards =
        parentFields.guarded().orderedGuards();
    parentValidator.setGuards(parentFields.guarded().guardSet()); // T14
    parentValidator.setNativeScriptMemo(hierarchyNativeScriptMemo);
    parentValidator.setHierarchyScripts(hierarchyScripts);
    // PLT-3: the plan stays enforced on guarded levels; it now covers GUARD needs.
    parentValidator.setOrderedGuards(orderedGuards);
    parentValidator.setPhase2Valid(phase2Valid);
    // NDC-2: the parent's PlutusV4 witness scripts are scripts of its UTXOW (well-formedness only;
    // the hierarchy's TX-10 rules are not given them here).
    parentValidator.setPlutusV4ScriptsForWellFormedness(parentV4);
    // Utxow.hs:277 (the aggregate missing / extraneous test) precedes :301 (well-formedness): the
    // top transaction's own test runs after requireHierarchyScriptWitnesses below.
    parentValidator.setScriptWellFormedDeferred(true);
    // UTXO Sum 2 at the top level, ahead of the fee rule exactly as dijkstraUtxoTransition orders
    // them (Utxo.hs:374 then :396). Each sub level gets its own, below.
    parentValidator.requireValidityInterval(parentConway, slot);
    requireOutsideForecast(parentConway, parentWits); // #6350
    // L-FEE-DJ: below W42 totExUnits is the parent's own redeemers (getConwayMinFeeTx, Tx.hs:217).
    // At W42 it is the top plus every sub-transaction (9df9f98c getTotalExUnits,
    // Dijkstra/Tx.hs:417-422). The fee runs before ExUnitsTooBigUTxO. A sub level carries no fee
    // and SubUtxo runs neither rule, so the sub loop below does not price or cap units.
    // W42-5-R1 (D2): a followed block prices and caps the top's own redeemers and counts
    // LEIOS_SUBTX_EXUNITS when the W42 total would fail. Admission and the forge leave blockPath
    // unset and still refuse on the total.
    List<WitnessSet.Redeemer> totalExUnits =
        parent.prototype().atLeast(LeiosPrototype.W42)
            ? DijkstraExUnits.total(parent.prototype(), parentWits, subWitnessSets)
            : null;
    long txSize = canonicalStandaloneSize(decoded);
    List<WitnessSet.Redeemer> pricedExUnits = blockPath ? null : totalExUnits;
    if (blockPath) {
      judgeSubTransactionExUnits(parentValidator, parentConway, totalExUnits, txSize);
    }
    if (pricedExUnits == null) {
      parentValidator.requireFeeAndSize(parentConway, parentWits, txSize);
    } else {
      parentValidator.requireFeeAndSize(parentConway, pricedExUnits, txSize);
    }
    // LF4 (rc-2026w41): in non-legacy mode the top transaction's supplemental datums may also name
    // its sub-transactions' datum hashes (UTxO.hs:201, 213-230 and Rules/Utxow.hs:282-285 at
    // 505fa722); in legacy mode UTXOW drops the sub-transactions first, which is the w36 rule.
    if (parent.prototype().atLeast(LeiosPrototype.W42)
        && !LedgerValidator.plutusLegacyMode(
            parentConway, parentWits, parentResolved, subProvided)) {
      parentValidator.setHierarchySupplementalDatumHashes(
          subSupplementalDatumHashes(subLevels, subResolvedList));
    }
    parentValidator.requireInputsAndWitnesses(
        phase2Valid ? parentConway : withoutCertificateDepositChecks(parentConway), parentWits);
    // A-HIGH-11: requireInputsAndWitnesses is UTXO+UTXOW only — its own javadoc scopes itself away
    // from "the size/min-UTxO/network admission rules", which live in applyTransaction and which
    // this
    // path never reaches. Without the call below, attaching ANY sub-transaction turned the parent's
    // min-UTxO / maxValueSize / network-id rules off, so a parent that was rejected standalone was
    // accepted the moment it carried key 23. Run them here, for the parent AND for every sub level.
    requireLevelAdmissionRules(
        parentValidator,
        parentConway,
        parentWits,
        true,
        parentState.certs(),
        slot,
        phase2Valid,
        parent.prototype(),
        pricedExUnits);
    if (phase2Valid) {
      requirePoolBlsKeyPossession(parent.prototype(), parentConway, decoded.rawBody()); // LF4
    }
    // N18, the gate of the pin and of the Leios testnet's ledger: validateBatchCollateral asks the
    // top transaction for collateral when it or any of its sub-transactions has redeemers
    // (Utxo.hs:297-315 at a8202cd7f3, :270-278 at d93c6546). The top transaction's own redeemers
    // are judged inside the call above.
    // One scan over the already-decoded sub witness sets (not two re-typing passes over the
    // subs): any redeemer on any level means collateral rules, none anywhere means the
    // collateral-input resolve fallback.
    boolean anyRedeemers = !parentWits.redeemers().isEmpty();
    if (!anyRedeemers) {
      for (WitnessSet subWits : subWitnessSets) {
        if (!subWits.redeemers().isEmpty()) {
          anyRedeemers = true;
          break;
        }
      }
    }
    if (anyRedeemers) {
      parentValidator.requireCollateralRules(parentConway);
    } else {
      // PLT3-6: no level carries redeemers, so requireCollateralRules runs nowhere; upstream
      // still scans the top transaction's collateral against the UTxO (Utxo.hs:354-360).
      parentValidator.requireCollateralInputsResolve(parentConway);
    }
    // RUL-81: batchNonDistinctRefScriptsSize — the parent's txNonDistinctRefScriptsSize plus each
    // sub level's, every level measured against the ORIGINAL UTxO (Dijkstra/UTxO.hs:262-275).
    long batchRefScriptsSize = parentValidator.referenceScriptsSize(parentConway);

    // Per-level UTXO + UTXOW for each sub-transaction, against the SAME read-only view. Each sub-tx
    // is folded with its own guards and validated against its own body id; a sub-tx witness novelty
    // Conway cannot type (guarding redeemer / Plutus V4) is deferred with an explicit reason.
    List<Transaction> subConways = new ArrayList<>(subs.size());
    for (int i = 0; i < subs.size(); i++) {
      SubTransaction sub = subs.get(i);
      // a sub-tx body's 25/26 are validated per level (network check + structural interval),
      // exactly like the top-level body (cardano-ledger applies these rules to every level)
      validateDirectDepositsAndIntervals(subFields.get(i), phase2Valid);
      // a sub-tx body's 24 (required_top_level_guards) gets the SubMalformedGuardDatums subset:
      // key-hash credentials need no state, script credentials the hierarchy-wide provided sets.
      validateRequiredTopLevelGuardDatums(
          subFields.get(i), false, hierarchyScripts.keySet(), providedPlutusScripts.keySet());
      WitnessSet subWits = subWitnessSets.get(i);
      Transaction subConway = subLevels.get(i);
      LevelState subState = levelStates.get(i);
      if (phase2Valid) {
        requireState(subConway, subState.gov());
      }
      Map<Transaction.Input, UtxoEntry> subResolved = subResolvedList.get(i);
      requireLevelScriptIntegrity(
          subConway, sub.rawBody(), sub.rawWitnessSet(), subResolved, providedPlutusScripts);
      LedgerValidator subValidator = conwayValidator(subResolved, parent.prototype(), subState);
      List<com.zw3rk.bean.ledger.conway.Credential> subOrderedGuards =
          subFields.get(i).guarded().orderedGuards();
      subValidator.setGuards(subFields.get(i).guarded().guardSet()); // T14: the level's own guards
      // J4/PLT6-1: the sub level's own key-8 PlutusV4 witness scripts, like the top level's.
      subValidator.setPlutusV4WitnessScripts(subV4.get(i));
      subValidator.setNativeScriptMemo(hierarchyNativeScriptMemo);
      subValidator.setHierarchyScripts(hierarchyScripts);
      // PLT-3: the plan stays enforced on guarded levels; it now covers GUARD needs.
      subValidator.setOrderedGuards(subOrderedGuards);
      subValidator.setPhase2Valid(phase2Valid);
      // NDC-2: SUBUTXOW judges the sub level's own witness scripts, V4 of key 8 included.
      subValidator.setPlutusV4ScriptsForWellFormedness(subV4.get(i));
      // SUBUTXO Sum 2 — dijkstraSubUtxoTransition's FIRST check (SubUtxo.hs:232 @ 1587f21a, :238 @
      // 9edd1c66): every sub level's own [invalid_before, invalid_hereafter) is judged against the
      // SAME environment slot as the parent's, and a violation is SubOutsideValidityIntervalUTxO.
      // A sub_transaction_body may carry keys 3 and 8 — only 2/13/16/17/23 are refused by presence
      // — so this is a reachable rule, not a vacuous one.
      subValidator.requireValidityInterval(subConway, slot);
      requireOutsideForecast(subConway, subWits); // #6350, SubUtxo level
      subValidator.requireInputsAndWitnesses(
          phase2Valid ? subConway : withoutCertificateDepositChecks(subConway), subWits);
      // P16: SUBUTXOW also binds a sub-transaction's auxiliary data to the auxiliary_data_hash of
      // its own body, as UTXOW binds the top transaction's (`runTestOnSignal $
      // Shelley.validateMetadata pp stAnnTx`, Rules/SubUtxow.hs:254-255 at a8202cd7f3 and :255 at
      // the Leios testnet's d93c6546, after the witness checks of :240-252).
      LedgerValidator.requireAuxiliaryData(
          sub.rawBody(), sub.rawAuxiliaryData(), DIJKSTRA_PROTOCOL_MAJOR);
      // The sub level's own share of the admission rules (SubUtxo.hs runs the output rules at every
      // level; the fee/size, ex-unit and collateral rules are the parent's alone — see below).
      requireLevelAdmissionRules(
          subValidator,
          subConway,
          subWits,
          false,
          subState.certs(),
          slot,
          phase2Valid,
          parent.prototype(),
          null);
      // LF4: SUBPOOL runs the same POOL rule, so a sub level's registration is judged too.
      if (phase2Valid) {
        requirePoolBlsKeyPossession(parent.prototype(), subConway, sub.rawBody());
      }
      batchRefScriptsSize += subValidator.referenceScriptsSize(subConway);
      subConways.add(subConway);
    }

    // A19: missing and extraneous scripts, judged once over every level on the top transaction's
    // UTXOW (cardano-ledger d93c6546 Rules/Utxow.hs:252-277; SUBUTXOW does not run them). After the
    // sub loop, as UTXOW runs after SUBLEDGERS.
    List<Transaction> scriptLevels = new ArrayList<>(subs.size() + 1);
    List<WitnessSet> scriptWitnessSets = new ArrayList<>(subs.size() + 1);
    scriptLevels.add(parentConway);
    scriptWitnessSets.add(parentWits);
    scriptLevels.addAll(subConways);
    scriptWitnessSets.addAll(subWitnessSets);
    // J4: with every level's PlutusV4 witness scripts of key 8 (rc-2026w41; none before).
    List<List<WitnessSet.PlutusScript>> scriptPlutusV4 = new ArrayList<>(subs.size() + 1);
    scriptPlutusV4.add(parentV4);
    scriptPlutusV4.addAll(subV4);
    LedgerValidator.requireHierarchyScriptWitnesses(
        scriptLevels, scriptWitnessSets, scriptPlutusV4, hierarchyResolved);
    parentValidator.requireDeferredScriptsWellFormed(parentConway, parentWits);

    // P7: MissingRequiredGuards, judged once on the top transaction's UTXOW over the parent's and
    // every sub-transaction's key 24. After the sub loop, as UTXOW runs after SUBLEDGERS.
    requireRequiredTopLevelGuardsAreGuards(parentFields, subFields);

    // RUL-81 — Dijkstra/Rules/Ledger.hs validateAllRefScriptSize (:315-330, run at :397): the whole
    // batch against the governed maxRefScriptSizePerTx (pparam 35), not one level against Conway's
    // constant. Reported against the parent, which is the transaction upstream judges.
    if (phase2Valid) {
      parentValidator.requireRefScriptsWithinCap(batchRefScriptsSize, parentConway);
    } else if (parent.prototype().atLeast(LeiosPrototype.W42)) {
      // W42-6: the same batch total, already summed above against the original UTxO, on the
      // invalid arm. Below W42 the cap stays gated on Phase2Valid (DJINVALID-1).
      long measuredBatch = batchRefScriptsSize;
      judgeInvalidArm(
          () -> parentValidator.requireRefScriptsWithinCap(measuredBatch, parentConway));
    }

    // Ordering semantics (CONFIRMED FORBIDDEN, M9.2 P1 — see the class Javadoc): the per-level
    // inputs-exist checks above already resolve every level against the SAME constant original
    // view,
    // reproducing SubUtxo.hs:252 (`validateBadInputsUTxO ORIGINALutxo (inputs ∪ refInputs)`) — a
    // sub-tx cannot spend a sibling's freshly-produced output (intra-parent chaining is rejected as
    // BadInputsUTxO). This second check reproduces SubUtxo.hs:253 + Utxo.hs:369-370
    // (`validateBadInputsUTxO (utxosUtxo utxos) inputs` — each spend checked against the WORKING
    // state after earlier levels applied, which removes a doubly-spent input): no input may be
    // spent
    // by more than one level, else bean would accept-what-the-node-rejects.
    // W4-C303-4: SUBUTXO updates the working UTxO only when the top transaction is Phase2Valid
    // (d93c6546 SubUtxo.hs:264-265), so cross-level double-spend binds on the valid arm only.
    if (phase2Valid) {
      requireNoCrossLevelDoubleSpend(parentConway, subConways);
    }

    // LF4: from rc-2026w41 on, both conservation checks bind on the phase-2-valid arm only
    // (Rules/Utxo.hs:369-387 at 505fa722); every earlier generation judges them on both arms.
    if (phase2Valid || !parent.prototype().atLeast(LeiosPrototype.W42)) {
      // Aggregate value conservation across the parent and every sub-transaction.
      requireAggregateConservation(
          parentConway, subConways, Set.of(), phase2Valid, hierarchyResolved);
      // Q6: in Plutus legacy mode the top transaction must also conserve on its own.
      requireLegacyModeConservation(
          parent.prototype(),
          parentConway,
          parentWits,
          parentResolved,
          subProvided,
          phase2Valid ? subConways : List.of(),
          phase2Valid);
    }
    // Q22: every level's direct deposits pay into accounts registered after its certificates.
    if (phase2Valid) {
      requireDirectDepositAccounts(parentConway, subConways);
      requireHierarchyStakeRegistrations(parentConway, subConways, parent.prototype());
      // PLT5-9: key-26 intervals per level against the accounts as the earlier levels leave them
      // (the top level against the current pre-effect accounts), key-27 against the original
      // pre-sub-transaction accounts.
      requireAccountBalanceIntervals(parentFields, subFields, parentConway, subConways);
    }
    // X42: the refusal conwayLevels makes of a w35 sub level's certificates or governance, made
    // here too, after every rule and before the fold below, so validate and the level projection
    // agree, and a hierarchy the closure applier would refuse there leaves nothing in the pass.
    if (!parent.prototype().atLeast(LeiosPrototype.W42)) {
      for (SubTransaction sub : subs) {
        requireNoUnadjudicatedSubLevelEffects(sub.rawBody());
      }
    }

    // BEAN-AR-20260819-19: every rule has passed, so this transaction is ACCEPTED — fold its
    // reward-account effects into the pass. Last, and only here, so a hierarchy rejected by any
    // rule above leaves no trace in the overlay (the same discipline as Conway's applyTransaction,
    // which folds after spendAndProduce). Every level, sub levels first in wire order and then the
    // parent, as SUBLEDGERS and then ENTITIES fold the accounts (d93c6546 Rules/Ledger.hs:402,
    // :431, ENTITIES seeded from certStateAfterSubLedgers): each level's withdrawals, then its
    // certificates, then its direct deposits (SUBENTITIES, Rules/SubEntities.hs:262-275): from w36
    // on, withdrawals (E16), registrations (T15) and deposits (E17). A w35 sub level's withdrawal,
    // certificates and governance are refused above, so of a w35 sub level only its deposits
    // remain, and a w35 projection carries none.
    if (phase2Valid) {
      if (pinnedAccounts != null) {
        for (Transaction subConway : subConways) {
          if (parent.prototype().atLeast(LeiosPrototype.W42)) {
            pinnedAccounts.applyValidated(subConway);
          } else {
            pinnedAccounts.applyWithdrawals(subConway);
            pinnedAccounts.applyDirectDeposits(subConway);
          }
        }
      }
      recordAccountEffects(parentConway);
      if (pinnedDRepRegistrations != null) {
        if (parent.prototype().atLeast(LeiosPrototype.W42)) {
          for (Transaction subConway : subConways) {
            pinnedDRepRegistrations.applyValidated(subConway);
          }
        }
        pinnedDRepRegistrations.applyValidated(parentConway);
      }
    }
  }

  /**
   * The withdrawal rules of a {@code prototype-2026w36} hierarchy (E16), as the Leios testnet's
   * ledger runs them (cardano-ledger {@code d93c6546}): the sub-transactions first, in order, then
   * the top transaction, all against the accounts as they stood before the transaction ({@code
   * originalAccounts}) and as the earlier levels leave them.
   *
   * <ul>
   *   <li><b>Each sub level</b> (SUBENTITIES, {@code Rules/SubEntities.hs:258-277}): every account
   *       it withdraws from is registered before the transaction ({@code
   *       SubWithdrawalAccountsMissingFromOriginal}) and now ({@code
   *       SubWithdrawalAccountsMissing}); the amount is then taken from the account ({@code
   *       applyWithdrawals}), the level's certificates register and deregister accounts (SUBCERTS,
   *       T15), and the level's direct deposits are paid in. "Now" is therefore the accounts as the
   *       earlier levels' withdrawals and certificates leave them, and so is the parent's.
   *   <li><b>The top level</b> (ENTITIES, {@code Rules/Entities.hs:286-301}): its accounts are
   *       registered now and, in Plutus legacy mode, each withdrawal drains its account as the sub
   *       levels leave it ({@code validateWithdrawalsAgainstCurrentAccounts}, {@code :387-406}).
   *       And per account, against the balance before the transaction: outside legacy mode the
   *       withdrawals of every level together, in legacy mode those of the sub levels, are at most
   *       that balance ({@code validateWithdrawalsAgainstOriginalAccounts}, {@code :341-385};
   *       {@code Withdrawals} sum on union, {@code Address.hs:984-985}).
   * </ul>
   *
   * A wrong-network withdrawal is refused at every level by {@link #requireLevelAdmissionRules}.
   * The accounts are the pinned pass overlay when there is one, else one lookup of every account
   * the hierarchy withdraws from; with neither wired a withdrawal-bearing hierarchy is refused, as
   * on every other path (#204). Nothing here changes the pass overlay: the levels' effects are
   * folded into it only once the whole transaction is accepted.
   *
   * <p>The pin {@code a8202cd7f3} keeps the batch rule in UTXO instead ({@code
   * validateBatchWithdrawals}, {@code Rules/Utxo.hs:265-289}); {@code d93c6546}'s head commit
   * reverted that. {@code cardano-ledger-conway-1.22.1.0} admits a sub-level withdrawal delegated
   * to a DRep and never takes it from the account. By the owner's ruling of 2026-10-14 the Dijkstra
   * era follows {@code d93c6546}.
   */
  private void requireHierarchyWithdrawals(
      Transaction parentConway,
      WitnessSet parentWits,
      List<Transaction> subLevels,
      Map<Transaction.Input, UtxoEntry> parentResolved,
      List<LedgerValidator.ProvidedScripts> subProvided,
      LeiosPrototype prototype) {
    boolean anyWithdrawal = !parentConway.withdrawalEntries().isEmpty();
    for (Transaction subConway : subLevels) {
      anyWithdrawal |= !subConway.withdrawalEntries().isEmpty();
    }
    if (!anyWithdrawal) {
      return;
    }
    RewardAccountView.AccountFacts original = originalAccounts(parentConway, subLevels);
    RewardAccountView.Overlay current = new RewardAccountView.Overlay(original);
    current.setWithdrawalPrototype(prototype);
    for (Transaction sub : subLevels) {
      requireSubLevelWithdrawalAccounts(sub, original, current, parentConway);
      // Withdrawals, then the level's certificates (SUBCERTS, T15), then its deposits: the
      // accounts the next level and the parent meet (Rules/SubEntities.hs:262-277).
      current.applyValidated(sub);
    }
    boolean legacy =
        !parentConway.withdrawalEntries().isEmpty()
            && LedgerValidator.plutusLegacyMode(
                parentConway, parentWits, parentResolved, subProvided);
    LedgerValidator.requireWithdrawals(
        parentConway,
        current,
        legacy
            ? (prototype.atLeast(LeiosPrototype.W51)
                ? LedgerValidator.WithdrawalRule.ZERO_OR_EXACT_DRAIN
                : LedgerValidator.WithdrawalRule.EXACT_DRAIN)
            : LedgerValidator.WithdrawalRule.UP_TO_BALANCE);
    List<Transaction> batch = new ArrayList<>(subLevels);
    if (!legacy) {
      batch.add(parentConway);
    }
    requireBatchWithinOriginalBalances(batch, original, parentConway);
  }

  /**
   * {@code DirectDepositAccountsMissing} (Q22): every direct deposit pays into an account that is
   * registered once its level's withdrawals and certificates have applied — the sub-transactions in
   * wire order, each against the accounts the earlier ones leave, then the top transaction.
   *
   * <p>cardano-ledger {@code d93c6546}: SUBENTITIES runs {@code
   * validateMissingAccountsInDirectDeposits directDeposits network accountsAfterSubCerts} after the
   * level's withdrawals and SUBCERTS ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubEntities.hs:264-275}), and ENTITIES the
   * same against {@code accountsAfterCerts} for the top transaction, seeded from {@code
   * certStateAfterSubLedgers} ({@code Rules/Entities.hs:297-308}, the rule at {@code :326-335},
   * {@code Rules/Ledger.hs:430-441}); it fails unless every deposit names a registered credential
   * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:337-353}). The pin {@code
   * a8202cd7f3} is the same, as {@code MissingAccountsInDirectDeposits} ({@code Entities.hs:301},
   * {@code :319-327}; {@code SubEntities.hs:274}). The w35 ledger {@code f3104f00} has no such
   * rule, and a w35 projection carries no deposits ({@link #appliedDirectDeposits}); the relays'
   * {@code cardano-ledger-conway-1.22.1.0} has no direct-deposit rule. By the owner's ruling of
   * 2026-10-14 the Dijkstra era follows {@code d93c6546}.
   *
   * <p>The accounts are the pinned pass overlay, whose union names every deposit's account ({@link
   * LedgerValidator#openAccountsPass}), else one lookup of the deposits' accounts. With neither
   * wired the rule is not judged, as bean's other account-membership rules (DELEG, GOVCERT) are not
   * on an unarmed validator; the ledger-bearing Gate B always wires the accounts. The scratch
   * overlay is discarded: the pass overlay receives the transaction's effects only once it is
   * accepted.
   */
  private void requireDirectDepositAccounts(
      Transaction parentConway, List<Transaction> subConways) {
    Set<com.zw3rk.bean.ledger.conway.Credential> credentials = new java.util.LinkedHashSet<>();
    for (Transaction level : allLevels(parentConway, subConways)) {
      for (Transaction.DirectDeposit deposit : level.directDeposits()) {
        com.zw3rk.bean.ledger.conway.Credential c =
            com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(deposit.rewardAccount());
        if (c != null) {
          credentials.add(c);
        }
      }
    }
    if (credentials.isEmpty()) {
      return;
    }
    RewardAccountView.AccountFacts base =
        pinnedAccounts != null
            ? pinnedAccounts
            : rewardAccounts != null ? rewardAccounts.lookup(credentials) : null;
    if (base == null) {
      return;
    }
    RewardAccountView.Overlay current = new RewardAccountView.Overlay(base);
    current.setWithdrawalPrototype(LeiosPrototype.W42);
    List<Transaction> inOrder = new ArrayList<>(subConways);
    inOrder.add(parentConway);
    for (Transaction level : inOrder) {
      // Withdrawals, then certificates, then the deposits; the deposits change no membership, so
      // membership after applyValidated is membership after the level's certificates.
      current.applyValidated(level);
      for (Transaction.DirectDeposit deposit : level.directDeposits()) {
        com.zw3rk.bean.ledger.conway.Credential c =
            com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(deposit.rewardAccount());
        if (c != null && !current.covers(c)) {
          throw new IllegalStateException(
              "reward-account snapshot does not cover an account paid a direct deposit by tx "
                  + idHex(parentConway.txId())
                  + " — the caller's credential union is incomplete");
        }
        if (c == null || !current.isRegistered(c)) {
          throw new ValidationException(
              "direct deposit into an unregistered reward account (DirectDepositAccountsMissing /"
                  + " MissingAccountsInDirectDeposits) in tx "
                  + idHex(parentConway.txId()));
        }
      }
    }
  }

  /**
   * PLT5-9: the account-balance bound (body key 26) and the starting bound (key 27). For every
   * level, in wire order, each interval's account must be registered and its balance must satisfy
   * the interval — each sub-transaction level against the accounts as the earlier levels leave them
   * (the level's own effects fold only after its intervals are judged), the top level against the
   * current pre-effect accounts, and the starting bound (key 27) against the original
   * pre-sub-transaction accounts. Key-26/27 credentials resolve like direct-deposit payees: a w35
   * credential key names the credential, a w36 reward-account key resolves through {@link
   * com.zw3rk.bean.ledger.conway.Addresses#rewardAccountCredential}.
   *
   * <p>Judged only when the account state is wired (a pass overlay or an explicit reward view), on
   * the phase-2-valid arm of a W42 hierarchy — matching {@link #requireDirectDepositAccounts}, so
   * bare structural unit tests without wired accounts stay untouched. Skipped entirely below W42
   * and whenever neither account source is wired.
   */
  private void requireAccountBalanceIntervals(
      DecodedLevelFields parent,
      List<DecodedLevelFields> subFields,
      Transaction parentConway,
      List<Transaction> subConways) {
    if (!parent.body().prototype().atLeast(LeiosPrototype.W42)) {
      return;
    }
    if (pinnedAccounts == null && rewardAccounts == null) {
      return;
    }
    Set<com.zw3rk.bean.ledger.conway.Credential> union = new java.util.LinkedHashSet<>();
    List<Optional<AccountBalanceIntervals>> subBounds = new ArrayList<>(subFields.size());
    for (DecodedLevelFields sub : subFields) {
      Optional<AccountBalanceIntervals> bounds = sub.accountBalanceIntervals();
      subBounds.add(bounds);
      bounds.ifPresent(b -> collectIntervalCredentials(b, union));
      sub.startingAccountBalanceIntervals().ifPresent(b -> collectIntervalCredentials(b, union));
    }
    Optional<AccountBalanceIntervals> parentBounds = parent.accountBalanceIntervals();
    Optional<AccountBalanceIntervals> parentStarting = parent.startingAccountBalanceIntervals();
    parentBounds.ifPresent(b -> collectIntervalCredentials(b, union));
    parentStarting.ifPresent(b -> collectIntervalCredentials(b, union));
    if (union.isEmpty()) {
      return;
    }
    RewardAccountView.AccountFacts base =
        pinnedAccounts != null ? pinnedAccounts : rewardAccounts.lookup(union);
    if (base == null) {
      return;
    }
    RewardAccountView.Overlay current = new RewardAccountView.Overlay(base);
    current.setWithdrawalPrototype(LeiosPrototype.W42);
    for (int i = 0; i < subFields.size(); i++) {
      checkIntervalBalances(subBounds.get(i), current, parentConway, "sub-tx");
      current.applyValidated(subConways.get(i));
    }
    checkIntervalBalances(parentBounds, current, parentConway, "tx");
    checkIntervalBalances(parentStarting, base, parentConway, "tx");
  }

  private static void collectIntervalCredentials(
      AccountBalanceIntervals intervals, Set<com.zw3rk.bean.ledger.conway.Credential> union) {
    for (AccountBalanceIntervals.Entry e : intervals.entries()) {
      com.zw3rk.bean.ledger.conway.Credential c = intervalCredential(e.account());
      if (c != null) {
        union.add(c);
      }
    }
  }

  private static com.zw3rk.bean.ledger.conway.Credential intervalCredential(
      AccountBalanceIntervals.Account account) {
    if (account instanceof AccountBalanceIntervals.CredentialKey key) {
      return key.credential();
    }
    if (account instanceof AccountBalanceIntervals.RewardAccountKey key) {
      return com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(key.address());
    }
    return null;
  }

  private void checkIntervalBalances(
      Optional<AccountBalanceIntervals> intervals,
      RewardAccountView.AccountFacts facts,
      Transaction parentConway,
      String level) {
    if (intervals.isEmpty()) {
      return;
    }
    for (AccountBalanceIntervals.Entry e : intervals.get().entries()) {
      com.zw3rk.bean.ledger.conway.Credential c = intervalCredential(e.account());
      if (c == null) {
        continue;
      }
      if (!facts.covers(c)) {
        // HC8: as for withdrawals and direct deposits, an account the pass never resolved is a
        // caller bug (an incomplete union), never an "unregistered" verdict.
        throw new IllegalStateException(
            "reward-account snapshot does not cover an account bound by account_balance_intervals"
                + " in tx "
                + idHex(parentConway.txId())
                + " — the caller's credential union is incomplete");
      }
      if (!facts.isRegistered(c)) {
        throw new ValidationException(
            "account_balance_intervals binds an unregistered account ("
                + level
                + " key 26/27) in"
                + " tx "
                + idHex(parentConway.txId()));
      }
      if (!facts.balanceKnown(c)) {
        // L2: membership is known, the amount is not (an epoch-crossing leg judged before the
        // reward payout is in the view). Abstain rather than judge a stand-in either way; the
        // view counted the account as not judged.
        continue;
      }
      long balance = facts.balanceOf(c);
      if (!e.interval().contains(balance)) {
        throw new ValidationException(
            "account_balance_intervals bound violated ("
                + level
                + " key 26/27): balance "
                + com.zw3rk.bean.ledger.conway.ValueConservation.u64(balance)
                + " outside "
                + e.interval()
                + " in tx "
                + idHex(parentConway.txId()));
      }
    }
  }

  /**
   * The accounts the hierarchy is judged against: the pinned pass overlay, else one lookup of every
   * account any level withdraws from. Refuses when neither is wired (#204).
   */
  private RewardAccountView.AccountFacts originalAccounts(
      Transaction parentConway, List<Transaction> subConways) {
    if (pinnedAccounts != null) {
      return pinnedAccounts;
    }
    if (rewardAccounts == null) {
      throw new ValidationException(
          "withdrawal present but no reward-account state is wired, so the drain rule cannot be"
              + " enforced — refusing to validate tx "
              + idHex(parentConway.txId())
              + " unchecked");
    }
    Set<com.zw3rk.bean.ledger.conway.Credential> union = new java.util.LinkedHashSet<>();
    for (Transaction level : allLevels(parentConway, subConways)) {
      for (Transaction.Withdrawal w : level.withdrawalEntries()) {
        com.zw3rk.bean.ledger.conway.Credential c =
            com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(w.rewardAccount());
        if (c != null) {
          union.add(c);
        }
      }
    }
    return rewardAccounts.lookup(union);
  }

  /**
   * SUBENTITIES' membership tests for one sub level: every account it withdraws from is registered
   * before the transaction and as the earlier levels leave it (cardano-ledger {@code d93c6546},
   * {@code Rules/SubEntities.hs:261-262}).
   */
  private static void requireSubLevelWithdrawalAccounts(
      Transaction sub,
      RewardAccountView.AccountFacts original,
      RewardAccountView.AccountFacts current,
      Transaction parentConway) {
    for (Transaction.Withdrawal w : sub.withdrawalEntries()) {
      com.zw3rk.bean.ledger.conway.Credential c =
          com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(w.rewardAccount());
      if (c != null && !original.covers(c)) {
        throw new IllegalStateException(
            "reward-account snapshot does not cover an account withdrawn from by a sub-transaction"
                + " of tx "
                + idHex(parentConway.txId())
                + " — the caller's credential union is incomplete");
      }
      if (c == null || !original.isRegistered(c) || !current.isRegistered(c)) {
        throw new ValidationException(
            "sub-transaction withdrawal from an unregistered reward account"
                + " (SubWithdrawalAccountsMissingFromOriginal / SubWithdrawalAccountsMissing) in"
                + " tx "
                + idHex(parentConway.txId()));
      }
    }
  }

  /**
   * ENTITIES' batch bound: per registered account, the withdrawals of {@code levels} together are
   * at most its balance before the transaction ({@code WithdrawalAmountsExceedingOriginalBalance},
   * cardano-ledger {@code d93c6546}, {@code Rules/Entities.hs:341-385}). Summed unbounded, as
   * {@code Coin} is; an account that is not registered before the transaction is rejected ({@code
   * WithdrawalAccountsMissingFromOriginal}, {@code Rules/Entities.hs:341-375}) even when a
   * sub-transaction registered it mid-batch.
   */
  private static void requireBatchWithinOriginalBalances(
      List<Transaction> levels, RewardAccountView.AccountFacts original, Transaction parentConway) {
    Map<com.zw3rk.bean.ledger.conway.Credential, BigInteger> sums = new java.util.LinkedHashMap<>();
    for (Transaction level : levels) {
      for (Transaction.Withdrawal w : level.withdrawalEntries()) {
        com.zw3rk.bean.ledger.conway.Credential c =
            com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(w.rewardAccount());
        if (c != null) {
          sums.merge(c, ValueConservation.u64(w.coin()), BigInteger::add);
        }
      }
    }
    for (Map.Entry<com.zw3rk.bean.ledger.conway.Credential, BigInteger> e : sums.entrySet()) {
      if (!original.isRegistered(e.getKey())) {
        throw new ValidationException(
            "withdrawal from an unregistered reward account (WithdrawalAccountsMissingFromOriginal)"
                + " in tx "
                + idHex(parentConway.txId()));
      }
      BigInteger balance = ValueConservation.u64(original.balanceOf(e.getKey()));
      if (e.getValue().compareTo(balance) > 0) {
        throw new ValidationException(
            "the withdrawals of the hierarchy from "
                + e.getKey()
                + " total "
                + e.getValue()
                + ", more than its balance "
                + balance
                + " before the transaction (WithdrawalAmountsExceedingOriginalBalance) in tx "
                + idHex(parentConway.txId()));
      }
    }
  }

  /**
   * Fold an accepted hierarchy's reward-account effects into the pinned pass overlay, so the next
   * transaction in the pass is judged against the state it will actually meet on-chain. A no-op
   * outside a pass — there each admission resolves live state for itself and there is nothing to
   * sequence.
   *
   * <p>Called from the hierarchical path only. The single-level path reaches Conway's {@code
   * applyTransaction}, which does exactly this itself ({@code
   * LedgerValidator.recordAccountEffects}) on the same pinned {@link RewardAccountView.Overlay}
   * instance — this validator hands that instance to every Conway validator it builds — so folding
   * here as well would double-count.
   *
   * <p>Deliberately invoked by the validator rather than by the pass driver: a driver that forgets
   * costs a self-invalidated EB, which is the same "a construction site forgot to wire it" bypass
   * class #204 already had to close once (BEAN-AR-20260819-19).
   */
  private void recordAccountEffects(Transaction tx) {
    if (pinnedAccounts != null) {
      pinnedAccounts.applyValidated(tx);
    }
  }

  /**
   * Each sub-transaction's share of upstream's recursive {@code getScriptsProvided} over
   * already-resolved levels: the sub-transaction bodies projected once ({@code subLevels}) with
   * their typed witness sets and resolved inputs, so a judged hierarchy never resolves the same
   * level twice. The witness sets are the required typed ones, which coincide with the judged ones
   * wherever this runs (a novelty would already have thrown).
   */
  private List<LedgerValidator.ProvidedScripts> providedScriptsOf(
      List<Transaction> subLevels,
      List<WitnessSet> subWitnessSets,
      List<Map<Transaction.Input, UtxoEntry>> subResolvedList) {
    List<LedgerValidator.ProvidedScripts> levels = new ArrayList<>(subLevels.size());
    for (int i = 0; i < subLevels.size(); i++) {
      Transaction subConway = subLevels.get(i);
      levels.add(
          new LedgerValidator.ProvidedScripts(
              subWitnessSets.get(i), subConway.readInputs(), subResolvedList.get(i)));
    }
    return List.copyOf(levels);
  }

  /**
   * {@code ValueNotConservedInLegacyMode} (Q6): a top transaction in Plutus legacy mode conserves
   * value <em>on its own</em>, with its sub-transactions cleared, as well as in the aggregate.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:411-423} (the revision the Leios
   * testnet runs, {@code d93c6546}, has it at {@code :374}):
   *
   * <pre>{@code
   * {- legacyMode ≡ true → consumedLegacy ≡ producedLegacy -}
   * when (stAnnTx ^. plutusLegacyModeStAnnTxG) $
   *   runTest $ first (fmap ValueNotConservedInLegacyMode) $
   *     validateValueNotConservedUTxO pp originalUtxo postSubsPState
   *       (txBody & subTransactionsTxBodyL .~ mempty)
   * }</pre>
   *
   * A Plutus V1-V3 script cannot see sub-transactions, so what it authorises is the top transaction
   * as it reads it; without this a legacy script's transaction could pay out more than its own
   * inputs hold while a sub-transaction made up the difference.
   *
   * <p>The mode is {@link LedgerValidator#plutusLegacyMode} over the parent's needed scripts and
   * the whole hierarchy's provided ones, the predicate the withdrawal rule already uses; it exists
   * from {@code prototype-2026w36} only.
   *
   * <p>The parent-only balance is {@link #requireAggregateConservation(Transaction, List, Set,
   * boolean, Map)} over the parent with no sub-transaction. Its pool deposits are priced against
   * the pool set <em>the sub-transactions leave</em> ({@code postSubsPState}; {@code :412-415}: "if
   * a sub-transaction registered a pool, then the top-transaction must not add to the produced
   * value if it registers the same pool, since it will count as a re-registration"), where the
   * aggregate is priced against the set before the transaction (C12). Without the registered-pool
   * set or the deposit it takes the same carve-out as the aggregate.
   */
  private void requireLegacyModeConservation(
      LeiosPrototype prototype,
      Transaction parentConway,
      WitnessSet parentWits,
      Map<Transaction.Input, UtxoEntry> parentResolved,
      List<LedgerValidator.ProvidedScripts> subProvided,
      List<Transaction> subConways,
      boolean phase2Valid) {
    // w41 (cardano-ledger 505fa722, Rules/Utxo.hs:369-387): both conservation checks run only for a
    // phase-2-valid transaction; the caller gates that (validateWithSubTransactions, LF4).
    if (!prototype.atLeast(LeiosPrototype.W42)
        || !LedgerValidator.plutusLegacyMode(
            parentConway, parentWits, parentResolved, subProvided)) {
      return;
    }
    try {
      requireAggregateConservation(
          parentConway, List.of(), poolsRegisteredBy(subConways), phase2Valid, parentResolved);
    } catch (ValidationException notConserved) {
      throw new ValidationException(
          "top-level transaction in Plutus legacy mode does not conserve value on its own"
              + " (ValueNotConservedInLegacyMode): "
              + notConserved.getMessage());
    }
  }

  /**
   * LF4 (rc-2026w41 step 7b): the sub-transactions' share of {@code
   * getDijkstraSupplementalDataHashes} (cardano-ledger {@code 505fa722}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:213-230}): for every sub-transaction
   * body, {@code getBabbageSupplementalDataHashes} — the datum hash of each output it creates and
   * of each output its reference inputs name in the original UTxO ({@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs:74-84}). Lowercase hex.
   */
  private Set<String> subSupplementalDatumHashes(
      List<Transaction> subLevels, List<Map<Transaction.Input, UtxoEntry>> subResolvedList) {
    Set<String> hashes = new HashSet<>();
    for (int i = 0; i < subLevels.size(); i++) {
      Transaction sub = subLevels.get(i);
      List<Transaction.Output> outputs = new ArrayList<>(sub.outputs());
      if (sub.collateral() != null && sub.collateral().returnOutput() != null) {
        outputs.add(sub.collateral().returnOutput());
      }
      for (Transaction.Output output : outputs) {
        addDatumHash(hashes, output.datum());
      }
      Map<Transaction.Input, UtxoEntry> resolved = subResolvedList.get(i);
      for (Transaction.Input reference : sub.referenceInputs()) {
        UtxoEntry entry = resolved.get(reference);
        addDatumHash(hashes, entry == null ? null : entry.datum());
      }
    }
    return hashes;
  }

  private static void addDatumHash(Set<String> hashes, Transaction.Output.OutputDatum datum) {
    if (datum != null && datum.hash() != null) {
      hashes.add(HEX.formatHex(datum.hash()));
    }
  }

  /** The pool ids the certificates of {@code levels} register, as {@link CertState} keys them. */
  private static Set<String> poolsRegisteredBy(List<Transaction> levels) {
    Set<String> pools = new HashSet<>();
    for (Transaction level : levels) {
      for (Cert cert : level.certificates().certs()) {
        if (cert instanceof Cert.PoolRegister registration) {
          pools.add(HEX.formatHex(registration.poolId()));
        }
      }
    }
    return pools;
  }

  /**
   * Reject a transaction that spends the same UTxO input in two levels of the hierarchy (parent +
   * sub or sub + sub). In cardano-ledger the sub-transactions are applied sequentially to a working
   * UTxO state and each level's spend set is checked against that state ({@code SubUtxo.hs}:253,
   * {@code Utxo.hs}:369-370 — "prevents double-spend with subtxs"), so an input spent by one level
   * is gone before the next is checked. bean resolves every level against the same read-only view,
   * so it captures the same invariant directly: a spend input that appears in more than one level's
   * spend set is a double-spend. Reference inputs and collateral are not spends and do not count.
   *
   * <p>This is distinct from — and complements — the intra-parent chaining check: the per-level
   * inputs-exist check (against the constant original view) already reproduces {@code
   * SubUtxo.hs}:252 and forbids spending a sibling's newly-created output; this method reproduces
   * {@code SubUtxo.hs}:253 and forbids spending the <em>same original</em> input twice. Together
   * they pin the CONFIRMED ordering semantics (see the class Javadoc).
   */
  private static void requireNoCrossLevelDoubleSpend(Transaction parent, List<Transaction> subs) {
    java.util.Set<Transaction.Input> seen = new java.util.HashSet<>();
    for (Transaction level : allLevels(parent, subs)) {
      for (Transaction.Input input : level.inputs()) {
        if (!seen.add(input)) {
          throw new ValidationException(
              "input "
                  + input
                  + " is spent by more than one level of the sub-transaction"
                  + " hierarchy (double-spend) in tx "
                  + idHex(parent.txId()));
        }
      }
    }
  }

  /**
   * The aggregate ADA + native-asset conservation across the parent and all its sub-transactions.
   * Mirrors cardano-ledger {@code getConsumedDijkstraValue} / {@code dijkstraProducedValue}: every
   * level contributes its consumed (inputs + withdrawals + refunds) and produced (outputs +
   * deposits + donation + governance deposits) value; only the parent contributes a fee. Sums are
   * overflow-safe unsigned-64 BigIntegers (reusing {@link ValueConservation#consumedBig}/{@link
   * ValueConservation#producedBig}) so an adversarial coin total that wraps int64 cannot fabricate
   * a false balance.
   *
   * <p>The key/pool-deposit handling matches Conway's single-level path: key deposits are accounted
   * only when protocol parameters are available ({@code keyDeposit}), and pool registrations on
   * <em>every</em> level are priced exactly when the registered-pool set and the deposit are both
   * wired (C12 ⋊ PLT3-5, {@link #newPoolDeposits}): the levels are priced sequentially, so a pool
   * first registered by an earlier level counts as a re-registration in a later one (cardano-ledger
   * {@code a8202cd7f3}, {@code Dijkstra/UTxO.hs:166-195} {@code produced}). Where a registration
   * cannot be priced the ADA EQUALITY is carved out, as on Conway's path, and only the lower bound
   * is checked: deposits only add to produced, so {@code consumed >= produced} holds for every
   * legitimate hierarchy and fund creation is still refused (BEAN-AR-20260818-29). That is the case
   * without a {@link CertState} or without protocol parameters (the bare test path; the
   * ledger-bearing closure gate wires both and requires the former). A w36 sub level that registers
   * a pool is folded (T15); a w35 one is refused ({@link #requireNoUnadjudicatedSubLevelEffects}).
   *
   * <p>Native-asset conservation is unaffected either way.
   */
  /**
   * The aggregate conservation with {@code registeredBeside}, pool ids that count as registered
   * beside those of the wired {@link CertState}: none for the aggregate, the sub levels'
   * registrations for the legacy-mode balance of the parent alone (Q6, {@link
   * #requireLegacyModeConservation}).
   */
  private void requireAggregateConservation(
      Transaction parent,
      List<Transaction> subs,
      Set<String> registeredBeside,
      boolean phase2Valid,
      Map<Transaction.Input, UtxoEntry> resolved) {
    List<Transaction> levels = allLevels(parent, subs);
    requireAggregateAssetConservation(levels, resolved);

    long keyDeposit = pparams == null ? -1 : pparams.keyDeposit();
    boolean parentPoolRegistration = parent.certificates().poolRegistration();
    boolean subPoolRegistration = false;
    for (Transaction sub : subs) {
      subPoolRegistration |= sub.certificates().poolRegistration();
    }
    BigInteger consumed = BigInteger.ZERO;
    BigInteger produced = BigInteger.ZERO;
    for (Transaction level : levels) {
      BigInteger resolvedInputCoin = BigInteger.ZERO;
      for (Transaction.Input input : level.inputs()) {
        resolvedInputCoin = resolvedInputCoin.add(ValueConservation.u64(coinOf(resolved, input)));
      }
      consumed =
          consumed.add(
              phase2Valid
                  ? ValueConservation.consumedBig(resolvedInputCoin, level, keyDeposit)
                  : consumedBigInvalidArm(resolvedInputCoin, level, keyDeposit));
      produced =
          produced.add(
              phase2Valid
                  ? ValueConservation.producedBig(level, keyDeposit)
                  : producedBigInvalidArm(level, keyDeposit));
      // E17: each level's direct deposits are produced value of that level (localProducedValue,
      // UTxO.hs:145 at a8202cd7f3 / d93c6546); a level carries them from w36 on only.
      for (Transaction.DirectDeposit deposit : level.directDeposits()) {
        produced = produced.add(ValueConservation.u64(deposit.coin()));
      }
    }

    // PLT3-5: when the registered-pool set and the deposit are both wired, price the pool
    // deposits of EVERY level sequentially, tracking pools registered by earlier levels so a
    // pool first registered in one level counts as a re-registration in a later one
    // (cardano-ledger Dijkstra/UTxO.hs:166-195 `produced`). Sub-transaction PoolRegister
    // certificates then pay the pool deposit and the exact conservation below holds for them.
    boolean poolDepositsPriced = certState != null && pparams != null;
    if (poolDepositsPriced) {
      Set<String> priced = new HashSet<>(registeredBeside);
      for (Transaction level : levels) {
        produced = produced.add(newPoolDeposits(level, priced));
      }
    }
    if ((parentPoolRegistration || subPoolRegistration) && !poolDepositsPriced) {
      // CARVE-OUT (mirrors LedgerValidator): a pool deposit is charged only on a FIRST
      // registration, which depends on the registered-pool set. Reached only where that set or the
      // deposit is not wired (see the Javadoc).
      //
      // BEAN-AR-20260818-29: this used to `return` here and check NOTHING, dropping the ADA
      // equality for the whole aggregate because one level might register a pool. That is more than
      // the uncertainty requires. `producedBig` omits pool deposits entirely, so the true produced
      // is `produced + k * poolDeposit` for some k >= 0 (k = the number of FIRST registrations,
      // which is what this validator cannot know here). Conservation therefore implies
      //
      //     consumed - produced = k * poolDeposit >= 0
      //
      // regardless of k. So `consumed >= produced` holds for every legitimate hierarchy and cannot
      // false-reject a first-time registration — the reason the carve-out exists — while still
      // refusing outright fund CREATION, which is the direction that matters and was previously
      // unchecked here.
      if (consumed.compareTo(produced) < 0) {
        throw new ValidationException(
            "aggregate value created (consumed "
                + consumed
                + " < produced "
                + produced
                + ") — a pool-registration carve-out cannot explain a shortfall, deposits only add"
                + " to produced — in tx "
                + idHex(parentLevelId(parent)));
      }
      return;
    }

    if (!consumed.equals(produced)) {
      throw new ValidationException(
          "aggregate value not conserved (consumed "
              + consumed
              + " != produced "
              + produced
              + ") in tx "
              + idHex(parentLevelId(parent)));
    }
  }

  /**
   * W4-C303-1: upstream {@code dijkstraConsumed pp = getConsumedValue pp (const Nothing)} ({@code
   * d93c6546 Dijkstra/UTxO.hs:76}, {@code TxCert.hs:269-272,319}) sums the declared refunds of
   * {@code UnRegDepositTxCert} and {@code UnRegDRepTxCert} without consulting {@code CertState},
   * using unbounded {@code Coin} addition.
   */
  private static BigInteger consumedBigInvalidArm(
      BigInteger resolvedInputCoin, Transaction tx, long keyDeposit) {
    com.zw3rk.bean.ledger.conway.Certificates c = tx.certificates();
    if (c.certs().isEmpty()) {
      return ValueConservation.consumedBig(resolvedInputCoin, tx, keyDeposit);
    }
    BigInteger consumed = resolvedInputCoin.add(ValueConservation.u64(tx.withdrawals()));
    for (Cert cert : c.certs()) {
      switch (cert) {
        case Cert.UnRegStaking u -> {
          if (u.refund().isPresent()) {
            consumed = consumed.add(ValueConservation.u64(u.refund().getAsLong()));
          } else if (keyDeposit >= 0) {
            consumed = consumed.add(ValueConservation.u64(keyDeposit));
          }
        }
        case Cert.UnRegDRep u -> consumed = consumed.add(ValueConservation.u64(u.refund()));
        default -> {}
      }
    }
    return consumed;
  }

  /**
   * W4-C303-1 &amp; W4-C303-3: on the invalid arm (where CERTS and GOV are skipped), upstream
   * {@code dijkstraProducedValue} ({@code d93c6546 Dijkstra/UTxO.hs:143}, {@code
   * Conway/TxBody.hs:394-397}) prices stake/DRep registration deposits and governance proposal
   * deposits from {@code pparams} rather than the wire-declared coins.
   */
  private BigInteger producedBigInvalidArm(Transaction tx, long keyDeposit) {
    BigInteger produced = ValueConservation.u64(tx.fee()).add(ValueConservation.u64(tx.donation()));
    for (Transaction.Output o : tx.outputs()) {
      produced = produced.add(ValueConservation.u64(o.value().coin()));
    }
    com.zw3rk.bean.ledger.conway.Certificates c = tx.certificates();
    if (pparams != null && !c.certs().isEmpty()) {
      long drepDeposit = pparams.drepDeposit();
      for (Cert cert : c.certs()) {
        switch (cert) {
          case Cert.RegStaking r ->
              produced =
                  produced.add(
                      ValueConservation.u64(pparams != null ? keyDeposit : r.deposit().orElse(0L)));
          case Cert.RegDeleg r ->
              produced =
                  produced.add(ValueConservation.u64(pparams != null ? keyDeposit : r.deposit()));
          case Cert.RegDRep r ->
              produced =
                  produced.add(ValueConservation.u64(pparams != null ? drepDeposit : r.deposit()));
          default -> {}
        }
      }
    } else {
      produced = produced.add(ValueConservation.u64(c.explicitDeposits()));
      if (keyDeposit >= 0 && c.keyRegistrations() != 0) {
        produced =
            produced.add(
                ValueConservation.u64(keyDeposit)
                    .multiply(BigInteger.valueOf(c.keyRegistrations())));
      }
    }
    int proposals = tx.governanceProposals().size();
    if (pparams != null) {
      produced =
          produced.add(
              ValueConservation.u64(pparams.govActionDeposit())
                  .multiply(BigInteger.valueOf(proposals)));
    } else {
      for (Governance.ProposalProcedure p : tx.governanceProposals()) {
        produced = produced.add(ValueConservation.u64(p.deposit()));
      }
    }
    return produced;
  }

  /**
   * The pool deposits the certificates of {@code level} owe: the protocol {@code poolDeposit} once
   * per pool id that is not registered in the wired {@link CertState} — the pool set as it stood
   * before this transaction — however many certificates of the level name it. This is {@code
   * numNewRegPoolCerts <×> ppPoolDeposit} of {@code shelleyTotalDepositsTxCerts} (cardano-ledger
   * {@code a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:618-630};
   * {@code cardano-ledger-conway-1.22.1.0}, {@code :614-626}), and the same count Conway's
   * single-level path makes in {@link LedgerValidator}. A pool id in {@code priced} counts as
   * registered too, and the level's newly seen pool ids are added to it, so the caller pricing the
   * levels in sequence needs no second walk over the level's certificates. Requires {@code
   * certState} and {@code pparams}.
   */
  private BigInteger newPoolDeposits(Transaction level, Set<String> priced) {
    Set<String> newPools = new HashSet<>();
    for (Cert cert : level.certificates().certs()) {
      if (cert instanceof Cert.PoolRegister registration) {
        String poolId = HEX.formatHex(registration.poolId());
        if (!certState.isPoolRegistered(poolId) && !priced.contains(poolId)) {
          newPools.add(poolId);
        }
      }
    }
    priced.addAll(newPools);
    return ValueConservation.u64(pparams.poolDeposit())
        .multiply(BigInteger.valueOf(newPools.size()));
  }

  /**
   * Aggregate native-asset conservation: across every level, {@code Σ output quantity − Σ input
   * quantity == Σ mint quantity}, computed as a single net map that must be all-zero. Mirrors
   * Conway's per-tx {@code requireAssetConservation}, summed over the parent and all sub-txs.
   */
  private void requireAggregateAssetConservation(
      List<Transaction> levels, Map<Transaction.Input, UtxoEntry> resolved) {
    Map<AssetId, BigInteger> net = new HashMap<>();
    for (Transaction level : levels) {
      for (Transaction.Output output : level.outputs()) {
        output.value().multiAsset().addInto(net, +1); // produced
      }
      for (Transaction.Input input : level.inputs()) {
        assetsOf(resolved, input).addInto(net, -1); // consumed
      }
      level.mint().addInto(net, -1); // produced - consumed must equal mint
    }
    for (Map.Entry<AssetId, BigInteger> entry : net.entrySet()) {
      if (entry.getValue().signum() != 0) {
        throw new ValidationException(
            "aggregate multi-asset not conserved for "
                + entry.getKey()
                + " (net "
                + entry.getValue()
                + ")");
      }
    }
  }

  /**
   * The Dijkstra {@code bls_key_registration_cert} (tag 19) rule — cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a> {@code
   * Dijkstra/Rules/Cert.hs}, repeated verbatim in {@code Rules/SubCert.hs}:
   *
   * <ol>
   *   <li>the pool must already be registered, else {@code StakePoolNotRegisteredOnKeyPOOL};
   *   <li>the proof of possession must verify against the key, else the new {@code
   *       BlsKeyPossessionProofInvalidPOOL}.
   * </ol>
   *
   * <p>Both make the <em>transaction</em> invalid — a change from the w30 {@code pool_params} slot,
   * where a bad proof merely produced a keyless committee seat. The one implementation is {@link
   * LeiosKeyRegistrationRule}, which {@link LedgerValidator} shares for mempool admission and block
   * apply (D-POP).
   *
   * <p>Each half degrades to a skip when the state it needs is not wired: no {@link CertState}
   * means the registration check cannot run, and no verifier (neither this validator's nor the
   * process-wide installed one) means the proof check cannot. The latter is logged. See {@link
   * #setLeiosPossessionProofVerifier} for why the missing-verifier case is fail-open.
   *
   * <p><b>#6048 is still open.</b> The predicate names and their wire tags may move; the two rules
   * themselves are the stable part.
   */
  private void requireLeiosKeyRegistrations(Transaction level) {
    requireLeiosKeyRegistrations(level, certState);
  }

  /**
   * LF4 (rc-2026w41 step 7b): POOL / SUBPOOL tag 7 {@code BlsKeyInvalidProofOfPossession} on one
   * level ({@link LedgerValidator#requirePoolBlsKeyPossession(LeiosPrototype, Transaction, byte[],
   * LeiosKeyRegistrationRule.PossessionProofVerifier)}), with this validator's verifier or else the
   * process-wide one, as {@link #requireLeiosKeyRegistrations(Transaction, CertState)} picks it.
   * Inert before {@link LeiosPrototype#W42}.
   */
  private void requirePoolBlsKeyPossession(
      LeiosPrototype prototype, Transaction level, byte[] rawLevelBody) {
    LedgerValidator.requirePoolBlsKeyPossession(
        prototype,
        level,
        rawLevelBody,
        leiosPopVerifier != null ? leiosPopVerifier : LeiosKeyRegistrationRule.installed());
  }

  /** {@link #requireLeiosKeyRegistrations(Transaction)} against {@code levelCerts} (T15). */
  private void requireLeiosKeyRegistrations(Transaction level, CertState levelCerts) {
    LeiosKeyRegistrationRule.require(
        level,
        levelCerts == null ? null : levelCerts::isPoolRegistered,
        leiosPopVerifier != null ? leiosPopVerifier : LeiosKeyRegistrationRule.installed());
  }

  /**
   * The UTXO admission rules <b>every level</b> of a sub-transaction hierarchy must still pass —
   * everything the reference rules check beyond inputs-exist, witnessing and the (aggregate) value
   * conservation. Without this, {@link #validateWithSubTransactions} ran {@code
   * requireInputsAndWitnesses} only, whose javadoc explicitly scopes itself away from "value
   * conservation, the size/min-UTxO/network admission rules" — so carrying a {@code
   * sub_transactions} key switched those rules off for the whole hierarchy, <em>including the
   * parent</em> (A-HIGH-11).
   *
   * <p>Which rule belongs to which level is taken from the reference at {@link PinnedCddl#COMMIT}:
   *
   * <ul>
   *   <li><b>every level, but not here</b> — {@code Allegra.validateOutsideValidityIntervalUTxO}.
   *       It needs the environment slot, which this method is not given, so it is called directly
   *       at each level's site in {@link #validateWithSubTransactions} (and on the single-level
   *       path in {@link #validate(DijkstraTx.DecodedTransaction, long)}), first, where the
   *       reference runs it. Listed here so this remains the complete per-level rule ledger;
   *   <li><b>every level</b> — {@code Dijkstra/Rules/SubUtxo.hs} {@code dijkstraSubUtxoTransition}
   *       runs {@code Babbage.validateOutputTooSmallUTxO} (min-UTxO), {@code
   *       Alonzo.validateOutputTooBigUTxO} ({@code maxValSize}), {@code
   *       Shelley.validateWrongNetwork} (output addresses) and {@code
   *       Alonzo.validateWrongNetworkInTxBody} — the same output rules the top-level {@code
   *       Dijkstra/Rules/Utxo.hs} {@code dijkstraUtxoTransition} runs;
   *   <li><b>top level only</b> — {@code validateMaxTxSizeUTxO} + {@code validateFeeTooSmallUTxO}
   *       (already applied via {@link LedgerValidator#requireFeeAndSize} on the parent), {@code
   *       Alonzo.validateExUnitsTooBigUTxO}, {@code Alonzo.validateTooManyCollateralInputs} and the
   *       collateral rule family of a transaction with redeemers (N18, below). A {@code
   *       sub_transaction_body} carries no fee (key 2) and no collateral (13/16/17) at all — {@link
   *       DijkstraTx#decodeBody} rejects them by presence — so those rules have no sub-level
   *       subject, exactly as the reference has none.
   * </ul>
   *
   * <p>{@code validateWrongNetworkWithdrawal} is part of Conway's {@code requireNetwork}, so it
   * arrives with {@link AdmissionRules#requireOutputRules} (DRY-6). It was once skipped as "covered
   * for free" because every withdrawal was refused outright by {@link
   * #requireNoUncheckedWithdrawals} — stale since BEAN-AR-20260818-28 ({@code 43fa6139d}) admitted
   * a <em>parent</em>-level withdrawal via the network-blind drain rule; a sub level's withdrawal
   * is admitted from {@code prototype-2026w36} on (E16), so the half is live at every level. {@code
   * validateOutputBootAddrAttrsTooBig} arrives with {@link AdmissionRules#requireOutputRules} (Q8).
   * The Dijkstra-only {@code validateNoPtrInCollateralReturn} is {@link
   * #requireNoPointerInCollateralReturn}, run here for the top level and on the single-level path
   * (Q20).
   *
   * <p><b>Collateral (N18).</b> The top level also runs Conway's collateral rule family ({@link
   * LedgerValidator#requireCollateralRules}: at least one collateral input in the UTxO, every one
   * key-locked, an ADA-only balance, the declared total, the percentage of the fee) when the top
   * transaction itself carries redeemers, as {@code applyTransaction} does on the single-level
   * path. That is the gate the two revisions share: {@code validateBatchCollateral} at the pin
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:297-315}, run at {@code :398}) and
   * {@code feesOK} in {@code cardano-ledger-conway-1.22.1.0} ({@code Dijkstra/Rules/Utxo.hs:282},
   * {@code eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:217-219}). The pin also asks
   * for collateral when only a sub-transaction has redeemers ({@code :312-314}); the relays'
   * revision does not. The Leios testnet's ledger {@code d93c6546} has the pin's gate ({@code
   * Rules/Utxo.hs:270-278}, run at {@code :358}), and by the owner's ruling of 2026-10-14 the
   * Dijkstra era follows it: {@link #validateWithSubTransactions} runs the same rule on the
   * parent's collateral for that case.
   *
   * <p><strong>The duplication is gone (F7 / T12).</strong> Five of these rules — {@code
   * requireMinUtxo}, {@code requireValueSize}, {@code requireNetwork}, {@code requireBodyNetworkId}
   * and {@code requireCollateralInputs} — used to be <em>mirrored</em> here: copied bodies, kept in
   * step by the 494-line {@code Phase1RuleMirrorAgreementTest}, because the Conway originals were
   * private and this path must not call {@code applyTransaction} (that would impose per-level value
   * conservation, which aggregate conservation replaces). The mirrors are now DELETED:
   * ledger-conway exposes exactly that set as {@link AdmissionRules}, which {@link LedgerValidator}
   * implements, so every level runs the Conway code itself and the two eras cannot drift. Merging
   * also closed two gaps the mirror had opened — Conway's {@code requireNetwork} also checks the
   * <em>collateral return</em> output's network, and its admission set also runs the structural
   * output-address check (DEF-03 / W-2); neither reached a hierarchy level before.
   *
   * <p>{@code Regression_dijkstra_subtx_path_runs_utxo_rules} pins the per-level behaviour and
   * {@code Regression_dry6_wrong_network_withdrawal} the withdrawal half, so the collapse is
   * checkable as the refactor it is.
   *
   * @param topExUnitRedeemers the redeemers {@code ExUnitsTooBigUTxO} sums when {@code topLevel} is
   *     true, or {@code null} to sum {@code levelWits} alone. At W42 admission and the forge pass
   *     the top plus every sub-transaction. A followed block passes {@code null}, so the cap stays
   *     the top's own redeemers. A sub level ignores the list. The collateral gate stays the top
   *     level's own redeemers.
   */
  private void requireLevelAdmissionRules(
      LedgerValidator levelValidator,
      Transaction level,
      WitnessSet levelWits,
      boolean topLevel,
      CertState levelCerts,
      long slot,
      boolean phase2Valid,
      LeiosPrototype prototype,
      List<WitnessSet.Redeemer> topExUnitRedeemers) {
    // The Conway originals, not copies of them: min-UTxO, maxValueSize, output/withdrawal/
    // collateral-return network, the structural address check and the body's network_id.
    levelValidator.requireOutputRules(phase2Valid ? level : withoutWithdrawals(level));
    if (!level.governanceProposals().isEmpty()) {
      // R5-S1-018: the shape check reads only the transaction — no throwaway validator and no
      // InfoAction projection. The projection's wider requireLevelStateRules fold reduced to
      // exactly this check on an unarmed validator (pool/vote rules inert without certificates
      // or votes; the proposal fold's deposit, network, membership and gate arms inert without
      // parameters, network, state or arming), over the same reward accounts and tx id.
      LedgerValidator.requireProposalReturnAccounts(level);
    }
    // CERT / SUBCERT: upstream registers a Leios voting key through BOTH paths (#6048 adds the
    // rule to Rules/Cert.hs and repeats it in Rules/SubCert.hs), so every level is checked —
    // against the pools the earlier levels leave registered (T15, levelStates).
    if (phase2Valid) {
      levelValidator.requirePoolRetirementEpoch(level, slot);
      requireLeiosKeyRegistrations(level, levelCerts);
      com.zw3rk.bean.ledger.conway.TxAdmissionSeam.requireTreasuryValue(levelValidator, level);
    } else if (prototype != null && prototype.atLeast(LeiosPrototype.W42)) {
      // W42-6: every level checks the declared treasury on both arms (9df9f98c). Pool retirement
      // and the Leios-key registration stay on the valid arm (DJINVALID-1).
      if (blockPath) {
        // Treasury has its own block policy; LEIOS_INVALID_ARM must not mask enforcement.
        com.zw3rk.bean.ledger.conway.TxAdmissionSeam.requireTreasuryValue(levelValidator, level);
      } else {
        judgeInvalidArm(
            () ->
                com.zw3rk.bean.ledger.conway.TxAdmissionSeam.requireTreasuryValue(
                    levelValidator, level));
      }
    }
    if (topLevel) {
      // Q20: the top transaction's collateral return (a sub_transaction_body has no key 16).
      requireNoPointerInCollateralReturn(level);
      // The whole-transaction caps: ex-units + the collateral-input count (+ ref-script cap on the
      // Phase2Valid arm). SubUtxo.hs runs none at a sub level, and a sub_transaction_body cannot
      // carry collateral at all.
      List<WitnessSet.Redeemer> exUnits =
          topExUnitRedeemers != null ? topExUnitRedeemers : levelWits.redeemers();
      levelValidator.requireTransactionCaps(
          phase2Valid ? level : withoutSpendAndReferenceInputs(level), exUnits);
      // N18: a top transaction with redeemers pledges collateral (validateTotalCollateral), with
      // sub-transactions as without. The gate is the top transaction's own redeemers, on which the
      // two revisions agree; see the Javadoc for the case they do not agree on.
      if (!levelWits.redeemers().isEmpty()) {
        levelValidator.requireCollateralRules(level);
      }
    }
    if (phase2Valid) {
      requireStatelessGovernance(levelValidator, level);
    }
  }

  /**
   * {@code PtrPresentInCollateralReturn} (Q20): the collateral return of a Dijkstra transaction may
   * not pay to an address whose stake reference is a pointer.
   *
   * <p>The top transaction's UTXO runs it, with or without sub-transactions (cardano-ledger {@code
   * a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:250-261}, run
   * at {@code :445}; the Leios testnet's {@code d93c6546}, {@code :245-256}, run at {@code :403};
   * {@code cardano-ledger-conway-1.22.1.0}, {@code :242-253}, run at {@code :283}):
   *
   * <pre>{@code
   * SJust collateralReturn <- pure $ txBody ^. collateralReturnTxBodyL
   * Addr _ _ (StakeRefPtr {}) <- pure $ collateralReturn ^. addrTxOutL
   * }</pre>
   *
   * A pointer address is CIP-19 header type 4 or 5 (bits 7..5 = {@code 010}). Such an address
   * either decodes to {@code StakeRefPtr} or does not decode at all, so refusing every one refuses
   * nothing upstream accepts. From protocol major 9 a pointer that fits its fields is a valid
   * output address ({@code Addresses.outputAddressViolation}), so no other rule refuses it here.
   */
  private static void requireNoPointerInCollateralReturn(Transaction tx) {
    Transaction.Output collateralReturn = tx.collateral().returnOutput();
    if (collateralReturn == null) {
      return;
    }
    byte[] address = collateralReturn.address();
    if (address != null && address.length > 0 && (address[0] & 0xE0) == 0x40) {
      throw new ValidationException(
          "collateral return pays to a pointer address (PtrPresentInCollateralReturn) in tx "
              + idHex(tx.txId()));
    }
  }

  /**
   * The POOL and GOV rules Conway's {@code applyTransaction} runs on every transaction and whose
   * verdict depends on parent ledger state — a pool registration's VRF key, the proposal deposit /
   * reward-account network / return-account registration checks and the disallowed-voter check —
   * reached through {@link LedgerValidator#requireLevelStateRules}.
   *
   * <p>That seam is {@link LedgerValidator#requireParentStateRules} without its <em>single-level
   * </em> value conservation, which is wrong on this path: Dijkstra conserves in the
   * <b>aggregate</b>, so a level need not balance on its own, and {@link
   * #requireAggregateConservation} prices a parent registration itself (C12). A level that
   * registers a pool used to be skipped here altogether to stay clear of that conservation, which
   * also skipped its VRF-key rule and every GOV rule of the same level (N17).
   */
  private static void requireStatelessGovernance(
      LedgerValidator levelValidator, Transaction level) {
    levelValidator.requireLevelStateRules(level);
  }

  private void requireHierarchyStakeRegistrations(
      Transaction parentConway, List<Transaction> subConways, LeiosPrototype prototype) {
    if (!enforceRegistrationRules) {
      return;
    }
    List<Transaction> levels = new ArrayList<>();
    if (prototype.atLeast(LeiosPrototype.W42)) {
      levels.addAll(subConways);
    }
    levels.add(parentConway);
    Set<com.zw3rk.bean.ledger.conway.Credential> named = new java.util.LinkedHashSet<>();
    for (Transaction level : levels) {
      LedgerValidator.collectStakeCredentials(level, named);
    }
    if (named.isEmpty()) {
      return;
    }
    RewardAccountView.AccountFacts base =
        pinnedAccounts != null
            ? pinnedAccounts
            : rewardAccounts != null ? rewardAccounts.lookup(named) : null;
    if (base == null) {
      if (certStateRequired) {
        throw new ValidationException(
            "reward-account state unavailable: the stake registration rules cannot be checked in tx"
                + " "
                + idHex(parentConway.txId()));
      }
      return;
    }
    RewardAccountView.Overlay current = new RewardAccountView.Overlay(base);
    current.setWithdrawalPrototype(prototype);
    for (Transaction level : levels) {
      LedgerValidator.requireStakeRegistrations(level, current);
      current.applyValidated(level);
    }
  }

  private void requireLevelScriptIntegrity(
      Transaction levelConway,
      byte[] rawBody,
      byte[] rawWitnessSet,
      Map<Transaction.Input, UtxoEntry> levelResolved,
      Map<String, WitnessSet.PlutusScript.Language> providedPlutusScripts) {
    if (!scriptIntegrityEnforce || pparams == null) {
      return;
    }
    Set<WitnessSet.PlutusScript.Language> languages =
        levelPlutusLanguagesUsed(levelConway, levelResolved, providedPlutusScripts);
    Optional<com.zw3rk.bean.ledger.conway.ConwayApplyTxErr.ScriptIntegrityHashMismatch> mismatch =
        LedgerValidator.scriptIntegrityMismatch(
            rawBody, rawWitnessSet, languages, pparams.costModels(), DIJKSTRA_PROTOCOL_MAJOR);
    if (mismatch.isPresent()) {
      throw new ValidationException(
          LedgerValidator.scriptIntegrityMessage(mismatch.get())
              + " in tx "
              + idHex(levelConway.txId()),
          mismatch.get());
    }
  }

  private static Set<WitnessSet.PlutusScript.Language> levelPlutusLanguagesUsed(
      Transaction levelConway,
      Map<Transaction.Input, UtxoEntry> levelResolved,
      Map<String, WitnessSet.PlutusScript.Language> providedPlutusScripts) {
    java.util.EnumSet<WitnessSet.PlutusScript.Language> languages =
        java.util.EnumSet.noneOf(WitnessSet.PlutusScript.Language.class);
    for (String scriptHash :
        com.zw3rk.bean.ledger.conway.TxAdmissionSeam.neededScriptHashes(
            levelConway, levelResolved)) {
      WitnessSet.PlutusScript.Language lang = providedPlutusScripts.get(scriptHash);
      if (lang != null) {
        languages.add(lang);
      }
    }
    return languages;
  }

  private static Map<String, WitnessSet.PlutusScript.Language> dijkstraProvidedPlutusScripts(
      LeiosPrototype prototype,
      Transaction parentConway,
      WitnessSet parentWits,
      List<WitnessSet.PlutusScript> parentV4,
      Map<Transaction.Input, UtxoEntry> parentResolved,
      List<Transaction> subLevels,
      List<WitnessSet> subWitnessSets,
      List<List<WitnessSet.PlutusScript>> subV4,
      Map<Transaction.Input, UtxoEntry> hierarchyResolved) {
    Map<String, WitnessSet.PlutusScript.Language> out = new HashMap<>();
    addProvidedPlutusScripts(out, parentConway, parentWits, parentV4, parentResolved);
    for (int i = 0; i < subLevels.size(); i++) {
      addProvidedPlutusScripts(
          out, subLevels.get(i), subWitnessSets.get(i), subV4.get(i), hierarchyResolved);
    }
    return out;
  }

  private static void addProvidedPlutusScripts(
      Map<String, WitnessSet.PlutusScript.Language> out,
      Transaction tx,
      WitnessSet wits,
      List<WitnessSet.PlutusScript> v4Scripts,
      Map<Transaction.Input, UtxoEntry> resolved) {
    for (WitnessSet.PlutusScript ps : wits.plutusV1Scripts()) {
      out.putIfAbsent(HEX.formatHex(ps.scriptHash()), ps.language());
    }
    for (WitnessSet.PlutusScript ps : wits.plutusV2Scripts()) {
      out.putIfAbsent(HEX.formatHex(ps.scriptHash()), ps.language());
    }
    for (WitnessSet.PlutusScript ps : wits.plutusV3Scripts()) {
      out.putIfAbsent(HEX.formatHex(ps.scriptHash()), ps.language());
    }
    for (WitnessSet.PlutusScript ps : v4Scripts) {
      out.putIfAbsent(HEX.formatHex(ps.scriptHash()), ps.language());
    }
    for (Transaction.Input in : tx.readInputs()) {
      UtxoEntry entry = resolved.get(in);
      if (entry != null && entry.referenceScript() != null) {
        WitnessSet.PlutusScript ref = entry.referenceScript();
        // Prefer the entry's precomputed hash over re-running Blake2b-224 (identical bytes).
        byte[] scriptHash =
            entry.referenceScriptHash() != null ? entry.referenceScriptHash() : ref.scriptHash();
        out.putIfAbsent(HEX.formatHex(scriptHash), ref.language());
      }
    }
  }

  private static Transaction withoutSpendAndReferenceInputs(Transaction tx) {
    if (tx.inputs().isEmpty() && tx.referenceInputs().isEmpty()) {
      return tx;
    }
    return new Transaction(
        tx.txId(),
        List.of(),
        tx.outputs(),
        tx.fee(),
        tx.withdrawals(),
        tx.donation(),
        tx.certificates(),
        tx.collateral(),
        tx.requiredSigners(),
        tx.validityInterval(),
        tx.mint(),
        List.of(),
        tx.networkId(),
        tx.currentTreasuryValue(),
        tx.requiredKeyWitnesses(),
        tx.withdrawalEntries(),
        tx.requiredScriptWitnesses(),
        tx.hasGovernanceActions(),
        tx.governance(),
        tx.currentTreasuryValuePresent(),
        tx.directDeposits(),
        tx.accountReads());
  }

  private static Transaction withoutWithdrawals(Transaction tx) {
    if (tx.withdrawalEntries().isEmpty() && tx.withdrawals() == 0L) {
      return tx;
    }
    return new Transaction(
        tx.txId(),
        tx.inputs(),
        tx.outputs(),
        tx.fee(),
        0L,
        tx.donation(),
        tx.certificates(),
        tx.collateral(),
        tx.requiredSigners(),
        tx.validityInterval(),
        tx.mint(),
        tx.referenceInputs(),
        tx.networkId(),
        tx.currentTreasuryValue(),
        tx.requiredKeyWitnesses(),
        List.of(),
        tx.requiredScriptWitnesses(),
        tx.hasGovernanceActions(),
        tx.governance(),
        tx.currentTreasuryValuePresent(),
        tx.directDeposits(),
        tx.accountReads());
  }

  private static Transaction withoutCertificateDepositChecks(Transaction tx) {
    if (tx.certificates().isEmpty()) {
      return tx;
    }
    Cert.Delegatee abstain = new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain());
    List<Cert> certs =
        tx.certificates().certs().stream()
            .map(
                c ->
                    switch (c) {
                      case Cert.RegStaking r ->
                          r.deposit().isPresent() ? new Cert.DelegStaking(r.stake(), abstain) : r;
                      case Cert.UnRegStaking u -> new Cert.DelegStaking(u.stake(), abstain);
                      case Cert.RegDeleg rd -> new Cert.DelegStaking(rd.stake(), rd.delegatee());
                      case Cert.RegDRep r -> new Cert.UpdateDRep(r.drep());
                      case Cert.UnRegDRep u -> new Cert.UpdateDRep(u.drep());
                      default -> c;
                    })
            .toList();
    com.zw3rk.bean.ledger.conway.Certificates adjusted =
        new com.zw3rk.bean.ledger.conway.Certificates(
            0, 0, tx.certificates().poolRegistration(), 0L, 0L, certs);
    return new Transaction(
        tx.txId(),
        tx.inputs(),
        tx.outputs(),
        tx.fee(),
        tx.withdrawals(),
        tx.donation(),
        adjusted,
        tx.collateral(),
        tx.requiredSigners(),
        tx.validityInterval(),
        tx.mint(),
        tx.referenceInputs(),
        tx.networkId(),
        tx.currentTreasuryValue(),
        tx.requiredKeyWitnesses(),
        tx.withdrawalEntries(),
        tx.requiredScriptWitnesses(),
        tx.hasGovernanceActions(),
        tx.governance(),
        tx.currentTreasuryValuePresent(),
        tx.directDeposits(),
        tx.accountReads());
  }

  private static List<Transaction> allLevels(Transaction parent, List<Transaction> subs) {
    List<Transaction> all = new ArrayList<>(subs.size() + 1);
    all.add(parent);
    all.addAll(subs);
    return all;
  }

  /**
   * The resolved coin of a spending input (every input resolved by the per-level UTXO check).
   * Looked up in the already-resolved map first, falling back to the view for inputs no level
   * resolved (which the UTXO rule reports as missing).
   */
  private long coinOf(Map<Transaction.Input, UtxoEntry> resolved, Transaction.Input input) {
    UtxoEntry entry = resolved.get(input);
    if (entry != null) {
      return entry.coin();
    }
    return view.resolve(input).map(UtxoEntry::coin).orElse(0L);
  }

  /**
   * The resolved native assets of a spending input (empty when unresolved). Looked up in the
   * already-resolved map first, falling back to the view.
   */
  private com.zw3rk.bean.ledger.conway.MultiAsset assetsOf(
      Map<Transaction.Input, UtxoEntry> resolved, Transaction.Input input) {
    UtxoEntry entry = resolved.get(input);
    if (entry != null) {
      return entry.assets();
    }
    return view.resolve(input)
        .map(UtxoEntry::assets)
        .orElse(com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY);
  }

  private static byte[] parentLevelId(Transaction parent) {
    return parent.txId();
  }

  /**
   * T14 / PLT-3: the level body's guards in credential order (key-hash guards counted) and as a set
   * — the script-purpose plan keeps enforcing the phase-1 redeemer checks on guarded transactions
   * instead of being disabled for them, and native scripts' {@code script_require_guard} arms read
   * {@code tx ^. bodyTxL . guardsTxBodyL} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:343-352}). The GUARD need index is the
   * credential's position — the same index {@code dijkstraRedeemerPointerInverse} assigns GUARD
   * redeemers. Served from {@link GuardedLevel} (see {@link DecodedLevelFields}): decoded once per
   * level per pass.
   */

  /**
   * Type a sub-transaction's witness set through the reused Conway decoder. A Dijkstra witness-set
   * novelty Conway cannot type (a guarding redeemer / Plutus V4 script) makes the typed decode
   * empty; such a sub-tx is deferred with an explicit reason, except a rc-2026w41 guarding
   * redeemer, which is typed and judged (mirrors the top-level {@link #requireTypedWitnessSet}).
   */
  private static WitnessSet requireTypedSubWitnessSet(SubTransaction sub) {
    LeiosPrototype generation = sub.body().prototype();
    Optional<WitnessSet> typed =
        w41Witnesses(sub.witnessSet(), sub.rawWitnessSet(), generation, sub.body());
    if (typed.isPresent()) {
      return typed.get();
    }
    throw new ValidationException(
        "Dijkstra sub_transaction witness-set novelty not yet validated (deferred): "
            + deferralReason(sub.rawWitnessSet(), generation)
            + " in sub-tx "
            + idHex(sub.body().txId()));
  }

  /**
   * Project the Dijkstra body into the Conway {@link Transaction} the reused UTXOW rule validates,
   * folding the {@code guards} (body key 14) into its witness obligations and restoring the real
   * Dijkstra transaction id.
   *
   * <p><b>Guards → witness obligations</b> (cardano-ledger Dijkstra {@code TxBody.hs} {@code
   * reqSignerHashesTxBodyG} + {@code UTxO.hs} {@code getDijkstraScriptsNeeded =
   * getConwayScriptsNeeded ∪ guarding}):
   *
   * <ul>
   *   <li>a <em>key-hash</em> guard becomes a <b>required vkey witness</b> — appended to {@code
   *       requiredSigners}, exactly where Conway's {@code required_signers} (key 14) fed; the UTXOW
   *       completeness check then requires its signature present, satisfaction = the signer is
   *       present;
   *   <li>a <em>script-hash</em> guard becomes a <b>guarding-script need</b> ({@code
   *       GuardingPurpose}) — appended to {@code requiredScriptWitnesses}, the same slot Conway's
   *       certifying/voting/proposing script needs use; the reused UTXOW then requires the script
   *       present (TX-10) and, when a native script supplies it, satisfied (its signers/interval),
   *       deferring a Plutus/reference guard script (phase-2).
   * </ul>
   *
   * <p>Guards add <em>no</em> conservation term (they are a witness source only — confirmed against
   * {@code TxBody.hs}), so reusing Conway value conservation unchanged is correct.
   *
   * <p>The embedded Conway transaction's own id is over a Dijkstra-stripped re-projection of the
   * body, so it differs from the real id whenever the body carries a Dijkstra-only key (e.g. guards
   * itself). The vkey witnesses sign the <em>real</em> Dijkstra body id ({@link
   * DijkstraTransaction#txId()}), so we rebuild the transaction with that id; otherwise the reused
   * Ed25519 witness check would verify against the wrong message and a valid tx would be rejected.
   */
  /**
   * One level's guard bundle: the Conway projection with guards folded in, the guards in credential
   * order (the GUARD need index), and the same credentials as a set (the T14 witness set). Built
   * once per level per validate pass (see {@link DecodedLevelFields}).
   */
  private record GuardedLevel(
      Transaction conway,
      List<com.zw3rk.bean.ledger.conway.Credential> orderedGuards,
      Set<com.zw3rk.bean.ledger.conway.Credential> guardSet) {}

  /**
   * A level body's Dijkstra-only decodes, memoized for a single {@link #validate} / {@link
   * #validateWithSubTransactions} pass. Every {@code *Decoded()} accessor on {@link
   * DijkstraTransaction} re-decodes its raw CBOR on each call, and a pass touches the guards (for
   * the projection, the T14 set and the ordered needs), the required top-level guards, the direct
   * deposits and both account-balance interval keys several times over — so each body is decoded
   * once here and shared by every rule of the pass.
   */
  private static final class DecodedLevelFields {
    private final DijkstraTransaction body;
    private Optional<DijkstraGuards> guards;
    private GuardedLevel guarded;
    private Optional<RequiredTopLevelGuards> requiredTopLevelGuards;
    private Optional<DirectDeposits> directDeposits;
    private Optional<AccountBalanceIntervals> accountBalanceIntervals;
    private Optional<AccountBalanceIntervals> startingAccountBalanceIntervals;

    DecodedLevelFields(DijkstraTransaction body) {
      this.body = body;
    }

    DijkstraTransaction body() {
      return body;
    }

    Optional<DijkstraGuards> guards() {
      if (guards == null) {
        guards = body.guardsDecoded();
      }
      return guards;
    }

    GuardedLevel guarded() {
      if (guarded == null) {
        List<com.zw3rk.bean.ledger.conway.Credential> ordered =
            guards().map(g -> List.copyOf(g.credentials())).orElse(List.of());
        guarded = new GuardedLevel(withGuards(this), ordered, Set.copyOf(ordered));
      }
      return guarded;
    }

    Optional<RequiredTopLevelGuards> requiredTopLevelGuards() {
      if (requiredTopLevelGuards == null) {
        requiredTopLevelGuards = body.requiredTopLevelGuardsDecoded();
      }
      return requiredTopLevelGuards;
    }

    Optional<DirectDeposits> directDeposits() {
      if (directDeposits == null) {
        directDeposits = body.directDepositsDecoded();
      }
      return directDeposits;
    }

    Optional<AccountBalanceIntervals> accountBalanceIntervals() {
      if (accountBalanceIntervals == null) {
        accountBalanceIntervals = body.accountBalanceIntervalsDecoded();
      }
      return accountBalanceIntervals;
    }

    Optional<AccountBalanceIntervals> startingAccountBalanceIntervals() {
      if (startingAccountBalanceIntervals == null) {
        startingAccountBalanceIntervals = body.startingAccountBalanceIntervalsDecoded();
      }
      return startingAccountBalanceIntervals;
    }
  }

  private static Transaction withGuards(DijkstraTransaction body) {
    return withGuards(new DecodedLevelFields(body));
  }

  /**
   * {@link #withGuards(DijkstraTransaction)} over already-memoized level fields, so a validate pass
   * that holds the fields decodes the guards once instead of once here and once per rule.
   */
  private static Transaction withGuards(DecodedLevelFields fields) {
    DijkstraTransaction body = fields.body();
    Transaction conway = body.conway();
    // No allocation on the common guard-free path: the Conway lists are reused verbatim, and a
    // copy is made only when guards actually add witness obligations.
    List<byte[]> requiredSigners = conway.requiredSigners();
    List<byte[]> requiredScriptWitnesses = conway.requiredScriptWitnesses();
    Optional<DijkstraGuards> guards = fields.guards();
    if (guards.isPresent()) {
      if (!guards.get().keyHashes().isEmpty()) {
        requiredSigners = new ArrayList<>(requiredSigners);
        requiredSigners.addAll(guards.get().keyHashes()); // key-hash guard → required vkey witness
      }
      if (!guards.get().scriptHashes().isEmpty()) {
        requiredScriptWitnesses = new ArrayList<>(requiredScriptWitnesses);
        requiredScriptWitnesses.addAll(
            guards.get().scriptHashes()); // script-hash → guarding script
      }
    }
    // Rebuild via the canonical constructor: copy every Conway field verbatim, swap in the
    // real Dijkstra id and the guard-augmented witness obligations. (No mutation of the original.)
    return new Transaction(
        body.txId(),
        conway.inputs(),
        conway.outputs(),
        conway.fee(),
        conway.withdrawals(),
        conway.donation(),
        conway.certificates(),
        conway.collateral(),
        requiredSigners,
        conway.validityInterval(),
        conway.mint(),
        conway.referenceInputs(),
        conway.networkId(),
        conway.currentTreasuryValue(),
        conway.requiredKeyWitnesses(),
        conway.withdrawalEntries(),
        requiredScriptWitnesses,
        conway.hasGovernanceActions(),
        conway.governance(),
        conway.currentTreasuryValuePresent(),
        appliedDirectDeposits(fields),
        intervalAccountReads(fields));
  }

  /**
   * HC8: the credentials this level's {@code account_balance_intervals} (key 26) and {@code
   * starting_account_balance_intervals} (key 27) bind, carried on the Conway projection so every
   * pass union builder ({@link LedgerValidator#openAccountsPass}, the mempool's and the forge's
   * snapshot unions) resolves them. Without them a pinned pass overlay never covers an interval
   * account and {@link #requireAccountBalanceIntervals} would answer "unregistered" for a
   * registered account. Carried at every generation: a union naming an account too many costs a
   * lookup, while the verdict stays with {@link #requireAccountBalanceIntervals}.
   */
  private static List<com.zw3rk.bean.ledger.conway.Credential> intervalAccountReads(
      DecodedLevelFields fields) {
    Optional<AccountBalanceIntervals> bounds = fields.accountBalanceIntervals();
    Optional<AccountBalanceIntervals> starting = fields.startingAccountBalanceIntervals();
    if (bounds.isEmpty() && starting.isEmpty()) {
      return List.of();
    }
    Set<com.zw3rk.bean.ledger.conway.Credential> reads = new java.util.LinkedHashSet<>();
    bounds.ifPresent(b -> collectIntervalCredentials(b, reads));
    starting.ifPresent(b -> collectIntervalCredentials(b, reads));
    return List.copyOf(reads);
  }

  /**
   * The {@code direct_deposits} (body key 25) of {@code body} that its generation applies, as the
   * Conway projection carries them (E17): every entry from {@code prototype-2026w36} on, none
   * before.
   *
   * <p>From w36 on a direct deposit is produced value of its level and is paid into the account
   * after the level's certificates: cardano-ledger {@code 1587f21a} (the w36 ledger), the pin
   * {@code a8202cd7f3} and the Leios testnet's {@code d93c6546} all have {@code localProducedValue}
   * end with {@code inject (fold (unDirectDeposits ...))} ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:145}) and ENTITIES / SUBENTITIES apply
   * {@code applyDirectDeposits} after CERTS / SUBCERTS ({@code d93c6546}, {@code
   * Rules/Entities.hs:306-310}, {@code Rules/SubEntities.hs:275-277}). The w35 ledger {@code
   * f3104f00} has neither: it checks the deposit's network only ({@code Rules/Utxo.hs:304}), so a
   * w35 projection carries none and nothing about a w35 transaction changes. {@code
   * cardano-ledger-conway-1.22.1.0} has no direct-deposit rule at all; the owner's ruling of
   * 2026-10-14 is to follow {@code d93c6546} for the Dijkstra era.
   */
  private static List<Transaction.DirectDeposit> appliedDirectDeposits(DijkstraTransaction body) {
    return appliedDirectDeposits(new DecodedLevelFields(body));
  }

  private static List<Transaction.DirectDeposit> appliedDirectDeposits(DecodedLevelFields fields) {
    if (!fields.body().prototype().atLeast(LeiosPrototype.W42)) {
      return List.of();
    }
    return fields
        .directDeposits()
        .map(
            deposits ->
                deposits.entries().stream()
                    .map(e -> new Transaction.DirectDeposit(e.rewardAccount(), e.coin()))
                    .toList())
        .orElse(List.of());
  }

  /**
   * Validate the Dijkstra-only body keys 25 {@code direct_deposits}, 26 {@code
   * account_balance_intervals} and (top level, {@code prototype-2026w36}) 27 {@code
   * starting_account_balance_intervals} — applying every phase-1 check bean can enforce and
   * gracefully deferring the parts that are state-dependent (or not yet wired even in the reference
   * ledger). Called per level (top-level body AND each sub-transaction body), mirroring
   * cardano-ledger, which applies these rules at every level.
   *
   * <h2>direct_deposits (key 25) — network-id check enforced; conservation N/A</h2>
   *
   * The <b>only</b> phase-1 UTXO-rule check Dijkstra adds for {@code direct_deposits} is the
   * reward-account network-id check ({@code validateWrongNetworkInDirectDeposit} / {@code
   * WrongNetworkInDirectDeposit}, Dijkstra {@code Rules/Utxo.hs}): every reward-account key must be
   * on the configured network ({@code aaNetworkId a /= netId}). bean enforces it here when a
   * network is configured ({@code networkId >= 0}), exactly as Conway checks withdrawal / proposal
   * reward accounts ({@code account[0] & 0x0F}).
   *
   * <p>What else {@code direct_deposits} does depends on the generation (E17). Under {@code
   * prototype-2026w35} (ledger {@code f3104f00}) nothing: it is no conservation term and no account
   * is credited. From {@code prototype-2026w36} on (ledger {@code 1587f21a}, the pin {@code
   * a8202cd7f3}, the Leios testnet's {@code d93c6546}) the coin is produced value of the level that
   * declares it ({@code UTxO.hs:145}, {@code localProducedValue}) and ENTITIES / SUBENTITIES pay it
   * into the account after the level's certificates ({@code d93c6546} {@code
   * Rules/Entities.hs:306-310}, {@code Rules/SubEntities.hs:275-277}). The Conway projection
   * carries the entries in that case only ({@link #appliedDirectDeposits}), so Conway's
   * conservation, the aggregate, the pass overlay and the stake fold all read them from there.
   *
   * <h2>account_balance_intervals (key 26) — structural + network checks here; balance-bound in
   * {@link #requireAccountBalanceIntervals}</h2>
   *
   * The interval's <b>structural</b> validity is enforced by decoding it ({@link
   * AccountBalanceIntervals#decode}): each interval is a well-formed 2-element {@code [lower/nil,
   * upper/nil]} with at least one bound present (the upstream {@code "Both interval bounds cannot
   * be nil."} invariant, {@code Dijkstra/Scripts.hs}). The <b>balance-bound</b> check itself
   * ({@code lower <= resultingBalance < upper}) is <em>state-dependent</em> (it needs the account's
   * resulting balance): it is enforced by {@link #requireAccountBalanceIntervals}, which runs on
   * the phase-2-valid arm once account state is available, checking every level's intervals against
   * the accounts as the earlier levels leave them. This method performs the stateless half —
   * structural validity plus the network check below — so a malformed interval or a wrong-network
   * account is rejected as part of phase-1 on either arm.
   *
   * <p>The {@code prototype-2026w36} map is keyed by reward account, and its network is judged
   * here, as {@code WrongNetworkInAccountBalanceIntervals} (Q21, {@link #requireIntervalNetwork}):
   * that half of the rule reads no account state.
   *
   * <h2>starting_account_balance_intervals (key 27) — structural check enforced</h2>
   *
   * The {@code prototype-2026w36} top-level key 27 has key 26's type, {@code
   * AccountBalanceIntervals}, and the reference decodes it with the body and fails on an empty map
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:454-461}; the type is {@code
   * Scripts.hs:654-703}). {@link DijkstraTx#decodeBody} keeps the value as one raw item, so it is
   * decoded here like key 26: a value that is no non-empty map of reward account to interval, with
   * no repeated account, is refused. Its network is judged as key 26's ({@code
   * WrongNetworkInStartingAccountBalanceIntervals}, Q21); its state-dependent rest ({@code
   * validateStartingAccountBalanceIntervals}, {@code Rules/Entities.hs:445-458}) is deferred with
   * key 26's.
   */
  private void validateDirectDepositsAndIntervals(DecodedLevelFields fields, boolean phase2Valid) {
    DijkstraTransaction body = fields.body();
    fields
        .directDeposits()
        .ifPresent(
            deposits -> {
              if (!phase2Valid) {
                return;
              }
              List<byte[]> wrong = deposits.wrongNetworkAccounts(networkId);
              if (!wrong.isEmpty()) {
                throw new ValidationException(
                    "direct deposit reward account on wrong network (expected "
                        + networkId
                        + ", "
                        + wrong.size()
                        + " offending account(s)) in tx "
                        + idHex(body));
              }
            });
    // Decoding the intervals enforces the structural invariant (well-formed 2-element interval,
    // both
    // bounds not both nil); the balance-bound check itself is state-dependent and deferred (see the
    // Javadoc). We decode here so a malformed interval is rejected as part of phase-1.
    // Q21: the network half is not state-dependent, and is judged here when ENTITIES/SUBENTITIES
    // runs (phase2Valid).
    fields
        .accountBalanceIntervals()
        .ifPresent(
            intervals -> {
              if (phase2Valid) {
                requireIntervalNetwork(intervals, "WrongNetworkInAccountBalanceIntervals", body);
              }
            });
    // C13: key 27 is the same type and is kept by decodeBody as one raw item, so it is decoded
    // here for the same reason (TxBody.hs:454-461 at a8202cd7f3). A sub level never carries it.
    fields
        .startingAccountBalanceIntervals()
        .ifPresent(
            intervals -> {
              if (phase2Valid) {
                requireIntervalNetwork(
                    intervals, "WrongNetworkInStartingAccountBalanceIntervals", body);
              }
            });
    // The STATE-DEPENDENT half of 26 (account_balance_intervals' balance-bound `lower <=
    // resultingBalance < upper`) is enforced by requireAccountBalanceIntervals when account state
    // is available (phase-2-valid arm); without account state it stays a graceful skip, not a
    // false-reject — pinned by DijkstraDeferredSetTest. Key 25's account-state half is applied
    // from w36 on (E17, appliedDirectDeposits), and its registered-account check
    // (DirectDepositAccountsMissing, Q22) is requireDirectDepositAccounts: it needs the accounts
    // after the level's certificates.
  }

  /**
   * Q21: every reward account an {@code account_balance_intervals} (key 26) or {@code
   * starting_account_balance_intervals} (key 27) map names is on the ledger's network.
   *
   * <p>cardano-ledger {@code d93c6546}: ENTITIES runs {@code validateAccountBalanceIntervals} and
   * {@code validateStartingAccountBalanceIntervals} on the top transaction ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:283-284}) and SUBENTITIES the
   * first on every sub-transaction ({@code Rules/SubEntities.hs:260}); each starts with {@code
   * failureOnNonEmptySet wrongNetwork (WrongNetworkIn…AccountBalanceIntervals network)} over the
   * accounts whose {@code aaNetworkId} differs ({@code Entities.hs:467-471}, {@code :481-513}). The
   * pin {@code a8202cd7f3} is the same ({@code Entities.hs:286-287}, {@code :417-460}). The w35
   * ledger {@code f3104f00} keys the map by credential and has no such rule; a w35 map names no
   * network ({@link AccountBalanceIntervals#wrongNetworkAccounts}). The membership half of the same
   * rules stays deferred; the balance-bound half is enforced by {@link
   * #requireAccountBalanceIntervals} when account state is available (see {@link
   * #validateDirectDepositsAndIntervals}). A no-op when no network is configured.
   */
  private void requireIntervalNetwork(
      AccountBalanceIntervals intervals, String failure, DijkstraTransaction body) {
    List<byte[]> wrong = intervals.wrongNetworkAccounts(networkId);
    if (!wrong.isEmpty()) {
      throw new ValidationException(
          "account balance interval reward account on wrong network (expected "
              + networkId
              + ", "
              + wrong.size()
              + " offending account(s); "
              + failure
              + ") in tx "
              + idHex(body));
    }
  }

  /**
   * Validate a body's {@code required_top_level_guards} (key 24). The key is a
   * sub-transaction-body-only key under {@code prototype-2026w35} and is allowed on top-level and
   * sub-transaction bodies from {@code prototype-2026w36} on ({@link DijkstraTx#decodeBody}); the
   * relays' {@code cardano-ledger-conway-1.22.1.0} reads it in a sub-transaction body alone ({@code
   * Dijkstra/TxBody.hs:408-414}), so there a top-level body that carries it does not decode,
   * whatever its datums (P17). The reference runs the one function at both levels (cardano-ledger
   * {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:461-490}): UTXOW on the top-level
   * body, failing {@code MalformedGuardDatums} ({@code :317}), and SUBUTXOW on each sub-transaction
   * body, failing {@code SubMalformedGuardDatums} ({@code Rules/SubUtxow.hs:269}). {@code topLevel}
   * says which of the two this call is.
   *
   * <p>{@code validateGuardDatums} requires a key-hash <em>or</em> native-script guard credential
   * to carry <b>no</b> datum, and a Plutus-script guard credential to carry one. Both branches are
   * enforced here against the hierarchy-wide provided scripts ({@code nativeScriptHashes} / {@code
   * plutusScriptHashes}): a key-hash entry with a non-nil datum is rejected, as is a native-script
   * entry with a datum or a Plutus-script entry without one. A script hash in neither set is
   * undecidable without the providing witness and stays deferred.
   */
  private void validateRequiredTopLevelGuardDatums(
      DecodedLevelFields fields,
      boolean topLevel,
      Set<String> nativeScriptHashes,
      Set<String> plutusScriptHashes) {
    DijkstraTransaction body = fields.body();
    fields
        .requiredTopLevelGuards()
        .ifPresent(
            guards -> {
              List<com.zw3rk.bean.ledger.conway.Credential> bad =
                  guards.malformedKeyHashGuardDatums();
              List<RequiredTopLevelGuards.Entry> badScripts =
                  guards.malformedScriptGuardDatums(nativeScriptHashes, plutusScriptHashes);
              if (!bad.isEmpty() || !badScripts.isEmpty()) {
                throw new ValidationException(
                    "required_top_level_guards credential carries a forbidden datum state ("
                        + (topLevel ? "MalformedGuardDatums" : "SubMalformedGuardDatums")
                        + "; "
                        + bad.size()
                        + " offending key-hash credential(s), "
                        + badScripts.size()
                        + " offending script credential(s)) in "
                        + (topLevel ? "tx " : "sub-tx ")
                        + idHex(body));
              }
            });
  }

  /**
   * {@code MissingRequiredGuards} (P7): every credential the top transaction or any of its
   * sub-transactions names in {@code required_top_level_guards} (body key 24) must be one of the
   * top transaction's {@code guards} (body key 14). A sub-transaction's key 24 is how it demands a
   * guard of the transaction that carries it; the guard is then witnessed as the top transaction's
   * own ({@link #withGuards}), so a required guard the top transaction does not list is never
   * witnessed at all.
   *
   * <p>The rule, judged once, on the top transaction's UTXOW (cardano-ledger {@code a8202cd7f3},
   * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:309-314}; the revision the
   * Leios testnet runs, {@code d93c6546}, the same lines):
   *
   * <pre>{@code
   * let requiredGuards = Map.keysSet (txBody ^. requiredTopLevelGuardsL)
   *       <> foldMap (Map.keysSet . (^. bodyTxL . requiredTopLevelGuardsL)) subTxs
   *     topLevelGuards = OSet.toSet (txBody ^. guardsTxBodyL)
   *     missingGuards  = requiredGuards `Set.difference` topLevelGuards
   * runTestOnSignal $ failureOnNonEmptySet missingGuards MissingRequiredGuards
   * }</pre>
   *
   * A credential is compared whole, its kind (key hash or script hash) included. The relays' {@code
   * cardano-ledger-conway-1.22.1.0} runs no rule on a sub-transaction and has no such test; the
   * owner's ruling of 2026-10-14 is to follow {@code d93c6546} for the Dijkstra era.
   */
  private static void requireRequiredTopLevelGuardsAreGuards(
      DecodedLevelFields top, List<DecodedLevelFields> subFields) {
    Set<com.zw3rk.bean.ledger.conway.Credential> missing = new java.util.LinkedHashSet<>();
    top.requiredTopLevelGuards().ifPresent(g -> addCredentials(g, missing));
    for (DecodedLevelFields sub : subFields) {
      sub.requiredTopLevelGuards().ifPresent(g -> addCredentials(g, missing));
    }
    if (missing.isEmpty()) {
      return;
    }
    top.guards().ifPresent(guards -> guards.credentials().forEach(missing::remove));
    if (!missing.isEmpty()) {
      throw new ValidationException(
          "required_top_level_guards name "
              + missing.size()
              + " credential(s) the transaction's guards do not list (MissingRequiredGuards): "
              + missing
              + " in tx "
              + idHex(top.body()));
    }
  }

  private static void addCredentials(
      RequiredTopLevelGuards guards, Set<com.zw3rk.bean.ledger.conway.Credential> into) {
    for (RequiredTopLevelGuards.Entry entry : guards.entries()) {
      into.add(entry.credential());
    }
  }

  /**
   * The witness set typed through the reused Conway decoder. {@link Optional#empty()} signals a
   * Dijkstra witness-set novelty Conway cannot type; we <em>recognise</em> which one ({@link
   * DijkstraWitnessSet}) so the deferral reason is explicit:
   *
   * <ul>
   *   <li>a {@code script_require_guard} native arm ({@code [6, credential]}) — the Conway decoder
   *       of the era types it (decoder version 12, T14) and its {@code RequireGuard cred ∈ guards}
   *       is judged with the native scripts, so this arm is recognised here only beside another
   *       construct that decoder refuses, in a malformed witness set;
   *   <li>a {@code guarding} redeemer (redeemer_tag 6) — a Plutus guard, deferred before {@link
   *       LeiosPrototype#W42} and judged from it ({@link #w41Witnesses});
   *   <li>PlutusV4 witness scripts (key 8, from {@link LeiosPrototype#W42}) — judged with it;
   *   <li>anything else that fails to type — a genuinely malformed/unsupported witness set.
   * </ul>
   *
   * A transaction with a deferred witness set is refused with a reason naming the recognised
   * novelty.
   */
  private static WitnessSet requireTypedWitnessSet(DijkstraTx.DecodedTransaction decoded) {
    LeiosPrototype generation = decoded.body().prototype();
    Optional<WitnessSet> typed =
        w41Witnesses(decoded.witnessSet(), decoded.rawWitnessSet(), generation, decoded.body());
    if (typed.isPresent()) {
      return typed.get();
    }
    throw new ValidationException(
        "Dijkstra witness-set novelty not yet validated (deferred): "
            + deferralReason(decoded.rawWitnessSet(), generation)
            + " in tx "
            + idHex(decoded.body()));
  }

  /** A deferred witness set's reason: the novelty it carries. */
  private static String deferralReason(byte[] rawWitnessSet, LeiosPrototype generation) {
    return switch (DijkstraWitnessSet.recognise(rawWitnessSet, generation)) {
      case SCRIPT_REQUIRE_GUARD ->
          "a construct the decoder refuses beside a script_require_guard native arm (the arm"
              + " itself is typed and judged)";
      case GUARDING_REDEEMER -> "guarding redeemer (Plutus guard — phase-2/M5)";
      case PLUTUS_V4_SCRIPTS -> "Plutus V4 witness scripts, key 8 (Plutus V4 — phase-2/M5)";
      case NONE -> "unsupported witness-set construct";
    };
  }

  /**
   * J4, Plutus V4 step L6: a level's witness set, typed. The Conway decoder's typing ({@code
   * conwayTyped}) when it has one; else, under {@link LeiosPrototype#W42} or later, a witness set
   * whose novelty is a guarding redeemer or PlutusV4 witness scripts (key 8) is typed by the W41
   * decoder ({@link DijkstraPhase2.Witnesses#of}: redeemer tag 6 is {@link
   * WitnessSet.Redeemer.Tag#GUARD}; key 8 is read by {@link DijkstraWitnessSet#plutusV4Scripts},
   * which the TX-10 script-witness rules count, {@link LedgerValidator#setPlutusV4WitnessScripts})
   * and judged like any other. Every earlier generation keeps the deferral.
   *
   * <p>The rule: a redeemer key {@code [6, index]} is {@code DijkstraGuarding} (cardano-ledger pin
   * {@code a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:177};
   * {@code cardano-ledger-conway-1.22.1.0} {@code :158}; {@code 505fa722} {@code :181}), a purpose
   * like the others that UTXOW and UTXO judge and UTXOS runs. Its script must be PlutusV4
   * (PlutusV1-V3 refuse a script-hash guard), which runs only from rc-2026w41 ({@code
   * eraMaxLanguage}, {@code 505fa722} {@code Dijkstra/Scripts.hs:485}; {@code PlutusV3} at the w36
   * line's {@code d93c6546}, {@code :469}): hence the owner's ruling of 2026-10-14, deferred for
   * w36, judged for W41.
   *
   * <p>Key 8 is a field of the witness set at rc-2026w41 only ({@code 505fa722} {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}, its scripts in the one scripts map
   * {@code babbageMissingScripts} reads, {@code Dijkstra/Rules/Utxow.hs:264-277}); the pin, {@code
   * d93c6546} and the relays refuse it at decode ({@code TxWits.hs:649-650}, relays {@code :652}),
   * so before W41 nothing reaches here with it. A witness set the W41 decoder refuses is malformed
   * under that generation and is refused, not deferred.
   */
  private static Optional<WitnessSet> w41Witnesses(
      Optional<WitnessSet> conwayTyped,
      byte[] rawWitnessSet,
      LeiosPrototype generation,
      DijkstraTransaction level) {
    if (conwayTyped.isPresent()) {
      return conwayTyped;
    }
    DijkstraWitnessSet.Novelty novelty =
        generation.atLeast(LeiosPrototype.W42)
            ? DijkstraWitnessSet.recognise(rawWitnessSet, generation)
            : DijkstraWitnessSet.Novelty.NONE;
    if (novelty != DijkstraWitnessSet.Novelty.GUARDING_REDEEMER
        && novelty != DijkstraWitnessSet.Novelty.PLUTUS_V4_SCRIPTS) {
      return Optional.empty();
    }
    DijkstraPhase2.Witnesses witnesses;
    try {
      witnesses = DijkstraPhase2.Witnesses.of(rawWitnessSet, generation);
    } catch (IllegalStateException | com.zw3rk.bean.cbor.CborException malformed) {
      throw new ValidationException(
          "Dijkstra witness set does not decode under "
              + generation
              + ": "
              + malformed.getMessage()
              + " in tx "
              + idHex(level));
    }
    return Optional.of(witnesses.typed());
  }

  /**
   * Materialise the entries the Conway delegate needs — the spending inputs and reference inputs —
   * from the read-only view into a fresh map. Inputs missing from the view are simply absent from
   * the map; the delegate's UTXO rule reports them as {@code BadInputsUTxO}. A reference input not
   * in the view contributes nothing (its absence is a separate validation concern Conway already
   * tolerates).
   */
  private Map<Transaction.Input, UtxoEntry> resolveInputs(Transaction conway) {
    Map<Transaction.Input, UtxoEntry> resolved = new HashMap<>();
    for (Transaction.Input input : conway.inputs()) {
      view.resolve(input).ifPresent(entry -> resolved.put(input, entry));
    }
    for (Transaction.Input input : conway.referenceInputs()) {
      view.resolve(input).ifPresent(entry -> resolved.put(input, entry));
    }
    for (Transaction.Input input : conway.collateral().inputs()) {
      view.resolve(input).ifPresent(entry -> resolved.put(input, entry));
    }
    return resolved;
  }

  private static String idHex(DijkstraTransaction body) {
    return idHex(body.txId());
  }

  private static String idHex(byte[] txId) {
    return HEX.formatHex(txId);
  }
}
