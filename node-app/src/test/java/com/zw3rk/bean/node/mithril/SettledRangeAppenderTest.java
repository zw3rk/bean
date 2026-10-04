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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.SettledRangeAppender.Result;
import com.zw3rk.bean.node.mithril.SettledRangeAppender.SettledBlocks;
import com.zw3rk.bean.node.mithril.SettledRangeAppender.State;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Behaviour of {@link SettledRangeAppender} over an in-memory store and block source. */
final class SettledRangeAppenderTest {

  static byte[] h(long n) {
    byte[] b = new byte[32];
    ByteBuffer.wrap(b).putLong(24, n);
    return b;
  }

  static byte[] tx(int seed) {
    byte[] b = new byte[32];
    java.util.Arrays.fill(b, (byte) seed);
    return b;
  }

  static BlockSource blk(long n, byte[]... txs) {
    return new BlockSource(n, n, h(n), h(n - 1), List.of(txs), new byte[] {0});
  }

  /** In-memory source: blocks by number, settled tip explicit. */
  static final class FakeBlocks implements SettledBlocks {
    final Map<Long, BlockSource> byNo = new HashMap<>();
    long tip;

    FakeBlocks(long tip) {
      this.tip = tip;
    }

    FakeBlocks put(BlockSource b) {
      byNo.put(b.blockNo(), b);
      return this;
    }

    FakeBlocks fillEmpty(long from, long toInclusive) {
      for (long n = from; n <= toInclusive; n++) {
        byNo.putIfAbsent(n, blk(n));
      }
      return this;
    }

    @Override
    public OptionalLong tipBlockNo() {
      return OptionalLong.of(tip);
    }

    @Override
    public Optional<BlockSource> block(long blockNo) {
      return Optional.ofNullable(byNo.get(blockNo));
    }
  }

  /** Records calls; enforces the real store's start == settledEnd contract. */
  static final class FakeStore implements TxRangeRootStore {
    long settledEnd;
    final List<String> calls = new ArrayList<>();
    final List<TxRangeRootStore.RangeRoot> roots = new ArrayList<>();
    int failAppendOnCall = -1;

    FakeStore(long settledEnd) {
      this.settledEnd = settledEnd;
    }

    @Override
    public void append(long start, byte[] root) throws IOException {
      if (start != settledEnd) {
        throw new IllegalArgumentException("start " + start + " != settledEnd " + settledEnd);
      }
      if (calls.size() == failAppendOnCall) {
        failAppendOnCall = -1;
        throw new IOException("disk full");
      }
      calls.add("append@" + start);
      roots.add(new TxRangeRootStore.RangeRoot(start, root));
      settledEnd += BLOCK_RANGE_LENGTH;
    }

    @Override
    public void appendEmpty(long windowStart) {
      if (windowStart != settledEnd) {
        throw new IllegalArgumentException("start " + windowStart + " != settledEnd " + settledEnd);
      }
      calls.add("empty@" + windowStart);
      settledEnd += BLOCK_RANGE_LENGTH;
    }

    @Override
    public long settledEnd() {
      return settledEnd;
    }

    @Override
    public List<Peak> peaks() {
      throw new UnsupportedOperationException();
    }

    @Override
    public byte[] rootWithTail(List<RangeRoot> tail) {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<Peak> rebuildPeaksAt(long prefixEnd) {
      throw new UnsupportedOperationException();
    }
  }

  private static SettledRangeAppender appender(
      FakeStore s, FakeBlocks b, int max, List<String> warnings) {
    return new SettledRangeAppender(s, b, max, warnings::add);
  }

