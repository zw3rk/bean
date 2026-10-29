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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.leios.PhaseMarks;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Live 2026-10-29T03:33Z (Leios producer): the forge's EB commit waited 8.157 s for the demo
 * store's monitor ({@code demoEbMonitor}) and the forge loop leapt 7 slots. The monitor was held
 * across the {@code EbTxSlotObserver} callback of a peer-fetched closure deposit, which fsyncs the
 * closure to the 14 GB eb-txs sidecar. The forged block must never wait for that disk write.
 *
 * <p>The holder is simulated by an observer that parks on a latch; no real-time sleeps.
 */
final class LeiosRelayStoreObserverOffMonitorTest {

  /** Generous bound for work that must not wait; the red failure mode is "never returns". */
  private static final long BOUND_SECONDS = 5;

  private static DemoLeiosFetch.Block ebOf(byte[] tx) {
    return new DemoLeiosFetch.Block(
        List.of(new DemoLeiosFetch.TxRef(Blake2b.hash256(tx), tx.length)));
  }

  /** A peer closure deposit sits inside the durable observer; the forge's putEb must not wait. */
  @Test
  void aSlowDurableObserverDoesNotBlockTheForgeEbMirror() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    CountDownLatch inObserver = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    store.setEbTxObserver(
        (slot, ebHash, txs) -> {
          inObserver.countDown();
          try {
            release.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    byte[] peerTx = new byte[64];
    DemoLeiosFetch.Block peerEb = ebOf(peerTx);
    DemoPoint peerPoint = new DemoPoint(100, peerEb.computeEbHash());
    byte[] forgedTx = new byte[65];
    DemoLeiosFetch.Block forgedEb = ebOf(forgedTx);
    DemoPoint forgedPoint = new DemoPoint(101, forgedEb.computeEbHash());

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      store.putEb(peerPoint, peerEb);
      Future<?> holder = pool.submit(() -> store.putTxs(peerPoint, List.of(peerTx)));
      assertTrue(inObserver.await(BOUND_SECONDS, TimeUnit.SECONDS), "holder reached the observer");

      Future<?> forge = pool.submit(() -> store.putEb(forgedPoint, forgedEb, PhaseMarks.NONE));
      try {
        forge.get(BOUND_SECONDS, TimeUnit.SECONDS); // red: TimeoutException, the monitor is held
      } finally {
        release.countDown();
      }
      holder.get(BOUND_SECONDS, TimeUnit.SECONDS);
      assertTrue(store.hasTxs(peerPoint));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  /**
   * An {@link Error} from an off-thread observer (OOM, VirtualMachineError) must reach the runner
   * thread's uncaught-exception handler (NodeFatal.HANDLER in production), not be logged and
   * swallowed; a RuntimeException is contained and logged.
   */
  @Test
  void anErrorFromAnOffThreadObserverReachesTheThreadHandler() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    java.util.concurrent.atomic.AtomicReference<Throwable> handled =
        new java.util.concurrent.atomic.AtomicReference<>();
    CountDownLatch handlerRan = new CountDownLatch(1);
    ExecutorService runner =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform()
                .daemon(true)
                .uncaughtExceptionHandler(
                    (t, e) -> {
                      handled.set(e);
                      handlerRan.countDown();
                    })
                .factory());
    byte[] tx = new byte[67];
    DemoLeiosFetch.Block eb = ebOf(tx);
    DemoPoint point = new DemoPoint(103, eb.computeEbHash());
    try {
      store.setEbTxObserver(
          (slot, ebHash, txs) -> {
            throw new IllegalStateException("contained");
          });
      store.putEb(point, eb);
      store.putTxs(point, List.of(tx), PhaseMarks.NONE, runner);
      assertTrue(
          handlerRan.getCount() == 1, "a RuntimeException must not reach the thread handler");

      DemoLeiosFetch.Block eb2 = ebOf(new byte[68]);
      DemoPoint point2 = new DemoPoint(104, eb2.computeEbHash());
      Error vmError = new OutOfMemoryError("simulated");
      store.setEbTxObserver(
          (slot, ebHash, txs) -> {
            throw vmError;
          });
      store.putEb(point2, eb2);
      store.putTxs(point2, List.of(new byte[68]), PhaseMarks.NONE, runner);
      assertTrue(handlerRan.await(BOUND_SECONDS, TimeUnit.SECONDS), "the handler saw the Error");
      assertEquals(vmError, handled.get());
    } finally {
      runner.shutdownNow();
    }
  }

  /**
   * The forge's own closure mirror hands its durable observation to an executor: the append returns
   * while the observer is still parked, and the observation still happens once released.
   */
  @Test
  void theForgeClosureMirrorDoesNotWaitForItsOwnObserver() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    CountDownLatch inObserver = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch observed = new CountDownLatch(1);
    store.setEbTxObserver(
        (slot, ebHash, txs) -> {
          inObserver.countDown();
          try {
            release.await(30, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          observed.countDown();
        });
    byte[] tx = new byte[66];
    DemoLeiosFetch.Block eb = ebOf(tx);
    DemoPoint point = new DemoPoint(102, eb.computeEbHash());
    ExecutorService observerThread = Executors.newSingleThreadExecutor();
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      store.putEb(point, eb);
      Future<?> forge =
          caller.submit(() -> store.putTxs(point, List.of(tx), PhaseMarks.NONE, observerThread));
      try {
        forge.get(BOUND_SECONDS, TimeUnit.SECONDS);
        assertTrue(store.hasTxs(point), "the closure is served before the observer finishes");
        assertTrue(inObserver.await(BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, observed.getCount(), "the observer is still parked");
      } finally {
        release.countDown();
      }
      assertTrue(observed.await(BOUND_SECONDS, TimeUnit.SECONDS), "the observation still happens");
    } finally {
      release.countDown();
      caller.shutdownNow();
      observerThread.shutdownNow();
    }
  }
}
