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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Optional;

/**
 * The "serve-minimal" chain (design §3.2): a sentry holds no chain, but because it negotiates
 * InitiatorAndResponder, a peer it has hot may run <em>its</em> ChainSync/BlockFetch initiators
 * against the sentry's responders. Serving nothing at all would leave those requests unanswered
 * until the peer's response timeout fires and the (all-or-nothing) mux tears the whole connection
 * down — killing tx capture. So we run the real responders over this reader, which answers
 * <em>correctly</em>: an origin tip, no intersection, and no next header (the ChainSync server then
 * holds the reply open with {@code MsgAwaitReply} — a valid "caught up, nothing new" state). No
 * protocol error; the only residual risk is the peer's governor demoting us for delivering no
 * blocks, which the agent measures.
 */
public final class EmptyChainReader implements ChainReader {

  @Override
  public Tip tip() {
    return new Tip(Point.ORIGIN, 0);
  }

  @Override
  public Optional<Point> findIntersect(List<Point> points) {
    return Optional.empty();
  }

  @Override
  public Optional<ServedHeader> nextHeader(Point cursor) {
    return Optional.empty();
  }

  @Override
  public Optional<byte[]> block(Point point) {
    return Optional.empty();
  }
}
