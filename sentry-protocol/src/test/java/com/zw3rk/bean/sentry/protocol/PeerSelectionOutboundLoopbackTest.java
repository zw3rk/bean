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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Owner-visible characterization of the provider-backed outbound lifecycle over a real socket. */
final class PeerSelectionOutboundLoopbackTest {

  @Test
  @Timeout(40)
  void retriesThenDeliversAndClosesCleanly() throws Exception {
    byte[] fixture = FixtureChain.readFixture();
    BlockView view = BlockView.decode(fixture);
    FixtureChain chain = new FixtureChain(fixture);
    AtomicInteger acceptedConnections = new AtomicInteger();
    long magic = Network.PREVIEW.magic();
    byte[] txId = new byte[32];
    txId[31] = 7;
    byte[] tx = {1, 2, 3}; // adversarial bytes are intentionally still captured
    List<TxProvider.Entry> offered =
        List.of(new TxProvider.Entry(txId, TxSubmission2.txWireSize(tx.length), tx));
    CountDownLatch releaseProvider = new CountDownLatch(1);
    TxProvider txProvider =
        (from, max) -> {
          if (from == 0) {
            return offered;
          }
          await(releaseProvider);
          return List.of();
        };

    try {
      try (LoopbackServer peer =
          LoopbackServer.start(
              serverMux -> {
                if (acceptedConnections.incrementAndGet() == 1) {
                  serverMux.close(); // prove the owner path redials after a failed first connection
                  return;
                }
                Thread.ofVirtual()
                    .start(
                        () -> {
                          try {
                            HandshakeServer.respond(
                                serverMux.responderChannel(MiniProtocolId.HANDSHAKE), magic);
                          } catch (RuntimeException ignored) {
                            // torn down at end of test
                          }
                        });
                Thread.ofVirtual()
                    .start(
                        new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                            ::run);
                Thread.ofVirtual()
                    .start(
                        new ChainSyncServer(
                                serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)
                            ::run);
                Thread.ofVirtual()
                    .start(
                        new BlockFetchServer(
                                serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                            ::run);
                Thread.ofVirtual()
                    .start(
                        new TxSubmission2Client(
                                serverMux.channel(MiniProtocolId.TX_SUBMISSION2), txProvider)
                            ::run);
              })) {

        CollectingSentryEventSink sink = new CollectingSentryEventSink();
        PeerSelectionOutbound outbound =
            new PeerSelectionOutbound(
                Network.PREVIEW,
                List.of(peer.address()),
                /* targetPeers= */ 1,
                1_000,
                60_000,
                /* peerSharing= */ false,
                new byte[] {1, 2, 3},
                "k",
                sink,
                CaptureState.create(1000, 1000),
                CaptureConfig.lightBody(),
                /* knownSet= */ null,
                /* bodyCoordinator= */ null,
                List.of());
        try {
          outbound.start();
          awaitTrue(
              Duration.ofSeconds(10),
              () -> acceptedConnections.get() >= 2,
              "outbound must redial after the first connection drops");
          awaitTrue(
              Duration.ofSeconds(10),
              () -> sink.firstOfKind("peer_handshake_complete").isPresent(),
              "the redialled peer must complete its owner-visible handshake");
          awaitTrue(
              Duration.ofSeconds(10),
              () -> outbound.activePeers() == 1,
              "the redialled peer must become active");
          awaitTrue(
              Duration.ofSeconds(10),
              () -> sink.firstOfKind("tx_body_seen").isPresent(),
              "provider-backed outbound must retain responder-side transaction capture");
          assertTrue(sink.firstOfKind("tx_id_seen").isPresent());
          assertEquals(1, sink.rawObjects.size(), "the outbound transaction body is spooled once");

          Thread.sleep(1_200); // position at the synthetic tip before exposing the fixture block
          chain.reveal();
          awaitTrue(
              Duration.ofSeconds(10),
              () -> sink.firstOfKind("block_body_seen").isPresent(),
              "the provider-backed capture must deliver the selected block body");

          assertTrue(
              sink.firstOfKind("block_header_seen").isPresent(),
              "the provider-backed capture must deliver the block header");
          SentryPayload.BlockBodySeen body =
              (SentryPayload.BlockBodySeen) sink.firstOfKind("block_body_seen").orElseThrow();
          assertEquals(SentryPayload.VerifyStatus.OK, body.bodyHashVerified());
          assertEquals(view.header().slot(), body.slotNo());
        } finally {
          assertTimeoutPreemptively(Duration.ofSeconds(5), outbound::close);
        }
        assertEquals(0, outbound.activePeers(), "close publishes an empty active-peer snapshot");
      }
    } finally {
      releaseProvider.countDown();
    }
  }

  private static void awaitTrue(Duration timeout, BooleanSupplier condition, String message)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(25);
    }
    assertTrue(condition.getAsBoolean(), message);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
