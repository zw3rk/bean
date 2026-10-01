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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;

/**
 * The UTxO state-transition core of the from-genesis replay (genesis-sync plan M8.3/M8.4): apply a
 * block's transactions to the UTxO, in chain order. Each transaction removes the inputs it spends
 * and adds the outputs it creates, keyed by {@code TxIn = (txId, outputIndex)} — the same
 * production rule bean's live {@code LedgerValidator} uses ({@code Input(tx.txId(), i) →
 * output[i]}). It reuses {@code ledger-conway}'s body decode, which covers the Alonzo→Conway tx
 * shapes (Alonzo/Babbage tx bodies are Conway-compatible — the genesis-sync digest §3).
 *
 * <p>This is the <em>state transition</em>, not validation — it does not check that a spent input
 * exists or that value is conserved (that is the validator's job, layered on top when the full
 * replay runs against the snapshot oracle). Phase-2-invalid transactions (the {@code
 * invalid_transactions} segment) consume only collateral; that refinement is wired with the full
 * replay. The starting state is {@link GenesisUtxo}; the gate is the resulting UTxO vs a snapshot.
 *
 * <p>Operates on a <b>mutable</b> {@link Map} for replay throughput (millions of entries); the map
 * is the caller's UTxO and is updated in place — the documented exception to the immutable-default.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by tests only — it has no main-source caller at all. Its output is
 * a projected UTxO map — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class UtxoReplay {

  private UtxoReplay() {}

  /**
   * Apply every transaction in {@code block} to {@code utxo}, in order: remove each tx's inputs,
   * then add its outputs as {@code (txId, index)} entries. A header-only/non-segwit block is a
   * no-op.
   */
  public static void applyBlock(
      Map<Transaction.Input, Transaction.Output> utxo, SegwitBlock block) {
    if (block.segments().isEmpty()) {
      return;
    }
    // The bodies are read at the decoder version of the block's era (Conway 9, Dijkstra 12; WS77).
    for (Transaction tx :
        ConwayTx.decodeBodies(
            MemorySegment.ofArray(block.segments().get(0)),
            false,
            TxPartGrammar.decoderVersionOfBlockArm(block.blockArm()))) {
      for (Transaction.Input spent : tx.inputs()) {
        utxo.remove(spent);
      }
      byte[] txId = tx.txId();
      List<Transaction.Output> outputs = tx.outputs();
      for (int index = 0; index < outputs.size(); index++) {
        utxo.put(new Transaction.Input(txId, index), outputs.get(index));
      }
    }
  }
}
