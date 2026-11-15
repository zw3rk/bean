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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Test fixture: hand-built Dijkstra (arm 8) blocks whose transactions carry a {@code
 * sub_transactions} hierarchy (body key 23), in both block-body shapes a Dijkstra chain carries —
 * the segregated ranking block {@code [header, bodies, witness sets, aux, invalid, leios, peras]}
 * and the CIP-176 non-segregated {@code [header, [[* [body, witness set, aux, is_valid]], leios,
 * peras]]} of {@code prototype-2026w36}. The header is not read by the folds these blocks feed.
 *
 * <p>The wire follows the sub-transaction fixture of {@code UtxoProjectionLedgerDifferentialTest}:
 * a parent {@code {0: inputs, 1: outputs, 2: fee, 23: sub_transactions}}, each sub-transaction a
 * {@code [sub_body, witness_set, nil]} whose body is {@code {0: inputs, 1: outputs}} (no fee).
 */
final class DijkstraHierarchyBlocks {

  /** The Ed25519 seed the synthetic witnesses sign with (no real key material). */
  private static final byte[] SIGNING_SEED = filled(32, 0x42);

  private DijkstraHierarchyBlocks() {}

  /** A 29-byte CIP-19 enterprise payment address on the testnet. */
  static byte[] enterpriseAddress() {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) 0x60;
    return a;
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code {0: address, 1: coin}}. */
  static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A body without sub-transactions: {@code {0: [input#0], 1: [outputs…], 2: fee}}. */
  static byte[] plainBody(byte[] inputTxId, long fee, byte[]... outputs) {
    CborWriter w = new CborWriter().writeMapHeader(3);
    writeOneInput(w, inputTxId, 0);
    w.writeUInt(1).writeArrayHeader(outputs.length);
    for (byte[] output : outputs) {
      w.writeEncoded(output);
    }
    return w.writeUInt(2).writeUInt(fee).toByteArray();
  }

  /**
   * A parent body {@code {0: [inputTxId#inputIndex], 1: [output], 2: fee, 23: sub_transactions}},
   * optionally with collateral {@code 13: [collateralTxId#collateralIndex]} and a collateral return
   * {@code 16: output}.
   */
  static byte[] parentBody(
      byte[] inputTxId,
      int inputIndex,
      byte[] output,
      long fee,
      byte[] collateralTxId,
      int collateralIndex,
      byte[] collateralReturn,
      List<byte[]> subTransactions) {
    int fields = 4 + (collateralTxId == null ? 0 : 1) + (collateralReturn == null ? 0 : 1);
    CborWriter w = new CborWriter().writeMapHeader(fields);
    writeOneInput(w, inputTxId, inputIndex);
    w.writeUInt(1).writeArrayHeader(1).writeEncoded(output);
    w.writeUInt(2).writeUInt(fee);
    if (collateralTxId != null) {
      w.writeUInt(13)
          .writeTag(258)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(collateralTxId)
          .writeUInt(collateralIndex);
    }
    if (collateralReturn != null) {
      w.writeUInt(16).writeEncoded(collateralReturn);
    }
    w.writeUInt(23).writeTag(258).writeArrayHeader(subTransactions.size());
    for (byte[] subTransaction : subTransactions) {
      w.writeEncoded(subTransaction);
    }
    return w.toByteArray();
  }

  /**
   * A {@code sub_transaction_body} {@code {0: [inputTxId#inputIndex], 1: [output]}}: a sub level
   * pays no fee.
   */
  static byte[] subBody(byte[] inputTxId, int inputIndex, byte[] output) {
    CborWriter w = new CborWriter().writeMapHeader(2);
    writeOneInput(w, inputTxId, inputIndex);
    return w.writeUInt(1).writeArrayHeader(1).writeEncoded(output).toByteArray();
  }

  /** {@code [sub_body, witness_set, nil]}, the witness set signing the sub body's own id. */
  static byte[] subTransaction(byte[] subBody) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(subBody)
        .writeEncoded(vkeyWitnessSet(Blake2b.hash256(subBody)))
        .writeNull()
        .toByteArray();
  }

  /**
   * An era-tagged segregated Dijkstra ranking block {@code [8, [header, tx_bodies, tx_witness_sets,
   * auxiliary_data, invalid_transactions, leios, peras]]}; each transaction's witness set is empty
   * and the indices in {@code invalid} are phase-2 invalid.
   */
  static byte[] segregatedBlock(List<byte[]> bodies, Set<Integer> invalid) {
    CborWriter txBodies = new CborWriter().writeArrayHeader(bodies.size());
    CborWriter witnessSets = new CborWriter().writeArrayHeader(bodies.size());
    for (byte[] body : bodies) {
      txBodies.writeEncoded(body);
      witnessSets.writeMapHeader(0);
    }
    CborWriter invalidIndices = new CborWriter().writeArrayHeader(invalid.size());
    invalid.stream().sorted().forEach(index -> invalidIndices.writeUInt(index));
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // the Dijkstra cardanoBlock arm
        .writeArrayHeader(7)
        .writeArrayHeader(0) // header (not read by the UTxO folds)
        .writeEncoded(txBodies.toByteArray())
        .writeEncoded(witnessSets.toByteArray())
        .writeMapHeader(0) // auxiliary_data_set
        .writeEncoded(invalidIndices.toByteArray())
        .writeArrayHeader(0) // leios segment
        .writeNull() // peras segment
        .toByteArray();
  }

  /**
   * An era-tagged CIP-176 non-segregated Dijkstra block of {@code prototype-2026w36}: {@code [8,
   * [header, [[* [body, witness_set, nil, is_valid]], nil, nil]]]}; each witness set is empty and
   * the indices in {@code invalid} carry {@code is_valid = false}.
   */
  static byte[] nonSegregatedBlock(List<byte[]> bodies, Set<Integer> invalid) {
    CborWriter blockBody = new CborWriter().writeArrayHeader(3).writeArrayHeader(bodies.size());
    for (int index = 0; index < bodies.size(); index++) {
      blockBody
          .writeArrayHeader(4)
          .writeEncoded(bodies.get(index))
          .writeMapHeader(0)
          .writeNull()
          .writeBool(!invalid.contains(index));
    }
    blockBody.writeNull().writeNull(); // leios_certificate, peras_certificate
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(2)
        .writeArrayHeader(0) // header
        .writeEncoded(blockBody.toByteArray())
        .toByteArray();
  }

  private static void writeOneInput(CborWriter w, byte[] inputTxId, int index) {
    w.writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index);
  }

  private static byte[] vkeyWitnessSet(byte[] signedId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SIGNING_SEED))
        .writeBytes(Ed25519.sign(SIGNING_SEED, signedId))
        .toByteArray();
  }
}
