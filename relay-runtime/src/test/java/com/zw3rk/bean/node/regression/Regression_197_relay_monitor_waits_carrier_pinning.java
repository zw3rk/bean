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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.relay.RelayBlockPushFeed;
import com.zw3rk.bean.node.relay.RelayTxForwarder;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #197 same-class sweep — the relay JVM's event-driven waits must never block a virtual thread in
 * {@code Object.wait}.
 *
 * <p>The #197 wedge-birth RCA (lode/reports/2026-07-18-197-wedge-birth-rca.md) proved a virtual
 * thread's {@code Object.wait} pins its <b>carrier</b> whenever the JEP 491 preempt-freeze fails
 * (an uncompensated VM-level park); enough simultaneous waiters capture the whole FJP scheduler and
 * every peer freezes at once. The Mempool.awaitChange fix ({@code 6ca149ab4}) removed the
 * producer-side instance; the RCA flagged the relay-side waits as same-class candidates for the
 * residual stalls — all vthread-hot on the fly relays:
 *
 * <ul>
 *   <li>{@link RelayTxForwarder#awaitChange} — the relay's TxProvider poll, held open by the
 *       upstream TxSubmission2 initiator's {@code tx-diffuse} virtual thread in a 200 ms re-check
 *       loop (the EXACT shape of the Mempool wedge birth);
 *   <li>{@link RelayBlockPushFeed#awaitNext} — drained by every relay's push-client virtual thread
 *       ({@code RelayUpstreamClient} spawns them with {@code Thread.ofVirtual});
 *   <li>{@link WindowedChainReader#awaitNextHeader} (via its private {@code awaitTipChange}) —
 *       parked in by every downstream peer's {@code serve-chainsync} virtual thread on the fan-out
 *       relay, the highest-population wait in that JVM.
 * </ul>
 *
 * <p>Each converted wait must park via LockSupport (Condition/sleep) — no {@code Object.wait} frame
 * — while preserving the wake-on-event, timeout and interrupt semantics.
 */
final class Regression_197_relay_monitor_waits_carrier_pinning {

  /** A minimal decodable standalone tx: {@code [body={}, witness={}, true]}. */
  private static final byte[] TINY_TX = {(byte) 0x83, (byte) 0xA0, (byte) 0xA0, (byte) 0xF5};

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static FollowBlock block(int n) {
    return new FollowBlock(
        n,
        100L * n,
        hash(n),
        n == 0 ? new byte[0] : hash(n - 1),
        new byte[] {(byte) (n + 100)},
        new byte[] {(byte) n});
  }

  /**
   * Poll {@code waiter} until it is blocked inside {@code classSuffix.method}, then return that
   * stack. Fails if it never parks there.
   */
  private static StackTraceElement[] awaitParkedIn(Thread waiter, String classSuffix, String method)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Thread.State s = waiter.getState();
      if (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) {
        StackTraceElement[] stack = waiter.getStackTrace();
        for (StackTraceElement e : stack) {
          if (e.getClassName().endsWith(classSuffix) && e.getMethodName().equals(method)) {
            return stack;
          }
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("waiter never parked inside " + classSuffix + "." + method);
  }

  /** The #197 birth primitive: no frame of the parked stack may be {@code Object.wait}. */
  private static void assertNoMonitorWait(StackTraceElement[] stack, String site) {
    for (StackTraceElement e : stack) {
      if (e.getClassName().equals("java.lang.Object") && e.getMethodName().startsWith("wait")) {
        throw new AssertionError(
            site
                + " blocked in Object.wait on a virtual thread — the #197 carrier-pinning"
                + " primitive. Stack:\n"
                + java.util.Arrays.toString(stack));
      }
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: RelayTxForwarder.awaitChange parks via LockSupport and wakes on receive")
  void relayTxForwarderAwaitChange() throws Exception {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    long v0 = forwarder.changeVersion();

    CountDownLatch done = new CountDownLatch(1);
    Thread waiter =
        Thread.ofVirtual()
            .name("test-relay-tx-diffuse")
            .start(
                () -> {
                  forwarder.awaitChange(v0, Duration.ofSeconds(10));
                  done.countDown();
                });
    StackTraceElement[] stack = awaitParkedIn(waiter, ".RelayTxForwarder", "awaitChange");
    assertNoMonitorWait(stack, "RelayTxForwarder.awaitChange");

    forwarder.receive(TINY_TX); // an accepted public tx must release the waiter immediately
    assertTrue(done.await(5, TimeUnit.SECONDS), "waiter released by the receive signal");
    assertTrue(forwarder.buffered() == 1, "the tx was buffered");
  }

  @Test
  @Timeout(30)
  @DisplayName(
      "#197: interrupting a parked RelayTxForwarder waiter returns promptly, flag restored")
  void relayTxForwarderInterrupt() throws Exception {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    long v0 = forwarder.changeVersion();

    CountDownLatch done = new CountDownLatch(1);
    CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
    Thread waiter =
        Thread.ofVirtual()
            .name("test-relay-tx-diffuse-interrupt")
            .start(
                () -> {
                  forwarder.awaitChange(v0, Duration.ofSeconds(30));
                  interrupted.complete(Thread.currentThread().isInterrupted());
                  done.countDown();
                });
    awaitParkedIn(waiter, ".RelayTxForwarder", "awaitChange");
    waiter.interrupt();
    assertTrue(done.await(5, TimeUnit.SECONDS), "interrupt released the waiter promptly");
    assertTrue(interrupted.get(5, TimeUnit.SECONDS), "interrupt flag restored for the caller");
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: RelayBlockPushFeed.awaitNext parks via LockSupport and wakes on offer")
  void relayBlockPushFeedAwaitNext() throws Exception {
    RelayBlockPushFeed feed = new RelayBlockPushFeed();
    long v0 = feed.currentVersion();

    CompletableFuture<Optional<RelayBlockPushFeed.Next>> got = new CompletableFuture<>();
    Thread waiter =
        Thread.ofVirtual()
            .name("test-relay-push-client")
            .start(() -> got.complete(feed.awaitNext(v0, Duration.ofSeconds(10))));
    StackTraceElement[] stack = awaitParkedIn(waiter, ".RelayBlockPushFeed", "awaitNext");
    assertNoMonitorWait(stack, "RelayBlockPushFeed.awaitNext");

    feed.offer(new byte[] {1, 2}, new byte[] {3, 4}); // a fresh forge must release the waiter
    Optional<RelayBlockPushFeed.Next> next = got.get(5, TimeUnit.SECONDS);
    assertTrue(next.isPresent(), "waiter released with the freshly offered block");
    assertTrue(next.get().version() > v0, "the offered version supersedes the cursor");
  }

  @Test
  @Timeout(30)
  @DisplayName("#197: WindowedChainReader.awaitNextHeader parks via LockSupport, wakes on addBlock")
  void windowedChainReaderAwaitTipChange() throws Exception {
    WindowedChainReader reader = new WindowedChainReader(8, 8);
    assertTrue(reader.addBlock(block(0)), "anchor block installs");
    Point cursor = Point.at(0, hash(0));

    CompletableFuture<Optional<ChainReader.ServedHeader>> got = new CompletableFuture<>();
    Thread responder =
        Thread.ofVirtual()
            .name("test-serve-chainsync")
            .start(() -> got.complete(reader.awaitNextHeader(cursor, Duration.ofSeconds(10))));
    StackTraceElement[] stack = awaitParkedIn(responder, ".WindowedChainReader", "awaitTipChange");
    assertNoMonitorWait(stack, "WindowedChainReader.awaitTipChange");
    assertFalse(got.isDone(), "responder stays parked at the tip");

    assertTrue(reader.addBlock(block(1)), "tip extends"); // must wake the parked responder
    Optional<ChainReader.ServedHeader> header = got.get(5, TimeUnit.SECONDS);
    assertTrue(header.isPresent(), "responder released with the freshly followed header");
    assertTrue(header.get().point().slotNo() == 100L, "the served header is block 1");
  }
}
