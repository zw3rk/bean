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
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import java.util.List;
import java.util.function.IntFunction;

/**
 * Responder side of PeerSharing (mini-protocol 10): answer a peer's MsgShareRequest with addresses
 * from our known-peer set, so the peer can discover more of the network. Run {@link #run} on its
 * own (virtual) thread; it returns when the peer says it is done or the channel closes.
 *
 * <p>The set of peers to share is supplied by a {@link IntFunction} {@code peerSource}: given the
 * requested amount, it returns the addresses it is willing to advertise (it may return more than
 * the amount — every production source returns its whole shareable set). HC15: the server then
 * picks the reply with upstream's policy, {@link PeerShareSelection} ({@code
 * computePeerSharingPeers}): a salted-hash order re-salted every 823 s, at most {@code min(amount,
 * 10)} peers. It never returns {@code null} and never exceeds the requested amount.
 */
public final class PeerSharingServer implements Responders.Restartable {

  private final MuxChannel channel;
  private final IntFunction<List<PeerAddress>> peerSource;
  private final String peer; // the connection label, for attributing a violation
  private final ProtocolViolationLog violations;
  private final PeerShareSelection selection;

  public PeerSharingServer(MuxChannel channel, IntFunction<List<PeerAddress>> peerSource) {
    this(channel, peerSource, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} (so a malformed / out-of-protocol PeerSharing request from this peer is logged with
   * its identity and counted).
   */
  public PeerSharingServer(
      MuxChannel channel,
      IntFunction<List<PeerAddress>> peerSource,
      String peer,
      ProtocolViolationLog violations) {
    this(channel, peerSource, peer, violations, PeerShareSelection.shared());
  }

  /** As above, choosing each reply with {@code selection} (tests pass a seeded one). */
  public PeerSharingServer(
      MuxChannel channel,
      IntFunction<List<PeerAddress>> peerSource,
      String peer,
      ProtocolViolationLog violations,
      PeerShareSelection selection) {
    this.channel = channel;
    this.peerSource = peerSource;
    this.peer = peer;
    this.violations = violations;
    this.selection = selection;
  }

  private volatile boolean endedCleanly;

  /** Whether the last {@link #run} ended on the peer's {@code MsgDone}. */
  @Override
  public boolean endedCleanly() {
    return endedCleanly;
  }

  /** Answer share-requests until the peer is done or the channel closes. */
  @Override
  public void run() {
    endedCleanly = false;
    try {
      while (true) {
        PeerSharing.Request request = channel.receive(PeerSharing::decodeRequest);
        switch (request) {
          case PeerSharing.Request.ShareRequest share -> channel.send(replyFor(share.amount()));
          case PeerSharing.Request.Done ignored -> {
            endedCleanly = true;
            return;
          }
        }
      }
    } catch (MuxException disconnected) {
      // peer disconnected / channel closed (also a send after the peer left) — expected, quiet
    } catch (RuntimeException violation) {
      // F1: malformed / out-of-protocol request from the untrusted peer — end cleanly (MUX-W2),
      // attributing the violation to the peer so it is logged + counted (peer de-peerable).
      Responders.endOnViolation(violations, peer, "peer-sharing", violation);
    }
  }

  /**
   * The MsgSharePeers bytes for a request of {@code amount}: at most {@code min(amount, 10)}
   * addresses, chosen by {@link PeerShareSelection} (HC15).
   */
  private byte[] replyFor(int amount) {
    List<PeerAddress> available = peerSource.apply(amount);
    return PeerSharing.sharePeers(
        available == null ? List.of() : selection.select(available, amount));
  }
}
