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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A Conway block's transactions, re-paired from the four parallel body segments ({@code
 * transaction_bodies}, {@code transaction_witness_sets}, {@code auxiliary_data_set}, {@code
 * invalid_transactions}). Each {@link BlockTransaction} keeps the raw component bytes so the
 * standalone transaction (and thus its fee size) can be reconstructed exactly.
 */
public record ConwayBlockBody(List<BlockTransaction> transactions) {

  /** One transaction within a block, with its raw parts and validity flag. */
  public record BlockTransaction(
      Transaction tx,
      byte[] bodyBytes,
      WitnessSet witnessSet,
      byte[] witnessBytes,
      byte[] auxBytes, // null when the transaction has no auxiliary data
      boolean valid) {

    /**
     * The serialized size both min-fee and {@code maxTxSize} are charged against. The ledger
     * computes it via {@code toCBORForSizeComputation} (Alonzo {@code Tx.hs}):
     *
     * <pre>{@code encodeListLen 3 <> encCBOR body <> encCBOR wits
     *                         <> encodeNullStrictMaybe encCBOR auxData}</pre>
     *
     * — a <b>fixed 3-element</b> {@code [body, wits, aux/null]}. Note this <b>excludes {@code
     * is_valid}</b> (it is not part of the size encoding) and <b>always</b> carries the auxiliary
     * slot, as CBOR {@code null} ({@code 0xf6}) when the transaction has no auxiliary data.
     * Reconstructed byte-exactly from the original component bytes.
     *
     * <p>For a tx without aux the trailing {@code null} byte is exactly the byte we previously
     * (wrongly) spent on {@code is_valid}, so the two forms coincide; for a tx with aux the old
     * form was 1 byte too large (the stray {@code is_valid} byte), which over-charged min-fee by
     * {@code minFeeA} lovelace — a false-reject (regression {@code
     * Regression_min_fee_size_excludes_is_valid}).
     */
    public long size() {
      CborWriter w =
          new CborWriter().writeArrayHeader(3).writeEncoded(bodyBytes).writeEncoded(witnessBytes);
      if (auxBytes != null) {
        w.writeEncoded(auxBytes);
      } else {
        w.writeNull();
      }
      return w.size();
    }
  }

  private static final byte[] EMPTY_WITNESS_SET_BYTES =
      new CborWriter().writeMapHeader(0).toByteArray();

  /** Decode the four body segments into paired, validity-tagged transactions. */
  public static ConwayBlockBody decode(List<byte[]> segments) {
    return decode(segments, false);
  }

  /**
   * Decode the segregated-witness body segments, {@code preConway} selecting the value domain (see
   * {@link ConwayTx#decodeBody(byte[], boolean)}). The earlier segwit eras differ from Conway in
   * two structural ways this handles: <b>Shelley/Allegra/Mary have only THREE segments</b> (no
   * {@code invalid_transactions} — no phase-2, every tx is valid), Alonzo/Babbage/Conway have four;
   * and pre-Conway tx bodies carry shapes Conway's strict decoder rejects (0-quantity assets,
   * duplicate set inputs, the {@code update} field), which {@code preConway=true} accepts. The
   * witness-set and auxiliary-data decoders are era-stable (proven across all six segwit eras), so
   * they are reused verbatim. This is the all-era block-body decode {@code bean-index}'s
   * from-genesis fold uses and the node's replay shares — one decoder set.
   */
  public static ConwayBlockBody decode(List<byte[]> segments, boolean preConway) {
    List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
    List<byte[]> witnessBytes = ConwayTx.rawItems(segments.get(1));
    Map<Integer, byte[]> auxByIndex =
        segments.size() > 2 ? ConwayTx.decodeAuxiliaryDataSet(segments.get(2)) : Map.of();
    Set<Integer> invalid =
        segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();

    List<BlockTransaction> transactions = new ArrayList<>(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      Transaction tx = ConwayTx.decodeBody(bodies.get(i), preConway);
      byte[] rawWitness = i < witnessBytes.size() ? witnessBytes.get(i) : EMPTY_WITNESS_SET_BYTES;
      WitnessSet witnessSet = ConwayTx.decodeWitnessSet(rawWitness);
      transactions.add(
          new BlockTransaction(
              tx, bodies.get(i), witnessSet, rawWitness, auxByIndex.get(i), !invalid.contains(i)));
    }
    return new ConwayBlockBody(transactions);
  }
}
