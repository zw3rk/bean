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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression (N-BFPRE, adversarial review 2026-09-21) — <b>a ~70-byte {@code MsgRequestRange} bought
 * thousands of full block-body reads before the responder decided to answer {@code MsgNoBlocks}</b>.
 *
 * <p>{@code preflight} walked up to {@code maxRangeBlocks} (4096) {@code nextHeader} <em>and</em>
 * {@code peekBlock} calls, or 8 MiB of bodies, and only then classified the range. {@code peekBlock}
 * has no production override — {@code ChainReader}'s default delegates to {@code block(point)} — so
 * every one of those was a full body materialisation from the store. Unauthenticated, unthrottled,
 * and the answer to an over-cap range is {@code MsgNoBlocks} anyway: the work was pure amplification.
 *
 * <p>Two things close it. The <b>count</b> cap is now decided from headers alone, so an over-cap
 * range costs zero body reads no matter how the reader implements {@code peekBlock}. The <b>byte</b>
 * budget then runs over {@link ChainReader#blockSize}, an index probe a store-backed reader answers
 * from its heap index (the settled store already carries {@code bodyLen} per entry) — so an in-cap
 * range is sized without reading a single body twice.
 *
 * <p>The readers below deliberately do <b>not</b> override {@code peekBlock}: that is the production
 * shape, and overriding it in a test would hide exactly the fall-through this finding is about.
 */
final class Regression_n_bfpre_preflight_is_index_only {

  /** Well past the 4096-block responder cap, so an unbounded walk is unmistakable. */
  private static final int CHAIN_LENGTH = 6_000;

  private static final int BODY_BYTES = 512;

  /**
   * A chain reader in the production shape as it is TODAY: {@code block} materialises a body,
   * {@code peekBlock} is left at the interface default (so it IS {@code block}), and {@code
   * blockSize} is left at the interface default too (so it is {@code peekBlock}, so it is {@code
   * block}). Every materialisation is counted.
   */
  private static class PlainChain implements ChainReader {
    final List<Point> points = new ArrayList<>();
    final List<byte[]> bodies = new ArrayList<>();
    int bodyReads;
    int sizeProbes;
    int headerReads;

    PlainChain(int n, int bodyBytes) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        hash[30] = (byte) (i >>> 8);
        points.add(Point.at(10L * i, hash));
        bodies.add(new byte[bodyBytes]);
      }
    }

    Point point(int i) {
      return points.get(i);
    }

    @Override
    public Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return candidates.stream().filter(points::contains).reduce((first, second) -> second);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      headerReads++;
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      int next = idx + 1;
      if (idx < -1 || next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), new byte[] {(byte) next}));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      bodyReads++;
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(bodies.get(idx));
    }
  }

  /** The same chain with the N-BFPRE index probe wired, as a store-backed reader must. */
  private static class IndexedChain extends PlainChain {
    IndexedChain(int n, int bodyBytes) {
      super(n, bodyBytes);
    }

    @Override
    public OptionalLong blockSize(Point point) {
      sizeProbes++;
      int idx = points.indexOf(point);
      return idx < 0 ? OptionalLong.empty() : OptionalLong.of(bodies.get(idx).length);
    }
  }

  private static BlockFetchServer serverOver(ChainReader reader, int maxBlocks, long maxBytes) {
    return new BlockFetchServer(
        null, reader, "n-bfpre", ProtocolViolationLog.shared(), maxBlocks, maxBytes);
  }

  /**
   * <b>−</b> The headline: an over-cap range is refused with <b>zero</b> body reads. Before the fix
   * the same ~70-byte request drove {@code maxRangeBlocks} full body materialisations through the
   * default {@code peekBlock}.
   */
  @Test
  @DisplayName("N-BFPRE: an over-cap range is refused from headers alone, with no body read")
  void anOverCapRangeCostsNoBodyReads() {
    IndexedChain chain = new IndexedChain(CHAIN_LENGTH, BODY_BYTES);
    BlockFetchServer server = serverOver(chain, 4096, 8L << 20);

    var outcome =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(0), chain.point(5_999)));

    assertTrue(
        outcome instanceof BlockFetchServer.RangePreflight.CapExceeded,
        "a 6000-block range over a 4096-block cap is CapExceeded");
    assertEquals(
        0, chain.bodyReads, "the count cap must be decided from headers alone — no body read");
    assertEquals(0, chain.sizeProbes, "not even an index probe is needed to refuse on count");
    assertTrue(
        chain.headerReads <= 4096,
        "the header walk must stop at the responder cap, not run to tip; it did "
            + chain.headerReads);
  }

  /**
   * <b>−</b> The same request against a reader with no index probe: still zero body reads, because
   * the count decision never consults a body. This is the production shape today — {@code
   * peekBlock} unoverridden — and the one that made the finding reachable.
   */
  @Test
  @DisplayName("N-BFPRE: zero body reads even when the reader has no index probe at all")
  void anOverCapRangeCostsNoBodyReadsWithoutAnIndexProbe() {
    PlainChain chain = new PlainChain(CHAIN_LENGTH, BODY_BYTES);
    BlockFetchServer server = serverOver(chain, 4096, 8L << 20);

    var outcome =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(0), chain.point(5_999)));

    assertTrue(outcome instanceof BlockFetchServer.RangePreflight.CapExceeded);
    assertEquals(
        0,
        chain.bodyReads,
        "an unindexed reader must still pay nothing for an over-cap range — the walk is headers"
            + " only");
  }

  /**
   * <b>−</b> An in-cap range that busts the byte budget is sized by index probes, not by body
   * reads. This is the second half of the amplification: the old walk read every body to add up its
   * length and then answered {@code MsgNoBlocks}.
   */
  @Test
  @DisplayName("N-BFPRE: the byte budget is evaluated by index probe, not by reading bodies")
  void theByteBudgetIsEvaluatedByIndexProbe() {
    IndexedChain chain = new IndexedChain(CHAIN_LENGTH, BODY_BYTES);
    // 100 blocks of 512 B = 51 200 B against a 4 096 B budget: in the count cap, over the bytes.
    BlockFetchServer server = serverOver(chain, 4096, 4096);

    var outcome =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(0), chain.point(99)));

    assertTrue(
        outcome instanceof BlockFetchServer.RangePreflight.CapExceeded,
        "a range over the byte budget is CapExceeded");
    assertEquals(0, chain.bodyReads, "the byte budget must be sized from the index, not from bodies");
    assertTrue(chain.sizeProbes > 0, "it must actually have probed sizes — not passed vacuously");
    assertTrue(
        chain.sizeProbes <= 100,
        "the probe stops as soon as the budget is exceeded; it did " + chain.sizeProbes);
  }

  /**
   * <b>+</b> A servable range still preflights to exactly its inclusive points, and still costs no
   * body read in preflight — the bodies are read once, by {@code serveRange}, on the wire path.
   */
  @Test
  @DisplayName("N-BFPRE: a servable in-cap range is unchanged and still reads no body in preflight")
  void aServableRangeIsUnchanged() {
    IndexedChain chain = new IndexedChain(CHAIN_LENGTH, BODY_BYTES);
    BlockFetchServer server = serverOver(chain, 4096, 8L << 20);

    var outcome =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(10), chain.point(19)));

    assertTrue(outcome instanceof BlockFetchServer.RangePreflight.Serve, "the range is servable");
    assertEquals(
        10,
        ((BlockFetchServer.RangePreflight.Serve) outcome).points().size(),
        "inclusive range [10,19] preflights to ten points");
    assertEquals(
        10, chain.sizeProbes, "each point is sized exactly once, by index probe");
    assertEquals(0, chain.bodyReads, "preflight reads no body at all");
  }

  /**
   * <b>+</b> A missing interior body is still a {@code NotOnChain} classification — the index probe
   * reports absence exactly as the body read did.
   */
  @Test
  @DisplayName("N-BFPRE: a hole in the range is still NotOnChain")
  void aMissingBodyIsStillNotOnChain() {
    IndexedChain chain =
        new IndexedChain(CHAIN_LENGTH, BODY_BYTES) {
          @Override
          public OptionalLong blockSize(Point point) {
            sizeProbes++;
            return point.equals(point(15)) ? OptionalLong.empty() : OptionalLong.of(BODY_BYTES);
          }
        };
    BlockFetchServer server = serverOver(chain, 4096, 8L << 20);

    var outcome =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(10), chain.point(19)));

    assertTrue(
        outcome instanceof BlockFetchServer.RangePreflight.NotOnChain,
        "a range with a body we do not hold is not servable");
  }
}
