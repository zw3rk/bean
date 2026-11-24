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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * E14 (a): a peer that learns of an announcing block from ChainSync can ask for its EB before the
 * producer's commit callback has stored it. The fetch server waits a bounded grace for a point at or
 * after the newest held EB; an old unknown point is still answered (skipped) at once.
 */
// SEPARATE_THREAD: MuxChannel.receiveItem() waits uninterruptibly, so the default same-thread
// timeout (an interrupt) cannot break a stuck read. Every read below is also bounded explicitly.
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class DemoLeiosFetchMissGraceTest {

  /** Upper bound for any single wait for a reply; generous against the 50 ms grace. */
  private static final long REPLY_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(20);

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  private static DemoLeiosFetch.Block eb(int seed) {
    return new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(h(seed), 3)));
  }

  /** Request {@code asked} then {@code sentinel}; returns the elapsed nanos to the first reply. */
  private static long timeToFirstReply(
      LeiosRelayStore store, DemoPoint asked, DemoPoint sentinel, Runnable concurrently)
      throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel responder = muxes.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      Thread.ofVirtual()
          .start(() -> new DemoLeiosFetchServer(responder, store).serve(running::get));
      MuxChannel fetch = muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      long t0 = System.nanoTime();
      fetch.send(new DemoLeiosFetch.BlockRequest(asked).encode());
      fetch.send(new DemoLeiosFetch.BlockRequest(sentinel).encode());
      if (concurrently != null) {
        concurrently.run();
      }
      assertInstanceOf(
          DemoLeiosFetch.Block.class,
          DemoLeiosFetch.decode(fetch.receiveItem(REPLY_TIMEOUT_NANOS)));
      return System.nanoTime() - t0;
    } finally {
      running.set(false);
    }
  }

  @Test
  void aRequestRacingTheCommitIsServed() throws Exception {
    DemoLeiosFetch.Block older = eb(1);
    DemoLeiosFetch.Block fresh = eb(9);
    DemoPoint oldPoint = new DemoPoint(100L, older.computeEbHash());
    DemoPoint freshPoint = new DemoPoint(111L, fresh.computeEbHash());
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(oldPoint, older);

    // The fresh EB is published 15 ms after the request arrived, inside the grace. The first
    // reply must therefore BE the fresh body (the request was held, not skipped).
    AtomicBoolean running = new AtomicBoolean(true);
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      MuxChannel responder = muxes.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      Thread.ofVirtual()
          .start(() -> new DemoLeiosFetchServer(responder, store).serve(running::get));
      MuxChannel fetch = muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      fetch.send(new DemoLeiosFetch.BlockRequest(freshPoint).encode());
      Thread.sleep(15);
      store.putEb(freshPoint, fresh);
      DemoLeiosFetch.Block got =
          assertInstanceOf(
              DemoLeiosFetch.Block.class,
              DemoLeiosFetch.decode(fetch.receiveItem(REPLY_TIMEOUT_NANOS)));
      assertTrue(java.util.Arrays.equals(fresh.computeEbHash(), got.computeEbHash()));
    } finally {
      running.set(false);
    }
  }

  @Test
  void anOldUnknownPointStillGetsTheImmediateSkip() throws Exception {
    DemoLeiosFetch.Block newer = eb(5);
    DemoPoint newerPoint = new DemoPoint(200L, newer.computeEbHash());
    DemoPoint unknownOld = new DemoPoint(150L, h(0x70));
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(newerPoint, newer);

    long nanos = timeToFirstReply(store, unknownOld, newerPoint, null);

    assertTrue(
        nanos < DemoLeiosFetchServer.MISS_GRACE_NANOS,
        "an old miss must not wait the grace, took " + nanos / 1_000_000 + " ms");
  }

  @Test
  void aMissAtTheTipWaitsTheBoundAndNoLonger() throws Exception {
    DemoLeiosFetch.Block newer = eb(5);
    DemoPoint newerPoint = new DemoPoint(200L, newer.computeEbHash());
    DemoPoint neverArrives = new DemoPoint(300L, h(0x71));
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(newerPoint, newer);

    long nanos = timeToFirstReply(store, neverArrives, newerPoint, null);

    assertTrue(
        nanos >= DemoLeiosFetchServer.MISS_GRACE_NANOS,
        "the tip-side miss is held for the grace, took " + nanos / 1_000_000 + " ms");
    assertTrue(
        nanos < DemoLeiosFetchServer.MISS_GRACE_NANOS + TimeUnit.SECONDS.toNanos(2),
        "the wait is bounded, took " + nanos / 1_000_000 + " ms");
  }
}
