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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect C26, first half, in the from-genesis leadership decision: on a stake slot an issuer that
 * has no entry in the stake distribution does not lead, by a check of its own.
 *
 * <p><b>The rule.</b> cardano-ledger {@code a8202cd7f3} (the revision bean follows), {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs}: a slot the overlay
 * schedule does not claim goes to {@code praosVrfChecks} ({@code :263-265}), which looks the issuer
 * up in the pool distribution and refuses when it is not there ({@code :203-206}, {@code
 * VRFKeyUnknown}) before the leader value is read ({@code :212-214}). An active overlay slot goes
 * to {@code pbftVrfChecks} ({@code :268-274}), which never consults the distribution. The tag the
 * relays run, cardano-ledger-conway-1.22.1.0, has the same text at {@code :256-258}, {@code
 * :196-199} and {@code :261-267}.
 *
 * <p>The leader value is the least a 256-bit hash can be, so it wins for every positive stake at
 * every coefficient: whatever refuses here is not the leader value.
 */
final class GenesisLeadershipAbsentIssuerTest {

  private static final Ratio MAINNET_F = Ratio.of(1, 20);
  private static final Ratio WHOLE_STAKE = Ratio.of(1, 1);
  private static final BigInteger BEST_LEADER_VALUE = BigInteger.ZERO;
  private static final String SOME_POOL = "ab".repeat(28);

  /** With {@code d = 0} in force every slot is a stake slot. */
  private static final double FULLY_DECENTRALISED = 0.0;

  private static ShelleyGenesis previewGenesis() throws Exception {
    try (var in =
        GenesisLeadershipAbsentIssuerTest.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "vendored preview shelley-genesis resource present");
      return ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /**
   * The defect: an absent issuer must not lead a stake slot though its leader value wins for the
   * stake handed in ({@code Overlay.hs:203-206} precedes {@code :212-214}).
   */
  @Test
  void anAbsentIssuerDoesNotLeadAStakeSlotThoughItsLeaderValueWins() throws Exception {
    ShelleyGenesis g = previewGenesis();
    for (Ratio f : List.of(MAINNET_F, Ratio.ONE)) {
      assertFalse(
          GenesisLeadership.leads(
              7, SOME_POOL, BEST_LEADER_VALUE, WHOLE_STAKE, f, FULLY_DECENTRALISED, g, true),
          "an issuer absent from the distribution does not lead at f = " + f);
    }
  }

  /**
   * At an active-slot coefficient of one, with the stake of zero a caller would hand in for an
   * absent issuer: no leader. The leader value passes there whatever the stake ({@code
   * checkLeaderNatValue}, {@code
   * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}), so only the lookup
   * ({@code Overlay.hs:203-206}) refuses; this fails as soon as the leader check is given the
   * ledger's order without the membership check in place.
   */
  @Test
  void anAbsentIssuerDoesNotLeadAtACoefficientOfOne() throws Exception {
    assertFalse(
        GenesisLeadership.leads(
            7,
            SOME_POOL,
            BEST_LEADER_VALUE,
            Ratio.ZERO,
            Ratio.ONE,
            FULLY_DECENTRALISED,
            previewGenesis(),
            true));
  }

  /**
   * The valid neighbours. A member whose leader value wins leads its stake slot ({@code
   * Overlay.hs:207-214}); and on an active overlay slot the scheduled genesis delegate leads
   * whatever the pool distribution says about it ({@code Overlay.hs:268-274}: {@code pbftVrfChecks}
   * does not look there).
   */
  @Test
  void aMemberLeadsAndAnOverlayDelegateIsNotLookedUp() throws Exception {
    ShelleyGenesis g = previewGenesis();
    for (Ratio f : List.of(MAINNET_F, Ratio.ONE)) {
      assertTrue(
          GenesisLeadership.leads(
              7, SOME_POOL, BEST_LEADER_VALUE, WHOLE_STAKE, f, FULLY_DECENTRALISED, g, false),
          "a member whose leader value wins leads at f = " + f);
    }
    // Preview's genesis is d == 1: slot 0 is an active overlay slot.
    String delegate = OverlayLeadership.expectedActiveOverlayDelegate(0, g).orElseThrow();
    assertTrue(
        GenesisLeadership.leads(
            0,
            delegate,
            BEST_LEADER_VALUE,
            Ratio.ZERO,
            MAINNET_F,
            g.decentralisationParam(),
            g,
            true),
        "the scheduled delegate leads its overlay slot though it is no stake pool");
  }
}
