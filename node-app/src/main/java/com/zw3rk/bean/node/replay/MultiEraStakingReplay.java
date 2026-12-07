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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.network.protocols.leios.LeiosSpecPin;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * The staking-ledger state-transition of the from-genesis replay (the keystone of
 * lode/plan/staking-ledger-from-genesis.md, task #40): fold a block's transactions into a {@link
 * LedgerState} — the per-credential UTxO stake (inputs/outputs), the stake/delegation/pool
 * certificates, and the block's producing pool (the per-epoch block tally that feeds rewards).
 *
 * <p>This is the multi-era counterpart of the live-follow driver {@code LedgerStateTracker} (whose
 * {@code applyBlock} this mirrors), kept <b>separate</b> so the consensus-critical live path is
 * untouched. Unlike that path it does not maintain a reorg/undo journal (a from-genesis replay is
 * monotonic) and it does not run epoch boundaries here — the reward + snapshot tick is layered next
 * (task #42/#43), once the pre-Conway {@code d}-parameter/overlay era-gating is in.
 *
 * <p><b>Era scope:</b> <b>Shelley→Conway</b> (every staking era). Transactions are folded straight
 * from the raw tx-bodies segment via {@link ConwayTx#decodeBody} with the era's value domain
 * (pre-Conway leniency via the {@code preConway} flag — verified to decode all Shelley→Babbage
 * shapes), skipping the {@code invalid_transactions} segment when present (Alonzo+). The block
 * producer is dispatched by consensus: the Praos header decode for Babbage/Conway (major ≥ 7), the
 * {@link TPraosHeader} issuer field for Shelley→Alonzo (major 2–6). <b>Byron</b> (major 0–1) carries
 * no stake (bootstrap-address outputs have no staking credential) and is deferred — rejected loudly.
 *
 * <p>Operates on the caller's <b>mutable</b> {@link LedgerState} (the documented exception to the
 * immutable default, for replay throughput).
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisStakingReplay}, itself driven only by {@code main()} drivers. Its output is
 * a replayed ledger state for those drivers — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class MultiEraStakingReplay {

  private static final HexFormat HEX = HexFormat.of();

  /** Praos was introduced at Babbage (protocol major 7); Shelley→Alonzo (2–6) run TPraos. */
  private static final int FIRST_PRAOS_MAJOR = 7;

  /**
   * Shelley (protocol major 2) is the first staking era. Byron (0–1) carries no stake/delegation —
   * its bootstrap-address outputs have no staking credential — so it is deferred (the UTxO it
   * contributes adds no stake). The {@code invalid_transactions} body segment exists only from
   * Alonzo (major 5); we read it when present and treat all transactions as valid otherwise.
   */
  private static final int FIRST_STAKING_MAJOR = 2;
  private static final int INVALID_TX_SEGMENT = 3; // segment index of invalid_transactions (Alonzo+)

  private MultiEraStakingReplay() {}

  /**
   * A sink for the constitutional-committee hot-key authorizations a block carries (cert tags 14
   * {@code auth_committee_hot} / 15 {@code resign_committee_cold}). The live snapshot path reads
   * these from the bootstrap snapshot's {@code CertState} {@code VState}; a from-genesis replay must
   * fold them itself so the committee that feeds RATIFY can actually vote (votes are keyed by hot
   * credential). {@link #IGNORE} discards them (the stake-only callers).
   */
  public interface CommitteeAuthSink {
    /** Member {@code cold} authorizes voting hot credential {@code hot} (replaces any prior). */
    void authorize(Credential cold, Credential hot);

    /** Member {@code cold} resigns — its hot authorization is dropped. */
    void resign(Credential cold);

    /** A sink that discards committee authorizations (for the stake-only replay callers). */
    CommitteeAuthSink IGNORE =
        new CommitteeAuthSink() {
          @Override
          public void authorize(Credential cold, Credential hot) {}

          @Override
          public void resign(Credential cold) {}
        };
  }

  /**
   * Fold one Shelley→Conway block into {@code ls}: record its producer, then apply each valid
   * transaction's UTxO/stake flow, fees, and stake-side certificates. A header-only block (no
   * transactions) records only the producer. Committee hot-key authorizations are discarded (see
   * {@link #applyBlock(LedgerState, byte[], CommitteeAuthSink)}).
   *
   * @throws UnsupportedOperationException for a Byron era (deferred — no stake; see class doc), or
   *     for an unrecognised block arm.
   */
  public static void applyBlock(LedgerState ls, byte[] rawBlock) {
    applyBlock(ls, rawBlock, CommitteeAuthSink.IGNORE);
  }

  /**
   * As {@link #applyBlock(LedgerState, byte[])}, additionally routing the block's committee hot-key
   * authorizations (cert tags 14/15) to {@code committeeSink} — folded in the same single decode
   * pass (committee certs are rare, so a separate decode would needlessly double the replay cost).
   *
   * @throws UnsupportedOperationException for a Byron era (deferred — no stake; see class doc), or
   *     for an unrecognised block arm.
   */
  public static void applyBlock(
      LedgerState ls, byte[] rawBlock, CommitteeAuthSink committeeSink) {
    applyBlock(ls, rawBlock, committeeSink, TxLevelProjection.active());
  }

  /**
   * As {@link #applyBlock(LedgerState, byte[], CommitteeAuthSink)} under an explicit {@link
   * TxLevelProjection} — the from-genesis half of the Dijkstra {@code sub_transactions} fold.
   *
   * <p><b>This must move together with the live fold</b> ({@code
   * LedgerStateTracker.applyTxBody}/{@code applyHierarchy}). They are the two halves {@code
   * MultiEraReplayPathEquivalenceTest} compares, and σ drives the leadership threshold: a producer
   * whose boot-time replay folds a hierarchy differently from its live follow forges at the wrong
   * rate and cannot tell. Shipping one without the other is the single failure mode {@code
   * lode/plan/dijkstra-sub-transaction-fold.md} §5 names as "must never ship half-done".
   */
  public static void applyBlock(
      LedgerState ls, byte[] rawBlock, CommitteeAuthSink committeeSink, TxLevelProjection levels) {
    applyBlock(ls, rawBlock, committeeSink, levels, null);
  }

  /**
   * As {@link #applyBlock(LedgerState, byte[], CommitteeAuthSink, TxLevelProjection)}, also moving
   * the coin of every output the block spends and creates in {@code utxo} (P37), the import fold's
   * coin map ({@link CoinUtxoMap}): a valid transaction spends its inputs and creates its outputs,
   * a phase-2-invalid one spends its collateral and creates its collateral return. The map prices
   * the collateral a phase-2-invalid transaction forfeits (see {@link #applyInvalidTxCollateral}).
   * {@code null} carries no coins, as the shorter forms do.
   *
   * @return the phase-2-invalid transactions of this block whose forfeited collateral could not be
   *     priced: a collateral input not in {@code utxo} (or no map) and no declared {@code
   *     total_collateral}. Each accrued nothing to the fees pot. 0 on a replay whose map holds the
   *     whole UTxO.
   */
  public static int applyBlock(
      LedgerState ls,
      byte[] rawBlock,
      CommitteeAuthSink committeeSink,
      TxLevelProjection levels,
      CoinUtxoMap utxo) {
    return applyBlock(ls, rawBlock, committeeSink, levels, utxo, true);
  }

  /**
   * As {@link #applyBlock(LedgerState, byte[], CommitteeAuthSink, TxLevelProjection, CoinUtxoMap)},
   * counting the block toward its producer's tally only when {@code blockMade}. X25: a block in an
   * overlay slot of its epoch is not a block made ({@code incrBlocks}, cardano-ledger {@code
   * a8202cd7f3} {@code Shelley/BlockBody/Internal.hs:294-308}; {@code :289-296} at {@code
   * cardano-ledger-conway-1.22.1.0}); the caller knows the epoch's {@code d} and decides.
   */
  public static int applyBlock(
      LedgerState ls,
      byte[] rawBlock,
      CommitteeAuthSink committeeSink,
      TxLevelProjection levels,
      CoinUtxoMap utxo,
      boolean blockMade) {
    SegwitBlock block = SegwitBlock.decode(rawBlock);
    Era era =
        block
            .era()
            .orElseThrow(
                () ->
                    new UnsupportedOperationException(
                        "unrecognised block arm " + block.blockArm()));
    if (era.protocolMajorLow() < FIRST_STAKING_MAJOR) {
      throw new UnsupportedOperationException(
          "from-genesis staking replay: Byron carries no stake, deferred ("
              + era.displayName()
              + ", protocol major "
              + era.protocolMajorLow()
              + "); Shelley→Conway are supported");
    }
    // Pre-Conway value domain (arm < 7: pruned zero assets, deduped set inputs, the dropped `update`
    // field — handles every Shelley→Babbage tx shape). Conway (arm 7) stays strict.
    boolean preConway = block.blockArm() < 7;

    // Count this block toward its producer's per-epoch tally (nesBcur): the producer's pool id is
    // Blake2b-224(issuer cold vkey). Praos eras (Babbage/Conway, major ≥ 7) read it via the Praos
    // header decode; the TPraos eras (Shelley→Alonzo, major 2–6) via the TPraos header's issuer.
    if (blockMade) {
      ls.recordBlock(HEX.formatHex(issuerPoolId(block, era)));
    }

    // Fold the transactions from the raw tx-bodies segment (segment 0). A phase-2-INVALID one (named
    // by the invalid_transactions segment, present only Alonzo+) folds its COLLATERAL instead of its
    // regular flow — not nothing (A-HIGH/A-MED-08 below). One decode per body, via the era's value
    // domain — no era-specific body decoder needed.
    List<byte[]> segments = block.segments();
    List<byte[]> bodies;
    Set<Integer> invalid;
    if (segments.size() == 1) {
      // WS96 (a): a CIP-176 non-segregated Dijkstra body (exactly one segment — the same test
      // BlockView.isNonSegregatedDijkstra() uses) is NOT an array of transaction_body items; it is
      // the whole block_body array ([[* block_transaction], leios_certificate/nil,
      // peras_certificate/nil] under w36). SegwitBlock.transactionBodies() fed that array through
      // TxPartGrammar.items as if its top-level fields WERE transaction bodies, so every real block
      // refused with "expected major type 5 but found major type 4/7" (the transactions array and
      // the two nil certificate slots) and folded none of its actual transactions. Reuse the same
      // reader the live follow path uses for this shape (ConwayShapedBody.of ->
      // ConwayBlockBody#decodeNonSegregated, Dijkstra decoder version 12 — WS75 + WS84) so this
      // offline replay and production can never disagree on what a Dijkstra body contains.
      // Decoded under the projection this replay folds with: it is the Dijkstra era judge of a
      // transaction the Conway decoder refuses (a block one of whose transactions no era decoder
      // reads is refused, ConwayBlockBody#pair), and then the projection that folds a hierarchy.
      ConwayBlockBody nonSegregated =
          ConwayBlockBody.decodeNonSegregated(
              segments.get(0), LeiosSpecPin.ERA_PROTOCOL_MAJOR, levels);
      List<ConwayBlockBody.BlockTransaction> txs = nonSegregated.transactions();
      bodies = new ArrayList<>(txs.size());
      invalid = new HashSet<>();
      for (int i = 0; i < txs.size(); i++) {
        bodies.add(txs.get(i).bodyBytes());
        if (!txs.get(i).valid()) {
          invalid.add(i);
        }
      }
    } else {
      bodies = block.transactionBodies();
      invalid =
          segments.size() > INVALID_TX_SEGMENT
              ? ConwayTx.decodeInvalidTransactions(segments.get(INVALID_TX_SEGMENT))
              : Set.of();
    }
    // A pre-Conway body cannot carry sub_transactions (body key 23 arrived with Dijkstra), so the
    // projection is not consulted at all there — the pre-Conway path stays exactly as it is.
    TxLevelProjection levelsHere = preConway ? TxLevelProjection.CONWAY : levels;
    int unpriced = 0;
    for (int i = 0; i < bodies.size(); i++) {
      if (invalid.contains(i)) {
        if (!applyInvalidTxCollateral(ls, bodies.get(i), preConway, levelsHere, utxo)) {
          unpriced++;
        }
      } else {
        applyTxBody(ls, bodies.get(i), preConway, committeeSink, levelsHere, utxo);
      }
    }
    return unpriced;
  }

  /**
   * A-MED-08: fold a phase-2-<b>invalid</b> transaction's collateral — the half the boot replay used
   * to skip entirely, which is the #159 class the live {@code LedgerState}/accounting path already
   * fixed.
   *
   * <p>A failed-script transaction still mutates the UTxO: its collateral inputs are consumed and
   * (Babbage rule) a collateral-return output is produced at index = the number of regular outputs.
   * Dropping that from the incremental stake <em>under</em>-counts σ (collateral inputs are usually
   * enterprise — a no-op consume — while the return lands at a stake-bearing base address), so the
   * boot-replayed mark/set/go snapshots diverge from live-follow on any chain containing a
   * phase-2-failed transaction and marginal leadership blocks false-reject (#158/#159).
   *
   * <p>P37: the forfeited collateral also accrues to the fees pot. The node adds {@code
   * collAdaBalance txBody utxoDel}, the coin of the collateral inputs found in the UTxO less the
   * collateral return's coin, to {@code utxosFees} (cardano-ledger {@code a8202cd7f3}, {@code
   * Babbage/Rules/Utxo.hs:489-499}, {@code Babbage/Collateral.hs:30-41}; Alonzo, which has no
   * return, {@code Alonzo/Rules/Utxo.hs:789-797}; {@code cardano-ledger-conway-1.22.1.0}: {@code
   * :497-507}, the same {@code Collateral.hs}, {@code :601-609}). It reads no {@code
   * total_collateral} (body key 17); key 17 is only checked equal to that balance when present.
   * This replay prices the collateral the same way, from {@code utxo}, the coin of every output it
   * carries. Without a map, or when a collateral input is not in it, the declared key 17 is the
   * amount (equal by that check); with neither, nothing accrues and the transaction is counted as
   * not priced. Its regular inputs/outputs, certificates, withdrawals and stated fee are NOT
   * applied — a phase-2-invalid transaction contributes none of them.
   *
   * <p>Errors are handled exactly as {@link #applyTxBody} does: recorded into the σ-fold census
   * (clean drop vs PARTIAL) so a boot-time σ hole stays visible, never swallowed.
   *
   * @return {@code false} when the forfeited collateral could not be priced (it accrued nothing)
   */
  private static boolean applyInvalidTxCollateral(
      LedgerState ls,
      byte[] bodyBytes,
      boolean preConway,
      TxLevelProjection levels,
      CoinUtxoMap utxo) {
    final int mark = ls.undoMark();
    boolean mutated = false;
    try {
      Transaction tx;
      if (levels.foldsAsLevels(bodyBytes)) {
        // A phase-2-invalid Dijkstra hierarchy: the parent's is_valid suppresses every level's UTxO
        // effect and a sub_transaction_body cannot carry collateral, so the parent's collateral is
        // the whole of it (cardano-ledger Rules/Ledger.hs:384 → SubLedger.hs:291 →
        // SubUtxo.hs:265-278). The parent is last in fold order. Mirrors the live tracker's
        // applyInvalidCollateral.
        List<TxLevelProjection.TxLevel> hierarchy = levels.levelsOf(bodyBytes);
        tx = hierarchy.get(hierarchy.size() - 1).tx();
      } else {
        tx = ConwayTx.decodeBody(bodyBytes, preConway);
      }
      mutated = true; // everything below mutates; a throw past here cannot be treated as a no-op
      ls.applyInvalidTransactionCollateral(tx);
      long forfeited = utxo == null ? NOT_PRICED : spendCollateral(utxo, tx);
      if (forfeited != NOT_PRICED) {
        ls.accrueFees(forfeited);
      } else if (tx.collateral().totalPresent()) {
        ls.accrueCollateralFees(tx); // key 17, which the node requires equal to the balance
      } else {
        return false;
      }
    } catch (RuntimeException e) {
      recordDrop(
          ls,
          "invalid-tx collateral",
          "a phase-2-invalid transaction's collateral",
          "Its collateral consumption / return is",
          mark,
          mutated,
          e);
      return false; // AD73: a dropped collateral accrued nothing, so it counts as unpriced
    }
    return true;
  }

  /** {@link #spendCollateral}'s answer when the map cannot price the collateral. */
  private static final long NOT_PRICED = -1L;

  /**
   * P37: move a phase-2-invalid transaction's collateral in {@code utxo} (its collateral inputs
   * spent, its collateral return created at index = the number of regular outputs, {@code
   * mkCollateralTxIn}, {@code Babbage/Collateral.hs:52-60}) and return {@code collAdaBalance}: the
   * coin of the inputs less the return's coin. {@link #NOT_PRICED} when an input is not in the map
   * (the map does not hold the whole UTxO) or the balance would be negative, which no block the
   * node accepted carries.
   */
  private static long spendCollateral(CoinUtxoMap utxo, Transaction tx) {
    Transaction.Collateral collateral = tx.collateral();
    long taken = 0;
    boolean allFound = true;
    for (Transaction.Input in : collateral.inputs()) {
      long coin = utxo.remove(in.txId(), in.index());
      if (coin == CoinUtxoMap.NOT_FOUND) {
        allFound = false;
      } else {
        taken = Math.addExact(taken, coin);
      }
    }
    long returned = 0;
    Transaction.Output back = collateral.returnOutput();
    if (back != null) {
      returned = back.value().coin();
      utxo.put(tx.txId(), CollateralReturnIndex.of(tx.outputs().size()), returned);
    }
    return allFound && taken >= returned ? taken - returned : NOT_PRICED;
  }

  /**
   * P37: move a valid transaction (or one level of a hierarchy) in {@code utxo}: its inputs spent,
   * its outputs created under its own id. The same transition the import fold applies ({@code
   * MultiEraReplay}). A no-op without a map.
   */
  private static void moveCoins(CoinUtxoMap utxo, Transaction tx) {
    if (utxo == null) {
      return;
    }
    for (Transaction.Input in : tx.inputs()) {
      utxo.remove(in.txId(), in.index());
    }
    List<Transaction.Output> outputs = tx.outputs();
    for (int j = 0; j < outputs.size(); j++) {
      utxo.put(tx.txId(), j, outputs.get(j).value().coin());
    }
  }

  /**
   * The producing pool's id ({@code Blake2b-224(issuer cold vkey)}) for a block, dispatched by era:
   * the Praos header decode for Babbage/Conway (major ≥ 7), the TPraos header's issuer field for
   * Alonzo (major 5–6). Overlay/BFT blocks (pre-decentralisation) carry a genesis-delegate issuer
   * that simply won't match a registered pool — correct, they earn no pool reward.
   */
  private static byte[] issuerPoolId(SegwitBlock block, Era era) {
    if (era.protocolMajorLow() >= FIRST_PRAOS_MAJOR) {
      return BlockHeader.issuerPoolId(block.header());
    }
    return Blake2b.hash224(TPraosHeader.decode(block.header()).issuerVkey());
  }

  /**
   * Fold one valid transaction body: its input/output flow into the incremental stake, its fee into
   * the reward pot, and its stake-side certificates into the delegation/registration/pool maps.
   * Body and certificates are decoded before any mutation; a failure is caught and skipped
   * (best-effort, like the live tracker) so one surprising transaction never stalls the replay.
   *
   * <p><b>Counted, not swallowed</b> — the boot-replay twin of {@code
   * LedgerStateTracker.applyTxBody}. A skipped body's delegations / registrations / pool params /
   * withdrawals never reach σ and the replay never revisits it, so the drop is recorded into the
   * {@link LedgerState}'s {@link com.zw3rk.bean.ledger.conway.SigmaFoldCensus} — the same
   * counter the live fold feeds and the node's periodic status lines report, so a σ hole created
   * during boot is still visible hours later. The replay runs <b>unjournalled</b> (no {@code
   * beginBlock} frame), so a mutation-phase failure cannot be unwound and is honestly recorded as
   * {@code PARTIAL} rather than as a clean skip.
   */
  private static void applyTxBody(
      LedgerState ls,
      byte[] bodyBytes,
      boolean preConway,
      CommitteeAuthSink committeeSink,
      TxLevelProjection levels,
      CoinUtxoMap utxo) {
    if (levels.foldsAsLevels(bodyBytes)) {
      applyHierarchy(ls, bodyBytes, committeeSink, levels, utxo);
      return;
    }
    final int mark = ls.undoMark();
    boolean mutated = false;
    try {
      Transaction tx = ConwayTx.decodeBody(bodyBytes, preConway);
      StakeDelegationCerts.TxStakeCerts certs = StakeDelegationCerts.fromTxBody(bodyBytes);
      mutated = true; // everything below mutates; a throw past here cannot be treated as a no-op
      ls.applyTransaction(tx);
      moveCoins(utxo, tx);
      ls.accrueFees(tx.fee());
      // A valid transaction's treasury donation (body key 22) joins the pending pot the boundary
      // moves into the treasury (Conway Rules/Utxo.hs:216-223); mirrors LedgerStateTracker.
      ls.accrueTreasuryDonation(tx);
      if (certs.hasLedgerEffect()) {
        ls.applyStakeCerts(certs);
      }
      // Fold the committee hot-key authorizations from the already-decoded certs (no extra decode).
      foldCommitteeCerts(tx.certificates().certs(), committeeSink);
    } catch (RuntimeException e) {
      recordDrop(
          ls,
          "tx",
          "a transaction it could not fold",
          "Its stake certificates and UTxO flow are",
          mark,
          mutated,
          e);
    }
  }

  /**
   * Fold one Dijkstra {@code sub_transactions} hierarchy — the from-genesis twin of {@code
   * LedgerStateTracker.applyHierarchy}, and it must stay its twin: these two are the halves {@code
   * MultiEraReplayPathEquivalenceTest} compares, and a boot replay that folds a hierarchy
   * differently from the live follow gives the producer a σ its own catch-up disagrees with.
   *
   * <p>Sub levels first in wire order, then the parent ({@code Rules/Ledger.hs:373-387},
   * {@code Rules/SubLedgers.hs:128-135}). Per level: the input/output flow, the treasury donation
   * ({@code Rules/SubUtxo.hs:276}), the stake certificates ({@code Rules/SubLedger.hs:259}) and the
   * committee certificates. The fee is taken once, from the fee-bearing (parent) level — a {@code
   * sub_transaction_body} cannot carry key 2 and its UTXO rule is fee-free ({@code
   * Shelley/Rules/Utxo.hs:602}). From {@code prototype-2026w36} on a sub level's withdrawal (E16)
   * and its certificates (T15) are folded with it, before the next level, as the live tracker folds
   * them; the projection refuses a {@code prototype-2026w35} hierarchy whose sub level carries
   * either (that ledger, {@code f3104f00}, keeps neither on a valid parent), and the refusal lands
   * in the census below (see {@code DijkstraLedgerValidator#requireNoUnadjudicatedSubLevelEffects}
   * for the coordinates).
   *
   * <p>Decode-then-mutate and counted-not-swallowed, exactly like {@link #applyTxBody}. The replay
   * runs unjournalled, so a mutation-phase failure is honestly recorded as {@code PARTIAL}.
   */
  private static void applyHierarchy(
      LedgerState ls,
      byte[] bodyBytes,
      CommitteeAuthSink committeeSink,
      TxLevelProjection levels,
      CoinUtxoMap utxo) {
    final int mark = ls.undoMark();
    boolean mutated = false;
    try {
      List<TxLevelProjection.TxLevel> hierarchy = levels.levelsOf(bodyBytes);
      List<StakeDelegationCerts.TxStakeCerts> certsPerLevel = new ArrayList<>(hierarchy.size());
      for (TxLevelProjection.TxLevel level : hierarchy) {
        certsPerLevel.add(StakeDelegationCerts.fromTxBody(level.rawBody()));
      }
      mutated = true; // everything below mutates; a throw past here cannot be treated as a no-op
      for (int i = 0; i < hierarchy.size(); i++) {
        TxLevelProjection.TxLevel level = hierarchy.get(i);
        ls.applyTransaction(level.tx());
        moveCoins(utxo, level.tx());
        if (level.feeBearing()) {
          ls.accrueFees(level.tx().fee());
        }
        ls.accrueTreasuryDonation(level.tx());
        StakeDelegationCerts.TxStakeCerts certs = certsPerLevel.get(i);
        if (certs.hasLedgerEffect()) {
          ls.applyStakeCerts(certs);
        }
        foldCommitteeCerts(level.tx().certificates().certs(), committeeSink);
      }
    } catch (RuntimeException e) {
      recordDrop(
          ls,
          "sub-transaction hierarchy",
          "a sub-transaction hierarchy it could not fold",
          "Its stake certificates and UTxO flow, at EVERY level, are",
          mark,
          mutated,
          e);
    }
  }

  /**
   * The single exit for anything the replay could not fold — the twin of {@code
   * LedgerStateTracker.recordFoldFailure}, and the one place this class writes to stderr.
   *
   * <p>Unwinds to {@code mark} when the failure came after a mutation began (the replay runs
   * unjournalled, so that may not be possible — then the drop is honestly recorded as {@code
   * PARTIAL} rather than as a clean skip), counts it into the {@link
   * com.zw3rk.bean.ledger.conway.SigmaFoldCensus} the node's periodic status lines report, and
   * says so once. {@code what} is the census label, {@code subject} names what was dropped and
   * {@code missing} what is therefore absent from σ.
   */
  private static void recordDrop(
      LedgerState ls,
      String what,
      String subject,
      String missing,
      int mark,
      boolean mutated,
      RuntimeException e) {
    boolean clean = !mutated || ls.undoToMark(mark);
    String reason = "staking-replay " + what + ": " + e;
    long total =
        clean
            ? ls.sigmaFoldCensus().recordDropped(reason)
            : ls.sigmaFoldCensus().recordPartial(reason);
    System.err.printf(
        "⚠️ σ DIVERGENCE: staking-replay dropped %s%s. %s missing from σ and is never retried."
            + " σ-fold drops so far: %d. Cause: %s%n",
        subject,
        clean ? "" : " AFTER PARTIALLY APPLYING IT (σ is now internally inconsistent)",
        missing,
        total,
        e);
  }

  /**
   * Route a transaction's constitutional-committee certificates to {@code sink}: tag 14 {@code
   * auth_committee_hot} → {@link CommitteeAuthSink#authorize}, tag 15 {@code resign_committee_cold}
   * → {@link CommitteeAuthSink#resign}. All other certificate kinds are inert here (folded into the
   * stake ledger elsewhere). Package-visible for unit testing without a full block.
   */
  static void foldCommitteeCerts(List<Cert> certs, CommitteeAuthSink sink) {
    for (Cert cert : certs) {
      switch (cert) {
        case Cert.AuthHotCommittee a -> sink.authorize(a.cold(), a.hot());
        case Cert.ResignColdCommittee r -> sink.resign(r.cold());
        default -> {
          /* not a committee cert */
        }
      }
    }
  }
}
