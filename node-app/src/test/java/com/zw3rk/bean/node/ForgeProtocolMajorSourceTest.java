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

package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;

/** T3: the forge protocol major survives momentarily unavailable live pparams. */
class ForgeProtocolMajorSourceTest {

  private static byte[] pparams(long major) {
    CborWriter w = new CborWriter().writeArrayHeader(13);
    for (int i = 0; i < 12; i++) {
      w.writeUInt(0);
    }
    return w.writeArrayHeader(2).writeUInt(major).writeUInt(0).toByteArray();
  }

  private static IntSupplier supplier(AtomicReference<byte[]> live) {
    return ProducerWiring.forgeProtocolMajorSupplier(
        -1, live::get, 10, new java.util.concurrent.atomic.AtomicBoolean(false));
  }

  @Test
  void unavailableAfterASuccessfulReadServesTheLastMajorAndCountsIt() {
    AtomicReference<byte[]> live = new AtomicReference<>(pparams(11));
    IntSupplier s = supplier(live);
    assertEquals(11, s.getAsInt());
    long before = ForgeProtocolMajorSource.usedLast();
    long refusedBefore = ForgeProtocolMajorSource.refused();
    live.set(null);
    assertEquals(11, s.getAsInt()); // no exception, not the constant fallback 10
    live.set(new byte[0]);
    assertEquals(11, s.getAsInt());
    assertEquals(before + 2, ForgeProtocolMajorSource.usedLast());
    assertEquals(refusedBefore, ForgeProtocolMajorSource.refused());
  }

  @Test
  void neverAvailableIsACountedSkipNotAnException() {
    AtomicReference<byte[]> live = new AtomicReference<>(null);
    IntSupplier s = supplier(live);
    long before = ForgeProtocolMajorSource.refused();
    assertEquals(ForgeProtocolMajorSource.UNAVAILABLE, s.getAsInt());
    assertEquals(before + 1, ForgeProtocolMajorSource.refused());
    assertTrue(
        ForgeProtocolMajorSource.prometheus()
            .contains("bean_forge_protocol_major_unavailable_total{served=\"none\"}"));
  }

  @Test
  void theValueStillFollowsAMajorChangeAndRecoversFromUnavailable() {
    AtomicReference<byte[]> live = new AtomicReference<>(pparams(11));
    IntSupplier s = supplier(live);
    assertEquals(11, s.getAsInt());
    live.set(null);
    assertEquals(11, s.getAsInt());
    live.set(pparams(12));
    assertEquals(12, s.getAsInt());
    live.set(null);
    assertEquals(12, s.getAsInt()); // the last read is the new major, not the old one
  }
}
