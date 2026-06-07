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
package com.zw3rk.bean.network.protocols.keepalive;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ProtocolException;

/** Initiator side of KeepAlive: send a cookie and expect it echoed back. */
public final class KeepAliveClient {

  private final MuxChannel channel;

  public KeepAliveClient(MuxChannel channel) {
    this.channel = channel;
  }

  /**
   * Send a keep-alive with {@code cookie} and return the cookie the peer echoes.
   * Also serves as a round-trip-time probe to keep the bearer warm.
   */
  public int probe(int cookie) {
    channel.send(KeepAlive.keepAlive(cookie));
    int echoed = channel.receive(KeepAlive::decodeResponse);
    if (echoed != (cookie & 0xFFFF)) {
      throw new ProtocolException("keep-alive cookie mismatch: sent " + cookie + ", got " + echoed);
    }
    return echoed;
  }
}
