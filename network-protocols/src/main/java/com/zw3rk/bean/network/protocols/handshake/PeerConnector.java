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
package com.zw3rk.bean.network.protocols.handshake;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import java.util.function.LongConsumer;

/**
 * DRY-2: the "connect TCP → negotiate the handshake → require {@link HandshakeResult.Accepted}"
 * happy path shared by every peer-dialling call site (the from-genesis / turbo-residue / follow /
 * multi-peer / Leios-follow / peer-sharing-probe connectors). Each call site previously duplicated
 * this glue with its own ad-hoc failure handling; this class extracts ONLY the identical
 * connect+negotiate+check sequence and throws the ONE canonical {@link PeerConnectionException} on
 * a refusal — callers keep their own {@code try/catch} and map that exception to their own,
 * unchanged failure policy (reconnect, ban, log, or a best-effort empty result).
 *
 * <p>On a refusal (or if {@link HandshakeClient#negotiate} itself throws, e.g. a handshake-reply
 * timeout) the dialled {@link Mux} is closed before the failure propagates — mirroring every
 * call site's own cleanup (whether via an explicit {@code mux.close()} or an enclosing {@code try
 * (Mux mux = …)}), so no caller leaks a socket through this seam.
 */
public final class PeerConnector {

  private PeerConnector() {}

  /** A live, handshake-accepted mux paired with the negotiated {@link HandshakeResult.Accepted}. */
  public record Connected(Mux mux, HandshakeResult.Accepted accepted) {}

  /** Connect as a pure initiator, proposing the full known version range. */
  public static Connected connect(
      String host, int port, int connectTimeoutMillis, long networkMagic) {
    return connect(host, port, connectTimeoutMillis, networkMagic, true);
  }

  /**
   * As above, declaring the diffusion mode ({@code initiatorOnly}; see {@link
   * HandshakeClient#negotiate(com.zw3rk.bean.network.mux.MuxChannel, long, boolean)}).
   */
  public static Connected connect(
      String host, int port, int connectTimeoutMillis, long networkMagic, boolean initiatorOnly) {
    return connect(host, port, connectTimeoutMillis, networkMagic, initiatorOnly, 0);
  }

  /**
   * As above, also declaring our {@code perasSupport} offer (Wave P4): negotiated support is
   * {@code local && remote} on a version carrying the field; declaring it ({@code --peras} only)
   * is what admits SDUs on PERAS_CERT(16)/PERAS_VOTE(17) on the connection. The default
   * {@code false} keeps every existing dial byte-identical.
   */
  public static Connected connect(
      String host,
      int port,
      int connectTimeoutMillis,
      long networkMagic,
      boolean initiatorOnly,
      int peerSharing,
      boolean perasSupport) {
    Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis);
    return negotiate(mux, host, port, networkMagic, initiatorOnly, peerSharing, perasSupport);
  }

  /**
   * As {@link #connect(String, int, int, long, boolean, int, boolean)} but with an explicit
   * steady-state read timeout (ms) for the dialled connection (the {@code OutboundPeerSessions}
   * 60 s reap).
   */
  public static Connected connect(
      String host,
      int port,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      long networkMagic,
      boolean initiatorOnly,
      int peerSharing,
      boolean perasSupport) {
    Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis, readTimeoutMillis);
    return negotiate(mux, host, port, networkMagic, initiatorOnly, peerSharing, perasSupport);
  }

  /**
   * As above, also requesting {@code peerSharing} (1 to ask the peer to share its known relays).
   */
  public static Connected connect(
      String host,
      int port,
      int connectTimeoutMillis,
      long networkMagic,
      boolean initiatorOnly,
      int peerSharing) {
    Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis);
    return negotiate(mux, host, port, networkMagic, initiatorOnly, peerSharing);
  }

  /** As above, with an explicit steady-state read timeout (ms) for the dialled connection. */
  public static Connected connect(
      String host,
      int port,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      long networkMagic,
      boolean initiatorOnly,
      int peerSharing) {
    Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis, readTimeoutMillis);
    return negotiate(mux, host, port, networkMagic, initiatorOnly, peerSharing);
  }

  /**
   * As the 4-arg {@link #connect(String, int, int, long)} (pure initiator, default read timeout),
   * plus {@code onConnected}: invoked with the elapsed TCP-connect nanos right after the socket
   * comes up and BEFORE the handshake negotiates — for a caller (e.g. a peer-latency scoreboard)
   * that measures the connect RTT specifically, not the combined connect+handshake time. Pass
   * {@code null} to skip.
   */
  public static Connected connect(
      String host,
      int port,
      int connectTimeoutMillis,
      long networkMagic,
      LongConsumer onConnected) {
    long t0 = System.nanoTime();
    Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis);
    if (onConnected != null) {
      onConnected.accept(System.nanoTime() - t0);
    }
    return negotiate(mux, host, port, networkMagic, true, 0);
  }

  private static Connected negotiate(
      Mux mux, String host, int port, long networkMagic, boolean initiatorOnly, int peerSharing) {
    return negotiate(mux, host, port, networkMagic, initiatorOnly, peerSharing, false);
  }

  private static Connected negotiate(
      Mux mux,
      String host,
      int port,
      long networkMagic,
      boolean initiatorOnly,
      int peerSharing,
      boolean perasSupport) {
    if (perasSupport) {
      // C-2 path 4: admit 16/17 at the framing layer on this mux (the peras gate in Mux still
      // fails closed unless the handshake actually negotiates perasSupport).
      mux.allowedProtocols(Mux.N2N_PROTOCOLS);
    }
    HandshakeResult hs;
    try {
      hs =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              networkMagic,
              initiatorOnly,
              peerSharing,
              perasSupport);
    } catch (RuntimeException e) {
      mux.close(); // the peer never answered / the channel died mid-negotiate — don't leak the mux
      throw e;
    }
    if (!(hs instanceof HandshakeResult.Accepted accepted)) {
      mux.close();
      throw new PeerConnectionException(
          "handshake refused by " + host + ":" + port + ": " + hs, hs);
    }
    return new Connected(mux, accepted);
  }
}
