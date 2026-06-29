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
package com.zw3rk.bean.node.p2p;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import java.net.InetSocketAddress;
import java.util.List;

/**
 * The mux-backed {@link PeerSharingDiscovery.PeerSharingQuerier} (#100): opens a short-lived N2N
 * connection to an established peer, negotiates the handshake <b>requesting PeerSharing</b>, runs
 * the {@link PeerSharingClient} (MsgShareRequest → MsgSharePeers), and closes — turning a connected
 * peer into the addresses it knows. Mirrors {@code PeerDiscovery.discoverFrom} (the from-genesis
 * seed expansion) but for the <em>live</em> follow path's discovery, behind the querier seam so
 * {@link PeerSharingDiscovery} stays network-free and unit-testable.
 *
 * <p>A dedicated, short-lived connection (rather than reusing the follower's mux) keeps this
 * <b>non-invasive</b>: the live follow/diffusion path is untouched. It is best-effort — any
 * connect/handshake/protocol error yields an empty result (a failed share never disrupts the follow
 * loop), and willingness is read from the peer's accepted handshake {@code peerSharing} flag so an
 * unwilling peer is never sent a request (an unexpected PeerSharing request resets the connection
 * on many nodes).
 *
 * <p>Stateless and immutable (the network magic + timeout); safe to share across discovery rounds /
 * threads.
 */
public final class MuxPeerSharingQuerier implements PeerSharingDiscovery.PeerSharingQuerier {

  private final long networkMagic;
  private final int connectTimeoutMillis;

  public MuxPeerSharingQuerier(long networkMagic, int connectTimeoutMillis) {
    this.networkMagic = networkMagic;
    this.connectTimeoutMillis = connectTimeoutMillis;
  }

  @Override
  public List<PeerAddress> requestPeers(PeerAddress from, int amount) {
    InetSocketAddress sa = from.socketAddress();
    try (Mux mux = Mux.connectTcp(sa.getHostString(), sa.getPort(), connectTimeoutMillis)) {
      mux.start();
      // negotiateWithPeerSharing proposes peerSharing=1 as a pure initiator — this is a discovery
      // probe, not a follow connection, so initiator-only is correct (we don't serve our chain
      // here).
      HandshakeResult hs =
          HandshakeClient.negotiateWithPeerSharing(
              mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(hs instanceof HandshakeResult.Accepted accepted)
          || accepted.data().peerSharing() == 0) {
        return List.of(); // wrong network / refused / the peer declined to share
      }
      PeerSharingClient ps = new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING));
      List<PeerAddress> shared = ps.requestPeers(Math.min(amount, 0xFF));
      ps.done();
      return shared;
    } catch (RuntimeException e) {
      return List.of(); // unreachable / handshake / protocol error — best-effort discovery
    }
  }

  /**
   * Whether {@code peer} advertises PeerSharing — discovered by a probe handshake. Best-effort:
   * unreachable / refusing peers report unwilling (we then don't ask them). NB: this opens its own
   * short connection; {@link #requestPeers} also re-checks the flag on its connection, so a peer
   * that flips between the two simply yields no peers rather than being sent an unwanted request.
   */
  @Override
  public boolean isWilling(PeerAddress peer) {
    InetSocketAddress sa = peer.socketAddress();
    try (Mux mux = Mux.connectTcp(sa.getHostString(), sa.getPort(), connectTimeoutMillis)) {
      mux.start();
      HandshakeResult hs =
          HandshakeClient.negotiateWithPeerSharing(
              mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      return hs instanceof HandshakeResult.Accepted accepted && accepted.data().peerSharing() != 0;
    } catch (RuntimeException e) {
      return false;
    }
  }
}
