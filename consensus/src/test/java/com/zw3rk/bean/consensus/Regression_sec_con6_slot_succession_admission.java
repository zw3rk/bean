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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * CON-6 — slot succession at candidate admission is unconditional wherever the parent's position is
 * known. A slot-regressing header admitted with the owner gate off used to skip its epoch-nonce
 * fold downstream (it reads as a redelivery) while still extending the candidate and winning
 * selection, failing only later at {@code ChainDb} admission.
 */
final class Regression_sec_con6_slot_succession_admission {

  private static final byte[] ANCHOR = filled(32, 0x00);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prevHash, int seed) {
    byte[] raw = new byte[] {(byte) seed, (byte) (seed >> 8), (byte) blockNo, (byte) slot};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        filled(28, 0x11),
        filled(64, 0x33),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        raw);
  }

  private static byte[] hashOf(BlockHeader h) {
    return Blake2b.hash256(h.rawHeader());
  }

  /** A positioned anchor with the owner gate OFF (the production default posture). */
  private static CandidateFragment fragmentGateOff() {
    return new CandidateFragment(
        new ChainExtension.Parent(10, 100, ANCHOR), h -> true, 100, null, false);
  }

  @Test
  void aSlotRegressingHeaderIsRefusedWithTheOwnerGateOff() {
    CandidateFragment frag = fragmentGateOff();
    BlockHeader h1 = header(11, 101, ANCHOR, 1);
    assertTrue(frag.extend(h1), "the tip header is admitted");
    // Exact block number, linked — but its slot regresses behind the tip. Before the fix this
    // was admitted (the owner gate was the only slot rule); downstream it would skip its nonce
    // fold as a seeming redelivery while winning selection on block number 12.
    BlockHeader regressing = header(12, 100, hashOf(h1), 2);
    assertFalse(frag.extend(regressing), "a slot-regressing header is refused");
    assertEquals(1, frag.size(), "the fragment is unchanged");
  }

  @Test
  void anExactSuccessionIsStillAdmittedWithTheOwnerGateOff() {
    CandidateFragment frag = fragmentGateOff();
    BlockHeader h1 = header(11, 101, ANCHOR, 1);
    BlockHeader h2 = header(12, 102, hashOf(h1), 2);
    assertTrue(frag.extend(h1));
    assertTrue(frag.extend(h2), "honest succession is unaffected by the unconditional rule");
    assertEquals(2, frag.size());
  }

  @Test
  void theFirstHeaderOffAHashOnlyAnchorKeepsHashLinkOnlyAdmission() {
    // Snapshot-start availability is preserved: with no parent position there is nothing to
    // succeed, so the first header still admits on the hash link alone.
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> true, 100);
    assertTrue(
        frag.extend(header(9_999_999, 50_000_000, ANCHOR, 1)),
        "first header off a hash-only anchor still admits");
  }
}
