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
package com.zw3rk.bean.sentry.protocol;

import java.util.UUID;

/**
 * The per-connection, privacy-safe peer identity stamped onto every event captured on a link: a
 * fresh {@code connectionId} (so events on one connection group together) and the peer's {@link
 * PeerHmac} (never a raw IP). Built once per dial.
 *
 * @param connectionId unique per connection
 * @param peerIdHmac HMAC of the peer address (design §8)
 * @param peerHmacKeyId which daily key produced {@code peerIdHmac}
 */
public record PeerContext(String connectionId, String peerIdHmac, String peerHmacKeyId) {

  /** A peerless context for sensor-local events (e.g. health). */
  public static final PeerContext NONE = new PeerContext("", "", "");

  /** Build a context for a freshly-dialled peer, computing its HMAC. */
  public static PeerContext forPeer(
      String host, int port, long magic, byte[] dailySecret, String hmacKeyId) {
    return new PeerContext(
        UUID.randomUUID().toString(), PeerHmac.of(dailySecret, host, port, magic), hmacKeyId);
  }
}
