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
package com.zw3rk.bean.sentry.ingest;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** Minimal checksum-verifying Bech32 decoder for sentry fixture addresses. */
final class TestBech32 {

  private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
  private static final int[] GENERATORS = {
    0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3
  };

  private TestBech32() {}

  static byte[] decode(String encoded) {
    int separator = encoded.lastIndexOf('1');
    if (separator < 1 || separator + 7 > encoded.length()) {
      throw new IllegalArgumentException("invalid bech32 data");
    }
    String hrp = encoded.substring(0, separator);
    String dataPart = encoded.substring(separator + 1);
    int[] values = new int[dataPart.length()];
    for (int i = 0; i < dataPart.length(); i++) {
      int value = CHARSET.indexOf(dataPart.charAt(i));
      if (value < 0) {
        throw new IllegalArgumentException("invalid bech32 character");
      }
      values[i] = value;
    }
    int[] expanded = expandHrp(hrp);
    int[] combined = new int[expanded.length + values.length];
    System.arraycopy(expanded, 0, combined, 0, expanded.length);
    System.arraycopy(values, 0, combined, expanded.length, values.length);
    if (polymod(combined) != 1) {
      throw new IllegalArgumentException("invalid bech32 checksum");
    }
    return toBytes(Arrays.copyOf(values, values.length - 6));
  }

  private static int polymod(int[] values) {
    int checksum = 1;
    for (int value : values) {
      int top = checksum >>> 25;
      checksum = ((checksum & 0x1ffffff) << 5) ^ value;
      for (int i = 0; i < GENERATORS.length; i++) {
        if (((top >>> i) & 1) != 0) {
          checksum ^= GENERATORS[i];
        }
      }
    }
    return checksum;
  }

  private static int[] expandHrp(String hrp) {
    int[] result = new int[hrp.length() * 2 + 1];
    for (int i = 0; i < hrp.length(); i++) {
      result[i] = hrp.charAt(i) >>> 5;
      result[hrp.length() + 1 + i] = hrp.charAt(i) & 31;
    }
    return result;
  }

  private static byte[] toBytes(int[] values) {
    int accumulator = 0;
    int bits = 0;
    ByteArrayOutputStream result = new ByteArrayOutputStream();
    for (int value : values) {
      accumulator = (accumulator << 5) | value;
      bits += 5;
      if (bits >= 8) {
        bits -= 8;
        result.write((accumulator >>> bits) & 0xff);
      }
    }
    if (bits >= 5 || ((accumulator << (8 - bits)) & 0xff) != 0) {
      throw new IllegalArgumentException("invalid bech32 padding");
    }
    return result.toByteArray();
  }
}
