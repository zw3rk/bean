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

import com.zw3rk.bean.network.mux.Mux;

/**
 * Opens a multiplexed connection to a peer. Injecting this (rather than calling {@link
 * Mux#connectTcp} directly) lets tests drive a {@link SentryFollower} over an in-memory loopback
 * bearer with no real socket. Production uses {@link #tcp(int)}.
 */
@FunctionalInterface
public interface SentryConnector {

  /** Open a started {@link Mux} to {@code peer}, or throw on failure. */
  Mux connect(PeerAddress peer);

  /** The production connector: a real TCP connection with the given connect timeout. */
  static SentryConnector tcp(int timeoutMillis) {
    return peer -> Mux.connectTcp(peer.host(), peer.port(), timeoutMillis);
  }

  /**
   * As {@link #tcp(int)} but with an explicit steady-state read timeout (ms). A sentry KeepAlives
   * every 20 s, so a shorter timeout than the mux's node-sized 135 s default sheds a dead-but-
   * connected peer faster (it never even answers the handshake) without dropping a healthy link.
   */
  static SentryConnector tcp(int connectTimeoutMillis, int readTimeoutMillis) {
    return peer ->
        Mux.connectTcp(peer.host(), peer.port(), connectTimeoutMillis, readTimeoutMillis);
  }
}
