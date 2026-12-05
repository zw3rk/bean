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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #204 — the startup readiness seed only arms the forge from a point every <b>present</b> derived
 * component demonstrably agrees on.
 *
 * <p>The forge readiness gate is fail-closed, so the node must be able to arm at boot or it would
 * never forge until it happened to follow a block. That makes the seed the one place where
 * readiness is asserted rather than observed — and it must therefore be strict. The specific trap
 * is a partial {@code ResumeUtxoReplay}: it can leave the ledger-state tracker at the chain tip
 * while the live UTxO lags behind, and a seed that checked only the tracker would arm the forge on
 * exactly the half-applied state the gate exists to catch.
 */
final class Regression_204_startup_readiness_seed {

  private static final LedgerPoint TIP = new LedgerPoint(1_000, filled(32, 0xAA));
  private static final LedgerPoint BEHIND = new LedgerPoint(999, filled(32, 0xBB));

  // ---- non-empty chain -------------------------------------------------------

  @Test
  @DisplayName("(+) every present component at the exact tip arms the forge at that tip")
  void allPresentComponentsAtTheTipAgree() {
    assertEquals(TIP, FullNodeMain.startupReadinessSeed(TIP, true, TIP, true, TIP));
  }

  @Test
  @DisplayName("(−) a lagging UTxO stays gated, even with the tracker at the tip")
  void laggingUtxoWithTrackerAtTipDisagrees() {
    assertNull(
        FullNodeMain.startupReadinessSeed(TIP, true, TIP, true, BEHIND),
        "the partial-ResumeUtxoReplay case: tracker at tip, UTxO behind");
  }

  @Test
  @DisplayName("(−) a lagging tracker stays gated, even with the UTxO at the tip")
  void laggingTrackerWithUtxoAtTipDisagrees() {
    assertNull(FullNodeMain.startupReadinessSeed(TIP, true, BEHIND, true, TIP));
  }

  @Test
  @DisplayName("(−) a PRESENT component reporting no point is the strongest disagreement")
  void presentButNullPointFailsClosed() {
    assertNull(
        FullNodeMain.startupReadinessSeed(TIP, true, null, true, TIP),
        "a wired tracker that folded nothing must not be read as 'absent, therefore agrees'");
    assertNull(
        FullNodeMain.startupReadinessSeed(TIP, true, TIP, true, null),
        "and the same for a wired UTxO with no point");
  }

  @Test
  @DisplayName("(+) an ABSENT component does not block agreement")
  void absentComponentsAreNotRequired() {
    assertEquals(
        TIP,
        FullNodeMain.startupReadinessSeed(TIP, false, null, true, TIP),
        "no tracker wired: UTxO agreement alone arms it — withdrawal admission fails closed"
            + " anyway without a reward-account view");
    assertEquals(TIP, FullNodeMain.startupReadinessSeed(TIP, true, TIP, false, null));
  }

  @Test
  @DisplayName("(−) with NO derived component present there is nothing to corroborate the tip")
  void noPresentComponentNeverArms() {
    assertNull(
        FullNodeMain.startupReadinessSeed(TIP, false, null, false, null),
        "publishing readiness here would assert a reconciliation nothing performed");
  }

  @Test
  @DisplayName("(−) an equal slot with a different hash is a different chain, not agreement")
  void equalSlotDifferentHashDisagrees() {
    LedgerPoint sameSlotOtherHash = new LedgerPoint(TIP.slot(), filled(32, 0xCC));
    assertNull(FullNodeMain.startupReadinessSeed(TIP, true, sameSlotOtherHash, true, TIP));
  }

  // ---- empty chain -----------------------------------------------------------

  @Test
  @DisplayName("(+) an empty chain with empty derived state arms at ORIGIN")
  void emptyEverywhereArmsAtOrigin() {
    // ORIGIN rather than null: the gate reads null as "unknown" and would keep a genesis producer
    // gated forever, so the empty chain needs an explicit representation.
    assertEquals(Mempool.ORIGIN, FullNodeMain.startupReadinessSeed(null, true, null, true, null));
    assertEquals(
        Mempool.ORIGIN,
        FullNodeMain.startupReadinessSeed(null, false, null, false, null),
        "with no derived component wired at all, an empty chain is still genuinely empty");
  }

  @Test
  @DisplayName("(−) an empty chain with derived state that folded something stays gated")
  void emptyChainWithNonEmptyDerivedStateFailsClosed() {
    assertNull(
        FullNodeMain.startupReadinessSeed(null, true, BEHIND, true, null),
        "the tracker has folded a block the chain store does not have — a disagreement, not a"
            + " fresh node");
    assertNull(FullNodeMain.startupReadinessSeed(null, true, null, true, BEHIND));
  }

  @Test
  @DisplayName("(+) an empty chain with components still at the genesis base arms at ORIGIN")
  void emptyChainWithComponentsAtGenesisBaseArmsAtOrigin() {
    // A snapshot-less boot: the live UTxO LSM reports its construction base (slot 0, zero hash)
    // having folded nothing. Fresh instances, not the LedgerPoint.GENESIS constant — LedgerPoint
    // equality is value-based, and production reports its own instance.
    LedgerPoint genesisBase = new LedgerPoint(0, new byte[32]);
    assertEquals(
        Mempool.ORIGIN, FullNodeMain.startupReadinessSeed(null, true, null, true, genesisBase));
    assertEquals(
        Mempool.ORIGIN,
        FullNodeMain.startupReadinessSeed(null, true, genesisBase, true, genesisBase));
    assertEquals(
        Mempool.ORIGIN,
        FullNodeMain.startupReadinessSeed(null, true, genesisBase, false, null),
        "a tracker still at its construction base is empty, even with no UTxO wired");
  }

  @Test
  @DisplayName("(−) an empty chain with a component past the genesis base stays gated")
  void emptyChainWithComponentPastGenesisBaseFailsClosed() {
    // A resumed overlay that folded anything has advanced past the base — slot 0 with a real
    // block hash is a real block, not the construction base.
    LedgerPoint slotZeroRealBlock = new LedgerPoint(0, filled(32, 0xAA));
    assertNull(
        FullNodeMain.startupReadinessSeed(null, true, null, true, slotZeroRealBlock),
        "slot alone is not the genesis base: the hash must be zero too");
    assertNull(
        FullNodeMain.startupReadinessSeed(null, true, BEHIND, true, new LedgerPoint(0, new byte[32])),
        "a tracker that folded a block the chain store does not have disagrees, even with"
            + " the UTxO still at its base");
  }

  @Test
  @DisplayName("ORIGIN is a distinguished sentinel the gate accepts as forgeable")
  void originIsRepresentableAndForgeable() {
    assertTrue(
        Mempool.ORIGIN.slot() < 0 && Mempool.ORIGIN.hash().length == 0,
        "ORIGIN is a sentinel, not a real block");
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.publishRevalidatedAt(Mempool.ORIGIN);
    assertTrue(
        mempool.revalidatedAtMatches(Mempool.ORIGIN),
        "a genesis producer arms at ORIGIN and stays forgeable");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
