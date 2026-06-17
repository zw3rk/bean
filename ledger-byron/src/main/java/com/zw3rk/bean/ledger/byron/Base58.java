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
package com.zw3rk.bean.ledger.byron;

import java.math.BigInteger;

/**
 * Base58 encoding (Bitcoin alphabet) — the text form of a Byron address.
 *
 * <p>A Byron address is the Base58 of {@code [#6.24(bstr .cbor [addrRoot, attrs, addrType]),
 * crc32]} (see the genesis-sync plan, M8.8). This is a pure, deterministic, side-effect-free codec
 * — a leading {@code 0x00} byte maps to a leading {@code '1'} and back, the rest is plain base-58
 * of the big-endian magnitude. It is <b>not</b> a cryptographic primitive (Rule 10 does not apply):
 * it is a positional number encoding, implemented here rather than pulled in as a dependency.
 *
 * <p>Address payloads are tiny (tens of bytes), so {@link BigInteger} arithmetic is more than fast
 * enough and keeps the implementation obviously correct; the hot ledger paths never touch this.
 */
public final class Base58 {

  /** The 58 symbols, in value order. 0/O/I/l are omitted to avoid visual ambiguity. */
  private static final String ALPHABET =
      "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";

  private static final char ZERO = ALPHABET.charAt(0); // '1' — encodes a leading zero byte
  private static final BigInteger BASE = BigInteger.valueOf(58);

  private Base58() {}

  /**
   * Encode bytes to Base58. Each leading {@code 0x00} byte becomes a leading {@code '1'}; the
   * remaining magnitude is emitted base-58, most-significant symbol first.
   */
  public static String encode(byte[] input) {
    int zeros = 0;
    while (zeros < input.length && input[zeros] == 0) {
      zeros++;
    }
    // Build the base-58 digits least-significant first, then reverse.
    StringBuilder sb = new StringBuilder();
    BigInteger num = new BigInteger(1, input); // unsigned big-endian
    while (num.signum() > 0) {
      BigInteger[] qr = num.divideAndRemainder(BASE);
      sb.append(ALPHABET.charAt(qr[1].intValue()));
      num = qr[0];
    }
    // Append the '1' prefix symbols after the digits so they land at the front post-reverse.
    for (int i = 0; i < zeros; i++) {
      sb.append(ZERO);
    }
    return sb.reverse().toString();
  }

  /**
   * Decode Base58 text to bytes. Each leading {@code '1'} becomes a leading {@code 0x00}.
   *
   * @throws IllegalArgumentException if a character is not in the Base58 alphabet
   */
  public static byte[] decode(String input) {
    if (input.isEmpty()) {
      return new byte[0];
    }
    BigInteger num = BigInteger.ZERO;
    for (int i = 0; i < input.length(); i++) {
      int digit = ALPHABET.indexOf(input.charAt(i));
      if (digit < 0) {
        throw new IllegalArgumentException(
            "invalid Base58 character '" + input.charAt(i) + "' at index " + i);
      }
      num = num.multiply(BASE).add(BigInteger.valueOf(digit));
    }
    // Minimal big-endian magnitude: drop BigInteger's sign byte and (for num == 0) all of it —
    // the value's leading zeros are carried entirely by the '1' prefix below, never by these bytes.
    byte[] magnitude = num.toByteArray();
    int offset = 0;
    while (offset < magnitude.length && magnitude[offset] == 0) {
      offset++;
    }
    int zeros = 0;
    while (zeros < input.length() && input.charAt(zeros) == ZERO) {
      zeros++;
    }
    int magLen = magnitude.length - offset;
    byte[] out = new byte[zeros + magLen];
    System.arraycopy(magnitude, offset, out, zeros, magLen);
    return out;
  }
}
