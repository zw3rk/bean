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

  /** A transaction output: a raw address (Bech32-decoded CIP-0019 payload) and its lovelace. */
  public record Output(byte[] address, long lovelace) {}

  /** CBOR map key for the certificates field of the transaction body. */
  private static final int KEY_CERTIFICATES = 4;

  /**
   * Encode a certificate-carrying transaction body: {@code {0: inputs, 1: outputs, 2: fee, [3:
   * ttl,] 4: certificates}}. Map keys are emitted in ascending order, as canonical CBOR requires.
   * This is the body a stake-pool (re-)registration needs — the {@code pool_registration}
   * certificate lives under key 4. No deposit field exists in the body: the ledger derives deposits
   * from the certificates, so a re-registration (which charges none) simply balances {@code inputs
   * = outputs + fee}.
   *
   * @param txIns the inputs to spend (already canonically ordered by the caller)
   * @param outputs the outputs (e.g. a single change output back to the funding address)
   * @param fee the fee in lovelace
   * @param ttlSlot the time-to-live slot, or 0 to omit the field
   * @param certs the CBOR-encoded certificates (at least one)
   */
  public static byte[] encodeCertTxBody(
      List<TxInput> txIns, List<Output> outputs, long fee, long ttlSlot, List<byte[]> certs) {
    if (certs == null || certs.isEmpty()) {
      throw new IllegalArgumentException("encodeCertTxBody requires at least one certificate");
    }
    CborWriter w = new CborWriter();
    int mapSize = 3 + (ttlSlot > 0 ? 1 : 0) + 1; // inputs, outputs, fee, [ttl], certs
    w.writeMapHeader(mapSize);

    // 0: inputs
    w.writeUInt(KEY_INPUTS).writeArrayHeader(txIns.size());
    for (TxInput in : txIns) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }

    // 1: outputs
    w.writeUInt(KEY_OUTPUTS).writeArrayHeader(outputs.size());
    for (Output o : outputs) {
      encodeOutput(w, o.address(), o.lovelace());
    }

    // 2: fee
    w.writeUInt(KEY_FEE).writeUInt(fee);

    // 3: ttl (optional)
    if (ttlSlot > 0) {
      w.writeUInt(KEY_TTL).writeUInt(ttlSlot);
    }

    // 4: certificates
    w.writeUInt(KEY_CERTIFICATES).writeArrayHeader(certs.size());
    for (byte[] cert : certs) {
      w.writeEncoded(cert);
    }

    return w.toByteArray();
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
