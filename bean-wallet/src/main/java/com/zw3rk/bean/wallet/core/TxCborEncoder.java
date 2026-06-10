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
package com.zw3rk.bean.wallet.core;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;

/**
 * CBOR encoder for Conway transactions.
 *
 * <p>Encodes:
 *
 * <ul>
 *   <li>Transaction body map: {@code {0: inputs, 1: outputs, 2: fee, 3: ttl}}
 *   <li>Witness set: {@code {0: [[vkey, sig], ...]}}
 *   <li>Full transaction: {@code [body, witness_set, is_valid, auxiliary_data]}
 * </ul>
 *
 * References: conway.cddl in cardano-ledger.
 */
public final class TxCborEncoder {

  private TxCborEncoder() {}

  /** CBOR map key constants for the transaction body. */
  private static final int KEY_INPUTS = 0;

  private static final int KEY_OUTPUTS = 1;
  private static final int KEY_FEE = 2;
  private static final int KEY_TTL = 3;

  /**
   * Encode a simple payment transaction body.
   *
   * @param txIns list of (txId, index) pairs — the inputs to spend
   * @param recipientAddr raw address bytes (Bech32-decoded CIP-0019 payload)
   * @param recipientAmount lovelace to send
   * @param changeAddr raw address bytes for the change output
   * @param changeAmount lovelace change
   * @param fee transaction fee in lovelace
   * @param ttlSlot optional time-to-live slot (0 to omit)
   * @return the CBOR-encoded transaction body bytes
   */
  public static byte[] encodeTxBody(
      List<TxInput> txIns,
      byte[] recipientAddr,
      long recipientAmount,
      byte[] changeAddr,
      long changeAmount,
      long fee,
      long ttlSlot) {

    CborWriter w = new CborWriter();
    int mapSize = ttlSlot > 0 ? 4 : 3;
    w.writeMapHeader(mapSize);

    // 0: inputs — array of [txid, index]
    w.writeUInt(KEY_INPUTS);
    w.writeArrayHeader(txIns.size());
    for (TxInput in : txIns) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }

    // 1: outputs — array of post-Alonzo map-form outputs
    int outputCount = 1 + (changeAmount > 0 ? 1 : 0);
    w.writeUInt(KEY_OUTPUTS);
    w.writeArrayHeader(outputCount);
    encodeOutput(w, recipientAddr, recipientAmount);
    if (changeAmount > 0) {
      encodeOutput(w, changeAddr, changeAmount);
    }

    // 2: fee
    w.writeUInt(KEY_FEE).writeUInt(fee);

    // 3: ttl (optional)
    if (ttlSlot > 0) {
      w.writeUInt(KEY_TTL).writeUInt(ttlSlot);
    }

    return w.toByteArray();
  }

  /** Encode a transaction output in post-Alonzo map form: {@code {0: address, 1: coin}}. */
  private static void encodeOutput(CborWriter w, byte[] addr, long lovelace) {
    w.writeMapHeader(2);
    w.writeUInt(0).writeBytes(addr);
    w.writeUInt(1).writeUInt(lovelace);
  }

  /**
   * Encode a witness set containing vkey witnesses.
   *
   * @param witnesses list of (vkey, signature) pairs
   */
  public static byte[] encodeWitnessSet(List<VkeyWitness> witnesses) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1);
    w.writeUInt(0); // vkeywitness array
    w.writeArrayHeader(witnesses.size());
    for (VkeyWitness vw : witnesses) {
      w.writeArrayHeader(2).writeBytes(vw.vkey()).writeBytes(vw.signature());
    }
    return w.toByteArray();
  }

  /** Encode the full Conway transaction: {@code [body, witness_set, is_valid, auxiliary_data]}. */
  public static byte[] encodeFullTx(byte[] body, byte[] witnessSet, boolean isValid) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4);
    w.writeEncoded(body);
    w.writeEncoded(witnessSet);
    w.writeBool(isValid);
    w.writeNull(); // auxiliary_data (null = no metadata)
    return w.toByteArray();
  }

  /**
   * The transaction size the min-fee rule is charged against, for a transaction with <b>no</b>
   * auxiliary data: the <b>3-element</b> {@code [body, witness_set, is_valid]} encoding. The node
   * omits the trailing {@code null} auxiliary-data byte when sizing for the fee (confirmed against
   * a stock cardano-node: a transaction paying exactly the minimum fee reconciles only when that
   * byte is absent — and the ledger's own size routine drops it). So we must size the fee over this
   * form, not the 4-element {@link #encodeFullTx} we submit on the wire — otherwise we overpay by
   * the one {@code null} byte (1 * minFeeA) on every transaction.
   */
  public static long minFeeSize(byte[] body, byte[] witnessSet) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(witnessSet)
        .writeBool(true)
        .toByteArray()
        .length;
  }

  /** A transaction input reference. */
  public record TxInput(byte[] txId, int index) {
    @Override
    public boolean equals(Object o) {
      return o instanceof TxInput t && Arrays.equals(txId, t.txId) && index == t.index;
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(txId) + Integer.hashCode(index);
    }
  }

  /** A vkey witness. */
  public record VkeyWitness(byte[] vkey, byte[] signature) {
    @Override
    public boolean equals(Object o) {
      return o instanceof VkeyWitness w
          && Arrays.equals(vkey, w.vkey)
          && Arrays.equals(signature, w.signature);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(vkey) + Arrays.hashCode(signature);
    }
  }
}
