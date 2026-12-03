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

  /**
   * Send one {@code MsgRequestNext} without waiting. Implementations must perform the send here:
   * silently deferring it to {@link #receiveNext()} makes a pipelined caller overstate its
   * in-flight window and can violate ChainSync agency after {@link ChainSyncMessage.AwaitReply}.
   */
  void sendRequestNext();

  /** Receive one ChainSync reply, including an intermediate {@link ChainSyncMessage.AwaitReply}. */
  ChainSyncMessage receiveNext();

  /**
   * As {@link #receiveNext()}, bounded: a reply that does not arrive within {@code timeoutNanos}
   * ends the wait with an exception (a {@code MuxException} on the live session). The default —
   * for scripted sessions — has no bound.
   */
  default ChainSyncMessage receiveNext(long timeoutNanos) {
    return receiveNext();
  }

  /**
   * Whether the last reply was an {@link ChainSyncMessage.AwaitReply}, so the next reply is bound
   * by upstream's {@code MustReply} timeout rather than {@code CanAwait} (ZD222). The default —
   * for scripted sessions — is {@code false}.
   */
  default boolean awaitingReply() {
    return false;
  }

  /**
   * Synchronous convenience: send exactly one request, then wait through every intermediate {@link
   * ChainSyncMessage.AwaitReply} until its final reply arrives.
   */
  default ChainSyncMessage requestNext() {
    sendRequestNext();
    ChainSyncMessage reply;
    do {
      reply = receiveNext();
    } while (reply instanceof ChainSyncMessage.AwaitReply);
    return reply;
  }

  /** Fetch the inclusive point range in chain order. */
  List<byte[]> fetchRange(Point from, Point to);

  /**
   * As {@link #fetchRange(Point, Point)}, with an explicit block-count cap for a caller that
   * already knows how many blocks the range holds (a batch of {@code maxBlocks} headers). This
   * sidesteps the slot-span heuristic inside {@code BlockFetchClient}, which under-counts across
   * Byron epoch-boundary blocks (an EBB shares its successor's slot, so a Byron range holds more
   * blocks than slots). The default keeps backwards compatibility for scripted sessions by
   * delegating to the two-arg form.
   */
  default List<byte[]> fetchRange(Point from, Point to, long maxBlocks) {
    return fetchRange(from, to);
  }

  @Override
  void close();
}
