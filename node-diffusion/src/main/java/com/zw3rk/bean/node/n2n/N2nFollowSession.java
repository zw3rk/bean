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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.List;

/**
 * Initiator-side ChainSync and BlockFetch session, independent of active node fork choice and
 * follower orchestration.
 */
public interface N2nFollowSession extends AutoCloseable {

  ChainSyncMessage findIntersect(List<Point> points);

  ChainSyncMessage requestNext();

  /**
   * Send one {@code MsgRequestNext} without waiting. The default pairs a no-op send with {@link
   * #receiveNext()}'s synchronous fallback so simple scripted sessions need only implement {@link
   * #requestNext()}.
   */
  default void sendRequestNext() {
    // Synchronous fallback: receiveNext() performs the combined request/receive.
  }

  /**
   * Receive one ChainSync reply, including an intermediate {@link ChainSyncMessage.AwaitReply}.
   */
  default ChainSyncMessage receiveNext() {
    return requestNext();
  }

  /** Fetch the inclusive point range in chain order. */
  List<byte[]> fetchRange(Point from, Point to);

  @Override
  void close();
}
