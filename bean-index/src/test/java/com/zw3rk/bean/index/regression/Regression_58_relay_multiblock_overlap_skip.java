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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AccountingProviderTestFixture;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (#58). Folding real mainnet ledger-accounting, stage 1 folded the ENTIRE settled
 * ImmutableDB cleanly to the settled tip (block 13587203), then the stage-2 relay catch-up
 * DEGRADED: {@code non-contiguous block 13587029 after 13587203 (a catch-up landed short of the
 * index tip)}. The relay's chain-sync intersected ~174 blocks BEFORE the settled tip and
 * re-streamed the already-folded overlap {@code 13587029..13587203} as forward RollForwards. The
 * existing #34 catch-up skips only the single leading intersection block, so a multi-block overlap
 * reached {@link LedgerAccountingProjection#apply} — where a re-delivered block at-or-before the
 * frontier either tripped the non-monotonic guard or degraded the contiguity guard, freezing
 * accounting one block short of the live tip (the last blocker to mainnet accounting reaching the
 * live tip).
 *
 * <p>The fix SKIPS any forward-applied block whose {@code blockNo <= lastBlockNo}: in the settled /
 * catch-up range that range is immutable (> k deep, no reorg — genuine reorgs arrive via the
 * explicit {@code rollbackTo} path, never as a forward apply), so the already-folded block is
 * canonical and the re-delivery is dropped. A genuine forward GAP ({@code blockNo > lastBlockNo+1})
 * still degrades, preserving the #31/#53 guard. Driven through the real projection fold, no
 * network.
 */
final class Regression_58_relay_multiblock_overlap_skip {

  private static final long EPOCH = 100_000L; // one large epoch: keep the whole run settled in it

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 9, 0);
  }

  /** A public provider-backed projection whose whole scenario stays within one epoch. */
  private static LedgerAccountingProjection seeded() {
    LedgerAccountingProjection projection = AccountingProviderTestFixture.accounting(EPOCH);
    projection.apply(block(30_000, 0x10, 0));
    return projection;
  }

  @Test
  void aMultiBlockRelayOverlapIsSkippedAndFoldingReachesTheTip() {
    LedgerAccountingProjection p = seeded();

    // Stage 1: continue the contiguous settled fold to block N = 10, all in one epoch.
    for (int i = 1; i <= 10; i++) {
      p.apply(block(30_000 + i, 0x10 + i, i));
    }
    IndexPoint tipAtN = new IndexPoint(30_010, filled(32, 0x1A)); // block 10's point
    assertFalse(p.isDegraded(), "the contiguous settled fold is healthy");
    assertEquals(tipAtN, p.tip().orElseThrow(), "tip at the settled frontier (block 10)");
    byte[] checkpointAtN = p.checkpoint();

    // Stage 2: the relay's chain-sync intersected 3 blocks BEHIND the frontier and re-streams the
    // already-folded overlap 7..10 as forward RollForwards. Each must be cleanly skipped without
    // touching the provider checkpoint bytes.
    for (int i = 7; i <= 10; i++) {
      p.apply(block(30_000 + i, 0x10 + i, i));
      assertFalse(p.isDegraded(), "re-delivered overlap block " + i + " must not degrade");
    }
    assertArrayEquals(checkpointAtN, p.checkpoint(), "overlap blocks did not mutate accounting");
    assertEquals(tipAtN, p.tip().orElseThrow(), "the tip stayed at block 10 across the overlap");

    // The relay now delivers past the overlap: block 11 (N+1) folds and the projection reaches the
    // live tip — contiguity resumed exactly at lastBlockNo+1.
    IngestBlock n1 = block(30_011, 0x1B, 11);
    p.apply(n1);
    assertFalse(p.isDegraded(), "folding continues past the overlap");
    assertEquals(n1.point(), p.tip().orElseThrow(), "the projection reached the intended live tip");
  }

  @Test
  void aGenuineForwardGapStillDegrades() {
    // The skip must NOT swallow a real forward gap: block 13 after block 10 (blockNo >
    // lastBlockNo+1,
    // same epoch — not a Byron-EBB boundary) means an earlier catch-up landed short. It must still
    // freeze the projection (the #31 guard, preserved).
    LedgerAccountingProjection p = seeded();
    for (int i = 1; i <= 10; i++) {
      p.apply(block(30_000 + i, 0x10 + i, i));
    }
    assertFalse(p.isDegraded(), "healthy through the contiguous fold");
    IndexPoint tipAtN = p.tip().orElseThrow();

    IllegalArgumentException gap =
        assertThrows(
            IllegalArgumentException.class,
            () -> p.apply(block(30_013, 0xB9, 13))); // +3 forward gap, same epoch

    assertTrue(gap.getMessage().contains("non-contiguous block 13 after 10"), gap.getMessage());
    assertTrue(p.isDegraded(), "a genuine forward gap still degrades");
    assertEquals(tipAtN, p.tip().orElseThrow(), "the gap block was not folded");
  }

  @Test
  void reDeliveryOfTheExactFrontierBlockIsAlsoSkipped() {
    // The boundary case: the relay re-delivers exactly the tip block (blockNo == lastBlockNo). It
    // is
    // the one overlap block whose point equals the retained tip; it too is skipped (blockNo <=
    // lastBlockNo), leaving the frontier unchanged, and folding then resumes at lastBlockNo+1.
    LedgerAccountingProjection p = seeded();
    IngestBlock b1 = block(30_001, 0xA1, 1);
    p.apply(b1);
    IngestBlock b2 = block(30_002, 0xA2, 2);
    p.apply(b2);
    byte[] checkpointAtB2 = p.checkpoint();

    // Re-deliver block 2 (the frontier); skipped, no degrade, no re-apply.
    p.apply(block(30_002, 0xA2, 2));
    assertFalse(p.isDegraded(), "re-delivering the frontier block does not degrade");
    assertEquals(b2.point(), p.tip().orElseThrow(), "the frontier is unchanged");
    assertArrayEquals(checkpointAtB2, p.checkpoint(), "the frontier block was not re-folded");

    // Contiguity resumes at block 3.
    IngestBlock b3 = block(30_003, 0xA3, 3);
    p.apply(b3);
    assertFalse(p.isDegraded(), "folding resumes after the frontier re-delivery");
    assertEquals(b3.point(), p.tip().orElseThrow(), "block 3 folded");
  }
}
