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
package com.zw3rk.bean.network.protocols.peersharing;

import com.zw3rk.bean.network.mux.MuxChannel;
import java.util.List;

/**
 * Initiator side of PeerSharing (mini-protocol 10): ask a peer for more peer addresses, so the
 * peer-selection governor can grow a diverse outbound set. A pull protocol — the client requests,
 * the peer answers with up to that many addresses (possibly fewer, possibly none), then the client
 * may request again or finish with {@link #done()}.
 */
public final class PeerSharingClient {

  private final MuxChannel channel;

  public PeerSharingClient(MuxChannel channel) {
    this.channel = channel;
  }

  /**
   * Send MsgShareRequest for up to {@code amount} peers (a word8, 0..255) and return the peer's
   * reply. The peer may return fewer than requested, or an empty list.
   *
   * @throws IllegalArgumentException if {@code amount} is outside [0, 255].
   */
  public List<PeerAddress> requestPeers(int amount) {
    channel.send(PeerSharing.shareRequest(amount));
    List<PeerAddress> reply = channel.receive(PeerSharing::decodeSharePeers);
    // PS-2: the protocol has no on-wire count cap (a reply is bounded only by the mux ingress cap,
    // ~800 addresses), and a malicious peer may return far more than we asked for. Honour the
    // request by keeping at most `amount` — the governor never needs more from one round.
    return reply.size() > amount ? List.copyOf(reply.subList(0, amount)) : reply;
  }

  /** Send MsgDone — end the protocol; no further requests are made on this channel. */
  public void done() {
    channel.send(PeerSharing.done());
  }
}