  @Test
  void appendsEverySettledWindowInOrderAndNeverAVolatileOne() throws IOException {
    // tip 43: windows [0,15) and [15,30) are settled; [30,45) is not (its last block is 44).
    FakeBlocks blocks = new FakeBlocks(43).fillEmpty(0, 50).put(blk(3, tx(1))).put(blk(31, tx(2)));
    FakeStore store = new FakeStore(0);
    Result r = appender(store, blocks, 100, new ArrayList<>()).tick();
    assertEquals(List.of("append@0", "empty@15"), store.calls);
    assertEquals(new Result(1, 1, State.CAUGHT_UP, Optional.empty()), r);
    assertEquals(30, store.settledEnd());
  }

  @Test
  void aWindowBecomesSettledExactlyWhenItsLastBlockIs() throws IOException {
    FakeBlocks blocks = new FakeBlocks(44).fillEmpty(0, 50);
    FakeStore store = new FakeStore(30);
    appender(store, blocks, 100, new ArrayList<>()).tick();
    assertEquals(List.of("empty@30"), store.calls);
    blocks.tip = 58; // [45,60) still needs block 59
    appender(store, blocks, 100, new ArrayList<>()).tick();
    assertEquals(45, store.settledEnd());
  }

  @Test
  void theSubRootIsTheMmrOverTheVolatileTailLeafOrder() throws IOException {
    BlockSource b2 = blk(2, tx(9), tx(1));
    BlockSource b5 = blk(5, tx(4));
    FakeBlocks blocks = new FakeBlocks(14).fillEmpty(0, 14).put(b2).put(b5);
    FakeStore store = new FakeStore(0);
    appender(store, blocks, 1, new ArrayList<>()).tick();
    byte[] expected = MithrilMmr.computeRoot(VolatileTxTail.leavesFor(List.of(b2, b5)));
    assertEquals(1, store.roots.size());
    assertArrayEquals(expected, store.roots.get(0).root());
  }

  @Test
  void nothingSettledOrNoCompleteWindowAppendsNothing() throws IOException {
    FakeStore store = new FakeStore(0);
    FakeBlocks blocks = new FakeBlocks(13).fillEmpty(0, 13);
    Result r = appender(store, blocks, 5, new ArrayList<>()).tick();
    assertEquals(new Result(0, 0, State.CAUGHT_UP, Optional.empty()), r);
    assertTrue(store.calls.isEmpty());
  }

  @Test
  void theBudgetBoundsOneTickAndTheNextResumes() throws IOException {
    FakeBlocks blocks = new FakeBlocks(1000).fillEmpty(0, 1000);
    FakeStore store = new FakeStore(0);
    SettledRangeAppender a = appender(store, blocks, 3, new ArrayList<>());
    Result r = a.tick();
    assertEquals(State.MORE_PENDING, r.state());
    assertEquals(3, r.empty());
    assertEquals(45, store.settledEnd());
    a.tick();
    assertEquals(90, store.settledEnd());
  }

  @Test
  void aMissingBlockBlocksWithAReasonAndIsNeverTreatedAsEmpty() throws IOException {
    FakeBlocks blocks = new FakeBlocks(100).fillEmpty(0, 100);
    blocks.byNo.remove(20L); // pruned inside window [15,30)
    FakeStore store = new FakeStore(0);
    List<String> warnings = new ArrayList<>();
    SettledRangeAppender a = appender(store, blocks, 100, warnings);
    Result r = a.tick();
    assertEquals(State.BLOCKED, r.state());
    assertTrue(r.reason().orElseThrow().contains("does not hold block 20"), r.reason().toString());
    assertEquals(List.of("empty@0"), store.calls);
    assertEquals(15, store.settledEnd());
    a.tick();
    assertEquals(1, warnings.size(), "a permanent wedge is logged once: " + warnings);
    blocks.put(blk(20)); // the gap is repaired: the next tick proceeds
    assertEquals(State.CAUGHT_UP, a.tick().state());
    assertEquals(90, store.settledEnd());
  }

