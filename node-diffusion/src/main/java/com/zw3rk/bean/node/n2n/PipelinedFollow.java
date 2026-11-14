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
package com.zw3rk.bean.node.n2n;

import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;

/** One neutral, scripted-testable step of a pipelined ChainSync follow. */
public final class PipelinedFollow {

  private PipelinedFollow() {}

  /**
   * Top up the request window, receive one reply, and update final/AwaitReply accounting ({@link
   * ChainSyncPipeline#onReply}).
   *
   * @param received highest received header block number, or {@link Long#MIN_VALUE} before one is
   *     known
   */
  public static ChainSyncMessage receive(
      N2nFollowSession session, ChainSyncPipeline pipeline, long received) {
    int toSend = pipeline.topUp(received);
    for (int i = 0; i < toSend; i++) {
      session.sendRequestNext();
    }
    ChainSyncMessage reply = session.receiveNext();
    // HC57: an out-of-state reply (an intersect reply, a server MsgDone, a second AwaitReply for
    // one request) is a ProtocolException, as on the synchronous requestNext path — it used to be
    // counted as a final reply and silently absorbed.
    pipeline.onReply(reply);
    return reply;
  }
}
