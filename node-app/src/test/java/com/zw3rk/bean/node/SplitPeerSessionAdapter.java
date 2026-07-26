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

import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;

/**
 * Test-only adapter for old scripted peers while retaining the split ChainSync agency contract.
 *
 * <p>Each receive must consume a previously sent request. {@link ChainSyncMessage.AwaitReply}
 * retains that request in flight because it is an agency-yielding acknowledgement, not the final
 * response.
 */
abstract class SplitPeerSessionAdapter implements MultiPeerFollower.PeerSession {

  private int requestsInFlight;

  @Override
  public final void sendRequestNext() {
    requestsInFlight++;
  }

  @Override
  public final ChainSyncMessage receiveNext() {
    if (requestsInFlight == 0) {
      throw new IllegalStateException("receiveNext without an in-flight RequestNext");
    }
    ChainSyncMessage reply = receiveSentRequest();
    if (!(reply instanceof ChainSyncMessage.AwaitReply)) {
      requestsInFlight--;
    }
    return reply;
  }

  /** Return the next scripted response to an already-sent RequestNext. */
  protected abstract ChainSyncMessage receiveSentRequest();
}
