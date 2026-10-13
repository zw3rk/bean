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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Test fixture: signing keys with a number, their key hashes, and witness sets signed with them.
 *
 * <p>A pre-Conway update is judged by who signed its transaction, so a test that folds one needs
 * keys that sign. Key number {@code n} is the Ed25519 key of the seed of 32 bytes {@code n}; the
 * seeds are fixture constants and guard nothing. Signing is the repository's own {@link
 * Ed25519#sign}.
 */
public final class GenesisKeysFixture {

  private static final HexFormat HEX = HexFormat.of();

  private GenesisKeysFixture() {}

  /** The signing seed of key number {@code number} (1 to 255). */
  public static byte[] secret(int number) {
    if (number < 1 || number > 255) {
      throw new IllegalArgumentException("key number must be 1 to 255: " + number);
    }
    byte[] seed = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(seed, (byte) number);
    return seed;
  }

  /** The key hash of key number {@code number}: lowercase hex of the Blake2b-224 of its key. */
  public static String keyHash(int number) {
    return HEX.formatHex(Blake2b.hash224(Ed25519.derivePublicKey(secret(number))));
  }

  /** A VRF key hash for key number {@code number}: 32 bytes, distinct per number, as hex. */
  public static String vrfHash(int number) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) number);
    hash[0] = (byte) 0xF0;
    return HEX.formatHex(hash);
  }

  /**
   * A {@code transaction_witness_set} of vkey witnesses only: {@code {0: [[vkey, signature], …]}},
   * one witness per key number, each a signature of {@code transactionId}.
   */
  public static byte[] witnessSet(byte[] transactionId, int... keyNumbers) {
    CborWriter witnesses = new CborWriter().writeMapHeader(1).writeUInt(0);
    witnesses.writeArrayHeader(keyNumbers.length);
    for (int number : keyNumbers) {
      byte[] seed = secret(number);
      witnesses
          .writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(Ed25519.sign(seed, transactionId));
    }
    return witnesses.toByteArray();
  }

  /**
   * The {@code genDelegs} block of a Shelley genesis, as a JSON object: genesis key {@code i} of
   * {@code genesisKeys} delegates to key number {@code firstDelegate + i}.
   */
  public static String genDelegsJson(int firstDelegate, String... genesisKeys) {
    StringBuilder json = new StringBuilder("{");
    for (int index = 0; index < genesisKeys.length; index++) {
      int delegate = firstDelegate + index;
      json.append(index == 0 ? "" : ",")
          .append('"')
          .append(genesisKeys[index])
          .append("\": {\"delegate\": \"")
          .append(keyHash(delegate))
          .append("\", \"vrf\": \"")
          .append(vrfHash(delegate))
          .append("\"}");
    }
    return json.append('}').toString();
  }
}
