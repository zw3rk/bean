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
import java.util.LinkedHashMap;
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

  // ================================================= #171 producer equal-height self-abandon

  /**
   * The no-relay multi-peer PRODUCER variant: abandon our own equal-height fork for the network.
   */
  private final MultiPeerSelection producer =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  @Test
  void abandonPicksTheSameTiedPeerWhateverTheInsertionOrder() {
    // E41: two peers serve the identical competing equal-height tip, so the unrestricted order
    // cannot separate them. The abandon target must then be the lowest key, not whichever entry the
    // map happens to yield first.
    SelectView ours = view(100, 100, 0xA0, 0x10);
    SelectView theirs = view(100, 101, 0xB0, 0x80); // same height, in-window, loses nothing to ours
    Map<String, SelectView> ab = new LinkedHashMap<>();
    ab.put("a-peer", theirs);
    ab.put("b-peer", theirs);
    Map<String, SelectView> ba = new LinkedHashMap<>();
    ba.put("b-peer", theirs);
    ba.put("a-peer", theirs);
    Optional<String> first = producer.bestPeer(ours, ab);
    Optional<String> second = producer.bestPeer(ours, ba);
    assertEquals(Optional.of("a-peer"), first, "the lowest key wins the tie");
    assertEquals(first, second, "the pick does not depend on the insertion order");
  }

  @Test
  void strictKeepsOurEqualHeightForkButProducerAbandonsIt() {
    // Our tip is our own forge that WINS the strict VRF tiebreak (lower VRF, in-window); a peer
    // offers a DIFFERENT block at equal height (higher VRF) — the network's competing branch.
    SelectView ours = view(100, 100, 0xA0, 0x10); // lower VRF ⇒ ours wins the strict tiebreak
    Map<String, SelectView> tips = Map.of("peerA", view(100, 101, 0xB0, 0x90));
    // Strict Praos keeps ours (the #171 orphan strand: our un-diffusable forge is never left).
    assertTrue(
        selection.bestPeer(ours, tips).isEmpty(), "strict order keeps our equal-height forge");
    // The producer abandons it: an equal-height competing branch is the network's chain.
    assertEquals(
        Optional.of("peerA"),
        producer.bestPeer(ours, tips),
        "the no-relay producer abandons its own un-diffusable equal-height fork");
  }

  @Test
  void producerDoesNotAbandonForAStrictlyShorterPeer() {
    // A strictly-shorter peer is never adopted, even under abandon — our newest block may yet land.
    SelectView ours = view(100, 100, 0xA0, 0x80);
    Map<String, SelectView> tips = Map.of("peerA", view(99, 99, 0xB0, 0x00));
    assertTrue(
        producer.bestPeer(ours, tips).isEmpty(), "never abandon to a strictly shorter chain");
  }

  @Test
  void producerDoesNotAbandonWhenAPeerServesBackOurOwnBlock() {
    // A peer whose candidate IS our tip (same view) has adopted our block — not a competing fork,
    // so our block is diffusing and must be kept (abandoning would churn to an identical chain).
    SelectView ours = view(100, 100, 0xA0, 0x10);
    Map<String, SelectView> tips = Map.of("peerA", view(100, 100, 0xA0, 0x10));
    assertTrue(
        producer.bestPeer(ours, tips).isEmpty(),
        "a peer serving our own block back is not an abandon trigger");
  }

  @Test
  void producerStillPrefersAStrictlyLongerPeer() {
    // Longest-chain (clause 1) is unchanged by the abandon policy.
    SelectView ours = view(100, 100, 0xA0, 0x10);
    Map<String, SelectView> tips = Map.of("peerA", view(102, 102, 0xB0, 0xFF));
    assertEquals(Optional.of("peerA"), producer.bestPeer(ours, tips));
  }

  @Test
  void producerAbandonsToTheStrictBestAmongEqualHeightCompetitors() {
    // Two equal-height competing branches; ours wins the strict VRF tiebreak over both. The abandon
    // target is the strict-best CANDIDATE among peers (lowest VRF in-window) — deterministic, not
    // dependent on map iteration order.
    SelectView ours = view(100, 100, 0xA0, 0x05); // ours wins strict; both competitors higher
    Map<String, SelectView> tips =
        Map.of(
            "forkHi", view(100, 101, 0xB0, 0x90), // competing branch, higher VRF
            "forkLo", view(100, 102, 0xC0, 0x30)); // competing branch, lower VRF ⇒ strict-best cand
    assertEquals(
        Optional.of("forkLo"),
        producer.bestPeer(ours, tips),
        "abandon to the strict-best competing branch, deterministically");
  }

  // ================================================= CON36-1 order-independent candidate ranking

  /**
   * CON36-1 (−): ours at slot 100; {@code candA} is in-window with a better VRF (eligible), {@code
   * candB} has an even lower VRF but sits more than {@code vrfTiebreakerMaxSlotDistance} (5) slots
   * from ours (ineligible — the restricted window gates comparisons against our chain). The old
   * incumbent fold picked {@code candB} when it visited {@code candA} first ({@code candB} is
   * in-window against {@code candA}, just not against ours); the fix picks {@code candA} under both
   * iteration orders.
   */
  @Test
  void bestPeerIsOrderIndependentAcrossVrfWindows() {
    SelectView ours = view(100, 100, 0xA0, 0x80);
    SelectView candA = view(100, 103, 0xB0, 0x10); // gap 3: eligible, better VRF
    SelectView candB = view(100, 108, 0xC0, 0x01); // gap 8: ineligible despite the lowest VRF
    Map<String, SelectView> ab = new LinkedHashMap<>();
    ab.put("candA", candA);
    ab.put("candB", candB);
    Map<String, SelectView> ba = new LinkedHashMap<>();
    ba.put("candB", candB);
    ba.put("candA", candA);
    assertEquals(Optional.of("candA"), selection.bestPeer(ours, ab));
    assertEquals(
        Optional.of("candA"),
        selection.bestPeer(ours, ba),
        "the winner must not depend on peer iteration order");
    assertEquals(Optional.of("candA"), selection.strictBestCandidate(ours, ab));
    assertEquals(Optional.of("candA"), selection.strictBestCandidate(ours, ba));
  }

  /**
   * CON36-1 (+): a lower-VRF candidate beyond the window never beats our chain on its own, while an
   * eligible candidate still wins alongside it — the restricted window still gates eligibility.
   */
  @Test
  void outOfWindowCandidatesNeverBeatOurChain() {
    SelectView ours = view(100, 100, 0xA0, 0x80);
    SelectView far = view(100, 108, 0xC0, 0x01); // lower VRF but 8 slots away (> 5)
    SelectView near = view(100, 103, 0xB0, 0x10); // in-window with a better VRF
    assertTrue(
        selection.bestPeer(ours, Map.of("far", far)).isEmpty(),
        "an out-of-window candidate does not beat our chain");
    assertTrue(
        selection.strictBestCandidate(ours, Map.of("far", far)).isEmpty(),
        "an out-of-window candidate is not eligible");
    assertEquals(Optional.of("near"), selection.bestPeer(ours, Map.of("far", far, "near", near)));
  }

  /**
   * CON36-1 (+): the ourTip-less fold ranks candidates against each other with the unrestricted
   * order, so the lowest VRF wins deterministically under both iteration orders.
   */
  @Test
  void strictBestCandidateWithoutOurTipRanksUnrestricted() {
    SelectView candA = view(100, 103, 0xB0, 0x10);
    SelectView candB = view(100, 108, 0xC0, 0x01);
    Map<String, SelectView> ab = new LinkedHashMap<>();
    ab.put("candA", candA);
    ab.put("candB", candB);
    Map<String, SelectView> ba = new LinkedHashMap<>();
    ba.put("candB", candB);
    ba.put("candA", candA);
    assertEquals(Optional.of("candB"), selection.strictBestCandidate(ab));
    assertEquals(Optional.of("candB"), selection.strictBestCandidate(ba));
  }

  @Test
  void producerKeepsOursWhenAMirrorProvesOurBlockIsWinningAndDiffusing() {
    // A peer mirroring our own block (same view) proves our forge diffused AND — being the lowest
    // VRF here — wins strict Praos network-wide, so it is the strict-best candidate and, being our
    // own block, is not an abandon trigger. We correctly KEEP ours even though competing forks
    // exist: abandoning a diffusing, tiebreak-winning block would throw away a block that lands.
    SelectView ours = view(100, 100, 0xA0, 0x05); // lowest VRF ⇒ wins strict everywhere
    Map<String, SelectView> tips =
        Map.of(
            "mirror", view(100, 100, 0xA0, 0x05), // a peer that adopted our block
            "fork", view(100, 101, 0xB0, 0x90)); // a competing branch, higher VRF (loses)
    assertTrue(
        producer.bestPeer(ours, tips).isEmpty(),
        "keep our diffusing, tiebreak-winning block; the mirror proves it is not un-diffusable");
  }
}
