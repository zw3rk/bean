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

import com.zw3rk.bean.network.mux.MuxChannel;

/**
 * Drives the initiator side of the handshake: propose our supported versions
 * over the handshake mini-protocol channel and decode the peer's reply.
 */
public final class HandshakeClient {

  /** Highest N2N version we currently know how to encode. */
  public static final int MAX_VERSION = 14;

  private HandshakeClient() {}

  /** Negotiate over the full known version range {@code [MIN_VERSION, MAX_VERSION]}. */
  public static HandshakeResult negotiate(MuxChannel handshakeChannel, long networkMagic) {
    return negotiate(handshakeChannel, networkMagic, Handshake.MIN_VERSION, MAX_VERSION);
  }

  /** Negotiate proposing versions {@code [minVersion, maxVersion]}. */
  public static HandshakeResult negotiate(
      MuxChannel handshakeChannel, long networkMagic, int minVersion, int maxVersion) {
    handshakeChannel.send(Handshake.proposeVersions(networkMagic, minVersion, maxVersion));
    return handshakeChannel.receive(Handshake::decodeResponse);
  }
}
