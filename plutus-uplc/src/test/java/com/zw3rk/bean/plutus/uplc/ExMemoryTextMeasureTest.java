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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * NDC-1: the two {@code Text} measures. Characters (A/B/C) are Unicode scalar values, not UTF-16
 * code units; bytes {@code quot} 4 (D-G) is the UTF-8 length truncated by four (plutus {@code
 * 48e9bf08f4} {@code ExMemoryUsage.hs:325-340}).
 */
final class ExMemoryTextMeasureTest {

  private static String repeat(String s, int n) {
    return s.repeat(n);
  }

  @Test
  void charactersAndBytesOfTheReferenceStrings() {
    assertEquals(0, ExMemory.textCharacters(""));
    assertEquals(0, ExMemory.textUtf8BytesDiv4(""));
    assertEquals(40, ExMemory.textCharacters(repeat("a", 40)));
    assertEquals(10, ExMemory.textUtf8BytesDiv4(repeat("a", 40)));
    assertEquals(9, ExMemory.textCharacters(repeat("é", 9)));
    assertEquals(4, ExMemory.textUtf8BytesDiv4(repeat("é", 9))); // 18 bytes quot 4
    // The equal case: a 4-byte character is one character and one quarter-word each.
    assertEquals(3, ExMemory.textCharacters(repeat("😀", 3)));
    assertEquals(3, ExMemory.textUtf8BytesDiv4(repeat("😀", 3)));
  }

  /** (-) The UTF-16 trap: a supplementary character is two Java chars but one Haskell Char. */
  @Test
  void aSupplementaryCharacterCountsOnceNotTwice() {
    String grinning = "😀";
    assertEquals(2, grinning.length(), "precondition: two UTF-16 units");
    assertEquals(1, ExMemory.textCharacters(grinning), "one Unicode scalar value");
    assertEquals(1, ExMemory.textUtf8BytesDiv4(grinning), "four bytes quot 4");
    // Mixed: 1 ASCII + 1 two-byte + 1 three-byte + 1 four-byte = 4 characters, 10 bytes.
    String mixed = "aé€😀";
    assertEquals(4, ExMemory.textCharacters(mixed));
    assertEquals(2, ExMemory.textUtf8BytesDiv4(mixed));
  }

  /** memUsage of a string constant stays the D/E bytes measure (the default model is variant E). */
  @Test
  void theDefaultConstantMeasureIsTheBytesMeasure() {
    UplcAst.Const s = new UplcAst.Const.StringValue(repeat("é", 9));
    assertEquals(4, ExMemory.memUsage(s));
  }

  /** Every character is one to four bytes, so characters are never fewer than bytes quot 4. */
  @Test
  void charactersNeverFallBelowBytesQuotFour() {
    Random rnd = new Random(0x4e4443L);
    int[] widths = {0x61, 0xe9, 0x20ac, 0x1F600};
    for (int i = 0; i < 2000; i++) {
      StringBuilder sb = new StringBuilder();
      int n = rnd.nextInt(60);
      for (int j = 0; j < n; j++) {
        sb.appendCodePoint(widths[rnd.nextInt(widths.length)]);
      }
      String s = sb.toString();
      assertEquals(n, ExMemory.textCharacters(s));
      assertTrue(
          ExMemory.textCharacters(s) >= ExMemory.textUtf8BytesDiv4(s),
          "chars >= bytes quot 4 for " + s);
    }
  }
}
