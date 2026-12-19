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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.TxPartGrammar;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * How W51 is armed (owner decision 2026-12-19): a W49-keyed dijkstra-genesis on magic 164 whose
 * shelley-genesis systemStart is at or after 2026-12-18T00:00:00Z is W51; {@code
 * -Dcardano.bean.leios.prototype=w51} forces it on any W49 key set; {@code w49} on a genesis the
 * date rule reads as W51 refuses boot. Arming W51 arms cardano-ledger #6326 in the transaction-part
 * walk, and does not arm CIP-0159 (cardano-ledger #6362 is not in the rc-2026w51 ledger pin).
 */
final class LeiosPrototypeW51DetectionTest {

  private static final Instant RESPIN = Instant.parse("2026-12-18T00:00:00Z");
  private static final Instant W49_START = Instant.parse("2026-12-03T00:00:00Z");

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  // ---- the date rule --------------------------------------------------------------------------

  /** (+) The respun Musashi genesis (magic 164, systemStart 2026-12-18T00:00:00Z) is W51. */
  @Test
  void theRespunMusashiGenesisIsW51() {
    assertEquals(LeiosPrototype.W51, LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, RESPIN));
    assertEquals(
        LeiosPrototype.W51,
        LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, Instant.parse("2027-01-05T06:00:00Z")),
        "a later respin on the same key set stays W51");
  }

  /**
   * (−) The W49 Musashi chain (systemStart 2026-12-03) and one second before the respin stay W49.
   */
  @Test
  void aMusashiGenesisBeforeTheRespinStaysW49() {
    assertEquals(LeiosPrototype.W49, LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, W49_START));
    assertEquals(
        LeiosPrototype.W49,
        LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, RESPIN.minusSeconds(1)));
  }

  /** (−) Another magic (a devnet), a W42 key set or no systemStart never reach W51 by date. */
  @Test
  void onlyAW49KeySetOnMagic164IsLifted() {
    assertEquals(LeiosPrototype.W49, LeiosPrototype.forGenesis(LeiosPrototype.W49, 42, RESPIN));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forGenesis(LeiosPrototype.W42, 164, RESPIN));
    assertEquals(LeiosPrototype.W49, LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, null));
  }

  // ---- the property ---------------------------------------------------------------------------

  /** The w51 names parse; w50 (never released for Musashi) still throws. */
  @Test
  void theW51NamesParse() {
    for (String name : new String[] {"w51", "W51", " 2026w51 ", "rc-2026w51"}) {
      assertEquals(Optional.of(LeiosPrototype.W51), LeiosPrototype.resolveOverride(name), name);
    }
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w50"));
  }

  /** (+) Unset, or agreeing: the genesis reading is armed. */
  @Test
  void anUnsetOrAgreeingAssertionArmsTheGenesisReading() {
    assertEquals(LeiosPrototype.W51, LeiosPrototype.reconcile(LeiosPrototype.W51, null));
    assertEquals(LeiosPrototype.W51, LeiosPrototype.reconcile(LeiosPrototype.W51, "w51"));
    assertEquals(LeiosPrototype.W49, LeiosPrototype.reconcile(LeiosPrototype.W49, " "));
    assertEquals(LeiosPrototype.W49, LeiosPrototype.reconcile(LeiosPrototype.W49, "w49"));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.reconcile(LeiosPrototype.W42, "w44"));
  }

  /** (+) w51 forces W51 on a W49 reading (a W51-release devnet the date rule does not cover). */
  @Test
  void w51ForcesW51OnAW49KeySet() {
    assertEquals(LeiosPrototype.W51, LeiosPrototype.reconcile(LeiosPrototype.W49, "w51"));
    assertEquals(LeiosPrototype.W51, LeiosPrototype.reconcile(LeiosPrototype.W49, "rc-2026w51"));
  }

  /** (−) w49 on a genesis the date rule reads as W51 refuses: it would weaken the decoder. */
  @Test
  void w49OnTheRespunChainRefuses() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W51, "w49"));
    assertTrue(refused.getMessage().contains("W51"), refused.getMessage());
  }

  /** (−) No flag crosses the key-set line: w51 or w49 on W42, w42 on W49 or W51. */
  @Test
  void noAssertionCrossesTheKeySetLine() {
    assertThrows(
        IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W42, "w51"));
    assertThrows(
        IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W42, "w49"));
    assertThrows(
        IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W49, "w42"));
    assertThrows(
        IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W51, "w42"));
  }

  // ---- what arming W51 does -------------------------------------------------------------------

  /** (+) Arming W51 arms #6326 in the part walk; resetting disarms it. */
  @Test
  void armingW51ArmsDefiniteStrings() {
    LeiosPrototype.arm(LeiosPrototype.W51);
    assertTrue(TxPartGrammar.definiteStringsAtEveryVersion());
    assertTrue(TxPartGrammar.refusesChunkedStrings(12));
    LeiosPrototype.resetForTesting();
    assertFalse(TxPartGrammar.definiteStringsAtEveryVersion());
  }

  /** (−) Arming W49 or W42 leaves version 12 chunk-tolerant. */
  @Test
  void armingW49OrW42LeavesChunkedStringsAt12() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertFalse(TxPartGrammar.refusesChunkedStrings(12));
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertFalse(TxPartGrammar.refusesChunkedStrings(12));
  }

  /**
   * (−) CIP-0159 is not armed by any generation: cardano-ledger #6362 ({@code df89a0763}) is not in
   * the rc-2026w51 pin {@code 8261c3ff4}, whose {@code Entities.hs:399-409} still refuses a
   * non-draining zero withdrawal in legacy mode.
   */
  @Test
  void noGenerationArmsZeroWithdrawalsInLegacyMode() {
    for (LeiosPrototype p : LeiosPrototype.values()) {
      assertFalse(p.zeroWithdrawalsInLegacyMode(), p.name());
    }
  }
}
