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
package com.zw3rk.bean.testkit.cbordataset;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.testkit.cbordataset.CborNormalizer.NormalizeException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The shape normaliser against vectors built by hand for this test (CBD rule 12). Every row of the
 * dataset README's <em>Normalization specification</em> table has a changing case and, where the
 * table says "survives", an unchanged case. None of these bytes is taken from the dataset: the
 * values are chosen here, so a normaliser that only reproduces the dataset's own vectors would not
 * pass by accident. Where a literal equals a dataset vector it is a forced encoding (the empty
 * indefinite array and map, the largest uint, the smallest too-large bignum), never a free choice.
 */
class CborNormalizerTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static void norm(String in, String out) {
    assertArrayEquals(hex(out), CborNormalizer.normalize(hex(in)), "normalize(" + in + ")");
  }

  private static void unchanged(String in) {
    norm(in, in);
  }

  @Test
  void indefiniteContainersBecomeDefiniteWithTheSameContentAndOrder() {
    norm("9f 0a 0b 0c ff", "83 0a 0b 0c");
    norm("bf 01 0a 02 0b ff", "a2 01 0a 02 0b");
    norm("9f ff", "80");
    norm("bf ff", "a0");
    norm("9f 9f 01 ff bf 02 03 ff ff", "82 81 01 a1 02 03");
  }

  @Test
  void chunkedStringsBecomeOneDefiniteString() {
    norm("5f 41 aa 42 bb cc 40 ff", "43 aa bb cc");
    norm("7f 62 78 79 61 7a ff", "63 78 79 7a");
    norm("5f ff", "40");
    norm("7f ff", "60");
  }

  @Test
  void theRewriteIsRecursiveAndReachesInsideTagsAndMapKeys() {
    norm("d8 18 9f 01 ff", "d8 18 81 01");
    norm("a1 9f 01 ff 9f 02 ff", "a1 81 01 81 02");
    norm("9f 5f 41 01 41 02 ff ff", "81 42 01 02");
  }

  @Test
  void nonMinimalHeadsAreMinimised() {
    norm("19 00 07", "07");
    norm("1a 00 00 01 00", "19 01 00");
    norm("1b 00 00 00 00 00 00 00 18", "18 18");
    norm("38 00", "20");
    norm("59 00 01 aa", "41 aa");
    norm("98 02 05 06", "82 05 06");
    norm("d9 00 18 41 aa", "d8 18 41 aa");
    unchanged("1b ff ff ff ff ff ff ff ff");
    unchanged("3b ff ff ff ff ff ff ff ff");
  }

  @Test
  void bignumsFoldToNativeHeadsExactlyWhenTheValueFits() {
    norm("c2 43 01 00 00", "1a 00 01 00 00");
    norm("c3 41 05", "25");
    norm("c2 43 00 00 07", "07");
    norm("c2 40", "00");
    norm("c3 40", "20");
    norm("c2 48 ff ff ff ff ff ff ff ff", "1b ff ff ff ff ff ff ff ff");
    norm("c3 48 ff ff ff ff ff ff ff ff", "3b ff ff ff ff ff ff ff ff");
    norm("c2 5f 41 01 41 00 ff", "19 01 00");
  }

  @Test
  void bignumsThatDoNotFitStayAndLoseOnlyTheirLeadingZeros() {
    unchanged("c2 49 01 00 00 00 00 00 00 00 00");
    unchanged("c3 49 01 00 00 00 00 00 00 00 00");
    norm("c2 4b 00 00 01 00 00 00 00 00 00 00 00", "c2 49 01 00 00 00 00 00 00 00 00");
  }

  @Test
  void aTagOnSomethingOtherThanAByteStringIsNotABignum() {
    unchanged("c2 01");
    unchanged("c3 80");
  }

  @Test
  void rationalsAreReducedToLowestTerms() {
    norm("d8 1e 82 04 0c", "d8 1e 82 01 03");
    norm("d8 1e 82 06 09", "d8 1e 82 02 03");
    norm("d8 1e 82 21 06", "d8 1e 82 20 03");
    norm("d8 1e 82 00 05", "d8 1e 82 00 01");
    norm("d8 1e 9f 0a 18 1e ff", "d8 1e 82 01 03");
    unchanged("d8 1e 82 03 05");
  }

  @Test
  void aRationalLookalikeThatIsNotOneIsLeftAlone() {
    unchanged("d8 1e 82 01 00");
    unchanged("d8 1e 83 01 02 03");
    unchanged("d8 1e 82 01 41 aa");
  }

  @Test
  void contentThatIsNotFormStaysExactlyAsItIs() {
    unchanged("a2 03 00 01 00"); // map key order is observable
    unchanged("a2 07 08 07 09"); // duplicate keys are content
    unchanged("d9 04 d2 01"); // an unknown tag number survives
    unchanged("d9 01 03 a1 05 06"); // a known tag over a definite map survives
    unchanged("f9 40 00"); // float widths are never shortened
    unchanged("fa 3f 80 00 00");
    unchanged("fb 3f f0 00 00 00 00 00 00");
    unchanged("f4");
    unchanged("f5");
    unchanged("f6");
    unchanged("f7");
    unchanged("f8 20");
    unchanged("82 61 61 61 62");
  }

  @Test
  void normalisationIsIdempotent() {
    byte[] once = CborNormalizer.normalize(hex("9f 19 00 05 5f 41 01 ff c2 40 d8 1e 82 02 04 ff"));
    assertArrayEquals(once, CborNormalizer.normalize(once));
  }

  @Test
  void malformedOrTrailingInputIsRefusedNotGuessed() {
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("82 01")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("01 02")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("ff")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("9f 01")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("1c")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("5f 61 aa ff")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("43 aa bb")));
    assertThrows(NormalizeException.class, () -> CborNormalizer.normalize(hex("bf 01 ff")));
  }
}
