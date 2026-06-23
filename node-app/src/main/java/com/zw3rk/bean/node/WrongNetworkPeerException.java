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
package com.zw3rk.bean.node;

/**
 * #130: a peer's handshake was refused for a <b>permanent</b> reason (wrong network magic /
 * incompatible version data, per {@link PeerBanPolicy#banOnHandshakeRefusal}). Thrown by a {@code
 * PeerSessionFactory} so {@code MultiPeerFollower.runPeer} bans the peer (never re-dial) instead of
 * treating it as a routine reconnectable disconnect — stopping ledger-peer churn from re-selecting a
 * cross-network relay forever.
 */
public final class WrongNetworkPeerException extends RuntimeException {

  private final String peer;
  private final String reason;

  public WrongNetworkPeerException(String peer, String reason) {
    super("wrong-network peer " + peer + " refused handshake (banned): " + reason);
    this.peer = peer;
    this.reason = reason;
  }

  public String peer() {
    return peer;
  }

  public String reason() {
    return reason;
  }
}
