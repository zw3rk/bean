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

import java.util.Locale;
import java.util.Optional;

/**
 * CIP-19 stake addresses ({@code stake1…} / {@code stake_test1…}). Bech32 only, same algorithm as
 * {@code PoolIdBech32}. The payload is the 29-byte address: one header byte plus the 28-byte
 * stake-key hash. Header {@code 0xe1} is mainnet key stake, {@code 0xe0} is testnet key stake.
 */
final class StakeAddress {

  private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";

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
      int idx = CHARSET.indexOf(lower.charAt(pos + 1 + i));
      if (idx < 0) {
        return Optional.empty();
      }
      values[i] = idx;
    }
    if (!verifyChecksum(hrpExpand(hrp), values)) {
      return Optional.empty();
    }
    byte[] payload = bits5to8(java.util.Arrays.copyOf(values, values.length - 6));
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
    int[] data = bits8to5(payload);
    int[] checksum = createChecksum(hrpExpand(hrp), data);
    StringBuilder sb = new StringBuilder(hrp).append('1');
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
        result[ri++] = (byte) ((value >>> bits) & 0xFF);
      }
    }
    return result;
  }

  private static int[] hrpExpand(String hrp) {
    int[] out = new int[hrp.length() * 2 + 1];
    for (int i = 0; i < hrp.length(); i++) {
      int c = hrp.charAt(i);
      out[i] = c >> 5;
      out[i + hrp.length() + 1] = c & 31;
    }
    return out;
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
      int b = chk >>> 25;
      chk = ((chk & 0x1ffffff) << 5) ^ v;
      if ((b & 1) != 0) {
        chk ^= 0x3b6a57b2;
      }
      if ((b & 2) != 0) {
        chk ^= 0x26508e6d;
      }
      if ((b & 4) != 0) {
        chk ^= 0x1ea119fa;
      }
      if ((b & 8) != 0) {
        chk ^= 0x3d4233dd;
      }
      if ((b & 16) != 0) {
        chk ^= 0x2a1462b3;
      }
    }
    return chk;
  }
}