  @Test
  void aStoreStartingAfterSettledEndBlocksAtTheHandoverBoundary() throws IOException {
    // backfilled store ended at 30; bean's own settled store only starts at block 40
    FakeBlocks blocks = new FakeBlocks(100).fillEmpty(40, 100);
    FakeStore store = new FakeStore(30);
    Result r = appender(store, blocks, 100, new ArrayList<>()).tick();
    assertEquals(State.BLOCKED, r.state());
    assertTrue(store.calls.isEmpty());
    // the remedy is a backfill up to 45 (first boundary >= 40), never one "at or before" 40
    String reason = r.reason().orElseThrow();
    assertTrue(reason.contains("at or after the store's first block"), reason);
  }

  @Test
  void aHandoverAtAFifteenBlockBoundaryContinuesWithoutGapOrOverlap() throws IOException {
    FakeBlocks blocks = new FakeBlocks(100).fillEmpty(45, 100).put(blk(50, tx(7)));
    FakeStore store = new FakeStore(45); // backfill covered everything below 45
    appender(store, blocks, 100, new ArrayList<>()).tick();
    assertEquals(List.of("append@45", "empty@60", "empty@75"), store.calls);
    assertEquals(90, store.settledEnd());
  }

  @Test
  void aStoreFailureLeavesTheCheckpointAndANewInstanceResumesThere() throws IOException {
    FakeBlocks blocks = new FakeBlocks(100).fillEmpty(0, 100).put(blk(20, tx(3)));
    FakeStore store = new FakeStore(0);
    store.failAppendOnCall = 1; // second call (window [15,30), non-empty) fails
    assertThrows(IOException.class, () -> appender(store, blocks, 100, new ArrayList<>()).tick());
    assertEquals(15, store.settledEnd());
    // restart: a fresh appender holds no state and resumes from settledEnd
    appender(store, blocks, 100, new ArrayList<>()).tick();
    assertEquals(
        List.of("empty@0", "append@15", "empty@30", "empty@45", "empty@60", "empty@75"),
        store.calls);
  }

  @Test
  void aNonConwayBlockIsReportedNotThrown() throws IOException {
    SettledBlocks bad =
        new SettledBlocks() {
          public OptionalLong tipBlockNo() {
            return OptionalLong.of(100);
          }

          public Optional<BlockSource> block(long n) {
            throw new IllegalArgumentException("era index 1");
          }
        };
    FakeStore store = new FakeStore(0);
    Result r = new SettledRangeAppender(store, bad, 5, w -> {}).tick();
    assertEquals(State.BLOCKED, r.state());
    assertTrue(r.reason().orElseThrow().contains("era index 1"));
  }

  @Test
  void anyRuntimeFailureOfTheSourceBlocksWithoutAppendingOrFlooding() throws IOException {
    for (RuntimeException failure :
        new RuntimeException[] {
          new com.zw3rk.bean.storage.StorageException("content check failed"),
          new IllegalStateException("corrupt block")
        }) {
      SettledBlocks bad =
          new SettledBlocks() {
            public OptionalLong tipBlockNo() {
              return OptionalLong.of(100);
            }

            public Optional<BlockSource> block(long n) {
              throw failure;
            }
          };
      FakeStore store = new FakeStore(15);
      List<String> warnings = new ArrayList<>();
      SettledRangeAppender a = new SettledRangeAppender(store, bad, 5, warnings::add);
      Result r = a.tick();
      assertEquals(State.BLOCKED, r.state());
      String reason = r.reason().orElseThrow();
      assertTrue(reason.contains(failure.getClass().getSimpleName()), reason);
      assertTrue(reason.contains(failure.getMessage()), reason);
      assertTrue(store.calls.isEmpty());
      assertEquals(15, store.settledEnd());
      a.tick();
      assertEquals(1, warnings.size(), "logged once: " + warnings);
    }
  }

  @Test
  void constructorRejectsNonPositiveBudget() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new SettledRangeAppender(new FakeStore(0), new FakeBlocks(0), 0));
  }
}
