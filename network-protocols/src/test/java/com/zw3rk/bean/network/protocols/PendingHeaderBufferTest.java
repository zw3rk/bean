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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The opportunistic-announce fast path (#169 / Lat-1). Positive and negative coverage of the
 * lock-free single-slot buffer: it serves the just-forged header ONLY to a cursor that its parent
 * hash names (so a peer at any other point falls through), answers the block by point, defends its
 * bytes, and retracts a reorged-away entry.
 */
final class PendingHeaderBufferTest {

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

  /** Positive: a forged block extending parent P is served to a cursor AT P (matched by hash). */
  @Test
  void servesTheForgedHeaderToACursorAtItsParent() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] parent = hash(10);
    byte[] forged = hash(11);
    byte[] header = bytes(100, 40);
    byte[] block = bytes(200, 80);
    buf.publish(parent, 1100L, forged, header, block);

    Optional<ServedHeader> served = buf.headerAfter(Point.at(1000L, parent));
    assertTrue(served.isPresent(), "a cursor at the forged block's parent is served the header");
    assertArrayEquals(forged, served.get().point().hash(), "the served point is the forged block");
    assertArrayEquals(header, served.get().header(), "the served header bytes are verbatim");
    assertArrayEquals(
        block, buf.blockAt(Point.at(1100L, forged)).orElseThrow(), "the block is answerable");
  }

  /** Positive: a genesis-successor forge (null parent) is served to the ORIGIN cursor. */
  @Test
  void servesAGenesisSuccessorToOrigin() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] forged = hash(0);
    buf.publish(null, 0L, forged, bytes(1, 20), bytes(2, 30));
    assertTrue(
        buf.headerAfter(Point.ORIGIN).isPresent(), "a genesis-successor forge is served to origin");
  }

  /** Negative: a cursor that the forged block does not extend gets nothing (falls through). */
  @Test
  void doesNotServeACursorThatIsNotTheParent() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    buf.publish(hash(10), 1100L, hash(11), bytes(100, 40), bytes(200, 80));
    assertTrue(
        buf.headerAfter(Point.at(900L, hash(9))).isEmpty(),
        "a cursor before the forged block's parent is not served (it must catch up via the"
            + " ChainDB)");
    assertTrue(
        buf.headerAfter(Point.at(1100L, hash(11))).isEmpty(),
        "a cursor already AT the forged block is not re-served (no announce loop)");
    assertTrue(
        buf.headerAfter(Point.ORIGIN).isEmpty(), "a non-genesis forge is not served to origin");
  }

  /** Negative: an empty buffer serves nothing. */
  @Test
  void emptyBufferServesNothing() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    assertTrue(buf.headerAfter(Point.ORIGIN).isEmpty());
    assertTrue(buf.headerAfter(Point.at(1L, hash(1))).isEmpty());
    assertTrue(buf.blockAt(Point.at(1L, hash(1))).isEmpty());
    assertTrue(buf.pendingPoint().isEmpty());
  }

  /** The block is only answered for the EXACT forged point, never a different one. */
  @Test
  void blockIsAnsweredOnlyForTheForgedPoint() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    buf.publish(hash(10), 1100L, hash(11), bytes(100, 40), bytes(200, 80));
    assertTrue(buf.blockAt(Point.at(1100L, hash(12))).isEmpty(), "wrong hash ⇒ no block");
    assertTrue(buf.blockAt(Point.at(999L, hash(11))).isEmpty(), "wrong slot ⇒ no block");
  }

  /** Publishing a newer forge supersedes the older single-slot entry. */
  @Test
  void latestForgeSupersedes() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    buf.publish(hash(10), 1100L, hash(11), bytes(100, 40), bytes(200, 80));
    buf.publish(hash(11), 1200L, hash(12), bytes(101, 40), bytes(201, 80));
    assertTrue(
        buf.headerAfter(Point.at(1000L, hash(10))).isEmpty(),
        "the superseded entry (parent 10) is gone");
    assertTrue(
        buf.headerAfter(Point.at(1100L, hash(11))).isPresent(),
        "the latest entry (parent 11) is served");
  }

  /** Retract drops an entry the chain no longer holds; keeps one it still holds. */
  @Test
  void retractIfAbsentDropsAReorgedAwayEntry() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] forged = hash(11);
    buf.publish(hash(10), 1100L, forged, bytes(100, 40), bytes(200, 80));

    // Still on chain ⇒ retained.
    buf.retractIfAbsent(h -> false);
    assertTrue(buf.headerAfter(Point.at(1000L, hash(10))).isPresent(), "a live entry is kept");

    // No longer on chain ⇒ dropped, so it can never be re-served after a reorg.
    buf.retractIfAbsent(h -> true);
    assertFalse(
        buf.headerAfter(Point.at(1000L, hash(10))).isPresent(),
        "a reorged-away entry is retracted (no re-serve livelock)");
    assertTrue(buf.pendingPoint().isEmpty());
  }

  /** Publish defensively copies its inputs; a later mutation of the caller's arrays is not seen. */
  @Test
  void publishDefensivelyCopies() {
    PendingHeaderBuffer buf = new PendingHeaderBuffer();
    byte[] parent = hash(10);
    byte[] forged = hash(11);
    byte[] header = bytes(100, 40);
    byte[] block = bytes(200, 80);
    buf.publish(parent, 1100L, forged, header, block);
    byte[] headerSnapshot = header.clone();
    byte[] blockSnapshot = block.clone();
    java.util.Arrays.fill(header, (byte) 0);
    java.util.Arrays.fill(block, (byte) 0);
    java.util.Arrays.fill(forged, (byte) 0);
    assertArrayEquals(
        headerSnapshot,
        buf.headerAfter(Point.at(1000L, parent)).orElseThrow().header(),
        "the buffered header is insulated from a later caller mutation");
    assertArrayEquals(
        blockSnapshot,
        buf.blockAt(Point.at(1100L, hash(11))).orElseThrow(),
        "the buffered block is insulated from a later caller mutation");
  }
}
