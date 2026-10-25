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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongUnaryOperator;

/**
 * P8: the block-path judge of a Dijkstra {@code sub_transactions} hierarchy (top-level body key
 * 23), for one leg of {@link BlockValidator}.
 *
 * <p><b>Why it exists.</b> The Conway decoder refuses key 23, so {@link ConwayBlockBody} keeps such
 * a transaction of a Dijkstra block as raw parts ({@code decoded() == false}) once the Dijkstra
 * decoder has read it. {@link BlockValidator} skipped every such transaction on every pass, so a
 * block whose hierarchy was unbalanced or unwitnessed raised no divergence and was adopted, while
 * the armed {@link TxLevelProjection} folded every level of it into the UTxO. This judge runs the
 * Dijkstra rules on it instead ({@link DijkstraLedgerValidator#validate}: every level's inputs and
 * witnesses, native scripts, guards, aggregate value conservation, the parent's fee and
 * collateral), so an enforcing validator refuses the block, and applies what it accepts to the
 * leg's state so the next transaction is judged against it.
 *
 * <p><b>The rule.</b> BBODY applies LEDGERS to every transaction of the block and one failure fails
 * the block; for a Dijkstra transaction LEDGER runs SUBLEDGERS over every sub-transaction and then
 * UTXOW on the top transaction, whose UTXO judges conservation over the whole hierarchy
 * (cardano-ledger {@code a8202cd7f3}: {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/
 * Bbody.hs:344,363}, {@code Rules/Ledger.hs:401-414, 471-482}, {@code Rules/Utxo.hs:402-409},
 * {@code UTxO.hs:90-117}; {@code cardano-ledger-conway-1.22.1.0}: {@code Dijkstra/Rules/
 * Bbody.hs:342-345}, {@code Rules/Ledger.hs:416-425}, {@code Rules/Utxo.hs:280-285}, {@code
 * UTxO.hs:60-113}). The owner's reference for the Dijkstra era, the Leios testnet's ledger {@code
 * d93c6546}, has the same shape ({@code Rules/Ledger.hs:388-472}, {@code Rules/Utxo.hs:363}).
 *
 * <p><b>Decide and fold run one projection.</b> The levels applied here are {@link
 * TxLevelProjection#levelsOf} of the projection the UTxO and σ folds use, so an accepted hierarchy
 * leaves exactly the outputs, under each level's own id, that the folds create, and one that
 * projection will not fold is judged but not applied, as the folds do not apply it ({@link
 * #judge}). The transactions judged here are the raw-parts transactions that projection claims
 * ({@link TxLevelProjection#claimsRawParts}): every hierarchy, and a single-level transaction whose
 * only Dijkstra novelty is its witness set (a guarding redeemer under W36 or W41, or Plutus V4
 * witness scripts under W41), which is one level. Under W36, a single-level transaction carrying a
 * guarding redeemer has its Phase-1 rules monitored here by default ({@link
 * #w36GuardPhase1MonitoredCount()}) and enforced when {@link #W36_GUARD_PHASE1_ENFORCE_PROP} is
 * enabled, while guarding-redeemer Phase-2 evaluation requires W41. It is an ordinary transaction
 * of the era (cardano-ledger pin {@code a8202cd7f3} {@code Dijkstra/Rules/Bbody.hs:358-366} runs
 * LEDGERS over every transaction; {@code 1.22.1.0} {@code :342-345}), so it is judged by the same
 * rules.
 *
 * <p><b>The leg's state.</b> One judge per leg, built only for a leg that carries a hierarchy (a
 * leg without one is judged exactly as before). It shares the leg's UTxO overlay and reward-account
 * pass overlay with the leg's Conway {@link LedgerValidator}, so both see each other's spends,
 * outputs, drains and registrations in block order. The certificate and governance state are held
 * by the Conway validator privately, so this judge keeps a copy advanced the way that validator
 * advances its own ({@link #conwayAccepted}, mirroring {@code
 * LedgerValidator#recordCertificateEffects} and {@code #recordGovernanceEffects}), judges each
 * hierarchy against it, and hands the result back to the Conway validator once a hierarchy is
 * accepted.
 *
 * <p><b>A chain-invalid hierarchy</b> ({@code is_valid = false}) consumes the parent's collateral
 * only. It is judged by the same {@link DijkstraLedgerValidator#validate}, against a scratch
 * account overlay so that it drains nothing in the pass, and its collateral is judged whatever its
 * redeemers (see {@link #judge}). That validator reads the chain's is_valid for one rule only: from
 * rc-2026w41 on, value conservation binds on the valid arm alone (cardano-ledger {@code 505fa722},
 * {@code Dijkstra/Rules/Utxo.hs:369-387}; LF4). So its ENTITIES rules (the withdrawal amounts and
 * accounts, the direct-deposit accounts) and the batch reference-script cap, which LEDGER runs only
 * for a valid transaction ({@code a8202cd7f3} {@code Dijkstra/Rules/Ledger.hs:419-466}, ENTITIES at
 * {@code :431}; {@code d93c6546} alike), also bind on that arm here. That is stricter than the
 * network on the invalid arm, which the P8 report lists.
 */
