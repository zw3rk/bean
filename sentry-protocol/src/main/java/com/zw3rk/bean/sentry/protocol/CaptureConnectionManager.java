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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peerselection.ConnectionManager;
import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;

/**
 * The sentry's {@link ConnectionManager} for the {@code PeerSelectionLoop}: it opens a TCP mux and
 * negotiates the N2N handshake as <b>InitiatorAndResponder</b> (so the peer can ask <em>us</em> for
 * peers — PeerSharing self-advertisement — and our serve-minimal responders keep it from tearing us
 * down), then hands back a {@link CapturePeerConnection} that captures the peer's chain on {@code
 * activate}. One per network (it fixes the handshake magic + the capture collaborators), driving
 * the sentry's outbound discovery + block capture through the framework
 * (lode/plan/sentry-outbound-on-peerselection.md).
 */
final class CaptureConnectionManager implements ConnectionManager {

  private final Network network;
  private final int connectTimeoutMillis;
  private final int readTimeoutMillis;
  private final boolean peerSharing;
  private final byte[] hmacSecret;
  private final String hmacKeyId;
  private final SentryEventSink sink;
  private final CaptureState state;
  private final CaptureConfig config;
  private final KnownSet knownSet; // nullable — GLOBAL_DEDUP only
  private final BodyCaptureCoordinator bodyCoordinator; // nullable — GLOBAL_DEDUP only
  private final List<PeerAddress> advertisedSelf;
  private final MutablePeerMetrics
      metrics; // nullable — the loop's shared metrics (delivery signal)

  CaptureConnectionManager(
      Network network,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      boolean peerSharing,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<PeerAddress> advertisedSelf,
      MutablePeerMetrics metrics) {
    this.network = network;
    this.connectTimeoutMillis = connectTimeoutMillis;
    this.readTimeoutMillis = readTimeoutMillis;
    this.peerSharing = peerSharing;
    this.hmacSecret = hmacSecret.clone();
    this.hmacKeyId = hmacKeyId;
    this.sink = sink;
    this.state = state;
    this.config = config;
    this.knownSet = knownSet;
    this.bodyCoordinator = bodyCoordinator;
    this.advertisedSelf = List.copyOf(advertisedSelf);
    this.metrics = metrics;
  }

  @Override
  public Optional<PeerConnection> connect(PeerAddress peer) {
    InetSocketAddress sa = peer.socketAddress();
    Mux mux = null;
    try {
      mux =
          Mux.connectTcp(sa.getHostString(), sa.getPort(), connectTimeoutMillis, readTimeoutMillis);
      mux.start();
      int peerSharingValue =
          peerSharing ? Handshake.PEER_SHARING_ENABLED : Handshake.PEER_SHARING_DISABLED;
      HandshakeResult result =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              network.magic(),
              Handshake.MIN_VERSION,
              HandshakeClient.MAX_VERSION,
              /* initiatorOnly= */ false, // so the peer pushes us peers + does not drop us
              peerSharingValue);
      if (result instanceof HandshakeResult.Accepted accepted) {
        PeerContext ctx =
            PeerContext.forPeer(
                network.tag(),
                sa.getHostString(),
                sa.getPort(),
                network.magic(),
                hmacSecret,
                hmacKeyId);
        return Optional.of(
            new CapturePeerConnection(
                peer,
                mux,
                ctx,
                network,
                sink,
                state,
                config,
                knownSet,
                bodyCoordinator,
                advertisedSelf,
                accepted.data().peerSharing(),
                metrics));
      }
      mux.close(); // refused — not a usable peer
      return Optional.empty();
    } catch (RuntimeException e) {
      if (mux != null) {
        mux.close();
      }
      return Optional.empty(); // unreachable / handshake error — the loop retries then forgets it
    }
  }
}
