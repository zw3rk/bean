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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.node.Bech32Support;
import java.util.HexFormat;
import java.util.Optional;

/**
 * A minimal Bech32 decoder for a Cardano stake-pool id ({@code pool1…}, HRP {@code pool}, CIP-0005)
 * → the 28-byte pool key hash as lowercase hex. The Mithril signer needs it to join the
 * aggregator's {@code /epoch-settings} registered signers — keyed by the bech32 {@code party_id} —
 * with bean's own σ stake distribution, which {@link BeanMithrilChainObserver#stakeDistribution}
 * keys by {@code hex(poolId)} (the {@code Blake2b-224} of the pool's cold key). Bech32 is plain
 * string plumbing, not a cryptographic primitive (rule 10 is unaffected); the shared mechanics live
 * in {@link com.zw3rk.bean.node.Bech32Support} inside {@code node-app}, so this needs no
 * upward dependency on any other project. Only the {@code pool} HRP / 28-byte-payload policy is
 * pool-specific.
 */
public final class PoolIdBech32 {

  private PoolIdBech32() {}

  /**
   * Decode {@code party_id} to {@code hex(28-byte pool key hash)}, or empty if it is not a valid
   * {@code pool1…} bech32 string (wrong HRP, bad checksum, or wrong payload length). Never throws —
   * an unparseable id simply yields no join key (the signer treats that signer's stake as unknown).
   */
  public static Optional<String> toPoolIdHex(String partyId) {
    if (partyId == null) {
      return Optional.empty();
    }
    String lower = partyId.toLowerCase(java.util.Locale.ROOT);
    if (!lower.equals(partyId)) {
      return Optional.empty(); // Cardano ids are all-lowercase; reject mixed case
    }
    int pos = lower.lastIndexOf('1');
    if (pos < 1 || pos + 7 > lower.length()) {
      return Optional.empty();
    }
    String hrp = lower.substring(0, pos);
    if (!"pool".equals(hrp)) {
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
    byte[] hash;
    try {
      hash = Bech32Support.bits5to8(java.util.Arrays.copyOf(values, values.length - 6));
    } catch (IllegalArgumentException nonCanonical) {
      return Optional.empty(); // non-zero padding bits: not a canonical pool id
    }
    if (hash.length != 28) {
      return Optional.empty(); // a pool key hash is Blake2b-224 = 28 bytes
    }
    return Optional.of(HexFormat.of().formatHex(hash));
  }

  /**
   * Encode a 28-byte pool key hash (given as hex) to its {@code pool1…} bech32 id — the inverse of
   * {@link #toPoolIdHex}. Used to present a pool id where a {@code party_id} is expected (and to
   * round-trip the codec in tests). Throws on a hex string that is not 28 bytes.
   */
  static String toBech32(String poolIdHex) {
    byte[] hash = HexFormat.of().parseHex(poolIdHex);
    if (hash.length != 28) {
      throw new IllegalArgumentException("a pool id is 28 bytes, got " + hash.length);
    }
    int[] data = Bech32Support.bits8to5(hash);
    int[] checksum = Bech32Support.createChecksum(Bech32Support.hrpExpand("pool"), data);
    StringBuilder sb = new StringBuilder("pool1");
    for (int v : data) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    for (int v : checksum) {
      sb.append(Bech32Support.CHARSET.charAt(v));
    }
    return sb.toString();
  }
}
