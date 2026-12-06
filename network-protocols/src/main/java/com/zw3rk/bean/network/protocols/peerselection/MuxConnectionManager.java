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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingProtocolViolation;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Optional;

/**
 * The real {@link ConnectionManager}: opens a TCP mux bearer to a peer and negotiates the N2N
 * handshake (cold→warm), then serves PeerSharing over it. Reuses {@link Mux#connectTcp}, {@link
 * HandshakeClient}, and {@link PeerSharingClient} — the same building blocks the M1 follow path
 * uses — without duplicating the follower.
 *
 * <p>{@code activate}/{@code deactivate} are hooks: wiring ChainSync + BlockFetch onto the
 * connection is the consensus follow path's job (a documented seam), so here they are no-ops — a
 * peer can be selected and discovered-from before the heavy protocols are attached. When the
 * follower is integrated it supplies a {@link ConnectionManager} whose connections start/stop those
 * protocols.
 */
public final class MuxConnectionManager implements ConnectionManager {

  private final long networkMagic;
  private final int connectTimeoutMillis;

  /** CN37: ids this dialer admits; the reference base set, never the Leios ids 16-19. */
  static final java.util.Set<Integer> DIAL_PROTOCOLS = Mux.N2N_BASE_PROTOCOLS;

  public MuxConnectionManager(long networkMagic, int connectTimeoutMillis) {
    this.networkMagic = networkMagic;
    this.connectTimeoutMillis = connectTimeoutMillis;
  }

  @Override
  public Optional<PeerConnection> connect(PeerAddress peer) {
    Mux mux = null;
    try {
      InetSocketAddress sa = peer.socketAddress();
      // DIFF-10: Mux.connectTcp already starts the ingress loop, and start() is idempotent — the
      // prior explicit mux.start() here was a redundant no-op.
      // CN37: peer selection speaks only handshake + PeerSharing; admit the reference base set,
      // not the Leios ids 16-19.
      mux =
          Mux.connectTcp(
              sa.getHostString(),
              sa.getPort(),
              connectTimeoutMillis,
              Mux.DEFAULT_READ_TIMEOUT_MILLIS,
              DIAL_PROTOCOLS);
      HandshakeResult result =
          HandshakeClient.negotiateWithPeerSharing(
              mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (result instanceof HandshakeResult.Accepted accepted) {
        // DIFF-10: honour the NEGOTIATED PeerSharing willingness. The default
        // isPeerSharingCapable()=true would let the selection loop ask a peer that did NOT enable
        // PeerSharing, and many peers reset the whole connection on an unexpected PeerSharing
        // request — the exact hazard PeerConnection's javadoc warns about. Reflect the accepted
        // flag so only a consenting peer is ever asked.
        boolean peerSharingCapable = accepted.data().peerSharing() == 1;
        return Optional.of(new MuxPeerConnection(peer, mux, peerSharingCapable));
      }
      mux.close(); // refused — not a usable peer
      return Optional.empty();
    } catch (RuntimeException e) {
      if (mux != null) {
        mux.close();
      }
      return Optional.empty(); // unreachable / handshake error — leave it to the driver's retry
    }
  }

  /** A live mux connection to a peer, over which PeerSharing runs. */
  private static final class MuxPeerConnection implements PeerConnection {
    private final PeerAddress peer;
    private final Mux mux;
    private final boolean peerSharingCapable; // DIFF-10: the peer's negotiated PeerSharing consent

    MuxPeerConnection(PeerAddress peer, Mux mux, boolean peerSharingCapable) {
      this.peer = peer;
      this.mux = mux;
      this.peerSharingCapable = peerSharingCapable;
    }

    @Override
    public PeerAddress peer() {
      return peer;
    }

    @Override
    public boolean isPeerSharingCapable() {
      return peerSharingCapable; // DIFF-10: never ask a peer that did not enable PeerSharing
    }

    @Override
    public void activate() {
      // Hook: start ChainSync + BlockFetch on this connection — attached by the follower.
    }

    @Override
    public void deactivate() {
      // Hook: stop ChainSync + BlockFetch on this connection.
    }

    @Override
    public List<PeerAddress> sharePeers(int amount) {
      try {
        return new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING)).requestPeers(amount);
      } catch (PeerSharingProtocolViolation violation) {
        // N-PS: an oversize reply ends the connection, as upstream's exception does.
        mux.close();
        return List.of();
      } catch (RuntimeException e) {
        return List.of(); // best-effort discovery; a failed share is not fatal
      }
    }

    @Override
    public void close() {
      mux.close();
    }
  }
}
