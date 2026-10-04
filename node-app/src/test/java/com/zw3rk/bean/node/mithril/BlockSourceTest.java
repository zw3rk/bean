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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link BlockSource} field validation and {@link BlockSourceStream} as a compile-time contract
 * (interface freeze S0): a trivial in-memory stream over a fixed list exercises the interface shape
 * end to end. Neither {@code HistoryBackfill} (MW4) nor bean's own-store adapter (MW3/MW5) exist
 * yet; this is not a test of either.
 */
final class BlockSourceTest {

  private static byte[] hash(int fill) {
    byte[] h = new byte[BlockSource.HASH_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void genesisBlockMayHaveAnEmptyPrevHash() {
    BlockSource b = new BlockSource(0, 0, hash(1), new byte[0], List.of(), new byte[] {1});
    assertTrue(b.isGenesisOrAnchor());
  }

  @Test
  void aNonGenesisBlockRequiresA32BytePrevHash() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new BlockSource(1, 100, hash(1), new byte[16], List.of(), new byte[] {1}));
  }

  @Test
  void ordinaryBlockIsNotGenesisOrAnchor() {
    BlockSource b = new BlockSource(1, 100, hash(2), hash(1), List.of(), new byte[] {1});
    assertFalse(b.isGenesisOrAnchor());
  }

  @Test
  void txHashesMustEachBe32Bytes() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new BlockSource(1, 100, hash(2), hash(1), List.of(new byte[10]), new byte[] {1}));
  }

  @Test
  void txHashesListIsDefensivelyCopiedAndImmutable() {
    var mutable = new java.util.ArrayList<byte[]>();
    mutable.add(hash(9));
    BlockSource b = new BlockSource(1, 100, hash(2), hash(1), mutable, new byte[] {1});
    mutable.add(hash(10)); // mutate the caller's list after construction
    assertEquals(1, b.txHashes().size(), "BlockSource must defensively copy its tx-hash list");
    assertThrows(UnsupportedOperationException.class, () -> b.txHashes().add(hash(11)));
  }

  @Test
  void blockSourceHasValueEqualityNotReferenceEquality() {
    // REVIEW (byte[]-copy rule): two BlockSources built from distinct-but-equal-content arrays —
    // including distinct-but-equal-content txHashes list entries — must be .equals(); the record
    // default would compare hash/prevHash/rawBlock by reference and txHashes element-wise by
    // List.equals(), which itself compares each byte[] element by reference.
    BlockSource a =
        new BlockSource(1, 100, hash(2), hash(1), List.of(hash(9)), new byte[] {1, 2, 3});
    BlockSource b =
        new BlockSource(1, 100, hash(2), hash(1), List.of(hash(9)), new byte[] {1, 2, 3});
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
  }

  @Test
  void blockSourceDoesNotAliasTheCallersArrays() {
    byte[] mutableHash = hash(2);
    byte[] mutablePrev = hash(1);
    byte[] mutableRaw = new byte[] {1, 2, 3};
    BlockSource b = new BlockSource(1, 100, mutableHash, mutablePrev, List.of(hash(9)), mutableRaw);
    mutableHash[0] = (byte) 0xFF;
    mutablePrev[0] = (byte) 0xFF;
    mutableRaw[0] = (byte) 0xFF;
    org.junit.jupiter.api.Assertions.assertArrayEquals(hash(2), b.hash());
    org.junit.jupiter.api.Assertions.assertArrayEquals(hash(1), b.prevHash());
    org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[] {1, 2, 3}, b.rawBlock());
  }

  @Test
  void negativeBlockNoOrSlotIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new BlockSource(-1, 0, hash(1), new byte[0], List.of(), new byte[] {1}));
    assertThrows(
        IllegalArgumentException.class,
        () -> new BlockSource(0, -1, hash(1), new byte[0], List.of(), new byte[] {1}));
  }

  /**
   * A minimal in-memory {@link BlockSourceStream} — exercises the interface as a real caller would.
   */
  private static final class InMemoryStream implements BlockSourceStream {
    private final Deque<BlockSource> remaining;
    private boolean closed;

    InMemoryStream(List<BlockSource> blocks) {
      this.remaining = new ArrayDeque<>(blocks);
    }

    @Override
    public Optional<BlockSource> next() throws IOException {
      if (closed) {
        throw new IOException("stream closed");
      }
      return Optional.ofNullable(remaining.poll());
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  @Test
  void blockSourceStreamYieldsInOrderThenEmpty() throws IOException {
    BlockSource b0 = new BlockSource(0, 0, hash(1), new byte[0], List.of(), new byte[] {1});
    BlockSource b1 = new BlockSource(1, 20, hash(2), hash(1), List.of(hash(99)), new byte[] {2});
    try (BlockSourceStream stream = new InMemoryStream(List.of(b0, b1))) {
      assertEquals(Optional.of(b0), stream.next());
      assertEquals(Optional.of(b1), stream.next());
      assertEquals(Optional.empty(), stream.next());
    }
  }
}
