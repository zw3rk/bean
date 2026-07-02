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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.EpochSlots;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Regression (#53). Enabling mainnet ledger-accounting, the fold DEGRADED almost immediately at the
 * first Byron epoch boundary: {@code non-contiguous block 21588 after 21586}. The skipped block
 * 21587 is the <b>Byron epoch-boundary block (EBB)</b> — it carries no transactions and sits at the
 * first slot of the epoch, so {@code MultiEraBlockDecoder} drops it (to keep the index strictly
 * monotone by slot). The #31 contiguity guard treated that legitimate {@code +2} block-number gap
 * as a catch-up landing short and froze accounting at genesis — useless on mainnet (testnets have
 * little/no Byron, so this was never exercised).
 *
 * <p>The fix tolerates the EBB gap by its precise signature — the block number advances by exactly
 * two AND the block crosses into the immediately-next epoch (the EBB being the first block of that
 * new epoch) — while a genuine mid-chain gap (a dropped non-EBB block, no epoch crossing) still
 * degrades, preserving the #31 guard. Driven through the real {@link LedgerAccountingProjection}
 * fold with the production mainnet {@link EpochSlots#epochOfNetwork} (Byron 21600-slot epochs), no
 * network.
 */
final class Regression_53_byron_ebb_contiguity_gap {

  // The exact production epochOf: mainnet Byron is 21600-slot epochs from genesis.
  private static final LongUnaryOperator EPOCH_OF = EpochSlots.epochOfNetwork("mainnet");
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long BYRON_EPOCH_SLOTS = 21_600L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(Regression_53_byron_ebb_contiguity_gap::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 1, 0);
  }

  /** A minimal ledger seeded at Byron epoch 0 (empty snapshots + pots) so the boundary ticks. */
  private static LedgerAccountingProjection seededAtEpochZero() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // currentEpoch = 0 (Byron genesis epoch)
    ls.seedPots(new Pots(0L, MAX_SUPPLY, 0L));
    return new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 16);
  }

  @Test
  void theDroppedByronEbbGapDoesNotDegradeTheFold() {
    LedgerAccountingProjection p = seededAtEpochZero();

    // The last regular block of Byron epoch 0 (slot 21599, blockNo 21586) — where prod degraded.
    IngestBlock lastOfEpoch0 =
        block(BYRON_EPOCH_SLOTS - 1, 0xA1, 21_586, produce(0xA1, 0x11, 100L));
    p.apply(lastOfEpoch0);
    assertFalse(p.isDegraded(), "healthy through Byron epoch 0");
    assertEquals(0L, p.currentEpoch(), "still in Byron epoch 0");

    // blockNo 21587 is the EBB for epoch 1 (slot 21600) — DROPPED by the decoder. The first regular
    // block of epoch 1 therefore arrives as blockNo 21588 at slot 21600: a +2 gap crossing into the
    // next epoch. Before the fix this froze accounting; now it folds.
    IngestBlock firstOfEpoch1 = block(BYRON_EPOCH_SLOTS, 0xB1, 21_588, produce(0xB1, 0x22, 200L));
    p.apply(firstOfEpoch1);

    assertFalse(p.isDegraded(), "the dropped-EBB +2 boundary gap must NOT degrade the fold");
    assertEquals(firstOfEpoch1.point(), p.tip().orElseThrow(), "the post-EBB block folded");
    assertEquals(
        1L, p.currentEpoch(), "the boundary tick advanced Byron epoch 0 → 1 across the gap");
    assertEquals(200L, p.utxoStakeOf(key(0x22)), "the post-EBB block's UTxO was applied");

    // Contiguity resumes at +1 from the post-EBB block (blockNo 21589 at slot 21601).
    p.apply(block(BYRON_EPOCH_SLOTS + 1, 0xB2, 21_589));
    assertFalse(p.isDegraded(), "contiguity resumes normally after the tolerated EBB gap");
  }

  @Test
  void aRealMidChainDroppedBlockStillDegrades() {
    // The #31 guard is preserved: a +2 gap WITHIN a Byron epoch (no boundary crossing) is a genuine
    // dropped block (a catch-up landing short), not an EBB — it must still freeze the projection.
    LedgerAccountingProjection p = seededAtEpochZero();
    IngestBlock b1 = block(10_000, 0xA1, 100, produce(0xA1, 0x11, 100L)); // epoch 0
    p.apply(b1);

    // A +2 gap that stays in epoch 0 (slot 10_002 → epoch 0): no epoch crossing ⇒ not an EBB gap.
    p.apply(block(10_002, 0xB9, 102, produce(0xB9, 0x22, 999L)));

    assertTrue(p.isDegraded(), "a mid-chain +2 gap (same Byron epoch) still degrades");
    assertEquals(b1.point(), p.tip().orElseThrow(), "the gap block was NOT folded");
  }
}
