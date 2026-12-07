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
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.List;
import java.util.Objects;

/**
 * Package-private compatibility adapter for an explicitly synchronous follow session.
 *
 * <p>The adapter permits exactly one pending request. It therefore supports a pipeline depth of one
 * without pretending that a combined {@link Delegate#requestNext()} call sent work ahead. An {@link
 * ChainSyncMessage.AwaitReply} is invalid from the delegate because a combined API has no
 * receive-only operation with which to collect the final reply while the server retains agency.
 */
final class NonPipelinedFollowAdapter implements N2nFollowSession {

  private final Delegate delegate;
  // AD161: atomic, not guarded by the adapter monitor, so close() never waits behind a blocked
  // requestNext().
  private final java.util.concurrent.atomic.AtomicBoolean pending =
      new java.util.concurrent.atomic.AtomicBoolean();

  NonPipelinedFollowAdapter(Delegate delegate) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
  }

  @Override
  public ChainSyncMessage findIntersect(List<Point> points) {
    return delegate.findIntersect(points);
  }

  @Override
  public void sendRequestNext() {
    if (!pending.compareAndSet(false, true)) {
      throw new IllegalStateException("non-pipelined session already has a pending request");
    }
  }

  @Override
  public ChainSyncMessage receiveNext() {
    if (!pending.compareAndSet(true, false)) {
      throw new IllegalStateException("non-pipelined session has no pending request");
    }
    ChainSyncMessage reply = delegate.requestNext();
    if (reply instanceof ChainSyncMessage.AwaitReply) {
      throw new ProtocolException(
          "non-pipelined requestNext returned AwaitReply without a receive-only continuation");
    }
    return reply;
  }

  @Override
  public List<byte[]> fetchRange(Point from, Point to) {
    return delegate.fetchRange(from, to);
  }

  @Override
  public void close() {
    pending.set(false);
    delegate.close();
  }

  /** Combined request/receive surface accepted only by this package-private adapter. */
  interface Delegate extends AutoCloseable {

    ChainSyncMessage findIntersect(List<Point> points);

    /**
     * Send one request and return its final reply. This method must never expose {@link
     * ChainSyncMessage.AwaitReply}.
     */
    ChainSyncMessage requestNext();

    List<byte[]> fetchRange(Point from, Point to);

    @Override
    void close();
  }
}
