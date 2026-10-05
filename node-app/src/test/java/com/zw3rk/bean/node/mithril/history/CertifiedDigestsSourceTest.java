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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S2e: the backfill trusts its digest list only after it is shown to be the certified one. */
final class CertifiedDigestsSourceTest {

  private static final ImmutableFileReconstructor.Trio TRIO =
      new ImmutableFileReconstructor.Trio(new byte[1], new byte[1], new byte[1]);
  private static final byte[] LIST = "[]".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

  private static final class CountingSource implements ImmutableChunkSource {
    final List<Long> fetched = new ArrayList<>();

    @Override
    public ImmutableFileReconstructor.Trio fetch(long chunkNo) {
      fetched.add(chunkNo);
      return TRIO;
    }
  }

  @Test
  void aCertifiedListLetsTheArchiveThroughAndIsCheckedOnce() throws IOException {
    CountingSource src = new CountingSource();
    int[] checks = {0};
    CertifiedDigestsSource gate = new CertifiedDigestsSource(src, LIST, list -> checks[0]++);

    assertSame(TRIO, gate.fetch(0));
    assertSame(TRIO, gate.fetch(1));

    assertEquals(1, checks[0], "one certificate check for the whole run");
    assertEquals(List.of(0L, 1L), src.fetched);
  }

  @Test
  void anUncertifiedListNeverHandsTheArchiveToTheRunner() {
    CountingSource src = new CountingSource();
    CertifiedDigestsSource gate =
        new CertifiedDigestsSource(
            src,
            LIST,
            list -> {
              throw new MithrilVerificationException("not the certified list");
            });

    assertThrows(MithrilVerificationException.class, () -> gate.fetch(0));
    assertThrows(MithrilVerificationException.class, () -> gate.fetch(1));
  }

  @Test
  void theCertifierSeesTheExactListBytes() throws IOException {
    byte[][] seen = {null};
    new CertifiedDigestsSource(new CountingSource(), LIST, list -> seen[0] = list).fetch(0);
    assertEquals(new String(LIST), new String(seen[0]));
  }
}
