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

import com.zw3rk.bean.ledger.byron.ByronAddress;

/**
 * Whose signature spends an output, as the import fold keeps it per output (C7): one kind byte and
 * a 28-byte hash, {@value CoinUtxoMap#CREDENTIAL_BYTES} bytes.
 *
 * <p>This is the part of an output's address that cardano-ledger's {@code inputAuthors} reads
 * (a8202cd7f3 {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:216-225}; relays'
 * revision cardano-ledger-conway-1.22.1.0 {@code :228-237}):
 *
 * <ul>
 *   <li>{@code Addr _ (KeyHashObj pay) _}: the payment key hash must sign ({@link #KEY}). Base,
 *       pointer and enterprise addresses alike: the staking part is not read;
 *   <li>{@code AddrBootstrap bootAddr}: {@code bootstrapKeyHash bootAddr}, the Byron address root,
 *       must be the root of a bootstrap witness ({@link #BOOTSTRAP});
 *   <li>any other address needs no key: a script payment credential ({@link #SCRIPT}) is authorized
 *       by its script, which this fold does not run.
 * </ul>
 *
 * <p>A Byron-shaped address that does not decode is {@link #UNSPENDABLE}, never {@link #NONE}.
 *
 * <p>{@link #NONE} is an output whose address this class cannot read as either form. It asks for no
 * signature, as the ledger's {@code _ -> ans} arm does for whatever is not one of the two.
 */
final class OutputCredential {

  private OutputCredential() {}

  /** No key signs for this output (an address that is neither form, or a credential not kept). */
  static final byte NONE = 0;

  /** A Shelley address with a key payment credential: its hash follows. */
  static final byte KEY = 1;

  /** A Shelley address with a script payment credential: the script hash follows. */
  static final byte SCRIPT = 2;

  /** A Byron address: its root follows. */
  static final byte BOOTSTRAP = 3;

  /**
   * A Byron-shaped address (CBOR array header) that does not decode as a Byron address, e.g. whose
   * attributes are not a Word8-to-bytes map (ZD120). Upstream refuses such an output when it
   * decodes the body, so a followed chain never carries one. If a hostile chain does, no witness
   * may ever unlock it: {@link FoldWitnessRule} reports it as missing a witness for any spender.
   */
  static final byte UNSPENDABLE = 4;

  private static final int HASH_BYTES = 28;

  /**
   * The credential of a Shelley-era output address, written to {@code out} at {@code offset}.
   * {@code address} is the address as the output carries it: the raw Shelley address bytes, or the
   * CBOR of a Byron address.
   */
  static void ofAddress(byte[] address, byte[] out, int offset) {
    byte kind = NONE;
    int from = 0;
    byte[] hash = address;
    if (address.length >= 1 + HASH_BYTES && (address[0] & 0x80) == 0) {
      // Header types 0..7: base, pointer, enterprise. Bit 4 says the payment part is a script.
      kind = (address[0] & 0x10) != 0 ? SCRIPT : KEY;
      from = 1;
    } else if (address.length >= 1 && (address[0] & 0xF0) == 0x80) {
      // Type 8, the first byte of the CBOR array a Byron address is.
      try {
        ByronAddress.decodeRootInto(address, out, offset + 1);
        out[offset] = BOOTSTRAP;
        return;
      } catch (RuntimeException notAByronAddress) {
        // Never NONE: that asks for no witness, which would make the output spendable by anyone.
        kind = UNSPENDABLE;
        from = 0;
        hash = new byte[HASH_BYTES];
      }
    }
    out[offset] = kind;
    if (kind == NONE || kind == UNSPENDABLE) {
      java.util.Arrays.fill(out, offset + 1, offset + 1 + HASH_BYTES, (byte) 0);
    } else {
      System.arraycopy(hash, from, out, offset + 1, HASH_BYTES);
    }
  }

  /** As {@link #ofAddress(byte[], byte[], int)}, into a new array. */
  static byte[] ofAddress(byte[] address) {
    byte[] credential = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
    ofAddress(address, credential, 0);
    return credential;
  }
}
