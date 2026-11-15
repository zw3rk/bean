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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads — and applies — the transactions an Endorser Block references (CIP-0164 §9; participation
 * Level 4). The EB transaction bodies bean fetches over {@code LeiosFetch} are <b>standalone Conway
 * transactions</b> ({@code serialize' tx} = {@code [body, witness_set, valid, auxiliary_data]}), so
 * bean's existing {@link ConwayTx#decodeTransaction} decodes them: bean <em>reads</em> the EB
 * layer's transactions, not just hashes their bytes. The Dijkstra era's transaction wire format is
 * Conway plus Leios additions, so this is the natural decoder until {@code ledger-dijkstra}
 * freezes.
 *
 * <p>{@link #COIN_UTXO_APPLIER} is a concrete {@link LeiosEbApplicator.TxApplier} — the missing
 * concrete half the generic applicator was built to accept — so {@link LeiosEbApplicator#applyEb}
 * (and its work-reuse) runs on <em>real decoded transactions</em>: it threads the phase-1 UTXO
 * <b>state transition</b> (consume each input, produce each output) over a coin-valued UTxO.
 *
 * <p><b>What is bean code vs gated.</b> Decoding + the UTXO state transition (consume/produce) are
 * freeze-independent bean code, exercised here on real Conway transactions. What is <em>gated</em>:
 * (1) full phase-1 <em>validation</em> — witnesses, fees, value conservation, the full {@link
 * com.zw3rk.bean.ledger.conway.UtxoEntry} (multi-asset, datum, reference scripts) — is the
 * byte-exact {@code ledger-dijkstra} validator, CDDL-freeze-gated; (2) a <em>starting</em> ledger
 * state — applying live EBs needs a magic-164 ledger snapshot, which does not exist (the prototype
 * is a fresh Dijkstra-genesis network, not the Conway-snapshot path bean bootstraps from). So this
 * is demonstrated against a synthetic UTxO; the live apply is one wiring step from the gated
 * pieces. See {@code lode/plan/leios-participation.md} and {@code
 * lode/research/leios/testnet-wire.md}.
 */
public final class LeiosEbTx {

  private LeiosEbTx() {}

  /** A decoded EB transaction's phase-1-relevant summary (the bytes are no longer opaque). */
  public record Info(byte[] txId, int inputs, int outputs, long fee, boolean valid) {
    public Info {
      txId = txId.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] txId() {
      return txId;
    }
  }

  /**
   * Decode an EB transaction (its {@code serialize' tx} bytes) and summarise it: the transaction id
   * (Blake2b-256 of the body), its input/output counts, declared fee, and the {@code is_valid}
   * flag. Throws if the bytes are not a well-formed standalone Conway transaction.
   */
  public static Info inspect(byte[] ebTxBytes) {
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      ConwayBlockBody.BlockTransaction block =
          ConwayBlockBody.decodeBlockTransaction(ebTxBytes, TxLevelProjection.active());
      if (!block.decoded()) {
        throw block.decodeFailure();
      }
      Transaction tx = block.tx();
      if (!block.valid()) {
        Transaction.Collateral collateral = tx.collateral();
        int inputs = collateral == null ? 0 : collateral.inputs().size();
        int outputs = collateral != null && collateral.returnOutput() != null ? 1 : 0;
        return new Info(tx.txId(), inputs, outputs, tx.fee(), false);
      }
      return new Info(tx.txId(), tx.inputs().size(), tx.outputs().size(), tx.fee(), true);
    }
    ConwayTx.DecodedTransaction d = ConwayTx.decodeTransaction(ebTxBytes);
    Transaction tx = d.body();
    return new Info(tx.txId(), tx.inputs().size(), tx.outputs().size(), tx.fee(), d.valid());
  }

  /**
   * A concrete {@link LeiosEbApplicator.TxApplier} over a coin-valued UTxO ({@code (txId,index) ->
   * coin}): decode the transaction, <b>consume</b> each input (which must be present — an unknown
   * input is a UTXO failure), then <b>produce</b> each output. The phase-1 UTXO state transition on
   * real Conway transactions; witness/fee/value-conservation validation is the gated ledger part.
   *
   * <p><b>DEMO / TEACHING ONLY — retired from live use (M9.2 P2, {@code
   * lode/plan/m9.2-authoritative-leios-eb-validation.md} §6.3).</b> This coin-only applier does
   * <em>not</em> validate witnesses, fees, value conservation, or the full multi-asset TxOut, so it
   * must NEVER drive a live EB apply. The <b>authoritative</b> {@link LeiosEbApplicator.TxApplier}
   * is {@code node-app}'s {@code LedgerHandleTxApplier} (decode → {@code DijkstraLedgerValidator} →
   * O(1)-forkable {@code LedgerHandle}), wired into the follow loop behind {@code
   * LeiosEbValidatingGate} (Gate B). This constant survives only to demonstrate the generic {@link
   * LeiosEbApplicator#applyEb} + work-reuse against a synthetic coin UTxO ({@code LeiosEbTxTest});
   * its sole caller is that test.
   */
  public static final LeiosEbApplicator.TxApplier<Map<Transaction.Input, Long>> COIN_UTXO_APPLIER =
      LeiosEbTx::applyCoinUtxo;

  static Map<Transaction.Input, Long> applyCoinUtxo(
      Map<Transaction.Input, Long> utxo, byte[] txBytes) {
    if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      return applyW42CoinUtxo(utxo, txBytes);
    }
    Transaction tx = ConwayTx.decodeTransaction(txBytes).body();
    Map<Transaction.Input, Long> next = new HashMap<>(utxo);
    for (Transaction.Input in : tx.inputs()) {
      if (next.remove(in) == null) {
        throw new IllegalStateException("EB transaction spends an unknown UTxO input: " + in);
      }
    }
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      next.put(new Transaction.Input(tx.txId(), i), outs.get(i).value().coin());
    }
    return Map.copyOf(next);
  }

  /**
   * W42 closure entry: a valid transaction spends its inputs; {@code is_valid=false} spends
   * collateral.
   */
  private static Map<Transaction.Input, Long> applyW42CoinUtxo(
      Map<Transaction.Input, Long> utxo, byte[] txBytes) {
    ConwayBlockBody.BlockTransaction block =
        ConwayBlockBody.decodeBlockTransaction(txBytes, TxLevelProjection.active());
    if (!block.decoded()) {
      throw block.decodeFailure();
    }
    Transaction tx = block.tx();
    Map<Transaction.Input, Long> next = new HashMap<>(utxo);
    if (!block.valid()) {
      Transaction.Collateral collateral = tx.collateral();
      if (collateral != null) {
        for (Transaction.Input in : collateral.inputs()) {
          if (next.remove(in) == null) {
            throw new IllegalStateException(
                "EB transaction spends an unknown collateral input: " + in);
          }
        }
        if (collateral.returnOutput() != null) {
          next.put(
              new Transaction.Input(tx.txId(), tx.outputs().size()),
              collateral.returnOutput().value().coin());
        }
      }
      return Map.copyOf(next);
    }
    for (Transaction.Input in : tx.inputs()) {
      if (next.remove(in) == null) {
        throw new IllegalStateException("EB transaction spends an unknown UTxO input: " + in);
      }
    }
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      next.put(new Transaction.Input(tx.txId(), i), outs.get(i).value().coin());
    }
    return Map.copyOf(next);
  }

  /**
   * Apply a (fetched) EB's transactions over a coin-valued UTxO, in EB order, skipping any already
   * applied in an earlier EB ({@code reuse}). The bridge that runs {@link
   * LeiosEbApplicator#applyEb} — the generic apply + work-reuse logic — concretely with {@link
   * #COIN_UTXO_APPLIER}.
   *
   * <p>The EB arrives as an {@link EndorserBlock}, the {@code (tx_hash, size)} reference list
   * {@link LeiosEbApplicator} already works in. A caller holding a <em>pre-freeze</em> demo-wire EB
   * body ({@code DemoLeiosFetch.Block}) maps its references across at the boundary — the same
   * pairs, one {@link EndorserBlock.TxRef} each — so the unstable wire record stays out of
   * consensus.
   *
   * @param base the UTxO to extend
   * @param eb the EB whose transactions to apply
   * @param txBytesByHash the fetched tx bytes, keyed by lowercase-hex {@code tx_hash}
   * @param reuse transactions a committed EB on this chain already applied — read only; the caller
   *     marks it once the result is committed (DC27, {@link LeiosEbApplicator#applyEb})
   * @return the UTxO after applying the EB's not-yet-seen transactions
   */
  public static Map<Transaction.Input, Long> applyEb(
      Map<Transaction.Input, Long> base,
      EndorserBlock eb,
      Map<String, byte[]> txBytesByHash,
      LeiosSeenTxSet reuse) {
    return LeiosEbApplicator.applyEb(base, eb, txBytesByHash, reuse, COIN_UTXO_APPLIER);
  }
}
