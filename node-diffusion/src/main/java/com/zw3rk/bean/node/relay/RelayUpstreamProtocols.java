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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import java.util.Set;

/** Immutable protocol-set seam shared by the node and the standalone relay runtime. */
public final class RelayUpstreamProtocols {

  private RelayUpstreamProtocols() {}

  /** Protocols admitted on the authenticated producer-to-relay duplex. */
  public static final Set<Integer> PROTOCOLS =
      Set.of(
          MiniProtocolId.HANDSHAKE.number(),
          MiniProtocolId.CHAIN_SYNC.number(),
          MiniProtocolId.BLOCK_FETCH.number(),
          MiniProtocolId.TX_SUBMISSION2.number(),
          MiniProtocolId.KEEP_ALIVE.number(),
          MiniProtocolId.RELAY_UPSTREAM_AUTH.number(),
          MiniProtocolId.RELAY_BLOCK_PUSH.number());
}
