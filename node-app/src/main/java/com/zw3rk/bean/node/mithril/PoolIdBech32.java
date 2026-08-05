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

import java.util.HexFormat;
import java.util.Optional;

/**
 * A minimal Bech32 decoder for a Cardano stake-pool id ({@code pool1…}, HRP {@code pool}, CIP-0005) →
 * the 28-byte pool key hash as lowercase hex. The Mithril signer needs it to join the aggregator's
 * {@code /epoch-settings} registered signers — keyed by the bech32 {@code party_id} — with bean's own
 * σ stake distribution, which {@link BeanMithrilChainObserver#stakeDistribution} keys by {@code
 * hex(poolId)} (the {@code Blake2b-224} of the pool's cold key). Bech32 is plain string plumbing, not
 * a cryptographic primitive (rule 10 is unaffected); the algorithm mirrors bean-wallet's
 * {@code core/Bech32} verbatim so the two never diverge, kept here so {@code node-app} needs no upward
 * dependency on {@code bean-wallet}.
 */
public final class PoolIdBech32 {

  private PoolIdBech32() {}

  private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
  private static final int[] GENERATOR = {
    0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3
  };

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
      int idx = CHARSET.indexOf(lower.charAt(pos + 1 + i));
      if (idx < 0) {
        return Optional.empty();
      }
      values[i] = idx;
    }
    if (!verifyChecksum(hrpExpand(hrp), values)) {
      return Optional.empty();
    }
    byte[] hash = bits5to8(java.util.Arrays.copyOf(values, values.length - 6));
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
    int[] data = bits8to5(hash);
    int[] checksum = createChecksum(hrpExpand("pool"), data);
    StringBuilder sb = new StringBuilder("pool1");
    for (int v : data) {
      sb.append(CHARSET.charAt(v));
    }
    for (int v : checksum) {
      sb.append(CHARSET.charAt(v));
    }
    return sb.toString();
  }

  private static int[] bits8to5(byte[] data) {
    int[] result = new int[(data.length * 8 + 4) / 5];
    int bits = 0;
    int value = 0;
    int ri = 0;
    for (byte b : data) {
      value = (value << 8) | (b & 0xFF);
      bits += 8;
      while (bits >= 5) {
        bits -= 5;
        result[ri++] = (value >>> bits) & 0x1F;
      }
    }
    if (bits > 0) {
      result[ri] = (value << (5 - bits)) & 0x1F;
    }
    return result;
  }

  private static int[] createChecksum(int[] hrpExpand, int[] values) {
    int[] combined = new int[hrpExpand.length + values.length + 6];
    System.arraycopy(hrpExpand, 0, combined, 0, hrpExpand.length);
    System.arraycopy(values, 0, combined, hrpExpand.length, values.length);
    int polymod = polymod(combined) ^ 1;
    int[] result = new int[6];
    for (int i = 0; i < 6; i++) {
      result[i] = (polymod >>> (5 * (5 - i))) & 0x1F;
    }
    return result;
  }

  private static byte[] bits5to8(int[] values) {
    byte[] result = new byte[values.length * 5 / 8];
    int bits = 0;
    int value = 0;
    int ri = 0;
    for (int v : values) {
      value = (value << 5) | v;
      bits += 5;
      while (bits >= 8) {
        bits -= 8;
        result[ri++] = (byte) (value >>> bits);
      }
    }
    return result;
  }

  private static int[] hrpExpand(String hrp) {
    int[] result = new int[2 * hrp.length() + 1];
    for (int i = 0; i < hrp.length(); i++) {
      result[i] = hrp.charAt(i) >>> 5;
    }
    result[hrp.length()] = 0;
    for (int i = 0; i < hrp.length(); i++) {
      result[hrp.length() + 1 + i] = hrp.charAt(i) & 0x1F;
    }
    return result;
  }

  private static boolean verifyChecksum(int[] hrpExpand, int[] values) {
    int[] combined = new int[hrpExpand.length + values.length];
    System.arraycopy(hrpExpand, 0, combined, 0, hrpExpand.length);
    System.arraycopy(values, 0, combined, hrpExpand.length, values.length);
    return polymod(combined) == 1;
  }

  private static int polymod(int[] values) {
    int chk = 1;
    for (int v : values) {
      int top = chk >>> 25;
      chk = ((chk & 0x1FFFFFF) << 5) ^ v;
      for (int i = 0; i < 5; i++) {
        if (((top >>> i) & 1) == 1) {
          chk ^= GENERATOR[i];
        }
      }
    }
    return chk;
  }
}
