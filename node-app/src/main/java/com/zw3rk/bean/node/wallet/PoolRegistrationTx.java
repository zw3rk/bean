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
package com.zw3rk.bean.node.wallet;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Builds and signs the Dijkstra transaction that carries one already-built pool registration
 * certificate: {@code {0: inputs, 1: [change], 2: fee, 3: ttl, 4: [certificate]}} witnessed by
 * plain vkey witnesses. The certificate bytes are spliced in verbatim; this class never edits a
 * {@code pool_params}.
 *
 * <p>The envelope is the native 3-element Dijkstra {@code mempool_transaction = [transaction_body,
 * transaction_witness_set, auxiliary_data / nil]} (cardano-ledger {@code
 * 7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f}, {@code eras/dijkstra/impl/cddl/data/dijkstra.cddl:11-24}):
 * the {@code is_valid} flag is deprecated in submitted transactions. The fee is {@code minFeeA *
 * size + minFeeB} over the exact submitted bytes, found as a fixpoint because the fee's own width
 * is part of the size.
 *
 * <p>Which keys must sign is the caller's decision (see {@link PoolRegistrationTransactionVerb});
 * this class signs with exactly the keys it is given, once each.
 */
final class PoolRegistrationTx {

  private PoolRegistrationTx() {}

  private static final int MAX_FEE_ITERATIONS = 8;

  /** A spendable output: its reference and value. */
  record Utxo(byte[] txId, int index, long lovelace) {
    Utxo {
      if (txId.length != 32) {
        throw new IllegalArgumentException("transaction id must be 32 bytes");
      }
      if (index < 0 || index > 0xFFFF) {
        throw new IllegalArgumentException("output index must fit 16 bits: " + index);
      }
      if (lovelace < 0) {
        throw new IllegalArgumentException("lovelace is a coin: " + lovelace);
      }
      txId = txId.clone();
    }
  }

  /** What to build. {@code deposit} is 0 for a re-registration of an already registered pool. */
  record Request(
      List<Utxo> inputs,
      byte[] changeAddress,
      byte[] certificate,
      long deposit,
      long ttl,
      long minFeeA,
      long minFeeB,
      long minChange,
      List<byte[]> secretKeys) {
    Request {
      Objects.requireNonNull(changeAddress, "changeAddress");
      Objects.requireNonNull(certificate, "certificate");
      if (inputs.isEmpty()) {
        throw new IllegalArgumentException("a transaction needs at least one input");
      }
      if (secretKeys.isEmpty()) {
        throw new IllegalArgumentException("no signing keys: the transaction would be refused");
      }
      if (ttl <= 0) {
        throw new IllegalArgumentException("ttl must be an absolute slot > 0");
      }
      if (deposit < 0 || minFeeA < 0 || minFeeB < 0 || minChange < 0) {
        throw new IllegalArgumentException("deposit, fee parameters and minChange are coins");
      }
    }
  }

  /** The signed transaction and the numbers a human checks before submitting it. */
  record Built(
      byte[] tx, byte[] body, byte[] txId, long fee, long change, List<byte[]> witnessKeyHashes) {}

  static Built build(Request req) {
    long totalIn = 0;
    for (Utxo u : req.inputs()) {
      totalIn = Math.addExact(totalIn, u.lovelace());
    }
    long available = totalIn - req.deposit();
    // One signature per distinct key, in a stable order.
    List<byte[]> publicKeys = new ArrayList<>();
    List<byte[]> secrets = new ArrayList<>();
    for (byte[] sk : req.secretKeys()) {
      byte[] pk = Ed25519.derivePublicKey(sk);
      if (publicKeys.stream().noneMatch(p -> Arrays.equals(p, pk))) {
        publicKeys.add(pk);
        secrets.add(sk);
      }
    }
    List<Utxo> inputs = new ArrayList<>(req.inputs());
    inputs.sort(
        Comparator.<Utxo, byte[]>comparing(Utxo::txId, Arrays::compareUnsigned)
            .thenComparingInt(Utxo::index));

    long fee = req.minFeeB();
    byte[] body = null;
    byte[] tx = null;
    long change = 0;
    for (int i = 0; i < MAX_FEE_ITERATIONS; i++) {
      change = available - fee;
      if (change < req.minChange()) {
        throw new IllegalStateException(
            "inputs "
                + totalIn
                + " less deposit "
                + req.deposit()
                + " and fee "
                + fee
                + " leave change "
                + change
                + " below the minimum "
                + req.minChange());
      }
      body = encodeBody(inputs, req.changeAddress(), req.certificate(), fee, change, req.ttl());
      tx = encodeTx(body, witnessSet(body, publicKeys, secrets));
      long required = Math.addExact(Math.multiplyExact(req.minFeeA(), tx.length), req.minFeeB());
      if (required == fee) {
        break;
      }
      fee = required;
    }
    long required = Math.addExact(Math.multiplyExact(req.minFeeA(), tx.length), req.minFeeB());
    if (fee < required) {
      throw new IllegalStateException("fee sizing did not converge: " + fee + " < " + required);
    }
    List<byte[]> hashes = new ArrayList<>();
    for (byte[] pk : publicKeys) {
      hashes.add(Blake2b.hash224(pk));
    }
    return new Built(tx, body, Blake2b.hash256(body), fee, change, hashes);
  }

  private static byte[] encodeBody(
      List<Utxo> inputs, byte[] changeAddress, byte[] cert, long fee, long change, long ttl) {
    CborWriter w = new CborWriter().writeMapHeader(5);
    w.writeUInt(0).writeArrayHeader(inputs.size());
    for (Utxo u : inputs) {
      w.writeArrayHeader(2).writeBytes(u.txId()).writeUInt(u.index());
    }
    w.writeUInt(1).writeArrayHeader(1);
    w.writeMapHeader(2).writeUInt(0).writeBytes(changeAddress).writeUInt(1).writeUInt(change);
    w.writeUInt(2).writeUInt(fee);
    w.writeUInt(3).writeUInt(ttl);
    w.writeUInt(4).writeArrayHeader(1).writeEncoded(cert);
    return w.toByteArray();
  }

  private static byte[] witnessSet(byte[] body, List<byte[]> publicKeys, List<byte[]> secrets) {
    byte[] txId = Blake2b.hash256(body);
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0);
    w.writeArrayHeader(publicKeys.size());
    for (int i = 0; i < publicKeys.size(); i++) {
      w.writeArrayHeader(2)
          .writeBytes(publicKeys.get(i))
          .writeBytes(Ed25519.sign(secrets.get(i), txId));
    }
    return w.toByteArray();
  }

  private static byte[] encodeTx(byte[] body, byte[] witnessSet) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(witnessSet)
        .writeNull()
        .toByteArray();
  }
}
