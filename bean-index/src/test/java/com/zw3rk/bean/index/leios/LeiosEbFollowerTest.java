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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.ingest.LeiosBackoffPolicy;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyServer;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class LeiosEbFollowerTest {

  @Test
  @Timeout(15)
  void runOnceIndexesOverRealMuxConnection() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LoopbackMux loopback = connectLoopbackMux();
    Mux clientMux = loopback.clientMux();
    Mux serverMux = loopback.serverMux();

    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x09), 4)));
    byte[] ebHash = eb.id();
    com.zw3rk.bean.network.protocols.leios.LeiosVote vote =
        new com.zw3rk.bean.network.protocols.leios.LeiosVote(
            90, ebHash, 7, filled(48, 0x0a));
    ArrayDeque<LeiosBlockNotify> offers =
        new ArrayDeque<>(
            List.of(
                new LeiosBlockNotify.BlockOffer(80, ebHash, 1),
                new LeiosBlockNotify.BlockOffer(81, ebHash, 1)));
    ArrayDeque<com.zw3rk.bean.network.protocols.leios.LeiosVote> votes =
        new ArrayDeque<>(List.of(vote));
    AtomicInteger fetchRequests = new AtomicInteger();
    AtomicReference<Throwable> serverFailure = new AtomicReference<>();

    Thread handshake =
        serverThread(
            serverFailure,
            () -> HandshakeServer.respond(serverMux.responderChannel(MiniProtocolId.HANDSHAKE), 42));
    Thread notify =
        serverThread(
            serverFailure,
            new LeiosBlockNotifyServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY),
                    () -> Optional.ofNullable(offers.pollFirst()))
                ::run);
    Thread fetch =
        serverThread(
            serverFailure,
            new LeiosFetchServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH),
                    new LeiosFetchServer.Responder() {
                      @Override
                      public Optional<LeiosFetch.Block> block(byte[] requestedHash) {
                        fetchRequests.incrementAndGet();
                        return Arrays.equals(ebHash, requestedHash)
                            ? Optional.of(new LeiosFetch.Block(eb, List.of(new byte[] {0x01})))
                            : Optional.empty();
                      }

                      @Override
                      public List<byte[]> txs(byte[] requestedHash, byte[] txIndexesBitmap) {
                        return List.of();
                      }
                    })
                ::run);
    Thread voteThread =
        serverThread(
            serverFailure,
            new LeiosVotesServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_VOTES),
                    () -> Optional.ofNullable(votes.pollFirst()))
                ::run);
    LeiosEbFollower follower =
        new LeiosEbFollower(
            index,
            () -> clientMux,
            42,
            0,
            1,
            2,
            new LeiosBackoffPolicy(0, 0, 1.0),
            ignored -> {});

    try {
      follower.runOnce();
    } finally {
      loopback.close();
      join(handshake, notify, fetch, voteThread);
    }

    if (serverFailure.get() != null) {
      throw new AssertionError("Leios loopback server failed", serverFailure.get());
    }
    assertEquals(1, fetchRequests.get(), "duplicate EB offer is deduped before fetch");
    assertEquals(80, index.ebByHash(ebHash).orElseThrow().slot());
    assertEquals(new LeiosDecodeRate(ebHash, 1, 1), index.decodeRate(ebHash).orElseThrow());
    assertEquals(1, index.votesByEb(ebHash).size());
    assertEquals("connected", index.followerStatus().state());
    assertEquals(90, index.followerStatus().highWaterSlot());
  }

  @Test
  @Timeout(10)
  void indexesNotifiedFetchedEbsAndVotes() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 4, 4, 0);
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x11), 8)));
    com.zw3rk.bean.network.protocols.leios.LeiosVote vote =
        new com.zw3rk.bean.network.protocols.leios.LeiosVote(
            77, eb.id(), 5, filled(48, 0x22));

    follower.runProtocolSession(
        sink -> sink.accept(new LeiosBlockNotify.BlockOffer(50, eb.id(), 9)),
        hashes -> {
          assertEquals(1, hashes.size());
          assertArrayEquals(eb.id(), hashes.get(0));
          return List.of(new LeiosFetch.Block(eb, List.of(new byte[] {0x01})));
        },
        sink -> sink.accept(vote),
        () -> {});

    assertEquals(50, index.ebByHash(eb.id()).orElseThrow().slot());
    assertEquals(
        new LeiosEbTxRefs(eb.id(), List.of(filled(32, 0x11))),
        index.ebTxRefs(eb.id()).orElseThrow());
    assertEquals(new LeiosDecodeRate(eb.id(), 1, 1), index.decodeRate(eb.id()).orElseThrow());
    assertEquals(1, index.votesByEb(eb.id()).size());
    assertEquals(77, index.followerStatus().highWaterSlot());
  }

  @Test
  @Timeout(10)
  void suppressesDuplicateOffersAndFlushesBoundedBatches() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 4, 2, 0);
    EndorserBlock eb1 =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x21), 1)));
    EndorserBlock eb2 =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x22), 1)));
    EndorserBlock eb3 =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x23), 1)));
    Map<HashKey, LeiosFetch.Block> blocks = new HashMap<>();
    blocks.put(HashKey.copyOf(eb1.id(), "eb1"), new LeiosFetch.Block(eb1, List.of()));
    blocks.put(HashKey.copyOf(eb2.id(), "eb2"), new LeiosFetch.Block(eb2, List.of()));
    blocks.put(HashKey.copyOf(eb3.id(), "eb3"), new LeiosFetch.Block(eb3, List.of()));
    List<Integer> batchSizes = new ArrayList<>();
    AtomicInteger fetchedBlocks = new AtomicInteger();

    follower.runProtocolSession(
        sink -> {
          sink.accept(new LeiosBlockNotify.BlockOffer(10, eb1.id(), 1));
          sink.accept(new LeiosBlockNotify.BlockOffer(11, eb1.id(), 1));
          sink.accept(new LeiosBlockNotify.BlockOffer(12, eb2.id(), 1));
          sink.accept(new LeiosBlockNotify.BlockOffer(13, eb3.id(), 1));
        },
        hashes -> {
          batchSizes.add(hashes.size());
          List<LeiosFetch.Block> out = new ArrayList<>();
          for (byte[] hash : hashes) {
            out.add(blocks.get(HashKey.copyOf(hash, "hash")));
            fetchedBlocks.incrementAndGet();
          }
          return out;
        },
        ignored -> {},
        () -> {});

    assertEquals(List.of(2, 1), batchSizes, "fetch batches stay within the configured bound");
    assertEquals(3, fetchedBlocks.get(), "duplicate EB offer is not fetched twice");
    assertEquals(3, index.stats().ebCount());
    assertEquals(13, index.followerStatus().highWaterSlot());
  }

  @Test
  @Timeout(10)
  void retriesOfferAfterFetchMiss() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 4, 1, 0);
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x2f), 1)));
    AtomicInteger fetches = new AtomicInteger();

    follower.runProtocolSession(
        sink -> {
          sink.accept(new LeiosBlockNotify.BlockOffer(40, eb.id(), 1));
          sink.accept(new LeiosBlockNotify.BlockOffer(41, eb.id(), 1));
        },
        hashes ->
            fetches.incrementAndGet() == 1
                ? List.of()
                : List.of(new LeiosFetch.Block(eb, List.of())),
        ignored -> {},
        () -> {});

    assertEquals(2, fetches.get(), "fetch miss does not permanently dedupe the EB");
    assertEquals(41, index.ebByHash(eb.id()).orElseThrow().slot());
    assertTrue(index.followerStatus().lastError().isEmpty(), "successful retry clears miss error");
  }

  @Test
  @Timeout(10)
  void extraFetchedTxBodiesDoNotAbortIndexing() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 1, 1, 0);
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x31), 1)));

    follower.runProtocolSession(
        sink -> sink.accept(new LeiosBlockNotify.BlockTxsOffer(30, eb.id(), 1)),
        hashes -> List.of(new LeiosFetch.Block(eb, List.of(new byte[] {1}, new byte[] {2}))),
        ignored -> {},
        () -> {});

    assertTrue(index.ebByHash(eb.id()).isPresent());
    assertEquals(new LeiosDecodeRate(eb.id(), 1, 1), index.decodeRate(eb.id()).orElseThrow());
    assertTrue(index.followerStatus().lastError().orElseThrow().contains("more tx bodies"));
  }

  @Test
  @Timeout(10)
  void operationalLogIncludesStatsDecodeRetentionAndLastError() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    index.putRbCert(
        new LeiosRbCert(
            new com.zw3rk.bean.index.IndexPoint(1, filled(32, 0x3f)),
            1,
            Optional.of(new byte[] {0x01}),
            Optional.empty()));
    List<String> logs = new ArrayList<>();
    LeiosEbFollower follower = follower(index, 1, 1, 5, logs::add);
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x34), 1)));
    com.zw3rk.bean.network.protocols.leios.LeiosVote vote =
        new com.zw3rk.bean.network.protocols.leios.LeiosVote(
            22, eb.id(), 6, filled(48, 0x35));

    follower.runProtocolSession(
        sink -> sink.accept(new LeiosBlockNotify.BlockOffer(20, eb.id(), 1)),
        hashes -> List.of(new LeiosFetch.Block(eb, List.of(new byte[] {1}, new byte[] {2}))),
        sink -> sink.accept(vote),
        () -> {});

    assertTrue(
        logs.stream()
            .anyMatch(
                line ->
                    line.contains("retention-pruned beforeSlot=")
                        && line.contains("highWaterSlot=")
                        && line.contains("rbCertCount=1")),
        logs.toString());
    assertTrue(
        logs.stream()
            .anyMatch(
                line ->
                    line.contains("indexed-eb")
                        && line.contains("decodedTxs=1 totalTxs=1")
                        && line.contains("ebCount=1")
                        && line.contains("decodeRateCount=1")
                        && line.contains("rbCertCount=1")
                        && line.contains("lastError=fetched more tx bodies")),
        logs.toString());
    assertTrue(
        logs.stream()
            .anyMatch(
                line ->
                    line.contains("indexed-vote")
                        && line.contains("voteCount=1")
                        && line.contains("rbCertCount=1")),
        logs.toString());
  }

  @Test
  @Timeout(10)
  void highWaterRetentionPrunesOldOffChainRows() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] oldEb = filled(32, 0x41);
    byte[] oldTx = filled(32, 0x42);
    index.putEb(new LeiosEb(oldEb, 10, 10, 1, 1, new byte[0]));
    index.putEbTxs(new LeiosEbTxRefs(oldEb, List.of(oldTx)));
    index.putVotes(List.of(new LeiosVote(oldEb, new byte[] {1}, 10, new byte[0], new byte[0])));
    index.putDecodeRate(new LeiosDecodeRate(oldEb, 0, 1));
    LeiosEbFollower follower = follower(index, 1, 1, 5);
    EndorserBlock newEb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x43), 1)));

    follower.runProtocolSession(
        sink -> sink.accept(new LeiosBlockNotify.BlockOffer(20, newEb.id(), 1)),
        hashes -> List.of(new LeiosFetch.Block(newEb, List.of())),
        ignored -> {},
        () -> {});

    assertTrue(index.ebByHash(oldEb).isEmpty());
    assertTrue(index.ebTxRefs(oldEb).isEmpty());
    assertTrue(index.votesByEb(oldEb).isEmpty());
    assertTrue(index.decodeRate(oldEb).isEmpty());
    assertTrue(index.ebByHash(newEb.id()).isPresent());
  }

  @Test
  void validatesFollowerConfiguration() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();

    assertThrows(IllegalArgumentException.class, () -> follower(index, 0, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> follower(index, 1, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> follower(index, 1, 1, -1));
  }

  @Test
  @Timeout(10)
  void startRecordsBackoffStatusAfterConnectionFailure() throws Exception {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    AtomicInteger attempts = new AtomicInteger();
    AtomicLong sleptMillis = new AtomicLong(-1);
    CountDownLatch slept = new CountDownLatch(1);
    List<String> logs = new ArrayList<>();
    LeiosEbFollower follower =
        new LeiosEbFollower(
            index,
            () -> {
              attempts.incrementAndGet();
              throw new IllegalStateException("relay unavailable");
            },
            42,
            0,
            1,
            1,
            new LeiosBackoffPolicy(7, 7, 1.0),
            millis -> {
              sleptMillis.set(millis);
              slept.countDown();
              throw new InterruptedException();
            },
            logs::add);

    follower.start();
    assertTrue(slept.await(5, TimeUnit.SECONDS));

    assertEquals(1, attempts.get());
    assertEquals(7, sleptMillis.get());
    assertEquals("backing_off", index.followerStatus().state());
    assertTrue(index.followerStatus().lastError().orElseThrow().contains("relay unavailable"));
    assertTrue(
        logs.stream()
            .anyMatch(
                line ->
                    line.contains("reconnect delayMillis=7")
                        && line.contains("lastError=relay unavailable")
                        && line.contains("ebCount=0")
                        && line.contains("voteCount=0")
                        && line.contains("decodeRateCount=0")
                        && line.contains("rbCertCount=0")),
        logs.toString());
    follower.close();
  }

  @Test
  void closeIsIdempotentAndDoesNotRewriteStatusAfterFirstClose() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 1, 1, 0);

    follower.close();
    index.updateFollowerStatus(
        new LeiosFollowerStatus(true, "manual", 0, 1, Optional.of("after first close")));
    follower.close();

    assertEquals("manual", index.followerStatus().state());
    assertEquals(Optional.of("after first close"), index.followerStatus().lastError());
  }

  @Test
  @Timeout(10)
  void voteStreamFailureFailsProtocolSessionBeforeShutdownSuppression() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 1, 1, 0);

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                follower.runProtocolSession(
                    ignored -> {},
                    ignored -> List.of(),
                    ignored -> {
                      throw new IllegalStateException("bad vote stream");
                    },
                    () -> {}));

    assertTrue(ex.getMessage().contains("Leios vote stream failed"));
    assertTrue(ex.getCause().getMessage().contains("bad vote stream"));
  }

  @Test
  @Timeout(10)
  void voteStreamFailureStopsBlockedNotifySession() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    LeiosEbFollower follower = follower(index, 1, 1, 0);
    AtomicBoolean stopped = new AtomicBoolean();
    AtomicInteger stopCalls = new AtomicInteger();

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                follower.runProtocolSession(
                    ignored -> {
                      while (!stopped.get()) {
                        Thread.sleep(1);
                      }
                    },
                    ignored -> List.of(),
                    ignored -> {
                      throw new IllegalStateException("bad vote stream");
                    },
                    () -> {
                      stopped.set(true);
                      stopCalls.incrementAndGet();
                    }));

    assertTrue(ex.getMessage().contains("Leios vote stream failed"));
    assertTrue(ex.getCause().getMessage().contains("bad vote stream"));
    assertTrue(stopCalls.get() > 0, "vote failure requests stream shutdown");
  }

  private static LeiosEbFollower follower(
      InMemoryLeiosIndex index, int credit, int batchSize, long retentionSlots) {
    return follower(index, credit, batchSize, retentionSlots, ignored -> {});
  }

  private static LeiosEbFollower follower(
      InMemoryLeiosIndex index,
      int credit,
      int batchSize,
      long retentionSlots,
      Consumer<String> logger) {
    return new LeiosEbFollower(
        index,
        () -> {
          throw new AssertionError("connection factory should not be used by protocol-session tests");
        },
        42,
        retentionSlots,
        credit,
        batchSize,
        new LeiosBackoffPolicy(0, 0, 1.0),
        ignored -> {},
        logger);
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static Thread serverThread(AtomicReference<Throwable> failure, ThrowingRunnable task) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                task.run();
              } catch (Throwable t) {
                failure.compareAndSet(null, t);
              }
            });
  }

  private static void join(Thread... threads) throws InterruptedException {
    for (Thread thread : threads) {
      thread.join(5_000);
      assertTrue(!thread.isAlive(), "server thread did not stop");
    }
  }

  private record LoopbackMux(
      Mux clientMux, Mux serverMux, SocketChannel clientChannel, SocketChannel serverChannel)
      implements AutoCloseable {
    @Override
    public void close() throws IOException {
      clientMux.close();
      serverMux.close();
      clientChannel.close();
      serverChannel.close();
    }
  }

  private static LoopbackMux connectLoopbackMux() throws IOException {
    SocketChannel clientChannel;
    SocketChannel serverChannel;
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    Mux clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)),
            0,
            Mux.N2N_PROTOCOLS);
    Mux serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)),
            0,
            Mux.N2N_PROTOCOLS);
    clientMux.start();
    serverMux.start();
    return new LoopbackMux(clientMux, serverMux, clientChannel, serverChannel);
  }
}
