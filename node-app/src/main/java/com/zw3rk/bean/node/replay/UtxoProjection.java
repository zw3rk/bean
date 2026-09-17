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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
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
 * all its key-1 outputs. This is a faithful UTxO transition; it is not (yet) a phase-1
 * <em>validator</em> — it does not check witnesses, fees, or scripts (that is the multi-era
 * validator work).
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
    List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
    Set<Integer> invalid =
        segments.size() > INVALID_TX_SEGMENT
            ? ConwayTx.decodeInvalidTransactions(segments.get(INVALID_TX_SEGMENT))
            : Set.of();

    for (int i = 0; i < bodies.size(); i++) {
      byte[] body = bodies.get(i);
      byte[] txId = ConwayTx.txId(body);
      List<byte[]> outputs = ConwayTx.rawOutputs(body);
      if (invalid.contains(i)) {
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
  }
}
