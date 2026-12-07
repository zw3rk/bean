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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.PendingParent;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ZD166: {@code atSlot} claimed the offer with an unconditional {@code seen.set(null)}, erasing a
 * replacement offer that {@code onPendingParent} registered after the read. The claim is now a
 * compare-and-set on the offer that was compared; losing it leaves the newer offer in place.
 *
 * <p>The interleaving is forced through the {@code afterSeenRead} seam, so the test is
 * deterministic.
 */
final class Regression_zd166_speculative_claim_keeps_a_replacement_offer {

  private static final long SLOT = 1_000L;
  private static final String TIP = HexFormat.of().formatHex(new byte[32]);

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static PendingParent parent(int n) {
    // prevHash == the tip, so the offer is "still pending" when registered.
    return new PendingParent(hash(n), new byte[32], SLOT - 1, 1, 0, false, false, List.of());
  }

  private static SpeculativeShadow shadow() {
    return new SpeculativeShadow(
        SpeculativeShadow.Mode.SHADOW,
        null,
        null,
        null,
        () -> TIP,
        null,
        new SpeculativeShadow.Stats(),
        task -> {}, // builds never run: only the offer bookkeeping is under test
        null,
        null);
  }

  private static String hex(int n) {
    return HexFormat.of().formatHex(hash(n));
  }

  @Test
  void aReplacementOfferRegisteredAfterTheReadSurvivesTheClaim() {
    SpeculativeShadow s = shadow();
    s.onPendingParent(SLOT, parent(1));
    // The follow thread replaces H1 with H2 right after the forge thread read H1.
    s.afterSeenRead = once(() -> s.onPendingParent(SLOT, parent(2)));

    s.atSlot(SLOT, hex(1), List.of(), List.of());

    assertTrue(s.offerRegistered(), "the replacement offer must not be erased by the old claim");
    assertEquals(0, s.stats().count("eligible"), "the lost claim is not an eligible forge");
    assertEquals(1, s.stats().count("superseded"));
  }

  @Test
  void anUndisturbedOfferIsStillClaimed() {
    SpeculativeShadow s = shadow();
    s.onPendingParent(SLOT, parent(1));

    s.atSlot(SLOT, hex(1), List.of(), List.of());

    assertFalse(s.offerRegistered(), "the claimed offer is consumed");
    assertEquals(1, s.stats().count("eligible"));
  }

  /**
   * AD33 (-): after the claim, a replacement offer registers and publishes ITS candidate; the older
   * claim must not take it (it would judge it against the older parent). (+, regression): the
   * candidate built for the claimed offer itself is still taken.
   */
  @Test
  void ad33TheClaimDoesNotTakeAReplacementOffersCandidate() {
    SpeculativeShadow s = shadow();
    s.onPendingParent(SLOT, parent(1));
    s.afterClaim =
        once(
            () -> {
              s.onPendingParent(SLOT, parent(2));
              s.publishCandidateForCurrentOfferForTesting(hex(2));
            });

    s.atSlot(SLOT, hex(1), List.of(), List.of());

    assertTrue(s.candidateHeld(), "AD33: the newer offer's candidate was not taken");
    assertEquals(1, s.stats().count("eligible"));
  }

  @Test
  void ad33TheClaimedOffersOwnCandidateIsStillTaken() {
    SpeculativeShadow s = shadow();
    s.onPendingParent(SLOT, parent(1));
    s.publishCandidateForCurrentOfferForTesting(hex(1));

    s.atSlot(SLOT, hex(1), List.of(), List.of());

    assertFalse(s.candidateHeld(), "the claimed offer's own candidate is consumed");
  }

  private static Runnable once(Runnable r) {
    boolean[] done = {false};
    return () -> {
      if (!done[0]) {
        done[0] = true;
        r.run();
      }
    };
  }
}
