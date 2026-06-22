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
import com.zw3rk.bean.sentry.event.SentryPayload;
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

  /**
   * Dial with a short read timeout so a peer that accepts TCP but never completes the N2N handshake
   * (a dead/non-serving endpoint discovered via PeerSharing) fails fast instead of holding a slot
   * for the full steady-state timeout; raised to the follow timeout once the handshake completes.
   */
  private static final int HANDSHAKE_READ_TIMEOUT_MILLIS = 5_000;

  /**
   * Throttle the handshake-refused log so a flood of incompatible discovered peers doesn't spam.
   */
  private static final long REFUSE_LOG_THROTTLE_NANOS = 30_000_000_000L; // 30 s

  private final java.util.concurrent.atomic.AtomicLong lastRefuseLogNanos =
      new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);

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

  // Workstream B (geo/ASN enrichment): an offline, in-process resolver run at dial — the raw host
  // is
  // still in-memory there for the HMAC — and the sensor's own coarse region. Defaults to the
  // bundled
  // sample resolver + an empty region.
  private final GeoResolver geoResolver;
  private final String sensorRegion;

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
    this(
        network,
        connectTimeoutMillis,
        readTimeoutMillis,
        peerSharing,
        hmacSecret,
        hmacKeyId,
        sink,
        state,
        config,
        knownSet,
        bodyCoordinator,
        advertisedSelf,
        metrics,
        BundledGeoResolver.load(),
        "");
  }

  /**
   * As above, plus the Workstream B geo enrichment: an offline {@link GeoResolver} (run at dial)
   * and the sensor's own coarse {@code sensorRegion}, both stamped onto the {@code
   * peer_handshake_complete} event (ASN + org + country + region) — never the raw host.
   */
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
      MutablePeerMetrics metrics,
      GeoResolver geoResolver,
      String sensorRegion) {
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
    this.geoResolver = geoResolver == null ? GeoResolver.NONE : geoResolver;
    this.sensorRegion = sensorRegion == null ? "" : sensorRegion;
  }

  @Override
  public Optional<PeerConnection> connect(PeerAddress peer) {
    InetSocketAddress sa = peer.socketAddress();
    Mux mux = null;
    try {
      // Dial with the short handshake timeout so a non-responsive peer fails fast (raised to the
      // steady-state follow timeout below, once the handshake completes). NB: connectTcp already
      // started the ingress loop — calling start() again would spawn a SECOND mux-ingress thread
      // that
      // races bearer reads (phantom "0 SDUs" drops); one ingress thread per bearer.
      mux =
          Mux.connectTcp(
              sa.getHostString(),
              sa.getPort(),
              connectTimeoutMillis,
              HANDSHAKE_READ_TIMEOUT_MILLIS);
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
        mux.readTimeoutMillis(readTimeoutMillis); // handshake done → raise to the follow timeout
        // Resolve the coarse geo/ASN label here — the raw host is still in-memory (it also feeds
        // the
        // HMAC) — and carry it on the context (Workstream B). The raw host is discarded after this.
        PeerContext ctx =
            PeerContext.forPeer(
                network.tag(),
                sa.getHostString(),
                sa.getPort(),
                network.magic(),
                hmacSecret,
                hmacKeyId,
                geoResolver,
                sensorRegion);
        // Emit peer_handshake_complete once per connection, carrying the geo/ASN + region labels
        // (the only event that does; §B.2). Join everything else to it by (sensor, peer_id_hmac).
        String peerSharingState =
            accepted.data().peerSharing() >= Handshake.PEER_SHARING_ENABLED
                ? "peer-sharing=enabled"
                : "peer-sharing=disabled";
        sink.publish(
            new SentryPayload.PeerEvent(
                "peer_handshake_complete",
                "outbound",
                String.valueOf(accepted.version()),
                0,
                0,
                peerSharingState,
                ctx.geo().asn(),
                ctx.geo().asnOrg(),
                ctx.geo().countryCode(),
                ctx.sensorRegion()),
            ctx);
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
      if (result instanceof HandshakeResult.Refused refused) {
        // Confirms Pattern B (immediate 1-SDU drop) = a handshake refuse, and names the reason
        // (e.g. network-magic mismatch from a cross-network discovered address, or version
        // mismatch).
        logRefused(peer, refused.reason());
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

  /** Log a handshake refusal (throttled) so we can see why incompatible peers are being dialed. */
  private void logRefused(PeerAddress peer, String reason) {
    long now = System.nanoTime();
    long last = lastRefuseLogNanos.get();
    if (now - last >= REFUSE_LOG_THROTTLE_NANOS && lastRefuseLogNanos.compareAndSet(last, now)) {
      System.err.println(
          "bean-sentry: " + network.tag() + " handshake REFUSED by " + peer + ": " + reason);
    }
  }
}
