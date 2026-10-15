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

import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Era-agnostic UTxO replay (genesis-sync M8.10). Where {@link UtxoReplay} decodes each transaction
 * into a typed {@link Transaction} via the strict Conway codec — which rejects historical bodies
 * (e.g. the Alonzo/Babbage {@code update} field, body key 6, removed in Conway) — this projects
 * only what UTxO replay needs: the inputs spent and the raw output bytes produced, tolerating any
 * other body keys and pre-Conway duplicate-input encodings. It threads a {@code TxIn -> raw output
 * CBOR} map, so it can re-serve outputs without re-encoding, across every Shelley-based era.
 *
 * <p><b>Phase-2 (script) validity is honoured.</b> A transaction whose index is in the block's
 * {@code invalid_transactions} list (a Plutus script failed) does <em>not</em> consume its regular
 * inputs or produce its outputs; instead its <em>collateral</em> inputs (body key 13) are consumed
 * and, if present, its collateral-return output (key 16) is produced at {@code TxIx = }number of
 * regular outputs (the Babbage rule). A valid transaction consumes its key-0 inputs and produces
 * all its key-1 outputs.
 *
 * <p><b>A Dijkstra block folds every level (P29).</b> Its body is decoded as the follow decodes it
 * (non-segregated, or the four Conway-shaped segments of a ranking block) and a transaction that
 * carries {@code sub_transactions} (body key 23) is folded level by level through {@link
 * DijkstraTxLevels}, as the production fold ({@code consensus.utxo.UtxoBlockDiff}) folds it: each
 * level spends its own inputs and creates its own outputs under its own body's id, sub levels
 * first; an invalid parent moves only its collateral. This is a faithful UTxO transition; it is not
 * (yet) a phase-1 <em>validator</em> — it does not check witnesses, fees, or scripts (that is the
 * multi-era validator work).
 *
 * <p>Verified by replaying the entire Preview chain from the genesis UTxO with no dangling inputs;
 * see {@code PreviewGenesisReplayIT}.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by tests and integration tests
 * only — it has no main-source caller at all. Its output is a projected UTxO map — a <b>harness
 * result, not consensus evidence</b>: the node never consults it to accept, reject, forge or serve
 * anything, and a divergence here cannot by itself corrupt node state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class UtxoProjection {

  /**
   * The block segment index of {@code invalid_transactions} in Alonzo→Conway blocks (which have
   * four segments: tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions).
   * Pre-Alonzo (Shelley-family) blocks have three segments and no such list.
   */
  private static final int INVALID_TX_SEGMENT = 3;

  /** Dijkstra's arm in the {@code cardanoBlock} union (= 8). */
  private static final int DIJKSTRA_ARM = Era.DIJKSTRA.blockArm();

  /** The level projection a Dijkstra block is decoded and folded under, held explicitly. */
  private static final TxLevelProjection DIJKSTRA_LEVELS = DijkstraTxLevels.INSTANCE;

  private static final System.Logger LOG = System.getLogger(UtxoProjection.class.getName());

  private UtxoProjection() {}

  /**
   * Apply {@code block}'s UTxO delta into {@code utxo} ({@code TxIn -> raw output CBOR}): consume
   * the inputs each transaction spends, produce its outputs at {@code (txId, index)}. A header-only
   * / non-segwit block is a no-op. See the class doc for the phase-2 {@code isValid}/collateral
   * rule.
   */
  public static void applyBlock(Map<Transaction.Input, byte[]> utxo, SegwitBlock block) {
    List<byte[]> segments = block.segments();
    if (segments.isEmpty()) {
      return; // header-only / non-segwit block: no UTxO change
    }
    if (block.blockArm() == DIJKSTRA_ARM) {
      applyDijkstraBlock(utxo, segments);
      return;
    }
    List<byte[]> bodies = block.transactionBodies();
    Set<Integer> invalid =
        segments.size() > INVALID_TX_SEGMENT
            ? ConwayTx.decodeInvalidTransactions(segments.get(INVALID_TX_SEGMENT))
            : Set.of();

    for (int i = 0; i < bodies.size(); i++) {
      applyTransaction(utxo, bodies.get(i), !invalid.contains(i));
    }
  }

  /** One transaction body's UTxO delta, {@code valid} or phase-2 invalid (see the class doc). */
  private static void applyTransaction(
      Map<Transaction.Input, byte[]> utxo, byte[] body, boolean valid) {
    byte[] txId = ConwayTx.txId(body);
    List<byte[]> outputs = ConwayTx.rawOutputs(body);
    if (!valid) {
      // Phase-2 failure: collateral consumed; collateral return (if any) produced; regular i/o
      // untouched.
      for (Transaction.Input collateral : ConwayTx.bodyInputs(body, 13)) {
        utxo.remove(collateral);
      }
      byte[] collateralReturn = ConwayTx.rawCollateralReturn(body);
      if (collateralReturn != null) {
        utxo.put(new Transaction.Input(txId, outputs.size()), collateralReturn);
      }
    } else {
      for (Transaction.Input spent : ConwayTx.bodyInputs(body, 0)) {
        utxo.remove(spent);
      }
      for (int j = 0; j < outputs.size(); j++) {
        utxo.put(new Transaction.Input(txId, j), outputs.get(j));
      }
    }
  }

  /**
   * P29: a Dijkstra block's UTxO delta, every level of a {@code sub_transactions} hierarchy
   * included.
   *
   * <p>cardano-ledger {@code a8202cd7f3}: LEDGER runs the sub levels first ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:396-402}); SUBUTXO applies
   * {@code updateUTxOAndInstantStake} to the sub level's own body when the top transaction is
   * phase-2 valid, and leaves the UTxO as it is when it is not ({@code Rules/SubUtxo.hs:258-265}),
   * so each level spends its inputs and creates its outputs under its own body's id ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:620-625}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-157}); an invalid parent moves
   * only its own collateral. The Leios testnet's {@code d93c6546} is the same ({@code
   * SubUtxo.hs:258-265}). The relays' {@code cardano-ledger-conway-1.22.1.0} has a stub SUBUTXO
   * ({@code pure state}) in an era it does not run; the owner's ruling for Dijkstra is {@code
   * d93c6546}.
   *
   * <p>The body is decoded as the follow decodes it ({@code consensus.runtime.ConwayShapedBody}): a
   * CIP-176 non-segregated {@code block_body} (one element after the header) by {@link
   * ConwayBlockBody#decodeNonSegregated(byte[], int, TxLevelProjection)}, a segregated ranking
   * block by its four Conway-shaped segments. A transaction neither decoder reads refuses the
   * block. A hierarchy the projection will not fold is skipped whole, as the production fold skips
   * it; every other transaction takes the single-level rule above.
   */
  private static void applyDijkstraBlock(
      Map<Transaction.Input, byte[]> utxo, List<byte[]> segments) {
    ConwayBlockBody body =
        segments.size() == 1
            ? ConwayBlockBody.decodeNonSegregated(
                segments.get(0), Era.DIJKSTRA.protocolMajorLow(), DIJKSTRA_LEVELS)
            : ConwayBlockBody.decode(
                segments.size() > 4 ? segments.subList(0, 4) : segments,
                false,
                TxPartGrammar.decoderVersionOfBlockArm(DIJKSTRA_ARM),
                DIJKSTRA_LEVELS);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!DIJKSTRA_LEVELS.foldsAsLevels(bt.bodyBytes())) {
        applyTransaction(utxo, bt.bodyBytes(), bt.valid());
        continue;
      }
      List<TxLevelProjection.TxLevel> levels;
      try {
        levels = DIJKSTRA_LEVELS.levelsOf(bt.bodyBytes());
      } catch (RuntimeException refused) {
        LOG.log(
            System.Logger.Level.WARNING,
            "utxo projection: skipping a multi-level transaction bean refuses to fold: " + refused);
        continue;
      }
      if (!bt.valid()) {
        // Only the parent's collateral moves; a sub body carries none.
        applyTransaction(utxo, levels.get(levels.size() - 1).rawBody(), false);
        continue;
      }
      for (TxLevelProjection.TxLevel level : levels) {
        for (Transaction.Input spent : level.tx().inputs()) {
          utxo.remove(spent);
        }
        List<byte[]> outputs = level.rawOutputs();
        for (int j = 0; j < outputs.size(); j++) {
          utxo.put(new Transaction.Input(level.txId(), j), outputs.get(j));
        }
      }
    }
  }
}
