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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** ZD115: count-first gate for the indefinite era-block segment count over header-first records. */
final class Regression_zd115_indefinite_segment_probe {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Alonzo (arm 5) indefinite block, [header, bodies, witnesses, aux-data-set, invalid]; the aux
   * entry is the header-first record {@code 9f ff a0 80} (fields outside the array frame), which a
   * structural walk counts as three items.
   */
  private static final byte[] HEADER_FIRST =
      HEX.parseHex("8205" + "9f" + "80" + "80" + "80" + "a100" + "9fffa080" + "80" + "ff");

  /** Same block with an ordinary aux record {@code 82 a0 80}: both walks agree. */
  private static final byte[] ORDINARY =
      HEX.parseHex("8205" + "9f" + "80" + "80" + "80" + "a100" + "82a080" + "80" + "ff");

  @AfterEach
  void clear() {
    System.clearProperty(SegwitBlock.GRAMMAR_COUNT_PROPERTY);
  }

  @Test
  void ordinaryIndefiniteBlockDecodesWithoutDisagreement() {
    long before = SegwitBlock.grammarDisagreementCount();
    assertEquals(4, SegwitBlock.decode(ORDINARY).segments().size());
    assertEquals(before, SegwitBlock.grammarDisagreementCount());
  }

  @Test
  void headerFirstIsRefusedAndCountedByDefault() {
    long before = SegwitBlock.grammarDisagreementCount();
    assertThrows(IllegalArgumentException.class, () -> SegwitBlock.decode(HEADER_FIRST));
    assertEquals(before + 1, SegwitBlock.grammarDisagreementCount());
  }

  @Test
  void headerFirstDecodesBehindTheSwitch() {
    System.setProperty(SegwitBlock.GRAMMAR_COUNT_PROPERTY, "true");
    SegwitBlock b = SegwitBlock.decode(HEADER_FIRST);
    assertEquals(4, b.segments().size());
    assertEquals(HEX.formatHex(HEX.parseHex("a1009fffa080")), HEX.formatHex(b.segments().get(2)));
  }

  @Test
  void switchedOnStillRefusesAWrongSegmentCount() {
    System.setProperty(SegwitBlock.GRAMMAR_COUNT_PROPERTY, "true");
    byte[] tooFew = HEX.parseHex("8205" + "9f" + "80" + "80" + "80" + "a100" + "9fffa080" + "ff");
    assertThrows(IllegalArgumentException.class, () -> SegwitBlock.decode(tooFew));
  }
}
