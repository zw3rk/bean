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
 * How W51 and W51A are armed (owner decision 2026-12-19, superseded by the rc-2026w51a drop-in): a
 * W49-keyed dijkstra-genesis on magic 164 whose shelley-genesis systemStart is at or after
 * 2026-12-18T00:00:00Z is W51A (cardano-node 11.3.0 replaced rc-2026w51 on that genesis); {@code
 * -Dcardano.bean.leios.prototype=w51} forces W51 on any W49 key set; {@code =w51a} forces W51A on a
 * W49 key set or an explicit W51 reading; {@code w49} or {@code w51} on a genesis the date rule
 * reads as W51A refuses boot. Arming W51A arms cardano-ledger #6326 in the transaction-part walk
 * and the four 11.3.0 rules (#6362 CIP-0159, #6382, #6379, #6365), none of which W51 arms.
 */
final class LeiosPrototypeW51DetectionTest {

  private static final Instant RESPIN = Instant.parse("2026-12-18T00:00:00Z");
  private static final Instant W49_START = Instant.parse("2026-12-03T00:00:00Z");

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  // ---- the date rule --------------------------------------------------------------------------

  /** (+) The respun Musashi genesis (magic 164, systemStart 2026-12-18T00:00:00Z) is W51A. */
  @Test
  void theRespunMusashiGenesisIsW51A() {
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, RESPIN));
    assertEquals(
        LeiosPrototype.W51A,
        LeiosPrototype.forGenesis(LeiosPrototype.W49, 164, Instant.parse("2027-01-05T06:00:00Z")),
        "a later respin on the same key set stays W51A");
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

  /** (−) Another magic (a devnet), a W42 key set or no systemStart never reach W51A by date. */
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

  /** (+) The w51a names parse to W51A; w51a forces W51A on a W49 key set and on a W51 reading. */
  @Test
  void theW51AReleaseParsesAndForces() {
    for (String name : new String[] {"w51a", "W51A", " 2026w51a ", "rc-2026w51a"}) {
      assertEquals(Optional.of(LeiosPrototype.W51A), LeiosPrototype.resolveOverride(name), name);
    }
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.reconcile(LeiosPrototype.W49, "w51a"));
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.reconcile(LeiosPrototype.W51, "rc-2026w51a"));
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.reconcile(LeiosPrototype.W51A, "w51a"));
  }

  /**
   * (−) w49 on a genesis the date rule reads as W51 (or W51A) refuses: it would weaken the decoder.
   */
  @Test
  void w49OnTheRespunChainRefuses() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W51, "w49"));
    assertTrue(refused.getMessage().contains("W51"), refused.getMessage());
    assertThrows(
        IllegalStateException.class, () -> LeiosPrototype.reconcile(LeiosPrototype.W51A, "w49"));
  }

  /** (−) w51 on the W51A chain refuses: it would keep the rc-2026w51 pin's stricter rules. */
  @Test
  void w51OnTheW51AChainRefuses() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> LeiosPrototype.reconcile(LeiosPrototype.W51A, "w51"));
    assertTrue(refused.getMessage().contains("W51A"), refused.getMessage());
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
   * (+) CIP-0159 is armed by W51A alone: cardano-ledger #6362 is in the cardano-node 11.3.0 pin but
   * not in the rc-2026w51 pin {@code 8261c3ff4}, whose {@code Entities.hs:399-409} still refuses a
   * non-draining zero withdrawal in legacy mode. The three sibling 11.3.0 predicates (#6382
   * starting intervals, #6379 retired-pool vote cleanup, #6365 Word16 cap) arm with it.
   */
  @Test
  void onlyW51AArmsThe1130Rules() {
    // cardano-node 12.0.0: V12_0 succeeds W51A and keeps its four rules (atLeast), so the
    // partition is W51A-and-later, not W51A alone.
    for (LeiosPrototype p : LeiosPrototype.values()) {
      boolean w51a = p.atLeast(LeiosPrototype.W51A);
      assertEquals(w51a, p.zeroWithdrawalsInLegacyMode(), p.name());
      assertEquals(w51a, p.refusesStartingAccountBalanceIntervalsForLegacyPlutus(), p.name());
      assertEquals(w51a, p.cleansRetiredStakePoolVotesAtBoundary(), p.name());
      assertEquals(w51a, p.capsTransactionsPerBlockAtWord16Max(), p.name());
    }
    assertEquals(65_535, LeiosPrototype.MAX_TXS_PER_BLOCK);
    assertTrue(LeiosPrototype.W51A.atLeast(LeiosPrototype.W51));
    assertFalse(LeiosPrototype.W51.atLeast(LeiosPrototype.W51A));
  }
}
