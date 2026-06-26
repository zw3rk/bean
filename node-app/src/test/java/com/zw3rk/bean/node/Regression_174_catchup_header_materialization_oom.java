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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Regression #174 — the <b>catch-up OOM</b>. {@code MultiPeerFollower.fastForwardToAnchor} walked
 * the <em>whole settled chain</em> into a {@code List<BlockHeader>} on <b>every peer connect</b>
 * (to evolve a fresh validator's nonce/opcert state to the fragment anchor). A heap dump of a
 * producer ~3.5 days behind showed ~7 {@code ArrayList<BlockHeader>} retaining <b>2.6M+ headers
 * (5.4GB)</b> — N concurrent peer connects during a far-behind catch-up each materialised the full
 * chain → heap exhaustion → the producer could not restart-recover. It was harmless on a short
 * chain / few peers (first-boot near-tip never exercised it). Found by an in-repo HPROF
 * referrer-analyzer (scratchpad/HprofReferrers.java): BlockHeader → {@code [Ljava/lang/Object;} → 7
 * {@code ArrayList}.
 *
 * <p>The fix ({@code trustedHeaderStream}) yields headers <b>lazily</b> so a fold-and-discard
 * consumer ({@link com.zw3rk.bean.node.PeerHeaderValidator#fastForwardThrough}) runs in O(1)
 * memory regardless of chain length. This pins both halves:
 *
 * <ul>
 *   <li><b>(+)</b> the stream yields the right headers, in order, and stops after the anchor;
 *   <li><b>(− / regression)</b> it is <b>lazy</b> — partial consumption touches O(consumed) blocks,
 *       <em>not</em> the whole chain (the eager {@code List} walked all N up front → the OOM).
 * </ul>
 */
final class Regression_174_catchup_header_materialization_oom {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * ns8-wrapped Conway header {@code [6, conwayHeader]} — the form {@code StoredBlock.header()}
   * carries and {@link BlockHeader#decode} reads (Conway = telescope arm 6).
   */
  private static byte[] ns8Header(long slot) {
    byte[] conway =
        BlockFixtures.conwayHeader(slot, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
    return new CborWriter().writeArrayHeader(2).writeUInt(6).writeEncoded(conway).toByteArray();
  }

  /**
   * A linked chain of {@code n} {@link StoredBlock}s; block i has slot i and hash {@code filled(32,
   * i+1)}. Returns the {@code next} walker {@code trustedHeaderStream} consumes, counting every
   * invocation in {@code calls} so a test can prove laziness.
   */
  private static Function<byte[], Optional<StoredBlock>> chainOf(int n, AtomicInteger calls) {
    List<StoredBlock> chain = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      chain.add(new StoredBlock(i, i, filled(32, i + 1), ns8Header(i), new byte[] {(byte) 0x80}));
    }
    return after -> {
      calls.incrementAndGet();
      if (after == null) {
        return chain.isEmpty() ? Optional.empty() : Optional.of(chain.get(0));
      }
      for (int i = 0; i < n; i++) {
        if (Arrays.equals(chain.get(i).hash(), after)) {
          return i + 1 < n ? Optional.of(chain.get(i + 1)) : Optional.empty();
        }
      }
      return Optional.empty();
    };
  }

  @Test
  void streamsHeadersInOrderAndStopsAtTheAnchor() {
    var calls = new AtomicInteger();
    var next = chainOf(10, calls);
    byte[] anchor = filled(32, 4); // block index 3 (hash = filled(32, 3+1))
    List<Long> slots = new ArrayList<>();
    for (BlockHeader h : MultiPeerFollower.trustedHeaderStream(next, anchor)) {
      slots.add(h.slot());
    }
    assertEquals(
        List.of(0L, 1L, 2L, 3L), slots, "yields blocks 0..3 inclusive, then stops at the anchor");
  }

  @Test
  void isLazy_partialConsumptionDoesNotWalkTheWholeChain() {
    var calls = new AtomicInteger();
    var next = chainOf(1000, calls); // a long chain — the far-behind catch-up
    Iterator<BlockHeader> it =
        MultiPeerFollower.trustedHeaderStream(next, filled(32, 1000)).iterator();
    it.next();
    it.next();
    it.next(); // consume only 3 of 1000
    assertTrue(
        calls.get() <= 5,
        "lazy: consuming 3 headers touches O(3) blocks, not 1000 — the eager List materialised all"
            + " N headers up front (the OOM). calls="
            + calls.get());
  }

  @Test
  void anchorAtTheFirstBlockYieldsOnlyThatHeader() {
    var calls = new AtomicInteger();
    var next = chainOf(10, calls);
    List<Long> slots = new ArrayList<>();
    for (BlockHeader h : MultiPeerFollower.trustedHeaderStream(next, filled(32, 1))) {
      slots.add(h.slot());
    }
    assertEquals(List.of(0L), slots, "anchor = first block → only its header");
  }
}
