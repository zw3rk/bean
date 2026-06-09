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
package com.zw3rk.bean.wallet.core;

import java.util.Arrays;

/**
 * Bech32 encoder/decoder for Cardano addresses (CIP-0005, CIP-0019).
 *
 * <p>Cardano extends standard Bech32 by removing the 90-character length
 * limit. The human-readable part (HRP) prefixes are:
 * <ul>
 *   <li>{@code addr} — mainnet Shelley address</li>
 *   <li>{@code addr_test} — testnet Shelley address</li>
 *   <li>{@code stake} — mainnet stake/reward address</li>
 *   <li>{@code stake_test} — testnet stake/reward address</li>
 * </ul>
 */
public final class Bech32 {

  private Bech32() {}

  private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";

  private static final int[] GENERATOR = {0x3b6a57b2, 0x26508e6d, 0x1ea119fa,
      0x3d4233dd, 0x2a1462b3};

  /**
   * Encode a human-readable part and data to a Bech32 string.
   */
  public static String encode(String hrp, byte[] data) {
    int[] values = bits8to5(data);
    int[] hrpExpand = hrpExpand(hrp);
    int[] checksum = createChecksum(hrpExpand, values);
    StringBuilder sb = new StringBuilder();
    sb.append(hrp).append('1');
    for (int v : values) {
      sb.append(CHARSET.charAt(v));
    }
    for (int v : checksum) {
      sb.append(CHARSET.charAt(v));
    }
    return sb.toString();
  }

  /**
   * Decode a Bech32 string. Returns a record with the HRP and data bytes, or null if invalid.
   */
  public static Bech32Data decode(String bech32) {
    String lower = bech32.toLowerCase();
    int pos = lower.lastIndexOf('1');
    if (pos < 1 || pos + 7 > lower.length()) {
      return null;
    }
    String hrp = lower.substring(0, pos);
    // Cardano HRPs are always lowercase; reject mixed/uppercase input
    // by verifying the original HRP segment matches the lowercased form.
    if (!bech32.substring(0, pos).equals(hrp)) {
      return null;
    }
    for (int i = 0; i < hrp.length(); i++) {
      char c = hrp.charAt(i);
      if (c < 33 || c > 126) {
        return null;
      }
    }
    int[] values = new int[lower.length() - pos - 1];
    for (int i = 0; i < values.length; i++) {
      int idx = CHARSET.indexOf(lower.charAt(pos + 1 + i));
      if (idx < 0) {
        return null;
      }
      values[i] = idx;
    }
    if (!verifyChecksum(hrpExpand(hrp), values)) {
      return null;
    }
    byte[] data = bits5to8(Arrays.copyOf(values, values.length - 6));
    return new Bech32Data(hrp, data);
  }

  /**
   * Validate that decoded payload conforms to CIP-0019 address structure.
   * Checks the address type nibble in the first byte.
   */
  public static boolean isValidAddressPayload(byte[] data) {
    if (data == null || data.length < 1) return false;
    int type = (data[0] >> 4) & 0xF;
    return type == 0 || type == 6 || type == 14;
  }

  public record Bech32Data(String hrp, byte[] data) {}

  // --- internal ---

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
      int c = hrp.charAt(i);
      result[i] = c >>> 5;
    }
    result[hrp.length()] = 0;
    for (int i = 0; i < hrp.length(); i++) {
      int c = hrp.charAt(i);
      result[hrp.length() + 1 + i] = c & 0x1F;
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
