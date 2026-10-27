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
package com.zw3rk.bean.node.deploy;

import com.zw3rk.bean.node.Bech32Support;
import java.util.Locale;
import java.util.Optional;

/**
 * CIP-19 stake addresses ({@code stake1…} / {@code stake_test1…}). Bech32 only, same algorithm as
 * {@code PoolIdBech32}. The payload is the 29-byte address: one header byte plus the 28-byte
 * stake-key hash. Header {@code 0xe1} is mainnet key stake, {@code 0xe0} is testnet key stake.
 */
final class StakeAddress {

  private StakeAddress() {}

  /** The 28-byte stake key hash, or empty when {@code text} is not a key stake address. */
  static Optional<byte[]> keyHash(String text) {
    if (text == null) {
      return Optional.empty();
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (!lower.equals(text)) {
      return Optional.empty();
    }
    int pos = lower.lastIndexOf('1');
    if (pos < 1 || pos + 7 > lower.length()) {
      return Optional.empty();
    }
    String hrp = lower.substring(0, pos);
    if (!"stake".equals(hrp) && !"stake_test".equals(hrp)) {
      return Optional.empty();
    }
    int[] values = new int[lower.length() - pos - 1];
    for (int i = 0; i < values.length; i++) {
      int idx = Bech32Support.CHARSET.indexOf(lower.charAt(pos + 1 + i));
      if (idx < 0) {
        return Optional.empty();
      }
      values[i] = idx;
    }
    if (!Bech32Support.verifyChecksum(Bech32Support.hrpExpand(hrp), values)) {
      return Optional.empty();
    }
    byte[] payload;
    try {
      payload = Bech32Support.bits5to8(java.util.Arrays.copyOf(values, values.length - 6));
    } catch (IllegalArgumentException nonCanonical) {
      return Optional.empty(); // non-zero padding bits: not a canonical address
    }
    if (payload.length != 29) {
      return Optional.empty();
    }
    int header = payload[0] & 0xFF;
    boolean mainnet = "stake".equals(hrp);
    if (mainnet && header != 0xE1 || !mainnet && header != 0xE0) {
      return Optional.empty();
    }
    byte[] hash = new byte[28];
    System.arraycopy(payload, 1, hash, 0, 28);
    return Optional.of(hash);
  }

  /** Encode a 28-byte key hash. {@code mainnet} selects {@code stake} versus {@code stake_test}. */
  static String encode(byte[] keyHash, boolean mainnet) {
    if (keyHash.length != 28) {
      throw new IllegalArgumentException("stake key hash must be 28 bytes");
    }
    byte[] payload = new byte[29];
    payload[0] = (byte) (mainnet ? 0xE1 : 0xE0);
    System.arraycopy(keyHash, 0, payload, 1, 28);
    String hrp = mainnet ? "stake" : "stake_test";
    int[] data = Bech32Support.bits8to5(payload);
    int[] checksum = Bech32Support.createChecksum(Bech32Support.hrpExpand(hrp), data);
    StringBuilder sb = new StringBuilder(hrp).append('1');
    for (int v : data) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    for (int v : checksum) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    return sb.toString();
  }
}
