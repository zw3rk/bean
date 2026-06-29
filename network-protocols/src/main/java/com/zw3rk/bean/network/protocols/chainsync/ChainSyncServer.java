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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;

/**
 * Responder side of N2N ChainSync (we serve our chain to a peer, acting as a relay). A thin adapter
 * over the shared {@link ChainSyncResponder} state machine that serves the raw header bytes in
 * {@code MsgRollForward} (the codec handles CBOR-in-CBOR wrapping). Run {@link #run} on its own
 * (virtual) thread; it returns when the peer says it is done or the channel closes.
 */
public final class ChainSyncServer {

  private final ChainSyncResponder responder;

  public ChainSyncServer(MuxChannel channel, ChainReader reader) {
    // N2N RollForward carries the header bytes directly.
    this.responder = new ChainSyncResponder(channel, reader, ChainReader.ServedHeader::header);
  }

  /**
   * As above, attributing any peer protocol violation to {@code peer} and routing it through {@code
   * violations} (so an out-of-protocol / malformed ChainSync message from this peer is logged with
   * its identity and counted).
   */
  public ChainSyncServer(
      MuxChannel channel, ChainReader reader, String peer, ProtocolViolationLog violations) {
    this.responder =
        new ChainSyncResponder(
            channel, reader, ChainReader.ServedHeader::header, peer, violations);
  }

  /** Serve requests until the peer is done or the channel closes. */
  public void run() {
    responder.run();
  }
}
