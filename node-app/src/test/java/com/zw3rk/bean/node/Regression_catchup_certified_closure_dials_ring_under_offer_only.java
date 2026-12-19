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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.demo.ClosureFetchOutcome;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for the 2026-12-12 darwin-2 Leios wedge. The producer ran with {@code
 * -Dcardano.bean.leios.closure.offerOnly=true} and the offer intake armed. It was down from
 * 22:38:23Z to 22:53:36Z. EB 5c7b133246fc was announced at slot 859114 in that gap and certified
 * at slot 859135. After every boot the forward judge HELD (CN55) the certifying block and started
 * a background fetch, and every fetch was {@code PREFETCH MISS ... elapsedMs=0}, ok=0, forever.
 *
 * <p>The cause: the judge's fetch went through the closure prefetch pool's announce-time dial,
 * {@code FoldSinkStage}'s {@code targetDial}, whose {@link LeiosClosureSources#sweep} under
 * offer-only dials only peers that offered the EB. Offers for an EB announced while the node was
 * down went to a connection that did not exist, and are never sent again. So the sweep returned a
 * miss without opening a socket, and the chain never advanced.
 *
 * <p>The fix: a fetch for an EB a chain block certifies goes through the certified dial ({@link
 * LeiosClosureSources#sweepCertified}): offerers first, then the configured ring, by point.
 * Fail-closed is unchanged: the block stays HELD until the closure is held.
 *
 * <p>The composition is the production one: {@link FoldSinkStage#closureDial} for both dials,
 * {@link FoldSinkStage#closurePrefetchPool}, and the forward judge {@link BranchClosures}. Only the
 * per-source wire fetch is scripted.
 */
final class Regression_catchup_certified_closure_dials_ring_under_offer_only {

  private static final long ANNOUNCE_SLOT = 859114;
  private static final long CERTIFY_SLOT = 859135;
  private static final byte[] EB = filled(32, 0x5c);
  private static final byte[] TIP_HASH = filled(32, 0x41);
  private static final byte[] CERTIFIER_HASH = filled(32, 0x42);

  private static final LedgerPoint TIP = new LedgerPoint(ANNOUNCE_SLOT, TIP_HASH);
  private static final List<BlockValidator.BranchBlock> CHUNK =
      List.of(
          new BlockValidator.BranchBlock(
              CERTIFY_SLOT,
              CERTIFIER_HASH,
              new ConwayBlockBody(List.of()),
              new BranchClosures.Link(null, true, true)));

  private String priorOfferOnly;

  /** What the closure store holds: set by a source that serves the EB. */
  private final AtomicReference<List<byte[]>> held = new AtomicReference<>();

  private final List<String> dialed = new CopyOnWriteArrayList<>();

  private final EbFoldingBlockSink.ClosureResolver store =
      (slot, ebHash) ->
          slot == ANNOUNCE_SLOT && Arrays.equals(ebHash, EB)
              ? Optional.ofNullable(held.get())
              : Optional.empty();

  @BeforeEach
  void armOfferOnly() {
    priorOfferOnly = System.getProperty(LeiosClosureSources.OFFER_ONLY_PROPERTY);
    System.setProperty(LeiosClosureSources.OFFER_ONLY_PROPERTY, "true");
  }

  @AfterEach
  void restoreOfferOnly() {
    if (priorOfferOnly == null) {
      System.clearProperty(LeiosClosureSources.OFFER_ONLY_PROPERTY);
    } else {
      System.setProperty(LeiosClosureSources.OFFER_ONLY_PROPERTY, priorOfferOnly);
    }
  }

  private static LeiosClosureSource src(int i) {
    return new LeiosClosureSource("s" + i + ".example", 3001, 164);
  }

  /** The production dial pair and pool over a ring of 3, where {@code servers} hold the EB. */
  private LeiosClosurePrefetchPool pool(LeiosOfferBook book, Set<String> servers) {
    LeiosClosureSources ring = LeiosClosureSources.of(src(0), List.of(src(1), src(2)));
    AtomicReference<LeiosRelayStore> storeRef = new AtomicReference<>(new LeiosRelayStore());
    java.util.function.Function<LeiosRelayStore, LeiosClosureSources.OutcomeSourceFetcher> fetchAt =
        relayStore ->
            (source, point, replyTimeoutNanos) -> {
              dialed.add(source.host());
              if (servers.contains(source.host())) {
                held.set(List.of(new byte[] {(byte) 0x80}));
                return ClosureFetchOutcome.SERVED;
              }
              return ClosureFetchOutcome.EB_ABSENT;
            };
    EbFoldingBlockSink.ClosureFetcher targetDial =
        FoldSinkStage.closureDial(
            ring, storeRef, fetchAt, LeiosClosureSources.AttemptObserver.NONE, book, false);
    EbFoldingBlockSink.ClosureFetcher certifiedDial =
        FoldSinkStage.closureDial(
            ring, storeRef, fetchAt, LeiosClosureSources.AttemptObserver.NONE, book, true);
    return FoldSinkStage.closurePrefetchPool(
        targetDial::fetch, certifiedDial::fetch, store, null, "s0.example:3001");
  }

  /** The forward judge over our tip, which announced {@link #EB}, fetching through {@code pool}. */
  private BranchClosures judge(LeiosClosurePrefetchPool pool) {
    return new BranchClosures(
        store,
        hash ->
            Arrays.equals(hash, TIP_HASH)
                ? Optional.of(new EbFoldingBlockSink.Announced(ANNOUNCE_SLOT, EB))
                : Optional.empty(),
        null,
        pool);
  }

  /** Wait until every started prefetch has finished. */
  private static void awaitIdle(LeiosClosurePrefetchPool pool, long expectedDone)
      throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (pool.succeeded() + pool.failed() + pool.skippedAtBound() < expectedDone
        && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
  }

  @Test
  @Timeout(30)
  void theAnnounceTimeDialOfAnUnofferedEbIsAZeroSocketMiss() throws Exception {
    // The incident signature: the judge used to schedule through this announce-time path.
    try (LeiosClosurePrefetchPool pool = pool(new LeiosOfferBook(), Set.of("s1.example"))) {
      pool.schedule(ANNOUNCE_SLOT, EB);
      awaitIdle(pool, 1);

      assertEquals(1, pool.failed(), pool.statusLine());
      assertEquals(0, pool.succeeded(), pool.statusLine());
      assertTrue(dialed.isEmpty(), "offer-only with no offer dials nothing: " + dialed);
      assertEquals(null, held.get());
    }
  }

  @Test
  @Timeout(30)
  void theForwardJudgeFetchesAnUnofferedCertifiedEbFromTheRingAndThenJudgesTheBlock()
      throws Exception {
    try (LeiosClosurePrefetchPool pool = pool(new LeiosOfferBook(), Set.of("s1.example"))) {
      BranchClosures judge = judge(pool);

      assertEquals(
          0, judge.forwardJudgeable(TIP, CHUNK, null), "CN55: held while the closure is missing");
      awaitIdle(pool, 1);

      assertEquals(List.of("s0.example", "s1.example"), dialed, "the ring, until one serves");
      assertEquals(1, pool.succeeded(), pool.statusLine());
      assertEquals(
          1, judge.forwardJudgeable(TIP, CHUNK, null), "the closure landed: the block is judged");
    }
  }

  @Test
  @Timeout(30)
  void aCertifiedEbNoPeerServesStaysHeld() throws Exception {
    try (LeiosClosurePrefetchPool pool = pool(new LeiosOfferBook(), Set.of())) {
      BranchClosures judge = judge(pool);

      assertEquals(0, judge.forwardJudgeable(TIP, CHUNK, null));
      awaitIdle(pool, 1);

      assertEquals(3, dialed.size(), "every ring member was asked: " + dialed);
      assertEquals(
          0, judge.forwardJudgeable(TIP, CHUNK, null), "fail-closed: never judged without it");
    }
  }

  @Test
  @Timeout(30)
  void anOfferingPeerIsAskedFirst() throws Exception {
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(
        new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(ANNOUNCE_SLOT, EB), src(2));
    try (LeiosClosurePrefetchPool pool = pool(book, Set.of("s2.example"))) {
      judge(pool).forwardJudgeable(TIP, CHUNK, null);
      awaitIdle(pool, 1);

      assertEquals(List.of("s2.example"), dialed);
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