public final class BlockHierarchyJudge {

  /**
   * System property enabling Phase-1 refusal on W36 guarding-redeemer ({@link #isFoldedOnly})
   * transactions. Default {@code false} (count-only: count and log divergences without refusing a
   * block on live magic-164 until history is counted).
   */
  public static final String W36_GUARD_BLOCK_ENFORCE_PROP = "cardano.bean.w36Guard.blockEnforce";

  public static final String W36_GUARD_PHASE1_ENFORCE_PROP = "cardano.bean.w36guard.phase1Enforce";

  private static final AtomicLong W36_GUARD_PHASE1_MONITORED = new AtomicLong();

  private static final System.Logger LOG = System.getLogger(BlockHierarchyJudge.class.getName());

  private static boolean isW36GuardEnforceEnabled() {
    return Boolean.getBoolean(W36_GUARD_BLOCK_ENFORCE_PROP)
        || Boolean.getBoolean(W36_GUARD_PHASE1_ENFORCE_PROP);
  }

  public static long w36GuardPhase1MonitoredCount() {
    return W36_GUARD_PHASE1_MONITORED.get();
  }

  public static void resetW36GuardPhase1MonitoredCountForTest() {
    W36_GUARD_PHASE1_MONITORED.set(0L);
  }

  private final TxLevelProjection levels;
  private final Map<Transaction.Input, UtxoEntry> view;
  private final ProtocolParams params;
  private final int networkId;
  private final RewardAccountView accounts;
  private final RewardAccountView.Overlay accountsPass;
  private final LedgerValidator.PoolVrfKeyHashSource vrf;
  private final boolean certStateRequired;
  private final boolean govStateRequired;

  /**
   * The slot → epoch map the pool-retirement bound needs (CON4-4), as the leg's Conway validator is
   * wired (see {@code BlockValidator.openLeg}). Null when unwired: the bound stays inert, as
   * before.
   */
  private final LongUnaryOperator epochOfSlot;

  /**
   * The generation a hierarchy is decoded under: the armed one in production; a test may judge a
   * leg under {@link LeiosPrototype#W42}, which cannot be armed yet (J4).
   */
  private final LeiosPrototype generation;

  /** The leg's certificate state as the Conway validator holds it: base, then accepted effects. */
  private CertState certState;

  /** The leg's governance state, likewise. */
  private GovState govState;

  /**
   * @param view the leg's UTxO overlay, the very map the leg's Conway validator spends from
   * @param accounts the reward-account view the leg's Conway validator was wired with
   * @param accountsPass the pass overlay pinned into the leg's Conway validator, or null
   * @param certState the certificate state the leg's Conway validator was wired with, or null
   * @param govState the governance state the leg's Conway validator was wired with, or null
   * @param generation the generation the leg is judged under (the armed one in production)
   */
  BlockHierarchyJudge(
      TxLevelProjection levels,
      Map<Transaction.Input, UtxoEntry> view,
      ProtocolParams params,
      int networkId,
      RewardAccountView accounts,
      RewardAccountView.Overlay accountsPass,
      LedgerValidator.PoolVrfKeyHashSource vrf,
      boolean certStateRequired,
      boolean govStateRequired,
      CertState certState,
      GovState govState,
      LeiosPrototype generation) {
    this(
        levels,
        view,
        params,
        networkId,
        accounts,
        accountsPass,
        vrf,
        certStateRequired,
        govStateRequired,
        certState,
        govState,
        generation,
        null);
  }

