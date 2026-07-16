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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared wire-builders for the Dijkstra phase-1 conformance tests. Extracted so the focused P1 test
 * classes (SUBLEDGERS ordering, the deferred-set, the ref-script fee tier) reuse the exact same
 * CBOR shapes rather than re-declaring them — mirroring the private builders in {@link
 * DijkstraLedgerValidatorTest} (which predate this helper and stay self-contained). Every builder
 * emits canonical, ascending-key {@code tx_body} maps as the Dijkstra CDDL requires.
 */
final class DijkstraTestWire {

  private DijkstraTestWire() {}

  /** The single Ed25519 seed every builder signs / key-locks with (deterministic). */
  static final byte[] SEED = filled(32, 0x42);

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The verification key derived from {@link #SEED}. */
  static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  /** The pay credential (key-hash of {@link #vkey()}) every self-witnessed input is locked by. */
  static Credential payCred() {
    return Credential.keyHash(Blake2b.hash224(vkey()));
  }

  /**
   * The Blake2b-256 transaction id of a raw {@code tx_body} — the message the vkey witness signs.
   */
  static byte[] bodyId(byte[] rawBody) {
    return Blake2b.hash256(rawBody);
  }

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * A {@code sub_transaction_body} {0: set[input], 1: [output]} — a sub-tx carries no fee (key 2).
   */
  static byte[] subTransactionBody(byte[] inputTxId, long index, byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /**
   * Wrap a body + raw witness set + nil aux into a 3-element Dijkstra transaction /
   * sub-transaction.
   */
  static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** A witness set carrying one vkey witness {0: [[vkey, signature]]} that signs {@code bodyId}. */
  static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /**
   * A parent body {0: inputs, 1: outputs, 2: fee, 23: sub_transactions} where key 23 is the
   * non-empty ordered set carrying the given (already-encoded) {@code sub_transaction}s in order.
   */
  static byte[] bodyWithSubTransactions(
      byte[] inputTxId, long index, byte[] address, long coin, long fee, List<byte[]> subTxs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(index)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(subTxs.size());
    for (byte[] subTx : subTxs) {
      w.writeEncoded(subTx);
    }
    return w.toByteArray();
  }

  /** A read-only view over a fixed {@code txin -> UtxoEntry} map. */
  static DijkstraLedgerValidator.UtxoView viewOf(Map<Transaction.Input, UtxoEntry> utxo) {
    return input -> Optional.ofNullable(utxo.get(input));
  }

  static Map<Transaction.Input, UtxoEntry> mutableUtxo() {
    return new HashMap<>();
  }
}
