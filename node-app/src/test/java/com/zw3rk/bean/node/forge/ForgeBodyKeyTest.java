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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.node.forge.ForgeBodyKey.Ident;
import org.junit.jupiter.api.Test;

/** Each dependency of a pre-built body, moved alone, is a miss that names it. */
final class ForgeBodyKeyTest {

  private static final Object VIEW = new Object();

  /** The base key with one component replaced (by position, see the record's order). */
  private static ForgeBodyKey with(int index, Object value) {
    Object[] c = {
      10L, "t", "5:ab", 1L, 2L, 3L, 4L, 5L, 10, "pp", "lim", 7L, 8L, new Ident(VIEW), 0L
    };
    if (index >= 0) {
      c[index] = value;
    }
    return new ForgeBodyKey(
        (long) c[0],
        (String) c[1],
        (String) c[2],
        (long) c[3],
        (long) c[4],
        (long) c[5],
        (long) c[6],
        (long) c[7],
        (int) c[8],
        c[9],
        c[10],
        (long) c[11],
        (long) c[12],
        (Ident) c[13],
        (long) c[14]);
  }

  @Test
  void anIdenticalKeyIsAHit() {
    assertNull(with(-1, null).firstDifference(with(-1, null)));
  }

  @Test
  void eachComponentMovedAloneNamesItself() {
    ForgeBodyKey b = with(-1, null);
    assertEquals("slot", b.firstDifference(with(0, 11L)));
    assertEquals("tip", b.firstDifference(with(1, "u")));
    assertEquals("reconciled", b.firstDifference(with(2, "6:ab")));
    assertEquals("mempool", b.firstDifference(with(3, 9L)));
    assertEquals("view-epoch", b.firstDifference(with(4, 9L)));
    assertEquals("sources", b.firstDifference(with(5, 9L)));
    assertEquals("epoch", b.firstDifference(with(6, 9L)));
    assertEquals("epoch", b.firstDifference(with(7, 9L)));
    assertEquals("rules", b.firstDifference(with(8, 11)));
    assertEquals("rules", b.firstDifference(with(9, "qq")));
    assertEquals("limits", b.firstDifference(with(10, "other")));
    assertEquals("cert-bytes", b.firstDifference(with(11, 9L)));
    assertEquals("eb-cap", b.firstDifference(with(12, 9L)));
    assertEquals("reservation", b.firstDifference(with(13, new Ident(new Object()))));
    assertEquals("bench", b.firstDifference(with(14, 1L)));
  }
}