  /**
   * @param epochOfSlot the slot → epoch map the pool-retirement bound needs (CON4-4), or null to
   *     leave the bound inert
   */
  BlockHierarchyJudge(
      TxLevelProjection levels,
      Map<Transaction.Input, UtxoEntry> view,
      ProtocolParams params,
      int networkId,
      RewardAccountView accounts,
      RewardAccountView.Overlay accountsPass,
      LedgerValidator.PoolVrfKeyHashSource vrf,
      boolean certStateRequired,
      boolean govStateRequired,
      CertState certState,
      GovState govState,
      LeiosPrototype generation,
      LongUnaryOperator epochOfSlot) {
    this.levels = levels;
    this.view = view;
    this.params = params;
    this.networkId = networkId;
    this.accounts = accounts;
    this.accountsPass = accountsPass;
    this.vrf = vrf;
    this.certStateRequired = certStateRequired;
    this.govStateRequired = govStateRequired;
    this.certState = certState;
    this.govState = govState;
    this.generation = generation;
    this.epochOfSlot = epochOfSlot;
  }

  /**
   * Whether {@code bt} is judged by {@code levels} ({@link TxLevelProjection#judgesRawParts}): a
   * hierarchy or, from rc-2026w41 on, a single-level transaction whose only novelty is its witness
   * set. The fold's wider {@link TxLevelProjection#claimsRawParts} also includes a W36 guarding
   * redeemer ({@link #isFoldedOnly}), whose Phase-1 rules are enforced here while guarding-redeemer
   * Phase-2 evaluation requires W41.
   */
  static boolean isHierarchy(ConwayBlockBody.BlockTransaction bt, TxLevelProjection levels) {
    return !bt.decoded() && levels.judgesRawParts(bt.bodyBytes(), bt.witnessBytes());
  }

  /**
   * Whether {@code bt} is kept as raw parts ({@code !bt.decoded()}), not claimed by {@link
   * TxLevelProjection#judgesRawParts} ({@code !levels.judgesRawParts}), yet folded by the UTxO and
   * σ folds ({@link TxLevelProjection#claimsRawParts}): historically a single-level transaction
   * whose witness set carries a guarding redeemer, claimed but not judged under the retired {@code
   * prototype-2026w36} generation; under {@link LeiosPrototype#W42} it is judged, so this arm no
   * longer fires for it.
   */
  static boolean isFoldedOnly(ConwayBlockBody.BlockTransaction bt, TxLevelProjection levels) {
    return !bt.decoded()
        && !levels.judgesRawParts(bt.bodyBytes(), bt.witnessBytes())
        && levels.claimsRawParts(bt.bodyBytes(), bt.witnessBytes());
  }

