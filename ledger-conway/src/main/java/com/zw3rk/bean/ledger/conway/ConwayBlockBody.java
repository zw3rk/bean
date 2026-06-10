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
 * A Conway block's transactions, re-paired from the four parallel body segments
 * ({@code transaction_bodies}, {@code transaction_witness_sets},
 * {@code auxiliary_data_set}, {@code invalid_transactions}). Each
 * {@link BlockTransaction} keeps the raw component bytes so the standalone
 * transaction (and thus its fee size) can be reconstructed exactly.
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
     * The serialized size of the standalone transaction
     * {@code [body, wits, isValid, auxiliary_data/null]} — the size the min-fee
     * rule is computed against. Reconstructed byte-exactly from the original
     * component bytes.
     */
    public long size() {
      // A transaction with auxiliary data is [body, wits, isValid, aux]; without
      // it the aux slot is omitted (3-element), not encoded as null — matching
      // the size the node charges min-fee against (confirmed: a tx paying exactly
      // min-fee reconciles only when the null byte is absent).
      CborWriter w =
          new CborWriter()
              .writeArrayHeader(auxBytes != null ? 4 : 3)
              .writeEncoded(bodyBytes)
              .writeEncoded(witnessBytes)
              .writeBool(valid);
      if (auxBytes != null) {
        w.writeEncoded(auxBytes);
      }
      return w.size();
    }
  }

  private static final byte[] EMPTY_WITNESS_SET_BYTES =
      new CborWriter().writeMapHeader(0).toByteArray();

  /** Decode the four body segments into paired, validity-tagged transactions. */
  public static ConwayBlockBody decode(List<byte[]> segments) {
    List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
    List<byte[]> witnessBytes = ConwayTx.rawItems(segments.get(1));
    Map<Integer, byte[]> auxByIndex = ConwayTx.decodeAuxiliaryDataSet(segments.get(2));
    Set<Integer> invalid = ConwayTx.decodeInvalidTransactions(segments.get(3));

    List<BlockTransaction> transactions = new ArrayList<>(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      Transaction tx = ConwayTx.decodeBody(bodies.get(i));
      byte[] rawWitness = i < witnessBytes.size() ? witnessBytes.get(i) : EMPTY_WITNESS_SET_BYTES;
      WitnessSet witnessSet = ConwayTx.decodeWitnessSet(rawWitness);
      transactions.add(
          new BlockTransaction(
              tx, bodies.get(i), witnessSet, rawWitness, auxByIndex.get(i), !invalid.contains(i)));
    }
    return new ConwayBlockBody(transactions);
  }
}
