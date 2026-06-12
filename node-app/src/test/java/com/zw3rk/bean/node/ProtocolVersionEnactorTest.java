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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Enact;
import org.junit.jupiter.api.Test;

/**
 * Increment 6 step 3: {@link ProtocolVersionEnactor} enacts a protocol-version change observed in
 * the followed headers into the served PParams (exact, tally-free). Uses the supplier/consumer seam
 * so no full block/snapshot is needed.
 */
final class ProtocolVersionEnactorTest {

  /** A 31-field Conway PParams positional array: idx i = uint i, except idx 12 = [major, 0]. */
  private static byte[] pparams(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  @Test
  void enactsAcrossAFork() {
    byte[][] served = {pparams(10)};
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0], pp -> served[0] = pp);

    e.observe(10, 0); // the version already served — no change
    assertEquals(10, Enact.protocolVersionOf(served[0]).major());

    e.observe(11, 0); // the fork: served protocol version must follow to 11
    assertEquals(11, Enact.protocolVersionOf(served[0]).major());
    assertEquals(0, Enact.protocolVersionOf(served[0]).minor());
  }

  @Test
  void unchangedVersionDoesNotReEnact() {
    byte[][] served = {pparams(10)};
    int[] enactCount = {0};
    ProtocolVersionEnactor e =
        new ProtocolVersionEnactor(
            () -> served[0],
            pp -> {
              served[0] = pp;
              enactCount[0]++;
            });
    byte[] before = served[0];
    e.observe(10, 0);
    e.observe(10, 0);
    assertEquals(0, enactCount[0]); // initialised at 10 → observing 10 is a no-op
    assertArrayEquals(before, served[0]); // served bytes untouched
  }

  @Test
  void enactsOntoTheLatestServedPParams() {
    // If something else updated the served pparams (e.g. a ParameterChange enactment), the PV bump
    // must apply onto that latest blob, not a stale copy — the supplier is re-read each time.
    byte[][] served = {pparams(10)};
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0], pp -> served[0] = pp);
    served[0] = pparams(10); // a fresh (e.g. ParameterChange-updated) blob, still PV 10
    e.observe(11, 0);
    assertEquals(11, Enact.protocolVersionOf(served[0]).major());
  }
}
