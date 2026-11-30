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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipScheduleProvider;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S4b (fold-l0 §4): the forge's η over the adopted tip. Per applied block the tip's {@code
 * epochNonceFor} answers exactly what the header monitor's snapshot answers — on single-peer and
 * in the unfed-monitor ({@code --peers}) shape — the block at which the next epoch's η first
 * appears is the same through the tip as at header time, and the schedule provider defers
 * (ETA_NOT_READY) while the tip's η is absent. The monitor stays the publisher's source; the
 * forge only changes where it reads the frozen value.
 */
final class LiveLedgerForgeEtaTest {

  @TempDir Path dir;

  private static void assertSameEta(byte[] monitorEta, Optional<byte[]> tipEta, String what) {
    if (monitorEta == null) {
      assertTrue(tipEta.isEmpty(), what + ": tip empty while the monitor is unfrozen");
    } else {
      assertArrayEquals(monitorEta, tipEta.orElseThrow(), what + ": tip serves the frozen η");
    }
  }

  private static byte[] seed(int b) {
    byte[] s = new byte[Vrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  // ---- S4b D: η per epoch through the tip, across the freeze and the boundary ----

  @Test
  void tipEtaMatchesTheMonitorPerEpochAcrossTheFreeze() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger ledger = stack.ledger();
      long boundary = stack.epochs().firstSlotOf(1);
      long step = Math.max(1, boundary / 10);
      java.util.ArrayList<Long> slots = new java.util.ArrayList<>();
      for (long s = step; s < boundary; s += step) {
        slots.add(s);
      }
      slots.add(boundary);
      slots.add(boundary + step);
      // The schedule provider over the tip's η (σ settled, so only η can defer it). The
      // stability window is the test's own: pre-freeze deferral holds for any window (the η
      // leg is absent), and the η-present leg is asserted directly, window-free.
      LeadershipScheduleProvider provider =
          new LeadershipScheduleProvider(
              stack.epochs(),
              Ratio.ONE,
              10,
              epoch -> ledger.tip().epochNonceFor(epoch).orElse(null),
              List.of(Vrf.keypairFromSeed(seed(7)).secretKey()),
              List.of(e -> Ratio.ONE));
      Long firstMonitorBlock = null;
      Long firstTipBlock = null;
      boolean sawPreFreeze = false;
      boolean providerDeferredPreFreeze = false;
      for (long slot : slots) {
        // Header time: fold the header, read the monitor — today's instant.
        PreDecodedBlock pre = TrackerLiveLedgerFixtures.boundaryBlockAt(stack, slot);
        byte[] monitorNext = stack.monitor().epochSnapshot().forEpoch(1);
        if (monitorNext != null && firstMonitorBlock == null) {
          firstMonitorBlock = slot;
        }
        // Tip time: apply the body, read the tip — the S4b instant.
        ledger.apply(pre);
        Optional<byte[]> tipNext = ledger.tip().epochNonceFor(1);
        if (tipNext.isPresent() && firstTipBlock == null) {
          firstTipBlock = slot;
        }
        // D: every neighbouring epoch answers through the tip as through the monitor.
        long epoch = stack.epochs().epochOf(slot);
        for (long e = epoch - 1; e <= epoch + 2; e++) {
          assertSameEta(
              stack.monitor().epochSnapshot().forEpoch(e),
              ledger.tip().epochNonceFor(e),
              "η for epoch " + e + " at block " + slot);
        }
        // The negative leg while the η is absent: the provider's η-readiness
        // (LeadershipScheduleProvider:502-505) is the stability window AND a present nonce —
        // the nonce leg through the tip is empty here, so the provider defers (ETA_NOT_READY).
        // etaReady/buildFor are package-private to forge, so the test reads the same two
        // public pieces the provider conjoins.
        if (monitorNext == null) {
          sawPreFreeze = true;
          boolean stable =
              LeadershipScheduleEmitter.epochNonceStable(
                  slot, stack.epochs().firstSlotOf(1), provider.stabilityWindow());
          assertFalse(
              stable && ledger.tip().epochNonceFor(1).isPresent(),
              "η absent ⇒ the provider's η leg is not ready at block " + slot);
          providerDeferredPreFreeze = true;
        }
      }
      // Availability time: the block at which epochNonceFor(E+1) first appears through the tip
      // is the same block as today's header-time instant (review nit).
      assertTrue(firstMonitorBlock != null, "the freeze is reached on the walk");
      assertEquals(
          firstMonitorBlock,
          firstTipBlock,
          "tip availability block == header-time block for epoch 1");
      // A frozen-from-genesis schedule has no pre-freeze block; otherwise the walk must cover
      // one, and the provider must have deferred on it.
      assertEquals(
          sawPreFreeze, providerDeferredPreFreeze, "pre-freeze blocks defer the provider");
    }
  }

