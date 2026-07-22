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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Characterization pin for the shared {@link CaptureFollow} collaborator (REUSE-2 / SENTRY-6): the
 * capture core the legacy {@link SentryFollower} and the peer-selection {@link
 * CapturePeerConnection} now both delegate to. It drives {@link CaptureFollow#followChain}
 * <em>directly</em> over a real loopback socket — bypassing both stacks' connect/lifecycle wiring —
 * so the capture round-trip is pinned to the collaborator itself: a real Conway block rolled
 * forward in ⇒ a {@code block_header_seen} and a body-hash-verified {@code block_body_seen} out,
 * with the {@code onRollForward} delivery hook fired. If a future capture-semantics change (a new
 * header field, a body-verify tweak) alters this, it now surfaces once here rather than diverging
 * between the two stacks.
 */
final class CaptureFollowCharacterizationTest {

  @Test
  @Timeout(30)
  void followChainCapturesHeaderAndVerifiedBodyAndFiresRollForwardHook()
      throws InterruptedException {
    byte[] fixture = FixtureChain.readFixture();
    BlockView view = BlockView.decode(fixture);
    FixtureChain chain = new FixtureChain(fixture);
    long magic = Network.PREVIEW.magic();

    try (LoopbackServer peer =
        LoopbackServer.start(
            serverMux -> {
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
            })) {

      CollectingSentryEventSink sink = new CollectingSentryEventSink();
      // Goal #1: kept in a local so the test can assert the shared best-seen-tip holder — the
      // same CaptureState a co-located SentryInbound's BestSeenTipReader would advertise.
      CaptureState state = CaptureState.create(1000, 1000);
      // The shared capture core, constructed exactly as both stacks construct it (default
      // spool-to-ingest path: no GLOBAL_DEDUP coordinator).
      CaptureFollow capture =
          new CaptureFollow(
              Network.PREVIEW, sink, state, CaptureConfig.lightBody(), /* bodyCoordinator= */ null);

      Mux mux = SentryConnector.tcp(5_000).connect(peer.address());
      // Negotiate the N2N handshake as the real capture path does before following.
      HandshakeClient.negotiate(
          mux.channel(MiniProtocolId.HANDSHAKE),
          magic,
          Handshake.MIN_VERSION,
          HandshakeClient.MAX_VERSION,
          /* initiatorOnly= */ false,
          Handshake.PEER_SHARING_DISABLED);
      PeerContext ctx =
          PeerContext.forPeer(
              Network.PREVIEW.tag(),
              peer.address().host(),
              peer.address().port(),
              magic,
              new byte[] {1, 2, 3},
              "k");

      AtomicBoolean running = new AtomicBoolean(true);
      AtomicInteger rollForwards = new AtomicInteger();
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  capture.followChain(mux, ctx, running::get, rollForwards::incrementAndGet);
                } catch (RuntimeException dropped) {
                  // mux closed at end of test — expected
                }
              });

      try {
        Thread.sleep(1_200); // let followChain position at the synthetic tip, then reveal the block
        chain.reveal();

        SentryPayload.BlockBodySeen body = null;
        for (int i = 0; i < 300 && body == null; i++) {
          body =
              (SentryPayload.BlockBodySeen)
                  sink.payloads.stream()
                      .filter(p -> p instanceof SentryPayload.BlockBodySeen)
                      .findFirst()
                      .orElse(null);
          Thread.sleep(50);
        }
        assertTrue(
            sink.payloads.stream().anyMatch(p -> p instanceof SentryPayload.BlockHeaderSeen),
            "CaptureFollow emits block_header_seen on roll-forward");
        assertTrue(body != null, "CaptureFollow fetches and emits block_body_seen");
        assertEquals(
            SentryPayload.VerifyStatus.OK,
            body.bodyHashVerified(),
            "the body hashes to the header's committed body hash (edge verify)");
        assertEquals(
            view.header().slot(), body.slotNo(), "the emitted body carries the block slot");
        assertTrue(
            rollForwards.get() >= 1, "the onRollForward delivery hook fires on each roll-forward");
        // Goal #1: the shared CaptureState's best-seen tip must track the rolled-forward header —
        // this is what BestSeenTipReader advertises over a co-located SentryInbound's ChainSync
        // instead of the old hardcoded Tip(ORIGIN, 0).
        assertEquals(
            view.header().blockNo(),
            state.bestSeenTip().blockNo(),
            "followChain feeds every rolled-forward header into CaptureState.observeTip");
      } finally {
        running.set(false);
        mux.close();
      }
    }
  }
}
