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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A replay-safe wrapper for a {@link ChainSyncFollower.BlockSource}.
 *
 * <p>The source is expected to advance mostly forward; this wrapper protects the ingest path from
 * duplicate {@link ChainEvent.RollForward} delivery by deduplicating by exact {@link IndexPoint}.
 * On rollback, cached points above the rollback target are dropped so the same point can be
 * replayed after a fork is rolled back.
 */
public final class ReplaySafeBlockSource implements ChainSyncFollower.BlockSource {

  private final ChainSyncFollower.BlockSource delegate;
  private final int maxReplaySize;
  private final ArrayDeque<IndexPoint> replayOrder;
  private final Set<IndexPoint> replaySet;

  /** Default keeps enough points for short replays without growth. */
  public ReplaySafeBlockSource(ChainSyncFollower.BlockSource delegate) {
    this(delegate, 1_024);
  }

  public ReplaySafeBlockSource(ChainSyncFollower.BlockSource delegate, int maxReplaySize) {
    if (maxReplaySize < 1) {
      throw new IllegalArgumentException("maxReplaySize must be >= 1");
    }
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.maxReplaySize = maxReplaySize;
    this.replayOrder = new ArrayDeque<>(maxReplaySize);
    this.replaySet = new HashSet<>(maxReplaySize * 2);
  }

  @Override
  public void stream(Optional<IndexPoint> resumeFrom, Consumer<ChainEvent> sink) throws Exception {
    if (resumeFrom.isPresent()) {
      remember(resumeFrom.get());
    }
    delegate.stream(resumeFrom, event -> route(event, sink));
  }

  private void route(ChainEvent event, Consumer<ChainEvent> sink) {
    switch (event) {
      case ChainEvent.RollForward f -> rememberAndEmit(f.block().point(), event, sink);
      case ChainEvent.RollBackward b -> {
        pruneAbove(b.target());
        sink.accept(event);
      }
      case ChainEvent.RollBackwardToOrigin ignored -> {
        clearReplayState();
        sink.accept(event);
      }
    }
  }

  private void rememberAndEmit(IndexPoint point, ChainEvent event, Consumer<ChainEvent> sink) {
    if (!replaySet.contains(point)) {
      remember(point);
      sink.accept(event);
    }
  }

  private void remember(IndexPoint point) {
    if (!replaySet.add(point)) {
      return;
    }
    replayOrder.addLast(point);
    while (replayOrder.size() > maxReplaySize) {
      IndexPoint dropped = replayOrder.removeFirst();
      replaySet.remove(dropped);
    }
  }

  private void pruneAbove(IndexPoint target) {
    replayOrder.removeIf(
        point -> point.slot() > target.slot() || sameSlotCompetingHash(point, target));
    replaySet.clear();
    replaySet.addAll(replayOrder);
  }

  private static boolean sameSlotCompetingHash(IndexPoint point, IndexPoint target) {
    return point.slot() == target.slot() && !point.equals(target);
  }

  private void clearReplayState() {
    replayOrder.clear();
    replaySet.clear();
  }
}
