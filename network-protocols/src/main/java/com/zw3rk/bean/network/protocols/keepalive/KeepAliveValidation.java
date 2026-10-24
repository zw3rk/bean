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

/**
 * NET26-1: the responder-side bound of the KeepAlive mini-protocol. Upstream runs the responder
 * until the peer sends {@code Done}, so one thread per peer lives as long as the connection does. A
 * peer that never says {@code Done} then holds a server thread forever; bounding the answered
 * probes bounds that lifetime. At the 20 s probe cadence the follow loop drives, {@link
 * #MAX_ROUNDS} is ~23 days of continuous connection — a legitimate session never reaches it, and a
 * peer cut off by it simply reconnects (the next probe throws, the follow loop redials, and the
 * fresh connection starts a new responder).
 */
public final class KeepAliveValidation {

  /**
   * The most probes one {@link KeepAliveServer} answers before it ends the protocol with a {@link
   * com.zw3rk.bean.network.protocols.ProtocolException}. Answered probes are counted; the
   * {@code Done} handshake is unaffected.
   */
  public static final int MAX_ROUNDS = 100_000;

  private KeepAliveValidation() {}
}
