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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import org.junit.jupiter.api.Test;

/**
 * Regression for PERF-13: the opportunistic-announce fast path must serve the just-forged block to
 * BlockFetch <b>without cloning the whole body per hit</b>. At the tip N peers pull the same forged
 * block at the most latency-critical instant; a per-hit full-body clone is N redundant copies on
 * the serve path.
 *
 * <p>{@link PendingHeaderBuffer#blockAtBorrowed} returns the buffer's own array by reference (the
 * documented read-only borrow), so repeated serves of the same forged point yield the <em>same</em>
 * array identity — no allocation per hit. The copying {@link PendingHeaderBuffer#blockAt} (kept for
 * untrusted callers) must still hand back a fresh array each call, and both must be byte-exact with
 * the published bytes (the borrow cuts allocation only, never changes the served bytes).
 *
 * <p>RED against the pre-fix code where the fast path cloned on every hit (the {@code assertSame}
 * on two borrowed serves would fail); GREEN once the serve borrows.
 */
final class Regression_perf13_blockfetch_body_not_cloned {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  @Test
  void borrowedServeDoesNotCloneTheBodyPerHit() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] block = bytes(200, 4096); // a full body — the clone this avoids is not trivial
    buf.publish(hash(10), 1100L, hash(11), bytes(100, 40), block);
    Point forged = Point.at(1100L, hash(11));

    byte[] first = buf.blockAtBorrowed(forged).orElseThrow();
    byte[] second = buf.blockAtBorrowed(forged).orElseThrow();

    // The heart of PERF-13: two BlockFetch hits for the same forged block share ONE array — no
    // per-hit full-body copy on the serve path.
    assertSame(first, second, "the borrow must not allocate a fresh body per BlockFetch hit");
    // Byte-exact preserved: borrowing cuts allocation, never the served bytes (defensive-copied in).
    assertArrayEquals(block, first, "the borrowed body is byte-exact with the published block");
  }

  @Test
  void copyingBlockAtStaysAvailableForUntrustedCallersAndReturnsAFreshArray() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] block = bytes(7, 128);
    buf.publish(hash(10), 1100L, hash(11), bytes(100, 40), block);
    Point forged = Point.at(1100L, hash(11));

    byte[] a = buf.blockAt(forged).orElseThrow();
    byte[] b = buf.blockAt(forged).orElseThrow();
    byte[] borrowed = buf.blockAtBorrowed(forged).orElseThrow();

    assertArrayEquals(block, a, "the copy is byte-exact");
    assertNotSame(a, b, "blockAt keeps its copy-per-call contract for untrusted callers");
    assertNotSame(a, borrowed, "a copy is a distinct array from the borrowed reference");
  }

  @Test
  void borrowedServeIsEmptyForAWrongPointAndAnEmptyBuffer() {
    PendingHeaderBuffer empty = new PendingHeaderBuffer();
    assertTrue(empty.blockAtBorrowed(Point.at(1L, hash(1))).isEmpty(), "empty buffer serves nothing");

    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    buf.publish(hash(10), 1100L, hash(11), bytes(100, 40), bytes(200, 80));
    assertTrue(buf.blockAtBorrowed(Point.at(1100L, hash(12))).isEmpty(), "wrong hash ⇒ no block");
    assertTrue(buf.blockAtBorrowed(Point.at(999L, hash(11))).isEmpty(), "wrong slot ⇒ no block");
  }
}
