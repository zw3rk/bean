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

import com.zw3rk.bean.cbor.CborReader;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;

/**
 * Byte builders for the smallest wrapper that reaches a Conway decoder entry point (CBD rule 7).
 * Every constant here is a fixed hand-built filler (zero hashes, empty lists), never a dataset
 * byte: the sample under test is spliced in whole and untouched.
 */
final class ConwayCborDatasetWrappers {

  private ConwayCborDatasetWrappers() {}

  /** The concatenation of the parts. */
  static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  /** Bytes from a hex literal (hand-built framing only). */
  static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  /** {@code n} zero bytes (a placeholder hash or key). */
  static byte[] zeros(int n) {
    return new byte[n];
  }

  /** A definite byte string around {@code payload}. */
  static byte[] bstr(byte[] payload) {
    int n = payload.length;
    byte[] head =
        n < 24
            ? new byte[] {(byte) (0x40 | n)}
            : n < 256
                ? new byte[] {0x58, (byte) n}
                : n < 65536
                    ? new byte[] {0x59, (byte) (n >> 8), (byte) n}
                    : new byte[] {
                      0x5a, (byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n
                    };
    return cat(head, payload);
  }

  /** {@code #6.24(bytes .cbor payload)}: CBOR-in-CBOR. */
  static byte[] cborInCbor(byte[] payload) {
    return cat(hex("d818"), bstr(payload));
  }

  /**
   * The sample must be exactly one CBOR item: the dataset's reference decoders run {@code
   * decodeFull}, so a sample with bytes after the item is a rejection. A wrapper that embeds the
   * sample would otherwise let such bytes fall outside the part the decoder reads.
   */
  static void requireSingleItem(byte[] sample) {
    CborReader r = new CborReader(MemorySegment.ofArray(sample));
    r.readRawItem();
    if (r.hasRemaining()) {
      throw new IllegalStateException("bytes after the item");
    }
  }

  /** The smallest transaction body: {@code {0: [], 1: [], 2: 0}}. */
  static final byte[] MIN_BODY = hex("a300800180" + "0200");

  /** The smallest body plus one more key: {@code {0: [], 1: [], 2: 0, key: value}}. */
  static byte[] bodyWith(int key, byte[] value) {
    return cat(hex("a4008001800200"), new byte[] {(byte) key}, value);
  }

  /** {@code {0: [input], 1: [], 2: 0}}. */
  static byte[] bodyWithInput(byte[] input) {
    return cat(hex("a30081"), input, hex("01800200"));
  }

  /** {@code {0: [], 1: [output], 2: 0}}. */
  static byte[] bodyWithOutput(byte[] output) {
    return cat(hex("a3008001" + "81"), output, hex("0200"));
  }

  /** A standalone transaction {@code [body, witness_set, true, aux]}. */
  static byte[] tx(byte[] body, byte[] witnessSet, byte[] aux) {
    return cat(hex("84"), body, witnessSet, hex("f5"), aux);
  }

  /** A standalone transaction with an empty witness set and no auxiliary data. */
  static byte[] txWithBody(byte[] body) {
    return tx(body, hex("a0"), hex("f6"));
  }

  /** A one-element array of {@code item}. */
  static byte[] list1(byte[] item) {
    return cat(hex("81"), item);
  }

  /** A reward account: header {@code e1}, then 28 zero bytes. */
  static byte[] rewardAccount() {
    return cat(hex("581de1"), zeros(28));
  }

  /** An anchor {@code ["", h32]}. */
  static byte[] anchor() {
    return cat(hex("826058" + "20"), zeros(32));
  }

  /** A key credential {@code [0, h28]}. */
  static byte[] keyCredential() {
    return cat(hex("8200581c"), zeros(28));
  }

  /** A proposal procedure {@code [0, reward_account, gov_action, anchor]}. */
  static byte[] proposal(byte[] govAction) {
    return cat(hex("8400"), rewardAccount(), govAction, anchor());
  }
}
