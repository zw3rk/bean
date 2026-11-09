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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD6: the standing link silently dropped a peer body whose hash did not match the offered point
 * (the routine empty-body "not yet" answer), while the no-reply path handed the point to the
 * closure ladder. A mismatching body is not this point's body, so it must reach the ladder the same
 * way; a matching body still does (through the same deferred hand-off) and is stored.
 */
final class Regression_zd6_mismatched_eb_body_reaches_the_ladder {

  private static final long REPLY_NANOS = TimeUnit.SECONDS.toNanos(5);

  /** A peer that answers every body request with the empty-body sentinel. */
  private static final DemoLeiosFetchServer.Store EMPTY_ANSWER =
      new DemoLeiosFetchServer.Store() {
        @Override
        public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
          return Optional.of(new DemoLeiosFetch.Block(List.of()));
        }

        @Override
        public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
          return List.of();
        }
      };

  /** A puller whose first dial (defer 0) is recorded; the dial itself fails. */
  private static final class Recorder {
    final List<DemoPoint> dialed = new CopyOnWriteArrayList<>();
    final CountDownLatch first = new CountDownLatch(1);
    final LeiosClosurePuller puller =
        new LeiosClosurePuller(
            (point, timeout) -> {
              dialed.add(point);
              first.countDown();
              return false;
            },
            new LeiosRelayStore(),
            () -> true,
            0L,
            new long[] {0L},
            1);
  }

  private static Thread serve(LeiosNotifyLoopback loop) {
    return serve(loop, EMPTY_ANSWER);
  }

  private static Thread serve(LeiosNotifyLoopback loop, DemoLeiosFetchServer.Store store) {
    DemoLeiosFetchServer server =
        new DemoLeiosFetchServer(
            loop.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
            store,
            "peer",
            com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared());
    return Thread.ofVirtual().start(() -> server.serve(() -> true));
  }

  private static DemoPoint pointOf(byte[] hash) {
    return new DemoPoint(1_000, hash);
  }

  @Test
  @Timeout(60)
  void mismatchedBodyOnABlockOfferIsHandedToTheLadder() throws Exception {
    DemoPoint offered = pointOf(new byte[32]); // not the empty body's hash
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      serve(loop);
      Recorder rec = new Recorder();
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.OfferTally tally = new LeiosEbFollower.OfferTally();
      LeiosEbFollower.onBlockOffer(
          new DemoLeiosNotify.BlockOffer(offered, 0),
          loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          store,
          REPLY_NANOS,
          REPLY_NANOS,
          rec.puller,
          WireGeneration.W36,
          slot -> Long.MAX_VALUE,
          tally);
      assertTrue(rec.first.await(10, TimeUnit.SECONDS), "the ladder never saw the point");
      assertEquals(offered, rec.dialed.get(0));
      assertEquals(0, tally.ebs, "a body for another hash must not be stored");
      assertTrue(store.block(offered).isEmpty());
    }
  }

  @Test
  @Timeout(60)
  void mismatchedBodyOnABlockTxsOfferIsEscalated() throws Exception {
    DemoPoint offered = pointOf(new byte[32]);
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      serve(loop);
      Recorder rec = new Recorder();
      LeiosEbFollower.onBlockTxsOffer(
          new DemoLeiosNotify.BlockTxsOffer(offered),
          loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          new LeiosRelayStore(),
          REPLY_NANOS,
          REPLY_NANOS,
          rec.puller,
          null,
          WireGeneration.W36,
          slot -> Long.MAX_VALUE,
          new LeiosEbFollower.OfferTally());
      assertTrue(rec.first.await(10, TimeUnit.SECONDS), "the ladder never saw the point");
      assertEquals(offered, rec.dialed.get(0));
    }
  }

  @Test
  @Timeout(60)
  void matchingBodyIsStoredAndStillDeferredToTheLadder() throws Exception {
    // One referenced tx, so the closure is not trivially complete (that case is ZD48).
    DemoLeiosFetch.Block body =
        new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 10)));
    DemoPoint offered = pointOf(body.computeEbHash());
    DemoLeiosFetchServer.Store holds =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
            return Optional.of(body);
          }

          @Override
          public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            return List.of();
          }
        };
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      serve(loop, holds);
      Recorder rec = new Recorder();
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.OfferTally tally = new LeiosEbFollower.OfferTally();
      LeiosEbFollower.onBlockOffer(
          new DemoLeiosNotify.BlockOffer(offered, 0),
          loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          store,
          REPLY_NANOS,
          REPLY_NANOS,
          rec.puller,
          WireGeneration.W36,
          slot -> Long.MAX_VALUE,
          tally);
      assertEquals(1, tally.ebs);
      assertFalse(store.block(offered).isEmpty());
      assertTrue(rec.first.await(10, TimeUnit.SECONDS));
    }
  }
}
