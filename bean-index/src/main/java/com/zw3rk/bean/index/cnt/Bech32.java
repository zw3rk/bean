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
package com.zw3rk.bean.index.cnt;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Bech32 (BIP-173) encoding — pure data encoding, not a cryptographic primitive (the checksum is a
 * BCH code, not a hash). bean-index keeps its own small copy rather than depend on bean-wallet
 * (which the dependency-direction gate would otherwise force, an index→wallet edge). Used to render
 * the CIP-14 native-asset fingerprint (HRP {@code asset}) and human-readable identifiers.
 *
 * <p>Checksum constant is 1 (bech32, not the bech32m constant 0x2bc830a3) — CIP-14, CIP-5 and the
 * Cardano address/stake encodings all use bech32.
 */
public final class Bech32 {

  private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
  private static final int[] GENERATORS = {
    0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3
  };

  private Bech32() {}

  /** Encode raw 8-bit {@code data} as a bech32 string under human-readable prefix {@code hrp}. */
  public static String encode(String hrp, byte[] data) {
    Objects.requireNonNull(hrp, "hrp");
    Objects.requireNonNull(data, "data");
    return encode5(hrp, convertBits(data, 8, 5, true));
  }

  private static String encode5(String hrp, int[] data) {
    int[] checksum = createChecksum(hrp, data);
    StringBuilder sb = new StringBuilder(hrp.length() + 1 + data.length + checksum.length);
    sb.append(hrp).append('1');
    for (int d : data) {
      sb.append(CHARSET.charAt(d));
    }
    for (int c : checksum) {
      sb.append(CHARSET.charAt(c));
    }
    return sb.toString();
  }

  private static int polymod(int[] values) {
    int chk = 1;
    for (int v : values) {
      int top = chk >>> 25;
      chk = ((chk & 0x1ffffff) << 5) ^ v;
      for (int i = 0; i < 5; i++) {
        if (((top >>> i) & 1) != 0) {
          chk ^= GENERATORS[i];
        }
      }
    }
    return chk;
  }

  private static int[] hrpExpand(String hrp) {
    int n = hrp.length();
    int[] out = new int[n * 2 + 1];
    for (int i = 0; i < n; i++) {
      out[i] = hrp.charAt(i) >>> 5;
    }
    out[n] = 0;
    for (int i = 0; i < n; i++) {
      out[n + 1 + i] = hrp.charAt(i) & 31;
    }
    return out;
  }

  private static int[] createChecksum(String hrp, int[] data) {
    int[] exp = hrpExpand(hrp);
    int[] values = new int[exp.length + data.length + 6];
    System.arraycopy(exp, 0, values, 0, exp.length);
    System.arraycopy(data, 0, values, exp.length, data.length);
    int mod = polymod(values) ^ 1;
    int[] checksum = new int[6];
    for (int i = 0; i < 6; i++) {
      checksum[i] = (mod >>> (5 * (5 - i))) & 31;
    }
    return checksum;
  }

  /** Re-pack {@code data} from {@code from}-bit groups into {@code to}-bit groups (BIP-173). */
  static int[] convertBits(byte[] data, int from, int to, boolean pad) {
    int acc = 0;
    int bits = 0;
    int maxv = (1 << to) - 1;
    List<Integer> out = new ArrayList<>();
    for (byte b : data) {
      acc = (acc << from) | (b & 0xff);
      bits += from;
      while (bits >= to) {
        bits -= to;
        out.add((acc >>> bits) & maxv);
      }
    }
    if (pad) {
      if (bits > 0) {
        out.add((acc << (to - bits)) & maxv);
      }
    } else if (bits >= from || ((acc << (to - bits)) & maxv) != 0) {
      throw new IllegalArgumentException("invalid bech32 padding");
    }
    int[] r = new int[out.size()];
    for (int i = 0; i < r.length; i++) {
      r[i] = out.get(i);
    }
    return r;
  }

  /** A decoded bech32 string: its human-readable prefix and the raw 8-bit data payload. */
  public record Decoded(String hrp, byte[] data) {
    public Decoded {
      data = data.clone();
    }

    /** The decoded payload (for a Cardano address, the raw address bytes). <b>Returns a copy.</b> */
    @Override
    public byte[] data() {
      return data.clone();
    }
  }

  /**
   * Decode a bech32 string and verify its checksum (constant 1). Lowercase is expected (the Cardano
   * convention); a bad separator, character, checksum, or padding throws {@link
   * IllegalArgumentException}.
   */
  public static Decoded decode(String bech) {
    Objects.requireNonNull(bech, "bech");
    int sep = bech.lastIndexOf('1');
    if (sep < 1 || sep + 7 > bech.length()) {
      throw new IllegalArgumentException("invalid bech32: missing/short data part");
    }
    String hrp = bech.substring(0, sep);
    String dataPart = bech.substring(sep + 1);
    int[] values = new int[dataPart.length()];
    for (int i = 0; i < dataPart.length(); i++) {
      int v = CHARSET.indexOf(dataPart.charAt(i));
      if (v < 0) {
        throw new IllegalArgumentException("invalid bech32 character: " + dataPart.charAt(i));
      }
      values[i] = v;
    }
    int[] exp = hrpExpand(hrp);
    int[] combined = new int[exp.length + values.length];
    System.arraycopy(exp, 0, combined, 0, exp.length);
    System.arraycopy(values, 0, combined, exp.length, values.length);
    if (polymod(combined) != 1) {
      throw new IllegalArgumentException("invalid bech32 checksum");
    }
    return new Decoded(hrp, toBytes(Arrays.copyOf(values, values.length - 6)));
  }

  /** Re-pack 5-bit groups into 8-bit bytes, requiring zero padding (BIP-173 decode). */
  private static byte[] toBytes(int[] data5) {
    int acc = 0;
    int bits = 0;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int v : data5) {
      acc = (acc << 5) | v;
      bits += 5;
      if (bits >= 8) {
        bits -= 8;
        out.write((acc >>> bits) & 0xFF);
      }
    }
    if (bits >= 5 || ((acc << (8 - bits)) & 0xFF) != 0) {
      throw new IllegalArgumentException("invalid bech32 padding");
    }
    return out.toByteArray();
  }
}
