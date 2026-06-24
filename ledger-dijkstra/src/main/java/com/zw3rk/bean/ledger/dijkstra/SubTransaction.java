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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A decoded Dijkstra {@code sub_transaction} — the Leios nested-transaction mechanism (body key
 * 23). Per the pinned CDDL (@ {@link PinnedCddl#COMMIT}):
 *
 * <pre>
 *   sub_transactions = nonempty_oset&lt;sub_transaction&gt;
 *   sub_transaction  = [sub_transaction_body, transaction_witness_set, auxiliary_data/ nil]
 * </pre>
 *
 * <p>The {@code sub_transaction_body} is a <em>strict subset</em> of {@code transaction_body}: it
 * carries inputs (0) and outputs (1) and the optional keys 3,4,5,7,8,9,11,14,15,18,19,20,21,22 plus
 * the sub-tx-only 24 ({@code required_top_level_guards}), 25 ({@code direct_deposits}) and 26
 * ({@code account_balance_intervals}); it <b>never</b> carries a fee (key 2), collateral (keys
 * 13/16/17) or nested sub-transactions (key 23). The fee for the whole hierarchy is the parent's; a
 * sub-tx contributes only its consumed/produced value to the aggregate balance (cardano-ledger
 * {@code Dijkstra/UTxO.hs}: {@code dijkstraSubTxProducedValue} has no fee term). The forbidden keys
 * are rejected at decode so bean never admits a sub-tx the Dijkstra network rejects.
 *
 * <p>The body is decoded by reusing {@link DijkstraTx#decodeBody} (which owns the Dijkstra keys
 * 14/23/24/25/26 and the Conway-shared keys); the witness set is typed through the reused Conway
 * decoder when it carries no Dijkstra novelty (a guarding redeemer / Plutus V4), and {@link
 * Optional#empty()} otherwise, with the verbatim bytes always preserved (mirrors {@link
 * DijkstraTx.DecodedTransaction}).
 */
public record SubTransaction(
    DijkstraTransaction body,
    Optional<WitnessSet> witnessSet,
    byte[] rawBody,
    byte[] rawWitnessSet,
    byte[] rawAuxiliaryData) {

  /** Defensive copy of the preserved raw bytes ({@code rawAuxiliaryData} may be {@code null}). */
  public SubTransaction {
    rawBody = rawBody.clone();
    rawWitnessSet = rawWitnessSet.clone();
    rawAuxiliaryData = rawAuxiliaryData == null ? null : rawAuxiliaryData.clone();
  }

  /**
   * Decode the raw {@code sub_transactions} value CBOR (the bytes {@link
   * DijkstraTransaction#subTransactions()} preserves) into the typed, wire-ordered list. The value
   * is a {@code nonempty_oset<sub_transaction>} — a {@code 258}-tagged (or bare) array of at least
   * one {@code sub_transaction}. An empty set is rejected so a malformed body cannot slip through
   * as "no sub-transactions".
   */
  public static List<SubTransaction> decodeOrderedSet(byte[] rawSubTransactions) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawSubTransactions));
    if (r.peekMajorType() == 6) {
      long tag = r.readTag(); // optional ordered-set tag — must be 258 if present
      if (tag != 258) {
        throw new IllegalStateException("sub_transactions set tag must be 258, was " + tag);
      }
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    List<SubTransaction> subs = new ArrayList<>();
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      subs.add(decodeOne(bytes(r.readRawItem())));
    }
    if (subs.isEmpty()) {
      throw new IllegalStateException("sub_transactions (body key 23) must be a non-empty set");
    }
    return subs;
  }

  /**
   * Decode one {@code sub_transaction = [sub_transaction_body, witness_set, aux/nil]}. The body is
   * decoded via the reused {@link DijkstraTx#decodeBody} and then asserted to be a valid strict
   * subset ({@link #requireStrictSubset}); the witness set is typed via Conway when it carries no
   * Dijkstra novelty.
   */
  private static SubTransaction decodeOne(byte[] subTxCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(subTxCbor));
    long n = r.readArrayHeader();
    if (n != 3) {
      throw new IllegalStateException(
          "sub_transaction must be a 3-element [sub_transaction_body, witness_set,"
              + " auxiliary_data/nil], got "
              + n
              + " elements");
    }
    byte[] rawBody = bytes(r.readRawItem());
    byte[] rawWitnessSet = bytes(r.readRawItem());
    byte[] rawAuxiliaryData = null;
    if (r.peekMajorType() == 7) {
      r.readNull(); // auxiliary_data = nil
    } else {
      rawAuxiliaryData = bytes(r.readRawItem());
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after sub_transaction");
    }
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    requireStrictSubset(body);
    return new SubTransaction(
        body, typeWitnessSet(rawWitnessSet), rawBody, rawWitnessSet, rawAuxiliaryData);
  }

  /**
   * Enforce the {@code sub_transaction_body} strict subset: no fee (key 2), no collateral (keys
   * 13/16/17) and no nested sub-transactions (key 23). The forbidden keys would mis-account the
   * aggregate balance (a sub-tx fee) or admit an unsupported nesting, so a sub-tx carrying any of
   * them is rejected. Bean's reused Conway body decode reads the fee/collateral keys into the
   * embedded {@link com.zw3rk.bean.ledger.conway.Transaction}; key 23 is preserved by {@link
   * DijkstraTx#decodeBody}. We assert all four absent here.
   */
  private static void requireStrictSubset(DijkstraTransaction body) {
    var conway = body.conway();
    if (conway.fee() != 0) {
      throw new IllegalStateException(
          "sub_transaction_body must not carry a fee (key 2) — the fee is the parent's");
    }
    if (!conway
        .collateral()
        .equals(com.zw3rk.bean.ledger.conway.Transaction.Collateral.NONE)) {
      throw new IllegalStateException(
          "sub_transaction_body must not carry collateral (keys 13/16/17)");
    }
    if (body.subTransactions().isPresent()) {
      throw new IllegalStateException(
          "sub_transaction_body must not carry nested sub_transactions (key 23)");
    }
  }

  /**
   * Type the witness set through the reused Conway decoder, returning {@link Optional#empty()} when
   * it carries a Dijkstra-only novelty Conway rejects (a guarding redeemer / Plutus V4). The raw
   * bytes are always preserved separately. (Mirrors {@link DijkstraTx}'s top-level witness typing.)
   */
  private static Optional<WitnessSet> typeWitnessSet(byte[] rawWitnessSet) {
    try {
      return Optional.of(ConwayTx.decodeWitnessSet(rawWitnessSet));
    } catch (IllegalStateException e) {
      return Optional.empty();
    }
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }
}
