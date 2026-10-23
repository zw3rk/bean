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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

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

  private static final HexFormat HEX = HexFormat.of();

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
   * as "no sub-transactions", and — since this is an <b>ordered set</b>, not a list — a repeated
   * element is rejected too: upstream's {@code OSet} decoding enforces distinctness, so a duplicate
   * would otherwise let bean validate (and double-count in the aggregate balance) a body the
   * network drops at decode.
   */
  public static List<SubTransaction> decodeOrderedSet(byte[] rawSubTransactions) {
    return decodeOrderedSet(rawSubTransactions, LeiosPrototype.active());
  }

  /**
   * {@link #decodeOrderedSet(byte[])} under an explicit prototype generation — the parent body's,
   * so a sub-transaction is never read under a different grammar than the body that carries it.
   */
  public static List<SubTransaction> decodeOrderedSet(
      byte[] rawSubTransactions, LeiosPrototype prototype) {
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
    // Distinctness is decided on the verbatim element bytes — the same identity upstream's OSet
    // uses
    // (two elements are equal iff their serialisations are, the sub-tx id being a hash of the
    // body).
    Set<String> seen = new HashSet<>();
    // PLT6-2: the transaction id is a hash of the body alone, so two elements can share it while
    // differing in their witness set or auxiliary data — and would then be validated (and
    // double-counted in the aggregate balance) twice. The network's OSet admits no such pair, so
    // neither does this decoder.
    Set<String> seenTxIds = new HashSet<>();
    long i = 0;
    while (indef ? !r.tryReadBreak() : i < n) {
      i++;
      byte[] rawSubTransaction = CborSegments.bytes(r.readRawItem());
      if (!seen.add(HEX.formatHex(rawSubTransaction))) {
        throw new IllegalStateException(
            "duplicate element in sub_transactions (body key 23): it is a nonempty_oset, so every"
                + " sub_transaction must be distinct");
      }
      SubTransaction sub = decodeOne(rawSubTransaction, prototype);
      String txIdHex = HEX.formatHex(sub.body().txId());
      if (!seenTxIds.add(txIdHex)) {
        throw new CborException("duplicate sub_transaction txId in key 25: " + txIdHex);
      }
      subs.add(sub);
    }
    if (subs.isEmpty()) {
      throw new IllegalStateException("sub_transactions (body key 23) must be a non-empty set");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after sub_transactions (body key 23)");
    }
    return subs;
  }

  /**
   * Decode one {@code sub_transaction = [sub_transaction_body, witness_set, aux/nil]}. The body is
   * decoded via the level-aware {@link DijkstraTx#decodeBody(byte[], boolean)} ({@code
   * isSubTransactionBody=true}), which enforces the strict-subset key set by presence — rejecting
   * the fee (key 2), collateral (13/16/17) and nested sub_transactions (key 23) and permitting key
   * 24. The witness set is typed via Conway when it carries no Dijkstra novelty.
   *
   * <p><b>The third element is {@code nil} or auxiliary data (P19).</b> Upstream reads it with
   * {@code decodeNullStrictMaybe decCBOR} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:179-184}; {@code
   * cardano-ledger-conway-1.22.1.0}, {@code :152-157}), and the auxiliary-data decoder picks its
   * form by the first token: a map, a list or a tag, and {@code fail "Failed to decode
   * AlonzoTxAuxData"} for every other token ({@code decodeTxAuxDataByTokenType}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:302-313}; {@code :237-248}). So an
   * integer or a string in that slot fails the decode of the sub-transaction. What the map, the
   * list or the tagged item holds is not judged here.
   */
  private static SubTransaction decodeOne(byte[] subTxCbor, LeiosPrototype prototype) {
    CborReader r = new CborReader(MemorySegment.ofArray(subTxCbor));
    // decodeRecordNamed "DijkstraSubTx" (const 3) (Dijkstra/Tx.hs:182-189, d93c6546), either
    // spelling.
    long n = r.readArrayHeader();
    if (n >= 0 && n != 3) {
      throw new IllegalStateException(
          "sub_transaction must be a 3-element [sub_transaction_body, witness_set,"
              + " auxiliary_data/nil], got "
              + n
              + " elements");
    }
    byte[] rawBody = CborSegments.bytes(r.readRawItem());
    byte[] rawWitnessSet = CborSegments.bytes(r.readRawItem());
    byte[] rawAuxiliaryData = null;
    int auxiliaryMajorType = r.peekMajorType();
    if (auxiliaryMajorType == 7) {
      r.readNull(); // auxiliary_data = nil
    } else if (auxiliaryMajorType == 4 || auxiliaryMajorType == 5 || auxiliaryMajorType == 6) {
      rawAuxiliaryData = CborSegments.bytes(r.readRawItem());
    } else {
      throw new IllegalStateException(
          "sub_transaction auxiliary_data must be nil, a map, a list or a tagged item (Failed to"
              + " decode AlonzoTxAuxData), got CBOR major type "
              + auxiliaryMajorType);
    }
    if (n < 0 && !r.tryReadBreak()) {
      throw new IllegalStateException("excess terms in an indefinite-length sub_transaction");
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing bytes after sub_transaction");
    }
    // Decode level-aware (isSubTransactionBody=true): the decoder enforces the strict-subset key
    // set
    // by PRESENCE — it rejects the fee (key 2, even an explicit `2: 0`), collateral (13/16/17) and
    // nested sub_transactions (key 23), and permits required_top_level_guards (key 24). This
    // matches
    // the upstream level-aware sparse decoder (Dijkstra/TxBody.hs @ PinnedCddl#COMMIT).
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody, true, prototype);
    return new SubTransaction(
        body, typeWitnessSet(rawWitnessSet, prototype), rawBody, rawWitnessSet, rawAuxiliaryData);
  }

  /**
   * Type the witness set through the reused Conway decoder, returning {@link Optional#empty()} when
   * it carries a Dijkstra-only novelty Conway rejects (a {@code script_require_guard} native arm, a
   * guarding redeemer). The raw bytes are always preserved separately. (Mirrors {@link
   * DijkstraTx}'s top-level witness typing, including its narrowing: a decode failure with <em>no
   * recognised novelty</em> is a genuinely malformed witness set and is re-thrown, not silently
   * turned into an empty typed witness set with a "Dijkstra novelty" deferral reason.)
   */
  private static Optional<WitnessSet> typeWitnessSet(
      byte[] rawWitnessSet, LeiosPrototype prototype) {
    // One method for the top-level and the sub-transaction witness set: the list refusal, the
    // rethrow of a bounded-field refusal and the fixed-size check before a deferral are shared,
    // under the generation the sub-transaction is decoded at.
    return DijkstraTx.typeWitnessSet(rawWitnessSet, prototype);
  }
}
