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
import java.time.Duration;
import java.util.List;

/**
 * Initiator side of PeerSharing (mini-protocol 10): ask a peer for more peer addresses, so the
 * peer-selection governor can grow a diverse outbound set. A pull protocol — the client requests,
 * the peer answers with up to that many addresses (possibly fewer, possibly none), then the client
 * may request again or finish with {@link #done()}.
 */
public final class PeerSharingClient {

  /**
   * DIFF-8: default response deadline for a {@code MsgShareRequest}. Once we send the request the
   * peer holds agency and owes us a {@code MsgSharePeers}; without a bound a peer that keeps the
   * bearer chatty (answering keepalives) but never replies pins the requesting (virtual) thread
   * forever — and since {@code RelayBootstrapDialer}/{@code PeerSelectionLoop} run one in-flight
   * share request at a time, one such hang permanently disables peer-share discovery. A generous
   * 60&nbsp;s bound (the same server-agency window {@code KeepAliveClient} adopted for this hang
   * class, #103) converts the hang into a transport-level {@code MuxException} the callers already
   * treat as a dead peer. Made injectable so a shorter deadline can be dialled in.
   */
  public static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(60);

  private final MuxChannel channel;

  /** The response deadline for {@link #requestPeers}; see {@link #DEFAULT_RESPONSE_TIMEOUT}. */
  private final Duration responseTimeout;

  public PeerSharingClient(MuxChannel channel) {
    this(channel, DEFAULT_RESPONSE_TIMEOUT);
  }

  /**
   * As {@link #PeerSharingClient(MuxChannel)} but with an explicit response deadline (the window a
   * peer that holds agency has to answer our {@code MsgShareRequest} before it is treated as hung).
   * A non-positive duration disables the deadline (blocking waits, the prior behaviour).
   */
  public PeerSharingClient(MuxChannel channel, Duration responseTimeout) {
    this.channel = channel;
    this.responseTimeout = responseTimeout;
  }

  /**
   * Send MsgShareRequest for up to {@code amount} peers (a word8, 0..255) and return the peer's
   * reply. The peer may return fewer than requested, or an empty list.
   *
   * @throws IllegalArgumentException if {@code amount} is outside [0, 255].
   */
  public List<PeerAddress> requestPeers(int amount) {
    channel.send(PeerSharing.shareRequest(amount));
    // DIFF-8: bounded receive — a peer that never answers throws a MuxException rather than pinning
    // this thread (and, with it, the single in-flight peer-share slot) forever.
    List<PeerAddress> reply =
        channel.receive(PeerSharing::decodeSharePeers, responseTimeout.toNanos());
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
