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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.*;

import java.util.AbstractMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link OverlayUtxoMap#forBlockValidation} probes its base at most once per key and {@link
 * OverlayUtxoMap#putFresh} never probes it; {@code new OverlayUtxoMap(base)} (the Mempool path) is
 * unchanged. A counting base map makes the probe counts observable.
 */
class OverlayUtxoMapBlockCacheTest {

  /** A base that counts get/containsKey probes. */
  private static final class CountingBase extends AbstractMap<Transaction.Input, UtxoEntry> {
    final Map<Transaction.Input, UtxoEntry> data = new HashMap<>();
    int gets;
    int contains;

    @Override
    public UtxoEntry get(Object key) {
      gets++;
      return data.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
      contains++;
      return data.containsKey(key);
    }

    @Override
    public int size() {
      return data.size();
    }

    @Override
    public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
      return data.entrySet();
    }

    int probes() {
      return gets + contains;
    }
  }

  private static Transaction.Input in(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    id[0] = (byte) (n >>> 8);
    return new Transaction.Input(id, n & 1);
  }

  private static UtxoEntry coin(long c) {
    return UtxoEntry.ofCoin(c);
  }

  @Test
  void repeatedContainsGetRemoveProbesBaseOnce() {
    var base = new CountingBase();
    base.data.put(in(1), coin(100));
    var m = OverlayUtxoMap.forBlockValidation(base);

    assertTrue(m.containsKey(in(1)));
    assertEquals(100, m.get(in(1)).coin());
    assertTrue(m.containsKey(in(1)));
    assertEquals(100, m.remove(in(1)).coin());
    assertEquals(1, base.probes(), "one base walk for containsKey+get+remove");
    assertEquals(1, base.gets);

    assertFalse(m.containsKey(in(1)), "removed key is hidden");
    assertNull(m.get(in(1)));
    assertNull(m.remove(in(1)));
    assertEquals(1, base.probes());
    assertTrue(base.data.containsKey(in(1)), "the base is never mutated");
  }

  @Test
  void putFreshNeverProbesBaseAndIsExactlyVisible() {
    var base = new CountingBase();
    var m = OverlayUtxoMap.forBlockValidation(base);

    m.putFresh(in(7), coin(70));
    assertEquals(0, base.probes(), "putFresh does not probe the base");
    assertTrue(m.containsKey(in(7)));
    assertEquals(70, m.get(in(7)).coin());
    assertEquals(0, base.probes(), "overlay hits do not probe the base");

    assertEquals(70, m.remove(in(7)).coin());
    assertEquals(1, base.probes(), "remove checks once whether the base held the key");
    assertFalse(m.containsKey(in(7)));
    assertNull(m.get(in(7)));
    assertEquals(1, base.probes());
  }

  @Test
  void absentKeyIsCachedThenVisibleAfterInsertAndNullAfterRemove() {
    var base = new CountingBase();
    var m = OverlayUtxoMap.forBlockValidation(base);

    assertNull(m.get(in(3)));
    assertFalse(m.containsKey(in(3)));
    assertNull(m.get(in(3)));
    assertEquals(1, base.probes(), "absent key probed once");

    m.putFresh(in(3), coin(30));
    assertEquals(30, m.get(in(3)).coin());
    assertTrue(m.containsKey(in(3)));

    assertEquals(30, m.remove(in(3)).coin());
    assertNull(m.get(in(3)));
    assertFalse(m.containsKey(in(3)));
    assertEquals(1, base.probes(), "ABSENT cache answers the remove too");

    // put (not putFresh) over a cached-absent key also becomes visible.
    assertNull(m.put(in(3), coin(31)));
    assertEquals(31, m.get(in(3)).coin());
  }

  @Test
  void blockModeSizeIsUnsupported() {
    var m = OverlayUtxoMap.forBlockValidation(new CountingBase());
    assertTrue(m.isBlockValidationMode());
    assertThrows(UnsupportedOperationException.class, m::size);
  }

  @Test
  void defaultConstructorKeepsUncachedBehaviourAndExactSize() {
    var base = new CountingBase();
    base.data.put(in(1), coin(100));
    var m = new OverlayUtxoMap(base);
    assertFalse(m.isBlockValidationMode());

    assertEquals(1, m.size());
    assertTrue(m.containsKey(in(1)));
    assertEquals(1, base.contains);
    assertEquals(100, m.get(in(1)).coin());
    assertEquals(100, m.get(in(1)).coin());
    assertEquals(2, base.gets, "no caching: every get reaches the base");

    // Live base visibility: a later base change is seen.
    base.data.put(in(2), coin(200));
    assertEquals(200, m.get(in(2)).coin());
    assertEquals(2, m.size());

    m.putFresh(in(9), coin(9)); // outside block mode, putFresh is exactly put
    assertEquals(3, m.size());
    assertEquals(100, m.remove(in(1)).coin());
    assertEquals(2, m.size());
    assertNull(m.get(in(1)));
  }
}
