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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The standing link's offer worker keeps the failure policy its work had inline on the node-wide
 * {@code leios-eb-fetch} thread ({@link LeiosEbFollower#standingOfferWorker}): a RuntimeException
 * ends this connection (WS81 count + mux close), an Error halts the node. And closing the worker
 * ends a fetch in progress instead of waiting out its join bound.
 */
final class LeiosNotifyOfferWorkerPolicyTest {

  private static LeiosClosurePuller idlePuller(LeiosRelayStore store) {
    return new LeiosClosurePuller(
        (point, timeout) -> false, store, () -> true, 60_000, new long[] {60_000}, 1);
  }

  private static LeiosNotifyOfferWorker.Task task(long slot, Runnable work) {
    return new LeiosNotifyOfferWorker.Task(new DemoPoint(slot, new byte[32]), false, work);
  }

  @Test
  @Timeout(30)
  @DisplayName("an Error on the standing offer worker halts the node (NodeFatal.HANDLER)")
  void errorHaltsTheNode() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    LinkedBlockingQueue<Integer> halts = new LinkedBlockingQueue<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback();
        LeiosClosurePuller puller = idlePuller(store)) {
      LeiosNotifyOfferWorker worker =
          LeiosEbFollower.standingOfferWorker(puller, store, "peer.test:3001", link.client, null);
      assertSame(NodeFatal.HANDLER, worker.uncaughtHandler());
      worker.submit(
          task(
              1,
              () -> {
                throw new AssertionError("an Error inside the offer fetch");
              }));
      assertEquals(NodeFatal.EXIT_CODE, halts.poll(10, TimeUnit.SECONDS));
      worker.close();
    } finally {
      NodeFatal.arm(previous);
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("a body that fails its check ends THIS connection: WS81 count, then mux close")
  void rejectedBodyEndsTheConnection() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    long before = PeerThreadFailures.shared().failures(LeiosEbFollower.EB_BODY_CHECK_ROLE);
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback();
        LeiosClosurePuller puller = idlePuller(store)) {
      LeiosNotifyOfferWorker worker =
          LeiosEbFollower.standingOfferWorker(puller, store, "peer.test:3001", link.client, null);
      worker.submit(
          task(
              1,
              () -> {
                throw new LeiosEbFollower.EbBodyRejected(
                    "test: a malformed body", new IllegalStateException("decode"));
              }));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!link.client.isClosed() && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertTrue(link.client.isClosed(), "the connection ended");
      assertEquals(
          before + 1, PeerThreadFailures.shared().failures(LeiosEbFollower.EB_BODY_CHECK_ROLE));
      worker.close();
    }
  }

  /** How long {@link LeiosNotifyOfferWorker#close()} takes with a task blocked in a fetch. */
  private static long closeMillisDuringFetch(boolean releaseClosesMux) throws Exception {
    try (LeiosNotifyLoopback link = new LeiosNotifyLoopback()) {
      MuxChannel fetch = link.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      link.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID); // never answers
      CountDownLatch inFetch = new CountDownLatch(1);
      LeiosNotifyOfferWorker worker =
          new LeiosNotifyOfferWorker(
              "test-offer-worker",
              4,
              (point, closureOffer) -> {},
              failed -> {},
              null,
              (t, e) -> {},
              releaseClosesMux ? link.client::close : () -> {});
      worker.submit(
          task(
              1,
              () -> {
                inFetch.countDown();
                try {
                  fetch.receiveItem(TimeUnit.SECONDS.toNanos(10)); // a timed reply wait
                } catch (MuxException released) {
                  // closed under it
                }
              }));
      assertTrue(inFetch.await(5, TimeUnit.SECONDS));
      Thread.sleep(50);
      long start = System.nanoTime();
      worker.close();
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("close releases a fetch in progress; without the release it waits its join bound")
  void closeReleasesAFetchInProgress() throws Exception {
    long released = closeMillisDuringFetch(true);
    assertTrue(released < 500, "close took " + released + " ms");
    // (-) control: an interrupt does not end a timed MuxChannel receive.
    long unreleased = closeMillisDuringFetch(false);
    assertTrue(unreleased >= 900, "close took " + unreleased + " ms");
  }

  @Test
  @Timeout(30)
  @DisplayName("spill (queue full) and left (worker stopped) are counted apart")
  void spillAndLeftAreCountedApart() throws Exception {
    LeiosNotifyPipelineStats stats = new LeiosNotifyPipelineStats();
    LeiosNotifyPipelineStats.Link counters = stats.connect("standing:counts");
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch started = new CountDownLatch(1);
    LeiosNotifyOfferWorker worker =
        new LeiosNotifyOfferWorker(
            "test-offer-worker",
            1,
            (point, closureOffer) -> {},
            failed -> {},
            counters,
            (t, e) -> {},
            release::countDown);
    worker.submit(
        task(
            0,
            () -> {
              started.countDown();
              try {
                release.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }));
    assertTrue(started.await(5, TimeUnit.SECONDS));
    assertTrue(worker.submit(task(1, () -> {}))); // fills the queue of one
    assertFalse(worker.submit(task(2, () -> {}))); // full: back-pressure
    worker.close(); // task 1 still queued: left
    assertFalse(worker.submit(task(3, () -> {}))); // after stop: left
    assertEquals(1, counters.offersSpilled());
    assertEquals(2, counters.offersLeft());
    String line = stats.report();
    assertTrue(line.contains("spill=1 left=2"), line);
  }
}
