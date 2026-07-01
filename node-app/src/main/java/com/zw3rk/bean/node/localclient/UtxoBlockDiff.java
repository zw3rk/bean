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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The pure block→forward-diff fold (ADR-0023 L2.3 A1): a Conway block becomes the {@code
 * Map<UtxoKey, UtxoLookup>} that {@link com.zw3rk.bean.storage.LedgerHandle#apply} consumes
 * as one immutable overlay layer. Every <b>created</b> output maps to a {@link UtxoLookup.Present}
 * of its raw Conway TxOut bytes (verbatim from the block — no re-encoding, so a served entry is
 * byte-identical to a stock node), every <b>spent</b> input to a {@link UtxoLookup.Tombstone}.
 *
 * <p>The fold is in transaction order with <b>newest-wins</b> (a later put overwrites an earlier
 * one for the same key), so the returned map is the block's <i>net</i> effect: an output created
 * and then spent within the same block ends as a {@code Tombstone}, exactly as the layered lookup
 * would resolve it. This mirrors the observable result of {@link SnapshotUtxoLsm#apply} — which
 * there cancels an in-block create-then-spend by dropping the unflushed memtable entry; both leave
 * the key absent in the live view.
 *
 * <p>It honours the Conway {@code is_valid} flag identically to {@code SnapshotUtxoLsm.apply}: a
 * valid transaction spends {@code tx.inputs()} and creates {@code rawOutputs}; an <b>invalid</b>
 * (phase-2-failed) transaction spends only its collateral inputs and, if it carries a
 * collateral-return output, creates that single output at index {@code |outputs|} (the Babbage
 * collateral-return rule). A {@code valid=false} transaction with no (or empty) collateral
 * contributes nothing.
 *
 * <p>Pure and side-effect-free: it reads only the supplied {@code body} and returns a fresh map; it
 * mutates neither its inputs nor any shared state. The map's {@code Present} values reference the
 * block's raw bytes (not copied) — treat them as read-only, as the rest of the UTxO path does.
 */
public final class UtxoBlockDiff {

  private UtxoBlockDiff() {}

  /**
   * The net forward diff of {@code body}: a key→change map ({@code Present} for created outputs,
   * {@code Tombstone} for spent inputs), folded in transaction order (newest-wins). An empty block
   * yields an empty map. Insertion order is deterministic (a {@link LinkedHashMap}) for stable
   * iteration in callers and tests.
   */
  public static Map<UtxoKey, UtxoLookup> of(ConwayBlockBody body) {
    return of(body, List.of());
  }

  /**
   * The net forward diff of a Leios <b>Ranking Block</b> ({@code rbBody}, its four Conway-shaped
   * body segments) <b>together with the transactions of the Endorser Block it applies</b> ({@code
   * endorserBlockTxBodies} — the raw Conway-shaped tx bodies the RB's announced/certified {@link
   * com.zw3rk.bean.network.protocols.leios.EndorserBlock} references, fetched by hash over
   * the Leios protocol; see {@link com.zw3rk.bean.consensus.leios.LeiosEbApplicator}).
   *
   * <p><b>Why this exists (the from-genesis UTxO Leios gap, #129).</b> On a Linear-Leios net
   * (magic-164) most transactions are carried by <em>Endorser Blocks</em>, not by the ranking
   * block's own {@code tx_bodies} segment — the RB header only <em>announces/certifies</em> the EB
   * (its hash + size), whose bodies diffuse separately. Folding the ranking block alone therefore
   * <b>misses every EB-only transaction</b>: their spends never tombstone their inputs, so bean's
   * live UTxO keeps a coin the network has already consumed and will build (and diffuse) a
   * double-spend. Verified on magic-164: input {@code 01c5d93d…#0} was spent by a tx in the EB
   * announced by ranking block 100700 ({@code announced_eb ed1ce3a8…}, 28 407 B) — present in
   * <em>no</em> ranking block's {@code tx_bodies} — yet bean served it as unspent and forged the
   * BEAN2 double-spend the network rejected. This overload lets the follow path apply the EB's
   * spends once it has fetched the bodies (the fetch wiring is the separate follow-on; {@code
   * --leios-wire none} opens no Leios protocol, so it never fetches — see {@code
   * lode/research/leios/from-genesis-utxo-eb-gap.md}).
   *
   * <p>The RB's own transactions are folded first (in tx order), then the EB's transactions (in
   * reference order), all newest-wins into one net diff — so an output created by the RB and spent
   * by an EB tx (or vice versa) nets to a {@code Tombstone}, exactly as the layered lookup resolves
   * it. An EB carries no {@code is_valid} flag (its referenced transactions are all valid), so each
   * spends its inputs and creates its outputs unconditionally.
   */
  public static Map<UtxoKey, UtxoLookup> of(
      ConwayBlockBody rbBody, List<byte[]> endorserBlockTxBodies) {
    Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
    for (ConwayBlockBody.BlockTransaction bt : rbBody.transactions()) {
      applyTx(bt, diff);
    }
    for (byte[] ebTxBody : endorserBlockTxBodies) {
      applyEndorserTx(ebTxBody, diff);
    }
    return diff;
  }

  /**
   * Fold one Endorser-Block transaction (its raw Conway-shaped body) into {@code diff}: spend every
   * input (a {@link UtxoLookup#TOMBSTONE}) and create every output (a {@link UtxoLookup.Present} of
   * its verbatim raw bytes at index {@code 0..|outputs|-1}). An EB transaction is always valid —
   * the EB carries no {@code is_valid} flag — so there is no collateral/invalid branch here (cf.
   * {@link #applyTx}). Newest-wins, like the block fold. Package-visible for the diff test.
   */
  static void applyEndorserTx(byte[] txBody, Map<UtxoKey, UtxoLookup> diff) {
    byte[] txId = ConwayTx.txId(txBody);
    for (Transaction.Input in : ConwayTx.decodeBody(txBody).inputs()) {
      diff.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE);
    }
    List<byte[]> outs = ConwayTx.rawOutputs(txBody);
    for (int i = 0; i < outs.size(); i++) {
      diff.put(new UtxoKey(txId, i), new UtxoLookup.Present(outs.get(i)));
    }
  }

  /**
   * The forward diff of a single <b>phase-1-valid</b> transaction whose body keys 0-22 are
   * Conway-shaped (a standalone Dijkstra transaction, which carries no top-level {@code is_valid} —
   * it is always valid — and whose inputs/outputs are byte-identical to Conway): every spent input
   * is a {@link UtxoLookup#TOMBSTONE}, every created output a {@link UtxoLookup.Present} of its raw
   * (verbatim) TxOut bytes at index {@code 0..|outputs|-1}. This is the per-tx form the Leios D1
   * {@code TxApplier<LedgerHandle>} extends a speculative handle with, reusing the same
   * create/spend mapping as the block fold above.
   *
   * <p>{@code txId} is the canonical id over the original body bytes (Blake2b-256 of {@code
   * rawBody}); for a Dijkstra tx pass {@code DijkstraTransaction.txId()}. {@code rawOutputs} are
   * the raw CBOR of body key 1 (e.g. {@link ConwayTx#rawOutputs(byte[])}), preserved verbatim so a
   * served entry is byte-identical. The returned map is a deterministic-order {@link
   * LinkedHashMap}: spends first, then creates. A create-then-spend within the <i>same</i> tx is
   * not representable (an output is only created at its own txid), so no in-tx cancellation arises
   * here — unlike the block fold, which nets across transactions.
   *
   * <p>Pure: it reads only its arguments and returns a fresh map; the {@code Present} values
   * reference {@code rawOutputs} entries (not copied) — treat them as read-only.
   */
  public static Map<UtxoKey, UtxoLookup> ofValidTx(
      byte[] txId, List<Transaction.Input> inputs, List<byte[]> rawOutputs) {
    Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
    for (Transaction.Input in : inputs) {
      diff.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE);
    }
    for (int i = 0; i < rawOutputs.size(); i++) {
      diff.put(new UtxoKey(txId, i), new UtxoLookup.Present(rawOutputs.get(i)));
    }
    return diff;
  }

  /**
   * Fold one transaction's UTxO changes into {@code diff} (in place), matching {@link
   * SnapshotUtxoLsm#apply}'s per-transaction handling of the {@code is_valid} flag. Spent inputs
   * become {@link UtxoLookup#TOMBSTONE}, created outputs become {@link UtxoLookup.Present}; later
   * puts shadow earlier ones for the same key (newest-wins), so a create-then-spend within the
   * block nets to a {@code Tombstone}.
   */
  static void applyTx(ConwayBlockBody.BlockTransaction bt, Map<UtxoKey, UtxoLookup> diff) {
    byte[] txId = ConwayTx.txId(bt.bodyBytes());
    if (bt.valid()) {
      for (Transaction.Input in : bt.tx().inputs()) {
        diff.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE);
      }
      List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
      for (int i = 0; i < outs.size(); i++) {
        diff.put(new UtxoKey(txId, i), new UtxoLookup.Present(outs.get(i)));
      }
    } else {
      // A phase-2-invalid transaction consumes its collateral and (if present) produces the
      // collateral-return output at index = the number of regular outputs (Babbage rule).
      Transaction.Collateral col = bt.tx().collateral();
      if (col != null && !col.isEmpty()) {
        for (Transaction.Input in : col.inputs()) {
          diff.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE);
        }
        byte[] ret = ConwayTx.rawCollateralReturn(bt.bodyBytes());
        if (ret != null) {
          diff.put(new UtxoKey(txId, bt.tx().outputs().size()), new UtxoLookup.Present(ret));
        }
      }
    }
  }
}
