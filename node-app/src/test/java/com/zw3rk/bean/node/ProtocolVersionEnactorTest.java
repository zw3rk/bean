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
import org.junit.jupiter.api.Test;

/**
 * {@link ProtocolVersionEnactor} <b>observes</b> a followed header's protocol version but must NOT
 * change the served PParams. The enacted version is governance-driven (a ratified {@code
 * HardForkInitiation} via {@link GovernanceEnactor}); a header's major/minor are the PRODUCER's
 * stamp. Critically the major can SIGNAL a fork above the enacted version — live Preview headers
 * carried PV12 over enacted PV11. An earlier version enacted the header major, which served the
 * wrong (un-enacted, signalled) version; these tests pin the corrected observe-only behaviour.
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
  void aSignalledHigherMajorDoesNotChangeTheServedPParams() {
    // The fix: live Preview headers signalled PV12 while the enacted major was 11. Observing such a
    // header must NOT write 12 into the served pparams (that would serve a version the network has
    // not enacted) — the enacted version follows GOVERNANCE, not the header. This is the same class
    // of bug the minor case already avoided.
    byte[][] served = {pparams(11)}; // enacted (11, 0)
    byte[] before = served[0].clone();
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0]);
    e.observe(12, 0); // a header signalling the next major (hard-fork signalling)
    assertArrayEquals(
        before, served[0], "a signalled header major must not change the served pparams");
  }

  @Test
  void aProducerSignalledMinorDoesNotChangeTheServedPParams() {
    // Same principle for the minor — a soak caught bean serving a producer's header minor 69 while
    // the oracle served the enacted 0 (Preview slot 114830136).
    byte[][] served = {pparams(11)};
    byte[] before = served[0].clone();
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0]);
    e.observe(11, 69); // a producer signalling software protocol minor 69
    assertArrayEquals(
        before, served[0], "a producer-signalled header minor must not change the served pparams");
  }

  @Test
  void observingTheEnactedVersionIsANoOp() {
    byte[][] served = {pparams(11)};
    byte[] before = served[0].clone();
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0]);
    e.observe(11, 0);
    assertArrayEquals(before, served[0]);
  }

  /** AD26 (-): the same signalled major logs once; a later, higher one logs again. */
  @Test
  void ad26ASecondHigherSignalledMajorLogsAgainTheSameOneOnce() {
    byte[][] served = {pparams(11)};
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0]);
    e.observe(12, 0);
    e.observe(12, 0);
    assertEquals(1, e.signalsLogged(), "the same signalled major logs once");
    e.observe(13, 0);
    assertEquals(2, e.signalsLogged(), "a higher signalled major is a new heads-up");
    e.observe(13, 0);
    assertEquals(2, e.signalsLogged());
  }

  /** AD26 (+): once governance enacts the signalled major the alarm re-arms for the next fork. */
  @Test
  void ad26EnactmentRearmsTheAlarm() {
    byte[][] served = {pparams(11)};
    ProtocolVersionEnactor e = new ProtocolVersionEnactor(() -> served[0]);
    e.observe(12, 0);
    assertEquals(1, e.signalsLogged());
    served[0] = pparams(12); // governance enacted 12
    e.observe(12, 0); // nothing above the enacted major: silent
    assertEquals(1, e.signalsLogged());
    e.observe(13, 0); // the next fork is signalled
    assertEquals(2, e.signalsLogged());
  }
}
