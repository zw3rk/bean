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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;

/**
 * Messages a ChainSync server can send us (the initiator). Tags match
 * chain-sync.cddl: awaitReply=1, rollForward=2, rollBackward=3,
 * intersectFound=5, intersectNotFound=6, done=7.
 */
public sealed interface ChainSyncMessage
    permits ChainSyncMessage.AwaitReply,
        ChainSyncMessage.RollForward,
        ChainSyncMessage.RollBackward,
        ChainSyncMessage.IntersectFound,
        ChainSyncMessage.IntersectNotFound,
        ChainSyncMessage.Done {

  /** The server has no block yet; it will follow up with a roll message. */
  record AwaitReply() implements ChainSyncMessage {}

  /**
   * Extend our chain by one header. {@code header} is the era-tagged header
   * (the {@code ns8} bytes from inside the outer tag-24 wrapper); decode it with
   * {@link BlockHeader#decode}.
   */
  record RollForward(byte[] header, Tip tip) implements ChainSyncMessage {
    public RollForward {
      header = header.clone();
    }
  }

  /** Roll our chain back to {@code point}. */
  record RollBackward(Point point, Tip tip) implements ChainSyncMessage {}

  /** Intersection with our proposed points was found at {@code point}. */
  record IntersectFound(Point point, Tip tip) implements ChainSyncMessage {}

  /** No intersection with our proposed points; only the tip is returned. */
  record IntersectNotFound(Tip tip) implements ChainSyncMessage {}

  /** The server is done. */
  record Done() implements ChainSyncMessage {}
}
