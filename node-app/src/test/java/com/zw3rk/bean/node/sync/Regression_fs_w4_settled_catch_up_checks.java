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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4: the checks {@link SettledCatchUpStore} runs on each in-order batch, with the
 * follower's instances stood in by recorders. The stage never checks less than the follower and
 * stops <em>before</em> it stores a block that fails a check (plan section 3.3, review R2, R3, R5).
 */
final class Regression_fs_w4_settled_catch_up_checks {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);

  /** {@code n} linked blocks after the snapshot point. */
  private static List<byte[]> blocks(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160);
  }

  private static SettledCatchUpStore store(
      ChainDb db,
      SettledCatchUpStore.Checks checks,
      SettledCatchUpStore.BoundaryConfirmer confirmer,
      java.util.function.Supplier<String> stop,
      Runnable heartbeat) {
    return new SettledCatchUpStore(db, SNAPSHOT, checks, confirmer, stop, heartbeat);
  }

  private static SettledCatchUpStore.Checks checks(
      ChainDb db,
      RecordingSink sink,
      SettledCatchUpStore.BodyCheck body,
      SettledCatchUpStore.HeaderCheck header,
      SettledCatchUpStore.LedgerJudge ledger) {
    return new SettledCatchUpStore.Checks(
        body, header, ledger, SettledCatchUpWiring.applier(db, sink));
  }

  private static final SettledCatchUpStore.BoundaryConfirmer CONFIRMED = p -> true;

  @Test
  void aRefusedBodyIsNotStoredAndNothingOfTheBatchIsFolded(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      AtomicInteger bodies = new AtomicInteger();
      SettledCatchUpStore s =
          store(
              db,
              checks(
                  db,
                  sink,
                  (block, header) -> {
                    if (bodies.incrementAndGet() == 3) {
                      throw new IllegalStateException("body hash mismatch");
                    }
                  },
                  header -> {},
                  null),
              CONFIRMED,
              () -> null,
              () -> {});
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(blocks(5)));
      assertEquals(SettledCatchUpMetrics.Reason.BODY_REFUSED, r.reason());
      assertTrue(db.tip().isEmpty(), "no block of the batch is stored");
      assertTrue(sink.applied.isEmpty(), "no block of the batch is folded");
      assertEquals(1, s.bodyRefusals());
      assertEquals(0, s.storedBlocks());
    }
  }

  @Test
  void aRefusedHeaderIsNotStoredAndHeadersAreCheckedInOrder(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      List<Long> seen = new ArrayList<>();
      SettledCatchUpStore s =
          store(
              db,
              checks(
                  db,
                  sink,
                  null,
                  header -> {
                    seen.add(header.blockNo());
                    if (header.blockNo() == 4) {
                      throw new IllegalStateException("bad kes signature");
                    }
                  },
                  null),
              CONFIRMED,
              () -> null,
              () -> {});
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(blocks(6)));
      assertEquals(SettledCatchUpMetrics.Reason.HEADER_REFUSED, r.reason());
      assertEquals(List.of(1L, 2L, 3L, 4L), seen, "in chain order, up to the refused header");
      assertTrue(db.tip().isEmpty());
      assertTrue(sink.applied.isEmpty());
      assertEquals(1, s.headerRefusals());
    }
  }

  @Test
  void theLedgerJudgeSeesTheWholeBatchBeforeAnythingIsStoredAndRefusesBeforeTheStore(
      @TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      List<Integer> sizes = new ArrayList<>();
      List<Boolean> storeEmptyAtJudge = new ArrayList<>();
      SettledCatchUpStore s =
          store(
              db,
              checks(
                  db,
                  sink,
                  null,
                  null,
                  batch -> {
                    sizes.add(batch.size());
                    storeEmptyAtJudge.add(db.tip().isEmpty());
                    if (sizes.size() == 2) {
                      throw new SettledCatchUpStore.Refusal(
                          SettledCatchUpMetrics.Reason.LEDGER_REFUSED, "phase-1 divergence");
                    }
                  }),
              CONFIRMED,
              () -> null,
              () -> {});
      List<byte[]> all = blocks(7);
      s.applyAndStore(all.subList(0, 4));
      SettledCatchUpStore.Refusal r =
          assertThrows(
              SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(all.subList(4, 7)));
      assertEquals(SettledCatchUpMetrics.Reason.LEDGER_REFUSED, r.reason());
      assertEquals(List.of(4, 3), sizes, "the judge sees each whole batch");
      assertEquals(List.of(true, false), storeEmptyAtJudge, "the judge runs before the batch is stored");
      assertEquals(4, db.tip().map(StoredBlock::blockNo).orElse(0L), "the refused batch is not stored");
      assertEquals(4, s.storedBlocks());
      assertEquals(1, s.ledgerRefusals());
    }
  }

  @Test
  void judgedBlocksEqualStoredBlocks(@TempDir Path dir) {
    // R3: the judge is never dropped. Every stored block was judged first.
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      SettledCatchUpStore s =
          store(
              db,
              checks(db, sink, null, null, batch -> {}),
              CONFIRMED,
              () -> null,
              () -> {});
      List<byte[]> all = blocks(20);
      s.applyAndStore(all.subList(0, 7));
      s.applyAndStore(all.subList(7, 20));
      assertEquals(20, s.storedBlocks());
      assertEquals(20, s.judgedBlocks(), "judged blocks equal stored blocks");
    }
  }

  @Test
  void anApplyFailureRollsTheStoreBackToTheParentAndEndsTheStage(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      AtomicInteger calls = new AtomicInteger();
      RecordingSink sink =
          new RecordingSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              if (calls.incrementAndGet() == 3) {
                throw new IllegalStateException("fold failed");
              }
              super.applyBlock(point, rawBlock);
            }
          };
      SettledCatchUpStore s =
          store(db, checks(db, sink, null, null, null), CONFIRMED, () -> null, () -> {});
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(blocks(5)));
      assertEquals(SettledCatchUpMetrics.Reason.APPLY_FAILED, r.reason());
      assertEquals(2, db.tip().map(StoredBlock::blockNo).orElse(0L), "the store ends at the parent");
      assertEquals(2, sink.applied.size());
      assertEquals(2, s.storedBlocks());
    }
  }

  @Test
  void aBatchThatDoesNotLinkIsRefusedBeforeAnythingIsStored(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      SettledCatchUpStore s =
          store(db, checks(db, sink, null, null, null), CONFIRMED, () -> null, () -> {});
      List<byte[]> all = blocks(5);
      List<byte[]> gap = new ArrayList<>(all.subList(0, 2));
      gap.add(all.get(3)); // block 4 after block 2: a gap
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(gap));
      assertEquals(SettledCatchUpMetrics.Reason.CHAIN_LINK, r.reason());
      assertTrue(db.tip().isEmpty());
      assertEquals(1, s.chainLinkViolations());
    }
  }

  @Test
  void aStopRequestEndsTheStageBeforeTheNextBatchAndTheHeartbeatRunsPerBatch(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      AtomicInteger beats = new AtomicInteger();
      String[] stop = {null};
      AtomicInteger bodies = new AtomicInteger();
      SettledCatchUpStore s =
          store(
              db,
              checks(db, sink, (b, h) -> bodies.incrementAndGet(), null, null),
              CONFIRMED,
              () -> stop[0],
              beats::incrementAndGet);
      List<byte[]> all = blocks(6);
      s.applyAndStore(all.subList(0, 3));
      assertEquals(1, beats.get(), "one heartbeat per batch");
      stop[0] = SettledCatchUpMetrics.Reason.SHUTDOWN;
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(all.subList(3, 6)));
      assertEquals(SettledCatchUpMetrics.Reason.SHUTDOWN, r.reason());
      assertEquals(3, bodies.get(), "no check ran for the stopped batch");
      assertEquals(3, db.tip().map(StoredBlock::blockNo).orElse(0L));
    }
  }

  @Test
  void anUnconfirmedBoundaryStoresOnlyTheConfirmedPrefix(@TempDir Path dir) {
    // R2 at the store: the majority holds blocks 1..3 of the batch of 6. The prefix is stored.
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      List<byte[]> all = blocks(6);
      long confirmedUpTo = 103; // slot of block 3
      SettledCatchUpStore s =
          store(
              db,
              checks(db, sink, null, null, batch -> {}),
              p -> p.slotNo() <= confirmedUpTo,
              () -> null,
              () -> {});
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(all));
      assertEquals(SettledCatchUpMetrics.Reason.BOUNDARY_UNCONFIRMED, r.reason());
      assertEquals(3, db.tip().map(StoredBlock::blockNo).orElse(0L), "the confirmed prefix");
      assertEquals(3, sink.applied.size());
      assertEquals(3, s.judgedBlocks(), "judged blocks equal stored blocks");
    }
  }

  @Test
  void aResumedStoreContinuesFromTheStoredTip(@TempDir Path dir) {
    // Crash and resume: the ChainDb holds the first span; a new store resumes at its tip.
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      List<byte[]> all = blocks(6);
      SettledCatchUpStore first =
          store(db, checks(db, sink, null, null, null), CONFIRMED, () -> null, () -> {});
      first.applyAndStore(all.subList(0, 3));
      SettledCatchUpStore resumed =
          store(db, checks(db, sink, null, null, null), CONFIRMED, () -> null, () -> {});
      assertEquals(
          SyntheticConwayChain.hashOf(all.get(2)).length,
          resumed.resumePoint().orElseThrow().hash().length);
      assertEquals(
          java.util.HexFormat.of().formatHex(SyntheticConwayChain.hashOf(all.get(2))),
          java.util.HexFormat.of().formatHex(resumed.resumePoint().orElseThrow().hash()),
          "the header stream resumes at the stored tip");
      resumed.applyAndStore(all.subList(3, 6));
      assertEquals(6, db.tip().map(StoredBlock::blockNo).orElse(0L));
      assertEquals(6, sink.applied.size());
    }
  }
}
