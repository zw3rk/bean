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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Stage E2: {@link MultiPeerSelection} picks the best of {our chain} ∪ {all peers' candidate tips}
 * by folding the Praos {@link ChainOrder}. Returns the peer to switch to, or empty when our chain
 * is still preferred.
 */
final class MultiPeerSelectionTest {

  private final MultiPeerSelection selection = new MultiPeerSelection(ChainOrder.conway());

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView view(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, filled(28, issuer), 0, filled(64, vrf));
  }

  @Test
  void picksTheStrictlyLongestPeer() {
    SelectView ours = view(100, 100, 0xA0, 0x40);
    Map<String, SelectView> tips =
        Map.of("peerA", view(102, 102, 0xB0, 0xFF), "peerB", view(101, 101, 0xC0, 0x01));
    assertEquals(Optional.of("peerA"), selection.bestPeer(ours, tips));
  }

  @Test
  void breaksAnEqualLengthTieByLowerVrfWithinTheWindow() {
    SelectView ours = view(100, 100, 0xA0, 0x80);
    Map<String, SelectView> tips =
        Map.of(
            "peerA", view(100, 101, 0xB0, 0x20), // same length, lower VRF, in-window
            "peerB", view(100, 102, 0xC0, 0x60)); // same length, higher VRF
    assertEquals(Optional.of("peerA"), selection.bestPeer(ours, tips), "the lower-VRF peer wins");
  }

  @Test
  void keepsOursWhenNoPeerIsPreferred() {
    SelectView ours = view(100, 100, 0xA0, 0x10);
    Map<String, SelectView> tips =
        Map.of("peerA", view(99, 99, 0xB0, 0x00), "peerB", view(98, 98, 0xC0, 0x00));
    assertTrue(selection.bestPeer(ours, tips).isEmpty(), "our chain is longer than every peer");
  }

  @Test
  void emptyCandidateSetKeepsOurs() {
    assertTrue(selection.bestPeer(view(100, 100, 0xA0, 0x10), Map.of()).isEmpty());
  }

  @Test
  void theWinnerIsIndependentOfMapIterationOrder() {
    // The true maximum (longest) must win whichever order the fold visits peers.
    SelectView ours = view(100, 100, 0xA0, 0x40);
    Map<String, SelectView> tips =
        Map.of(
            "z-peer", view(105, 105, 0xB0, 0x10), // the longest
            "a-peer", view(101, 101, 0xC0, 0x10),
            "m-peer", view(103, 103, 0xD0, 0x10));
    assertEquals(Optional.of("z-peer"), selection.bestPeer(ours, tips));
  }
}
