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
package com.zw3rk.bean.node;

/**
 * The shared Bech32 mechanics (bit conversion, alphabet, HRP expansion and checksum) behind the
 * application-level wrappers {@code com.zw3rk.bean.node.deploy.StakeAddress} and {@code
 * com.zw3rk.bean.node.mithril.PoolIdBech32}. The wrappers keep their own distinct policies —
 * lowercase handling, accepted HRPs, payload lengths, header checks and return types — and delegate
 * only the algorithm here. Bech32 is plain string plumbing, not a cryptographic primitive, and this
 * stays inside {@code node-app}, so no new dependency is introduced.
 */
public final class Bech32Support {

  /** The Bech32 data alphabet. */
  public static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";

  private static final int[] GENERATOR = {
    0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3
  };

  private Bech32Support() {}

  /** Convert 8-bit bytes to 5-bit Bech32 values (pads the trailing group with zero bits). */
  public static int[] bits8to5(byte[] data) {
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

  /**
   * Convert 5-bit Bech32 values back to 8-bit bytes. Per BIP-173 the leftover padding bits (fewer
   * than 5) must be zero — a non-zero pad is a different, non-canonical encoding that must not
   * alias the same payload.
   */
  public static byte[] bits5to8(int[] values) {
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
    if (bits >= 5 || ((value << (8 - bits)) & 0xFF) != 0) {
      throw new IllegalArgumentException("Non-canonical Bech32 padding");
    }
    return result;
  }

  /** Expand the human-readable part for checksum computation. */
  public static int[] hrpExpand(String hrp) {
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

  /** Compute the 6-value checksum for the expanded HRP plus data values. */
  public static int[] createChecksum(int[] hrpExpand, int[] values) {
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

  /** Verify that the data values (including the trailing checksum) check out. */
  public static boolean verifyChecksum(int[] hrpExpand, int[] values) {
    int[] combined = new int[hrpExpand.length + values.length];
    System.arraycopy(hrpExpand, 0, combined, 0, hrpExpand.length);
    System.arraycopy(values, 0, combined, hrpExpand.length, values.length);
    return polymod(combined) == 1;
  }

  /** The Bech32 checksum function over the combined values. */
  public static int polymod(int[] values) {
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