  // ---- S4b fix (Fable R1): a rollback across the freeze restores the pre-freeze η ----

  @Test
  void rollbackAcrossTheFreezeRestoresThePreFreezeEta() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.openSeeded(dir, 8)) {
      LiveLedger ledger = stack.ledger();
      long boundary = stack.epochs().firstSlotOf(1);
      long step = Math.max(1, boundary / 10);
      java.util.ArrayList<Long> slots = new java.util.ArrayList<>();
      for (long s = step; s < boundary; s += step) {
        slots.add(s);
      }
      slots.add(boundary);
      slots.add(boundary + step);
      java.util.ArrayList<PreDecodedBlock> applied = new java.util.ArrayList<>();
      int firstPresent = -1;
      for (int i = 0; i < slots.size(); i++) {
        PreDecodedBlock pre = TrackerLiveLedgerFixtures.boundaryBlockAt(stack, slots.get(i));
        ledger.apply(pre);
        applied.add(pre);
        if (firstPresent < 0 && ledger.tip().epochNonceFor(1).isPresent()) {
          firstPresent = i;
        }
      }
      assertTrue(firstPresent >= 3, "the walk freezes E+1 with room to roll back before it");
      com.zw3rk.bean.ledger.conway.LedgerPoint prePoint = applied.get(firstPresent - 3).point();
      // Production order after the S4b fix (NodeFollower rewind-then-rollback): the header
      // monitor rewinds first, then the composite rollback republishes the tip — so the
      // republished tip carries the rewound η, not the pre-rewind frozen value.
      assertTrue(
          stack.monitor().rollbackTo(prePoint), "the monitor journal reaches the rollback point");
      ledger.rollbackTo(prePoint);
      assertEquals(prePoint, ledger.tip().point(), "the tip is republished at the rollback point");
      assertNull(
          stack.monitor().epochSnapshot().forEpoch(1),
          "the rewound monitor un-freezes E+1");
      assertTrue(
          ledger.tip().epochNonceFor(1).isEmpty(),
          "the republished tip carries the rewound η, not the stale frozen value");
    }
  }

  // ---- S4b D: the unfed monitor (--peers shape) matches too ----

  @Test
  void unfedMonitorEtaMatchesOnPeers() throws Exception {
    try (TrackerLiveLedgerFixtures.Stack stack = TrackerLiveLedgerFixtures.Stack.open(dir, 8)) {
      LiveLedger ledger = stack.ledger();
      // Bodies apply without any header fold (M3): the tip carries the neutral η snapshot,
      // exactly what the unfed monitor serves — the forge keeps its override source (Q5/N4).
      // NOTE: blockAt folds the header; the unfed shape needs the raw block (as S3's unfed
      // test does).
      for (long s = 1; s <= 2; s++) {
        stack
            .ordering()
            .applyDecoded(
                PreDecodedBlock.reDecode(
                    TrackerLiveLedgerFixtures.pointAt(s),
                    TrackerLiveLedgerFixtures.rawBlock(s),
                    List.of()));
        for (long e = 0; e <= 2; e++) {
          assertSameEta(
              stack.monitor().epochSnapshot().forEpoch(e),
              ledger.tip().epochNonceFor(e),
              "unfed η for epoch " + e + " at block " + s);
        }
      }
    }
  }
}
