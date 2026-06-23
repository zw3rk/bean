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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The from-genesis leadership decision (HE-A4 σ-threshold core). Verifies the composition of the
 * overlay schedule and the stake lottery on the two exact-{@code d} regimes the first increment
 * covers: {@code d == 1} (the Preview genesis — every slot is overlay) for the overlay branch, and
 * the stake branch for a non-overlay slot. The {@code 0 < d < 1} transition is a later increment
 * (see {@link GenesisLeadership} scope note); the full-chain accept run is the IT.
 */
final class GenesisLeadershipTest {

  private static final Ratio F = Ratio.of(1, 20); // active-slot coefficient (0.05)

  private static ShelleyGenesis previewGenesis() throws Exception {
    try (var in =
        GenesisLeadershipTest.class.getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "vendored preview shelley-genesis resource present");
      return ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void overlaySlotAcceptsOnlyTheScheduledGenesisDelegate() throws Exception {
    // Preview genesis is d == 1 (fully federated at genesis): slot 0 is an active overlay slot.
    ShelleyGenesis g = previewGenesis();
    String delegate =
        OverlayLeadership.expectedActiveOverlayDelegate(0, g)
            .orElseThrow(() -> new AssertionError("slot 0 must be an active overlay slot at d=1"));
    // Overlay leadership ignores σ and the leader value — only the issuer's delegate identity matters.
    assertTrue(
        GenesisLeadership.leads(0, delegate, BigInteger.ZERO, Ratio.ZERO, F, g),
        "the scheduled genesis delegate leads its overlay slot");
    assertFalse(
        GenesisLeadership.leads(0, "00".repeat(28), BigInteger.ZERO, Ratio.ZERO, F, g),
        "a non-delegate issuer does not lead an overlay slot");
  }

  @Test
  void stakeSlotWithZeroStakeNeverLeads() throws Exception {
    ShelleyGenesis g = previewGenesis();
    // Find a non-active-overlay slot in the first epoch — at d=1 these are the slots between the
    // active overlay positions; they exercise the stake (VRF lottery) branch of leads().
    long stakeSlot = -1;
    for (long s = 1; s < 1000; s++) {
      if (OverlayLeadership.expectedActiveOverlayDelegate(s, g).isEmpty()) {
        stakeSlot = s;
        break;
      }
    }
    assertTrue(stakeSlot > 0, "found a non-overlay (stake-branch) slot in the first epoch");
    // A zero-stake issuer never wins the lottery, whatever the leader value.
    assertFalse(
        GenesisLeadership.leads(stakeSlot, "ab".repeat(28), BigInteger.ONE, Ratio.ZERO, F, g),
        "σ = 0 ⇒ never leads on a stake slot");
  }

  @Test
  void perEpochDOverridesGenesisD() throws Exception {
    // Preview genesis is d == 1, so slot 0 is overlay under the genesis-d path. But once
    // decentralisation has completed (d == 0 in force for the epoch), the SAME slot is a stake slot
    // — the per-epoch-d overload must take the d == 0 branch (no overlay), so a zero-stake issuer
    // no longer "leads" as a delegate.
    ShelleyGenesis g = previewGenesis();
    String delegate = OverlayLeadership.expectedActiveOverlayDelegate(0, g).orElseThrow();
    // Genesis-d (d == 1): slot 0 is the delegate's overlay slot.
    assertTrue(GenesisLeadership.leads(0, delegate, BigInteger.ZERO, Ratio.ZERO, F, g));
    // Per-epoch d == 0: slot 0 is now a stake slot — the genesis delegate with σ = 0 does NOT lead.
    assertFalse(
        GenesisLeadership.leads(0, delegate, BigInteger.ZERO, Ratio.ZERO, F, 0.0, g),
        "with d == 0 in force, slot 0 is stake-elected, not an overlay slot");
  }
}
