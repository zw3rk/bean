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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Base58 (Bitcoin alphabet) — the text encoding of Byron addresses. Golden vectors are the
 * canonical Bitcoin Core {@code base58_encode_decode.json} pairs (stable, deterministic),
 * exercising the empty input, single bytes, leading-zero handling (the {@code '1'} prefix), and
 * longer payloads.
 */
final class Base58Test {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h);
  }

  @Test
  void encodesCanonicalVectors() {
    assertEquals("", Base58.encode(hex("")));
    assertEquals("2g", Base58.encode(hex("61")));
    assertEquals("a3gV", Base58.encode(hex("626262")));
    assertEquals("aPEr", Base58.encode(hex("636363")));
    assertEquals(
        "2cFupjhnEsSn59qHXstmK2ffpLv2",
        Base58.encode(hex("73696d706c792061206c6f6e6720737472696e67")));
    assertEquals("ABnLTmg", Base58.encode(hex("516b6fcd0f")));
    assertEquals("3SEo3LWLoPntC", Base58.encode(hex("bf4f89001e670274dd")));
    assertEquals("3EFU7m", Base58.encode(hex("572e4794")));
    assertEquals("EJDM8drfXA6uyA", Base58.encode(hex("ecac89cad93923c02321")));
    assertEquals("Rt5zm", Base58.encode(hex("10c8511e")));
  }

  @Test
  void encodesLeadingZerosAsOnes() {
    assertEquals("1", Base58.encode(hex("00")));
    assertEquals("11", Base58.encode(hex("0000")));
    assertEquals("1111111111", Base58.encode(hex("00000000000000000000")));
    // A leading zero byte before a non-zero payload: one '1' then the encoded remainder.
    assertEquals(
        "1NS17iag9jJgTHD1VXjvLCEnZuQ3rJDE9L",
        Base58.encode(hex("00eb15231dfceb60925886b67d065299925915aeb172c06647")));
  }

  @Test
  void decodesCanonicalVectors() {
    assertArrayEquals(hex(""), Base58.decode(""));
    assertArrayEquals(hex("61"), Base58.decode("2g"));
    assertArrayEquals(hex("626262"), Base58.decode("a3gV"));
    assertArrayEquals(
        hex("73696d706c792061206c6f6e6720737472696e67"),
        Base58.decode("2cFupjhnEsSn59qHXstmK2ffpLv2"));
    assertArrayEquals(hex("516b6fcd0f"), Base58.decode("ABnLTmg"));
    assertArrayEquals(hex("bf4f89001e670274dd"), Base58.decode("3SEo3LWLoPntC"));
  }

  @Test
  void decodesLeadingOnesAsZeros() {
    assertArrayEquals(hex("00"), Base58.decode("1"));
    assertArrayEquals(hex("0000"), Base58.decode("11"));
    assertArrayEquals(hex("00000000000000000000"), Base58.decode("1111111111"));
    assertArrayEquals(
        hex("00eb15231dfceb60925886b67d065299925915aeb172c06647"),
        Base58.decode("1NS17iag9jJgTHD1VXjvLCEnZuQ3rJDE9L"));
  }

  @Test
  void roundTripsArbitraryBytes() {
    for (String h :
        new String[] {"", "00", "ff", "0001", "deadbeef", "0000ffff", "112233445566778899aabbcc"}) {
      byte[] b = hex(h);
      assertArrayEquals(b, Base58.decode(Base58.encode(b)), h);
    }
  }

  @Test
  void rejectsCharactersOutsideTheAlphabet() {
    // 0, O, I, l are deliberately excluded from the Base58 alphabet to avoid visual ambiguity.
    assertThrows(IllegalArgumentException.class, () -> Base58.decode("0"));
    assertThrows(IllegalArgumentException.class, () -> Base58.decode("O"));
    assertThrows(IllegalArgumentException.class, () -> Base58.decode("I"));
    assertThrows(IllegalArgumentException.class, () -> Base58.decode("l"));
    assertThrows(IllegalArgumentException.class, () -> Base58.decode("abc def")); // space
    assertThrows(IllegalArgumentException.class, () -> Base58.decode("a3gV+")); // non-alphabet
  }
}
