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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Stage A2: the {@link SelectView} projection of a Conway header into the five Praos
 * chain-selection inputs (block number, slot, issuer identity, opcert {@code issueNo}, raw VRF
 * tiebreak output). See lode/research/consensus/chain-selection.md.
 */
final class SelectViewTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A Conway {@link BlockHeader} with the consensus-relevant fields set; other fields are inert.
   */
  private static BlockHeader conway(
      long blockNo, long slot, byte[] issuer, long issueNo, byte[] vrf) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        new byte[0], // prevHash
        issuer,
        vrf,
        1L, // bodySize
        new byte[32], // bodyHash
        issueNo,
        9L, // protocolMajor
        0L, // protocolMinor
        new byte[] {0x01}); // rawHeader (non-empty so it is a plausible header)
  }

  @Test
  void projectsTheFiveTiebreakFields() {
    byte[] issuer = filled(28, 0xAB);
    byte[] vrf = filled(64, 0xCD);
    SelectView sv = SelectView.from(conway(100L, 200L, issuer, 7L, vrf));
    assertEquals(100L, sv.blockNo());
    assertEquals(200L, sv.slot());
    assertArrayEquals(issuer, sv.issuer());
    assertEquals(7L, sv.issueNo());
    assertArrayEquals(vrf, sv.tieBreakVRF());
  }

  @Test
  void rejectsANonConwayHeader() {
    // A non-Conway header carries no parsed body fields; projecting a SelectView from it is a bug.
    BlockHeader byron =
        new BlockHeader(
            0,
            -1,
            -1,
            new byte[0],
            new byte[0],
            new byte[0],
            -1,
            new byte[0],
            -1,
            -1,
            -1,
            new byte[] {0x00});
    assertThrows(IllegalStateException.class, () -> SelectView.from(byron));
  }

  @Test
  void defensivelyCopiesByteArrays() {
    byte[] issuer = filled(28, 0x01);
    byte[] vrf = filled(64, 0x02);
    SelectView sv = new SelectView(1L, 1L, issuer, 0L, vrf);
    issuer[0] = (byte) 0xFF;
    vrf[0] = (byte) 0xFF;
    assertEquals(
        0x01, sv.issuer()[0] & 0xFF); // construction cloned; the input mutation is invisible
    assertEquals(0x02, sv.tieBreakVRF()[0] & 0xFF);
  }
}
