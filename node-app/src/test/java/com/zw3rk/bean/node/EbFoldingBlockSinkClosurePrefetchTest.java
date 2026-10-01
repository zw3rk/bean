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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS85 — {@link EbFoldingBlockSink} must tell a wired {@link EbFoldingBlockSink.ClosurePrefetcher}
 * about an announcement the instant it is registered (the announce→certify gap a background
 * prefetch spends), exactly once per announcing RB, with the announcement's OWN (announce slot, EB
 * hash) — and never let a broken prefetcher affect the fold. The default ({@link
 * EbFoldingBlockSink.ClosurePrefetcher#NONE}) must change nothing: {@link EbFoldingBlockSinkTest}
 * pins that behaviour and is NOT touched by this class.
 */
final class EbFoldingBlockSinkClosurePrefetchTest {

  private static final class Recording implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void applyBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, new byte[32]));
    }
  }

  private record Scheduled(long announceSlot, byte[] ebHash) {}

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint at(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  @Test
  void announcingRbSchedulesExactlyOnePrefetchWithItsOwnAnnouncement() {
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(new Recording(), EbFoldingBlockSink.ClosureResolver.NONE);
    List<Scheduled> seen = new ArrayList<>();
    sink.setClosurePrefetcher(
        (announceSlot, ebHash) -> seen.add(new Scheduled(announceSlot, ebHash)));

    byte[] ebHash = filled(32, 0x0E);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());

    assertEquals(1, seen.size(), "exactly one schedule() per announcing RB");
    assertEquals(100, seen.get(0).announceSlot());
    assertArrayEquals(ebHash, seen.get(0).ebHash());

    // A plain (non-announcing) successor must not schedule anything else.
    SyntheticLeiosBlocks.Built plain =
        SyntheticLeiosBlocks.v2Block(2, 120, announcer.headerHash(), null, false, null, List.of());
    sink.applyBlock(at(120, plain.headerHash()), plain.block());
    assertEquals(1, seen.size(), "a plain block never schedules a prefetch");
  }

  @Test
  void aThrowingPrefetcherNeverEscapesApplyBlock() {
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(new Recording(), EbFoldingBlockSink.ClosureResolver.NONE);
    sink.setClosurePrefetcher(
        (announceSlot, ebHash) -> {
          throw new IllegalStateException("prefetcher bug");
        });

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    assertDoesNotThrow(() -> sink.applyBlock(at(100, announcer.headerHash()), announcer.block()));
  }

  @Test
  void defaultPrefetcherIsOffByDefault() {
    // No setClosurePrefetcher call at all — NONE must be inert (the pre-WS85 behaviour), which is
    // exactly what every OTHER EbFoldingBlockSink test (EbFoldingBlockSinkTest) already relies on.
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(new Recording(), EbFoldingBlockSink.ClosureResolver.NONE);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    assertDoesNotThrow(() -> sink.applyBlock(at(100, announcer.headerHash()), announcer.block()));
  }
}
