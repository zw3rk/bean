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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Review M1 of {@code b39ed11f2} (probe-reproduced): a link that timed out on a request was lent
 * again after a fixed 30 s rest. A reply later than that rest was then read as the answer to the
 * NEXT request; upstream's W42 {@code MsgLeiosBlockTxs} carries no request echo, so the byte-size
 * check threw and the honest peer's intake connection was closed ("MsgLeiosBlockTxs byte-size
 * mismatch: actual 8 != committed 18"). The fix counts owed replies: a link is lent only when every
 * request on it has been answered, and one owed past the retire bound is retired, never closed.
 * Here {@code LeiosFetchLinks(50, clock)} is that retire bound; the probe body is unchanged.
 */
final class Regression_w44_link_late_reply_mispair {

  private static final LeiosClosureSource SRC = new LeiosClosureSource("peer.example", 3001, 164);

  record Fx(DemoPoint point, DemoLeiosFetch.Block eb, List<byte[]> txs) {}

  static Fx fx(int n, int seed, int len) {
    List<byte[]> txs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] b = new byte[len];
      b[0] = (byte) i;
      b[1] = (byte) seed;
      txs.add(b);
    }
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            txs.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
    return new Fx(new DemoPoint(2000 + seed, eb.computeEbHash()), eb, txs);
  }

  @Test
  @Timeout(30)
  void lateReplyAfterHealKillsTheIntakeOnW42() throws Exception {
    WireGeneration w42 = WireGeneration.W42;
    Fx slow = fx(2, 1, 4);
    Fx later = fx(2, 2, 9);
    LeiosRelayStore serving = new LeiosRelayStore();
    for (Fx f : List.of(slow, later)) {
      serving.putEb(f.point, f.eb);
      serving.putTxs(f.point, f.txs);
    }
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger txCalls = new AtomicInteger();
    ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    Socket cs = new Socket(listener.getInetAddress(), listener.getLocalPort());
    Socket ss = listener.accept();
    Mux client = new Mux(new StreamBearer(cs.getInputStream(), cs.getOutputStream()));
    Mux server = new Mux(new StreamBearer(ss.getInputStream(), ss.getOutputStream()));
    client.start();
    server.start();
    DemoLeiosFetchServer.Store store =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
            return serving.block(p);
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
            if (txCalls.getAndIncrement() == 0) {
              try {
                release.await(20, TimeUnit.SECONDS); // upstream holds the first reply back
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return serving.txs(p, bitmaps);
          }
        };
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                new DemoLeiosFetchServer(
                        server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                        store,
                        "?",
                        ProtocolViolationLog.shared(),
                        w42)
                    .serve(() -> true);
              } catch (RuntimeException ended) {
                // over
              }
            });
    AtomicLong clock = new AtomicLong(System.nanoTime());
    LeiosFetchLinks links = new LeiosFetchLinks(50, clock::get);
    links.register(SRC, client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID), clock.get());
    LeiosOfferBook book = new LeiosOfferBook();
    book.recordClosure(slow.point, SRC);
    book.recordClosure(later.point, SRC);
    LeiosRelayStore local = new LeiosRelayStore();
    local.putEb(slow.point, slow.eb);
    local.putEb(later.point, later.eb);
    AtomicInteger freshCalls = new AtomicInteger();
    LeiosFetchLinks.FreshFetch fresh =
        (s, p, t, c) -> {
          freshCalls.incrementAndGet();
          return ClosureFetchOutcome.CONNECT_FAILED;
        };
    java.util.function.LongUnaryOperator max = slot -> 1L << 30;

    // 1. the slow pull times out on the link: out of step.
    links.fetch(SRC, slow.point, local, 200_000_000L, c -> {}, w42, max, book, fresh);
    assertEquals(1, freshCalls.get());
    // 2. the heal window passes while upstream still holds the first reply.
    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(51));
    CompletableFuture<ClosureFetchOutcome> next =
        CompletableFuture.supplyAsync(
            () ->
                links.fetch(
                    SRC, later.point, local, 5_000_000_000L, c -> {}, w42, max, book, fresh),
            task -> Thread.ofVirtual().start(task)); // not the 1-worker common pool of 2 vCPUs
    Thread.sleep(300); // the healed link has sent the `later` request
    release.countDown(); // upstream now answers, in order: slow's reply first
    ClosureFetchOutcome outcome = next.get(10, TimeUnit.SECONDS);
    assertEquals(ClosureFetchOutcome.CONNECT_FAILED, outcome, "the owed link was not lent");
    assertEquals(2, freshCalls.get(), "both pulls went fresh");
    assertFalse(
        client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID).isClosed(),
        "a late reply mis-paired after the heal must not close the intake connection");
    client.close();
    server.close();
    cs.close();
    ss.close();
    listener.close();
  }
}
