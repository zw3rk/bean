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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: the standalone transaction decoder must match the Haskell ledger's strictness, so
 * bean never admits/diffuses a tx the network drops at deserialization (the over-lenient direction
 * of the decoder-leniency / "Poison-Piggy" class; audit lode/audit-2026-06-19-network.md §5):
 *
 * <ul>
 *   <li><b>F2</b> — trailing bytes after the transaction are rejected ({@code decodeFull} fails on
 *       leftover; verified against cardano-binary).
 *   <li><b>F3</b> — a duplicate key in the {@code transaction_body} or {@code witness_set} is
 *       rejected: both are {@code SparseKeyed} maps in the node, whose {@code applyField} raises
 *       "Duplicate key:" (cardano-ledger-binary {@code Decoding/Coders.hs}).
 *   <li><b>F4</b> — an unknown {@code witness_set} key is rejected, not skipped (the witness set is
 *       {@code SparseKeyed} too — {@code Alonzo/TxWits.hs}; mirrors the already-strict body).
 * </ul>
 *
 * <p>These tighten only the standalone path ({@link ConwayTx#decodeTransaction}); the in-block
 * decoder reads each tx via {@code decodeBody}/{@code decodeWitnessSet} on already-sliced bytes.
 * The node rejects all three, so no node-produced block carries such a tx — there is no follow-path
 * over-strictness risk. A valid tx must still decode (the no-over-reject guard).
 */
final class Regression_conway_decode_leniency {

  private static byte[] txId() {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x0A);
    return id;
  }

  /** A valid one-input/one-output transaction_body: map {0: inputs, 1: outputs, 2: fee}. */
  private static byte[] validBody() {
    byte[] addr = new byte[29];
    Arrays.fill(addr, (byte) 0x10);
    addr[0] = 0x61; // a header upstream reads: enterprise, key credential
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId())
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(1_000)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** A transaction_body that repeats key 0 (inputs) — a duplicate SparseKeyed key. */
  private static byte[] bodyWithDuplicateKey() {
    byte[] oneInput =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId())
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeEncoded(oneInput)
        .writeUInt(0) // key 0 again — duplicate
        .writeEncoded(oneInput)
        .toByteArray();
  }

  /**
   * A valid body whose inputs (a set, key 0) carry an explicit CBOR {@code tag} before the list.
   */
  private static byte[] bodyWithInputsTag(long tag) {
    byte[] addr = new byte[29];
    Arrays.fill(addr, (byte) 0x10);
    addr[0] = 0x61; // a header upstream reads: enterprise, key credential
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(tag)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId())
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(1_000)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] wrap(byte[] body, byte[] wits) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void validTransactionStillDecodes() {
    byte[] emptyWits = new CborWriter().writeMapHeader(0).toByteArray();
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(wrap(validBody(), emptyWits)));
  }

  @Test
  void trailingBytesAfterTransactionRejected() {
    byte[] emptyWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx = wrap(validBody(), emptyWits);
    byte[] withTrailer = Arrays.copyOf(tx, tx.length + 1); // one extra (zero) byte after the tx
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(withTrailer),
        "trailing bytes after the transaction must be rejected (F2)");
  }

  @Test
  void duplicateTransactionBodyKeyRejected() {
    byte[] emptyWits = new CborWriter().writeMapHeader(0).toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(wrap(bodyWithDuplicateKey(), emptyWits)),
        "a duplicate transaction_body key must be rejected (F3)");
  }

  @Test
  void duplicateWitnessSetKeyRejected() {
    byte[] emptyList = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] witsDupKey0 =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeEncoded(emptyList)
            .writeUInt(0) // key 0 (vkey witnesses) again — duplicate
            .writeEncoded(emptyList)
            .toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(wrap(validBody(), witsDupKey0)),
        "a duplicate witness_set key must be rejected (F3)");
  }

  @Test
  void wrongSetTagRejected() {
    byte[] emptyWits = new CborWriter().writeMapHeader(0).toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(wrap(bodyWithInputsTag(259), emptyWits)),
        "a non-258 tag on a set field must be rejected (F5)");
  }

  @Test
  void set258TagAccepted() {
    // The node permits (but does not enforce) tag 258 on a set — so a 258-tagged set must still
    // decode (no over-reject); the untagged form is covered by validTransactionStillDecodes.
    byte[] emptyWits = new CborWriter().writeMapHeader(0).toByteArray();
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(wrap(bodyWithInputsTag(258), emptyWits)));
  }

  @Test
  void unknownWitnessSetKeyRejected() {
    byte[] witsUnknownKey =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(99) // not a defined witness_set key (0..7)
            .writeUInt(0)
            .toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(wrap(validBody(), witsUnknownKey)),
        "an unknown witness_set key must be rejected, not skipped (F4)");
  }
}