  /**
   * Whether any transaction of {@code bodies} is judged or folded here ({@link #isHierarchy} or
   * {@link #isFoldedOnly}).
   */
  static boolean anyHierarchy(List<ConwayBlockBody> bodies, TxLevelProjection levels) {
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (isHierarchy(bt, levels) || isFoldedOnly(bt, levels)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * What a leg's credential unions (reward accounts, certificate state) must name for {@code bt}:
   * the transaction itself when it decoded, the Conway projection of every level when it is judged
   * or folded here ({@link #isHierarchy}, {@link #isFoldedOnly}; {@link
   * DijkstraLedgerValidator#levelProjections}, {@link TxLevelProjection#levelsOf}), and nothing for
   * any other transaction kept as raw parts, which no rule here judges or folds. One that does not
   * decode names nothing: {@link #judge} refuses it.
   *
   * @param generation the generation the leg's judge decodes under, so that the union names what
   *     {@link #judge} will read
   */
  static List<Transaction> judgedTransactions(
      ConwayBlockBody.BlockTransaction bt, TxLevelProjection levels, LeiosPrototype generation) {
    if (bt.decoded()) {
      return List.of(bt.tx());
    }
    if (isFoldedOnly(bt, levels)) {
      try {
        return levels.levelsOf(bt.bodyBytes()).stream().map(TxLevelProjection.TxLevel::tx).toList();
      } catch (RuntimeException undecodable) {
        return List.of();
      }
    }
    if (!isHierarchy(bt, levels)) {
      return List.of();
    }
    try {
      return DijkstraLedgerValidator.levelProjections(decode(bt, generation));
    } catch (RuntimeException undecodable) {
      return List.of();
    }
  }

  /** Whether this judge decides or folds {@code bt}. */
  boolean claims(ConwayBlockBody.BlockTransaction bt) {
    return isHierarchy(bt, levels) || isFoldedOnly(bt, levels);
  }

  /**
   * The leg's Conway validator accepted {@code bt}: advance the certificate and governance state as
   * it advanced its own. A chain-invalid transaction changes neither (it reaches neither CERTS nor
   * GOV).
   */
  void conwayAccepted(ConwayBlockBody.BlockTransaction bt) {
    if (bt.valid()) {
      record(bt.tx());
    }
  }

  /**
   * Judge the hierarchy {@code bt} at {@code slot} (or the claimed single-level transaction {@code
   * bt}, which is one level; {@link #isHierarchy}, {@link #isFoldedOnly}). When it is accepted its
   * levels are applied to the leg's UTxO overlay and pass account overlay, and the certificate and
   * governance state it leaves are handed to {@code conway}.
   *
   * <p>A hierarchy the folds' projection will not fold ({@link TxLevelProjection#levelsOf} refuses
   * it: today a sub level carrying certificates or governance, which batch b200 is to fold) is
   * judged all the same, against a scratch account overlay, and is not applied: the UTxO and σ
   * folds skip it whole and the σ-fold census counts it, as before. It is not refused for that
   * alone, because the ledger the Dijkstra era follows applies it.
   *
   * @return null when accepted, else why it is refused; a refused hierarchy changes nothing
   */
  String judge(ConwayBlockBody.BlockTransaction bt, long slot, LedgerValidator conway) {
    return judge(bt, slot, conway, null);
  }

  /**
   * {@link #judge(ConwayBlockBody.BlockTransaction, long, LedgerValidator)} over an already-decoded
   * hierarchy: {@code preDecoded} carries the {@link #decode(ConwayBlockBody.BlockTransaction,
   * LeiosPrototype)} outcome the phase-2 pass computed, so the hierarchy is not decoded twice. A
   * {@code null} {@code preDecoded} decodes here, exactly once.
   */
  String judge(
      ConwayBlockBody.BlockTransaction bt,
      long slot,
      LedgerValidator conway,
      BlockValidator.PreDecodedHierarchy preDecoded) {
    // The levels the folds will apply, first, so that a hierarchy they will not fold records
    // nothing in the pass overlay while it is judged.
    List<TxLevelProjection.TxLevel> hierarchy;
    RuntimeException unfoldable = null;
    try {
      hierarchy = levels.levelsOf(bt.bodyBytes());
    } catch (RuntimeException refused) {
      hierarchy = null;
      unfoldable = refused;
    }
    boolean foldedOnly = !isHierarchy(bt, levels) && isFoldedOnly(bt, levels);
    boolean enforceFoldedOnly = isW36GuardEnforceEnabled();
    if (foldedOnly) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ slot "
              + slot
              + ": transaction "
              + HexFormat.of().formatHex(bt.tx().txId())
              + " carries a guarding redeemer (redeemer_tag = 6) under "
              + generation
              + ": "
              + (enforceFoldedOnly ? "enforcing" : "monitoring")
              + " Phase-1 rules while guarding-redeemer Phase-2 evaluation requires W41");
    }
    if (!foldedOnly || enforceFoldedOnly) {
      try {
        DijkstraTx.DecodedTransaction decoded =
            preDecoded != null ? preDecoded.decodedOrThrow() : decode(bt, generation);
        if (foldedOnly && decoded.witnessSet().isEmpty()) {
          WitnessSet typedWitnesses =
              DijkstraPhase2.Witnesses.of(decoded.rawWitnessSet(), LeiosPrototype.W42).typed();
          decoded =
              new DijkstraTx.DecodedTransaction(
                  decoded.body(),
                  Optional.of(typedWitnesses),
                  decoded.rawBody(),
                  decoded.rawWitnessSet(),
                  decoded.rawAuxiliaryData(),
                  decoded.valid());
        }
        // LF4: the chain's is_valid, which from rc-2026w41 on decides whether conservation binds.
        validateFolding(
            validatorFor(bt.valid() && hierarchy != null), decoded, slot, bt.valid(), conway);
        if (!bt.valid()) {
          // The invalid arm consumes the parent's collateral and creates its collateral return, so
          // the collateral is judged whatever the redeemers, as LedgerValidator#applyInvalid judges
          // a chain-invalid transaction's. Upstream takes a chain-invalid transaction only when a
          // script fails (ValidationTagMismatch PassedUnexpectedly: a8202cd7f3
          // Alonzo/Rules/Utxos.hs:229-238; 1.22.1.0 :273), so only with redeemers, where it judges
          // the collateral too (validateBatchCollateral, Dijkstra/Rules/Utxo.hs:297-315).
          new LedgerValidator(view, params, networkId)
              .requireCollateralRules(DijkstraLedgerValidator.conwayProjection(decoded));
        }
      } catch (ValidationException refused) {
        return refused.getMessage();
      } catch (RuntimeException unjudged) {
        // Not a rule verdict (a decode or state-coverage failure): nothing was judged, and an
        // enforcing caller must not take a block it could not check.
        return "NOT JUDGED: the Dijkstra transaction hierarchy could not be judged: " + unjudged;
      }
    } else {
      try {
        DijkstraTx.DecodedTransaction decoded =
            preDecoded != null ? preDecoded.decodedOrThrow() : decode(bt, generation);
        if (decoded.witnessSet().isEmpty()) {
          WitnessSet typedWitnesses =
              DijkstraPhase2.Witnesses.of(decoded.rawWitnessSet(), LeiosPrototype.W42).typed();
          decoded =
              new DijkstraTx.DecodedTransaction(
                  decoded.body(),
                  Optional.of(typedWitnesses),
                  decoded.rawBody(),
                  decoded.rawWitnessSet(),
                  decoded.rawAuxiliaryData(),
                  decoded.valid());
        }
        validateFolding(validatorFor(false), decoded, slot, bt.valid(), conway);
        if (!bt.valid()) {
          new LedgerValidator(view, params, networkId)
              .requireCollateralRules(DijkstraLedgerValidator.conwayProjection(decoded));
        }
      } catch (RuntimeException diverged) {
        W36_GUARD_PHASE1_MONITORED.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠ slot "
                + slot
                + ": W36 guarding-redeemer transaction "
                + HexFormat.of().formatHex(bt.tx().txId())
                + " Phase-1 divergence (monitored, not enforced; set -D"
                + W36_GUARD_PHASE1_ENFORCE_PROP
                + "=true to enforce): "
                + diverged.getMessage());
      }
    }
    if (hierarchy == null) {
      if (!foldedOnly) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠ slot "
                + slot
                + ": transaction hierarchy "
                + HexFormat.of().formatHex(bt.tx().txId())
                + " passes phase-1 but bean does not fold it ("
                + unfoldable.getMessage()
                + "): the UTxO and σ folds skip it whole and the σ-fold census counts it");
      }
      return null;
    }
    apply(hierarchy, bt.valid());
    if (bt.valid()) {
      for (TxLevelProjection.TxLevel level : hierarchy) {
        if (foldedOnly && !enforceFoldedOnly && accountsPass != null) {
          accountsPass.applyValidated(level.tx());
        }
        record(level.tx());
      }
      if (certState != null) {
        conway.setCertState(certState);
      }
      if (govState != null) {
        conway.setGovState(govState);
      }
    }
    return null;
  }

  /**
   * {@code validator.validate(decoded, slot, valid)}, then hand the evidence the validator's
   * per-level delegates counted - the count-first {@code MonitoredRule}s (e.g. {@code
   * SCRIPT_WELL_FORMED}) and this transaction's {@code LEIOS_SUBTX_EXUNITS} and {@code
   * LEIOS_INVALID_ARM} counts to {@code conway}, the leg's validator, whose counters {@link
   * BlockValidator} folds into its lifetime totals. In a {@code finally}: a level judged before a
   * later one refused still counted. A second fold of the same validator adds nothing.
   */
  private static void validateFolding(
      DijkstraLedgerValidator validator,
      DijkstraTx.DecodedTransaction decoded,
      long slot,
      boolean valid,
      LedgerValidator conway) {
    try {
      validator.validate(decoded, slot, valid);
    } finally {
      if (conway != null) {
        validator.foldMonitoredInto(conway);
      }
    }
  }

  /**
   * A validator over the leg's state. {@code applied}: the hierarchy's account effects go to the
   * pass overlay; otherwise (chain-invalid, which drains nothing, or not folded) to a scratch one.
   */
  private DijkstraLedgerValidator validatorFor(boolean applied) {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(
            input -> Optional.ofNullable(view.get(input)), params, networkId);
    // NDC-2: SCRIPT_WELL_FORMED is count-first on a followed block
    validator.setWellFormedCountOnly(true);
    validator.setCertState(certState);
    validator.setGovState(govState);
    validator.setPoolVrfKeyHashSource(vrf);
    // CON4-4: without this the pool-retirement epoch bound is a no-op on the hierarchy path.
    validator.setEpochOfSlot(epochOfSlot);
    if (certStateRequired) {
      validator.requireCertState();
    }
    if (govStateRequired) {
      validator.requireGovState();
    }
    if (accountsPass != null) {
      validator.pinAccounts(applied ? accountsPass : new RewardAccountView.Overlay(accountsPass));
    } else {
      validator.setRewardAccounts(accounts);
    }
    // W42-6 D2: count an invalid-arm treasury or batch ref-script failure. Admission and Gate B
    // never set this, so they still refuse.
    validator.monitorInvalidArm();
    // W42-5-R1 D2: price and cap the top's redeemers. A W42 total that would fail is counted.
    // Admission and Gate B never set this, so they still enforce the total.
    validator.setBlockPath(true);
    return validator;
  }

  /**
   * Apply accepted levels to the leg's UTxO overlay as the UTxO fold does ({@code
   * UtxoBlockDiff.applyLevels}): valid, every level spends its inputs and creates its outputs under
   * its own id; invalid, the parent's collateral is consumed and its collateral return created at
   * the index after its outputs.
   */
  private void apply(List<TxLevelProjection.TxLevel> hierarchy, boolean valid) {
    if (valid) {
      for (TxLevelProjection.TxLevel level : hierarchy) {
        for (Transaction.Input input : level.tx().inputs()) {
          view.remove(input);
        }
        List<Transaction.Output> outputs = level.tx().outputs();
        for (int i = 0; i < outputs.size(); i++) {
          view.put(new Transaction.Input(level.txId(), i), LedgerValidator.entryOf(outputs.get(i)));
        }
      }
      return;
    }
    TxLevelProjection.TxLevel parent = hierarchy.get(hierarchy.size() - 1);
    Transaction.Collateral collateral = parent.tx().collateral();
    if (collateral == null || collateral.isEmpty()) {
      return;
    }
    for (Transaction.Input input : collateral.inputs()) {
      view.remove(input);
    }
    if (collateral.returnOutput() != null) {
      view.put(
          new Transaction.Input(parent.txId(), parent.tx().outputs().size()),
          LedgerValidator.entryOf(collateral.returnOutput()));
    }
  }

  /** A transaction's CERTS and GOV effects, as {@code LedgerValidator} records them. */
  private void record(Transaction tx) {
    if (certState != null && params != null && !tx.certificates().isEmpty()) {
      certState =
          certState.applyCertificates(
              tx.certificates(), params.keyDeposit(), params.poolDeposit(), 0L);
    }
    if (govState != null && !tx.governance().isEmpty()) {
      govState = govState.applyTx(tx.txId(), tx.governance());
    }
  }

  /**
   * The transaction as the Dijkstra decoder reads it, {@code [body, witness_set, aux / nil]}, under
   * {@code generation}, which decides the body keys it admits and, for a guarding redeemer, whether
   * the transaction is judged (J4).
   */
  static DijkstraTx.DecodedTransaction decode(
      ConwayBlockBody.BlockTransaction bt, LeiosPrototype generation) {
    CborWriter tx =
        new CborWriter(
                1
                    + bt.bodyBytes().length
                    + bt.witnessBytes().length
                    + (bt.auxBytes() == null ? 1 : bt.auxBytes().length))
            .writeArrayHeader(3)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes());
    if (bt.auxBytes() == null) {
      tx.writeNull();
    } else {
      tx.writeEncoded(bt.auxBytes());
    }
    return DijkstraTx.decodeTransaction(tx.toByteArray(), generation);
  }
}
