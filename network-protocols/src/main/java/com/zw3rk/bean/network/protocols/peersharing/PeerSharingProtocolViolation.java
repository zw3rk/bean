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

import com.zw3rk.bean.network.protocols.ProtocolException;

/**
 * A peer answered {@code MsgShareRequest amount} with more than {@code amount} addresses (N-PS).
 * Mirrors ouroboros-network's {@code PeerSharingProtocolViolation}, which {@code
 * peerSharingClient} throws in the same case; there the exception ends the connection, and callers
 * here must close the bearer too.
 */
public final class PeerSharingProtocolViolation extends ProtocolException {

  private final int requested;
  private final int received;

  public PeerSharingProtocolViolation(int requested, int received) {
    super("peer sharing: asked for " + requested + " peers, received " + received);
    this.requested = requested;
    this.received = received;
  }

  /** The amount we asked for. */
  public int requested() {
    return requested;
  }

  /** How many addresses the peer sent. */
  public int received() {
    return received;
  }
}
