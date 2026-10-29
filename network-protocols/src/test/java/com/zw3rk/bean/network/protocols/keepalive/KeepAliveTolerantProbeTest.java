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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live 2026-10-29: the producer's strict 1 s KeepAlive deadline closed the relay backhaul whenever
 * the reply queued behind bulk traffic. {@link KeepAliveClient#probeRttTolerant} keeps a busy link
 * (SDUs still arriving) alive past the soft deadline, and still drops a silent or never-answering
 * one. Time is simulated: the probe's clock and the "last SDU" reading are driven by the test, so
 * no assertion depends on wall-clock sleeping.
 */
final class KeepAliveTolerantProbeTest {

  private static final KeepAliveClient.Tolerance TOLERANCE =
      new KeepAliveClient.Tolerance(
          Duration.ofSeconds(1),
          Duration.ofSeconds(5),
          Duration.ofSeconds(6),
          Duration.ofMillis(5));

  private Mux clientMux;
  private Mux serverMux;
  private MuxChannel serverChannel;
  private final AtomicLong nowNanos = new AtomicLong();
  private final AtomicLong lastIngressNanos = new AtomicLong();

  @BeforeEach
  void wire() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    serverChannel = serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE);
  }

  @AfterEach
  void tearDown() {
    clientMux.close();
    serverMux.close();
  }

  private KeepAliveClient client() {
    return new KeepAliveClient(
        clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofSeconds(1), nowNanos::get);
  }

  private CompletableFuture<Duration> startProbe() {
    KeepAliveClient client = client();
    return CompletableFuture.supplyAsync(
        () -> client.probeRttTolerant(0x1234, lastIngressNanos::get, TOLERANCE));
  }

  /** Advance simulated time in 100 ms steps until done; a busy link refreshes "last SDU". */
  private void advanceUntil(CompletableFuture<?> done, long maxMillis, boolean linkBusy)
      throws InterruptedException {
    for (long t = 0; t < maxMillis && !done.isDone(); t += 100) {
      nowNanos.addAndGet(Duration.ofMillis(100).toNanos());
      if (linkBusy) {
        lastIngressNanos.set(nowNanos.get());
      }
      Thread.sleep(2);
    }
  }

  @Test
  @Timeout(30)
  void aReplyThatIsLateOnABusyLinkDoesNotDropIt() throws Exception {
    CountDownLatch requestSeen = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread.ofVirtual()
        .start(
            () -> {
              KeepAlive.Request req = serverChannel.receive(KeepAlive::decodeRequest);
              requestSeen.countDown();
              try {
                release.await();
              } catch (InterruptedException e) {
                return;
              }
              serverChannel.send(KeepAlive.response(((KeepAlive.Request.Probe) req).cookie()));
            });
    CompletableFuture<Duration> probe = startProbe();
    assertTrue(requestSeen.await(10, TimeUnit.SECONDS));
    // 3 s of simulated time: well past the 1 s soft deadline, with SDUs still arriving each step.
    advanceUntil(probe, 3_000, true);
    assertTrue(!probe.isDone(), "a late reply on a busy link is waited for, not failed");
    release.countDown();
    Duration rtt = probe.get(10, TimeUnit.SECONDS);
    assertTrue(rtt.compareTo(Duration.ofSeconds(1)) > 0, "the late RTT is reported: " + rtt);
  }

  @Test
  @Timeout(30)
  void aSilentRelayIsStillDropped() throws Exception {
    Thread.ofVirtual().start(() -> serverChannel.receive(KeepAlive::decodeRequest)); // no reply
    CompletableFuture<Duration> probe = startProbe();
    advanceUntil(probe, 30_000, false); // no SDU ever arrives
    var e = assertThrows(ExecutionException.class, () -> probe.get(10, TimeUnit.SECONDS));
    assertTrue(e.getCause() instanceof MuxException, "dead link => MuxException: " + e.getCause());
    assertTrue(e.getCause().getMessage().contains("dead link"), e.getCause().getMessage());
    // Dropped once silent for 5 s (plus a step), nowhere near the 20 s hard limit.
    assertTrue(nowNanos.get() < Duration.ofSeconds(7).toNanos(), "dropped by the silence bound");
  }

  @Test
  @Timeout(30)
  void aBusyLinkWhoseKeepAliveIsNeverAnsweredHitsTheHardLimit() throws Exception {
    Thread.ofVirtual().start(() -> serverChannel.receive(KeepAlive::decodeRequest)); // no reply
    CompletableFuture<Duration> probe = startProbe();
    advanceUntil(probe, 60_000, true); // SDUs keep arriving
    var e = assertThrows(ExecutionException.class, () -> probe.get(10, TimeUnit.SECONDS));
    assertTrue(e.getCause().getMessage().contains("hard limit"), e.getCause().getMessage());
    assertEquals(6, Duration.ofNanos(nowNanos.get()).toSeconds(), 1);
  }

  @Test
  @Timeout(30)
  void lateReplyWarningsAreRateLimitedPerMinuteWithACount() throws Exception {
    java.io.PrintStream originalErr = System.err;
    java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
    System.setErr(new java.io.PrintStream(captured, true));
    try {
      KeepAliveClient client = client();
      // Responder: answer each probe only after the test releases it (so each reply is late).
      java.util.concurrent.Semaphore release = new java.util.concurrent.Semaphore(0);
      Thread.ofVirtual()
          .start(
              () -> {
                while (true) {
                  KeepAlive.Request req = serverChannel.receive(KeepAlive::decodeRequest);
                  release.acquireUninterruptibly();
                  serverChannel.send(KeepAlive.response(((KeepAlive.Request.Probe) req).cookie()));
                }
              });
      // Three late replies at 0 s, ~2 s, ~4 s of simulated time: one WARNING only.
      for (int i = 0; i < 3; i++) {
        CompletableFuture<Duration> probe =
            CompletableFuture.supplyAsync(
                () -> client.probeRttTolerant(0x1234, lastIngressNanos::get, TOLERANCE));
        advanceUntil(probe, 1_500, true);
        release.release();
        probe.get(10, TimeUnit.SECONDS);
      }
      assertEquals(1, count(captured), "one late-reply WARNING inside the 60 s window");
      // 61 s later a further late reply warns again, carrying the suppressed count.
      nowNanos.addAndGet(Duration.ofSeconds(61).toNanos());
      CompletableFuture<Duration> probe =
          CompletableFuture.supplyAsync(
              () -> client.probeRttTolerant(0x1234, lastIngressNanos::get, TOLERANCE));
      advanceUntil(probe, 1_500, true);
      release.release();
      probe.get(10, TimeUnit.SECONDS);
      assertEquals(2, count(captured));
      assertTrue(captured.toString().contains("(3 late replies since"), captured.toString());
    } finally {
      System.setErr(originalErr);
    }
  }

  private static int count(java.io.ByteArrayOutputStream log) {
    return log.toString().split("keep-alive response late", -1).length - 1;
  }
}
